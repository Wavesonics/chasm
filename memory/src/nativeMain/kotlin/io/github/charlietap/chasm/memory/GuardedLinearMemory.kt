@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.charlietap.chasm.memory

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.runtime.memory.LinearMemory

/** A memory followed by addresses that nothing else uses and that cannot be accessed, [reservedBytes] in all. */
@InternalChasmApi
fun GuardedLinearMemory(
    pages: LinearMemory.Pages,
    maximumPages: LinearMemory.Pages?,
    reservedBytes: Long,
): LinearMemory = NativeMappedLinearMemory.create(
    pages = pages,
    maximumPages = maximumPages,
    operations = NativeVirtualMemoryOperations(
        reserve = { bytes -> reserveVirtualMemory(maxOf(bytes, reservedBytes)) },
        commit = ::commitVirtualMemory,
        release = { base, bytes -> releaseVirtualMemory(base, maxOf(bytes, reservedBytes)) },
    ),
)
