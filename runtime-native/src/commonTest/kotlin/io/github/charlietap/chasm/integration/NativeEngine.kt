package io.github.charlietap.chasm.integration

import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.native.script.store as nativeStore

/** Differs from the interpreter only in its store. */
class NativeEngine : Engine by Interpreter() {

    override fun name(): String = NATIVE

    override fun store(
        module: Module,
        config: RuntimeConfig,
    ): Store = nativeStore(config)
}
