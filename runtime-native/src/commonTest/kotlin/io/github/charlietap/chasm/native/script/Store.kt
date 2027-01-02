package io.github.charlietap.chasm.native.script

import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.internal.ModuleCode
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.native.MachineCode
import io.github.charlietap.chasm.native.NativeCompilation
import io.github.charlietap.chasm.native.compileInParallel
import io.github.charlietap.chasm.native.environmentVariable
import io.github.charlietap.chasm.native.loweringOptions
import io.github.charlietap.chasm.native.useRequestedConvention
import io.github.charlietap.chasm.embedding.store as embeddingStore
import io.github.charlietap.chasm.runtime.instance.Import as RuntimeImport
import io.github.charlietap.chasm.runtime.store.Store as RuntimeStore

/** A store that says how each module ran, so that a passing suite can be told from an idle backend. */
fun store(config: RuntimeConfig = RuntimeConfig()): Store {
    useRequestedConvention()
    return embeddingStore(config, ::ReportingCode)
}

private class ReportingCode(private val interpreted: ModuleCode) : ModuleCode by MachineCode(null, interpreted, {}) {

    override suspend fun instantiate(
        config: RuntimeConfig,
        store: RuntimeStore,
        module: DecodedModule,
        imports: List<RuntimeImport>,
    ) = compileInParallel(module.module, config.loweringOptions(allocateRegisters = environmentVariable("CHASM_NATIVE_REGISTERS") != "0"))
        .also { compilation ->
            println(
                when (compilation) {
                    is NativeCompilation.Compiled -> "[native] compiled"
                    is NativeCompilation.Unsupported -> "[native] interpreted ${compilation.reasons.keys}"
                },
            )
        }.let { compilation -> MachineCode(compilation, interpreted) {}.instantiate(config, store, module, imports) }
}
