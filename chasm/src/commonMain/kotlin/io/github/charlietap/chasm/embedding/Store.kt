package io.github.charlietap.chasm.embedding

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.compiler.frontend.diagnostic.TrapSourceLocator
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.internal.InterpretedCode
import io.github.charlietap.chasm.embedding.internal.InterpreterTrapSources
import io.github.charlietap.chasm.embedding.internal.ModuleCode
import io.github.charlietap.chasm.embedding.internal.StoreRuntime
import io.github.charlietap.chasm.embedding.internal.interpreterEngine
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.parallel.coroutines.DefaultCoroutineParallelTaskExecutor
import io.github.charlietap.chasm.runtime.store.Store as RuntimeStore

fun store(config: RuntimeConfig = RuntimeConfig()): Store {
    return store(config) { interpreted -> interpreted }
}

/** A store whose modules get their code from [code], which can fall back on the interpreted code it gets. */
@InternalChasmApi
fun store(
    config: RuntimeConfig,
    code: (interpreted: ModuleCode) -> ModuleCode,
): Store {
    return interpreterEngine(
        storeRuntime = StoreRuntime(RuntimeStore(config = config)),
        interpreted = InterpretedCode(DefaultCoroutineParallelTaskExecutor, InterpreterTrapSources(TrapSourceLocator())),
        code = code,
    ).store
}
