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
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

/**
 * Instantiates [module] as machine code if this backend and [store]'s configuration allow it, and otherwise for the
 * interpreter, first telling [onFallback] why.
 */
fun instance(
    store: Store,
    module: Module,
    imports: List<Import>,
    config: RuntimeConfig = RuntimeConfig(),
    compilation: NativeCompilation = compile(module, meterFuel = store.store.config.meterFuel),
    onFallback: (Map<String, Int>) -> Unit = {},
): ChasmResult<Instance, ChasmError.ExecutionError> {
    val storeConfig = store.store.config
    val refused = when {
        storeConfig.interruptible -> mapOf("interrupts" to 1)
        compilation is NativeCompilation.Unsupported -> compilation.reasons
        else -> null
    }
    if (refused != null) {
        onFallback(refused)
        return interpretedInstance(store, module, imports, config)
    }
    compilation as NativeCompilation.Compiled
    require(compilation.meterFuel == storeConfig.meterFuel) { "the module was compiled for a store that ${if (compilation.meterFuel) "meters" else "does not meter"} fuel" }
    val declarations = module._declarations()
    return instantiate(store, imports, config, { null }) { effectiveConfig, runtime, runtimeImports ->
        ModuleInstantiator(effectiveConfig, runtime, declarations, runtimeImports) { runtimeStore, instance, _, _ ->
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
