package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.parallel.ParallelTaskExecutor
import io.github.charlietap.chasm.parallel.availableParallelProcessors
import io.github.charlietap.chasm.parallel.coroutines.CallerParticipatingParallelTaskExecutor
import kotlinx.coroutines.Dispatchers

/** How many threads compiling may use, however many modules are being compiled. */
internal val compileWorkers: Int = minOf(MAXIMUM_COMPILE_WORKERS, availableParallelProcessors())

internal val compileExecutor: ParallelTaskExecutor = CallerParticipatingParallelTaskExecutor(
    dispatcher = Dispatchers.Default,
    parallelism = compileWorkers,
)

private const val MAXIMUM_COMPILE_WORKERS = 6
