package io.github.charlietap.chasm.integration

import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.error.ChasmError
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes.flatMap
import io.github.charlietap.chasm.embedding.validate
import io.github.charlietap.chasm.native.instance
import io.github.charlietap.chasm.native.useRequestedConvention

/** Instantiates modules through this module, which leaves everything else to the interpreter's embedding functions. */
class NativeEngine : Engine by Interpreter() {

    init {
        useRequestedConvention()
    }

    override fun name(): String = NATIVE

    override fun instantiate(
        bytes: ByteArray,
        store: Store,
        imports: List<Import>,
        config: RuntimeConfig,
    ): ChasmResult<Instance, ChasmError> = module(bytes)
        .flatMap { module -> validate(module) }
        .flatMap { module -> instance(store, module, imports, config) }
}
