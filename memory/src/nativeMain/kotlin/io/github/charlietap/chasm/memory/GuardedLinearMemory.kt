@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.charlietap.chasm.memory

import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.runtime.memory.LinearMemory

/** A memory followed by addresses that nothing else uses and that cannot be accessed, [reservedBytes] in all. */
fun GuardedLinearMemory(
    pages: LinearMemory.Pages,
    maximumPages: LinearMemory.Pages?,
    config: LinearMemoryConfig,
    reservedBytes: Long,
): LinearMemory = NativeMappedLinearMemory.create(
    pages = pages,
    maximumPages = maximumPages,
    config = config,
    operations = NativeVirtualMemoryOperations(
        reserve = { bytes -> reserveVirtualMemory(maxOf(bytes, reservedBytes)) },
        commit = ::commitVirtualMemory,
        release = { base, bytes -> releaseVirtualMemory(base, maxOf(bytes, reservedBytes)) },
    ),
)
