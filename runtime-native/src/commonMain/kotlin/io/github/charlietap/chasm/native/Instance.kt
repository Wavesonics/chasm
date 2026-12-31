package io.github.charlietap.chasm.native

import com.github.michaelbull.result.Ok
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.error.ChasmError
import io.github.charlietap.chasm.embedding.internal.instantiate
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes._declarations
import io.github.charlietap.chasm.executor.instantiator.ModuleInstantiator
import io.github.charlietap.chasm.executor.invoker.compiled.CompiledFunctionInstallation
import io.github.charlietap.chasm.executor.invoker.compiled.installCompiledFunctions
import io.github.charlietap.chasm.runtime.instance.FunctionInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

/**
 * Instantiates [module] as machine code if this backend supports it, and otherwise for the interpreter, first telling
 * [onFallback] why.
 */
fun instance(
    store: Store,
    module: Module,
    imports: List<Import>,
    config: RuntimeConfig = RuntimeConfig(),
    compilation: NativeCompilation = compileFor(store, module, config),
    onFallback: (Map<String, Int>) -> Unit = {},
): ChasmResult<Instance, ChasmError.ExecutionError> {
    if (compilation !is NativeCompilation.Compiled) {
        onFallback((compilation as NativeCompilation.Unsupported).reasons)
        return interpretedInstance(store, module, imports, config)
    }
    val storeConfig = store.store.config
    require(compilation.meterFuel == storeConfig.meterFuel) { "the module was compiled for a store that ${if (compilation.meterFuel) "meters" else "does not meter"} fuel" }
    require(compilation.interruptible == storeConfig.interruptible) { "the module was compiled for a store that ${if (compilation.interruptible) "allows" else "does not allow"} interrupts" }
    val declarations = module._declarations()
    val trapSource = { instance: ModuleInstance -> NativeTrapSource(instance, module) }
    return instantiate(store, imports, config, trapSource) { effectiveConfig, runtime, runtimeImports ->
        ModuleInstantiator(effectiveConfig, runtime, declarations, runtimeImports, ::guardedMemoryAllocator) { runtimeStore, instance, _, _ ->
            if (compilation.traceable) instance.compiledFrames = NativeFrames
            val native = NativeModule(compilation, runtimeStore, instance)
            val defined = declarations.functionTypeIndices.size
            val imported = instance.functionAddresses.size - defined
            installCompiledFunctions(
                runtimeStore,
                List(defined) { index ->
                    val function = runtimeStore.functions[instance.functionAddresses[imported + index].address] as FunctionInstance.WasmFunction
                    CompiledFunctionInstallation(function, native.function(index, function.functionType))
                },
            )
            Ok(Unit)
        }
    }
}

private fun compileFor(
    store: Store,
    module: Module,
    runtimeConfig: RuntimeConfig,
): NativeCompilation {
    val config = store.store.config
    return compile(module, meterFuel = config.meterFuel, interruptible = config.interruptible, traceable = runtimeConfig.debugInfo)
}
