package io.github.charlietap.chasm.native

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.github.charlietap.chasm.config.CpuLimits
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.diagnostic.TrapSource
import io.github.charlietap.chasm.embedding.error.InstantiationError
import io.github.charlietap.chasm.embedding.internal.ModuleCode
import io.github.charlietap.chasm.embedding.internal.instantiate
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.executor.instantiator.ModuleInstantiator
import io.github.charlietap.chasm.executor.invoker.FunctionInvoker
import io.github.charlietap.chasm.executor.invoker.compiled.CompiledFunctionInstallation
import io.github.charlietap.chasm.executor.invoker.compiled.installCompiledFunctions
import io.github.charlietap.chasm.runtime.error.ModuleTrapError
import io.github.charlietap.chasm.runtime.instance.FunctionInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.embedding.store as interpreterStore
import io.github.charlietap.chasm.runtime.instance.Import as RuntimeImport
import io.github.charlietap.chasm.runtime.store.Store as RuntimeStore

/**
 * A store that compiles every module instantiated in it to machine code if this backend supports it, and otherwise
 * interprets it, first telling [onFallback] why.
 */
fun store(
    config: RuntimeConfig = RuntimeConfig(),
    onFallback: (Map<String, Int>) -> Unit = {},
): Store = interpreterStore(config) { interpreted -> MachineCode(null, interpreted, onFallback) }

/**
 * Instantiates [module] in [store], which can also be an interpreter's, as the machine code in [compilation] or else for
 * the interpreter, first telling [onFallback] why. Without a [compilation] it is compiled now.
 */
suspend fun instance(
    store: Store,
    module: Module,
    imports: List<Import>,
    compilation: NativeCompilation? = null,
    onFallback: (Map<String, Int>) -> Unit = {},
): ChasmResult<Instance, InstantiationError> = instantiate(store, module, imports) { interpreted -> MachineCode(compilation, interpreted, onFallback) }

internal class MachineCode(
    private val compilation: NativeCompilation?,
    private val interpreted: ModuleCode,
    private val onFallback: (Map<String, Int>) -> Unit,
) : ModuleCode {

    override suspend fun instantiate(
        config: RuntimeConfig,
        store: RuntimeStore,
        module: DecodedModule,
        imports: List<RuntimeImport>,
    ): Result<ModuleInstance, ModuleTrapError> {
        val meterFuel = config.limits.cpu is CpuLimits.Metered
        return when (val compilation = compilation ?: compileInParallel(module.module, config.loweringOptions())) {
            is NativeCompilation.Unsupported -> {
                onFallback(compilation.reasons)
                interpreted.instantiate(config, store, module, imports)
            }
            is NativeCompilation.Compiled -> {
                require(compilation.meterFuel == meterFuel) { "the module was compiled for a store that ${if (compilation.meterFuel) "meters" else "does not meter"} fuel" }
                require(compilation.interruptible == config.interrupts) { "the module was compiled for a store that ${if (compilation.interruptible) "allows" else "does not allow"} interrupts" }
                instantiate(compilation, config, store, module, imports)
            }
        }
    }

    private fun instantiate(
        compilation: NativeCompilation.Compiled,
        config: RuntimeConfig,
        store: RuntimeStore,
        module: DecodedModule,
        imports: List<RuntimeImport>,
    ) = ModuleInstantiator(
        config = config,
        store = store,
        module = module.declarations,
        imports = imports,
        memoryAllocator = ::guardedMemoryAllocator,
        codeInstaller = { _, instance ->
            instance.compiledFrames = NativeFrames
            val native = NativeModule(compilation, store, instance)
            val defined = module.declarations.functionTypeIndices.size
            val imported = instance.functionAddresses.size - defined
            installCompiledFunctions(
                store,
                List(defined) { index ->
                    val function = store.functions[instance.functionAddresses[imported + index].address] as FunctionInstance.WasmFunction
                    CompiledFunctionInstallation(function, native.function(index, store.types.table.functionType(function.rtt.value)))
                },
            )
            Ok(Unit)
        },
        startInvoker = ::FunctionInvoker,
    )

    override fun trapSource(
        module: DecodedModule,
        instance: ModuleInstance,
    ): TrapSource? = if (instance.compiledFrames === NativeFrames) NativeTrapSource(instance, module) else interpreted.trapSource(module, instance)
}
