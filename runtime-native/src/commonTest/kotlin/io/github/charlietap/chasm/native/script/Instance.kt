package io.github.charlietap.chasm.native.script

import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.error.ChasmError
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.native.NativeCompilation
import io.github.charlietap.chasm.native.compile
import io.github.charlietap.chasm.native.environmentVariable
import io.github.charlietap.chasm.native.useRequestedConvention
import io.github.charlietap.chasm.native.instance as nativeInstance

/** Says how each module ran, so that a passing suite can be told from an idle backend. */
fun instance(
    store: Store,
    module: Module,
    imports: List<Import>,
    config: RuntimeConfig = RuntimeConfig(),
): ChasmResult<Instance, ChasmError.ExecutionError> {
    useRequestedConvention()
    val compilation = compile(module, allocateRegisters = environmentVariable("CHASM_NATIVE_REGISTERS") != "0", traceable = config.debugInfo)
    println(
        when (compilation) {
            is NativeCompilation.Compiled -> "[native] compiled"
            is NativeCompilation.Unsupported -> "[native] interpreted ${compilation.reasons.keys}"
        },
    )
    return nativeInstance(store, module, imports, config, compilation)
}
