package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.memory.factory.LinearMemoryFactory
import io.github.charlietap.chasm.runtime.address.Address
import io.github.charlietap.chasm.runtime.memory.LinearMemory
import io.github.charlietap.chasm.runtime.memory.OutOfMemoryError
import io.github.charlietap.chasm.runtime.resource.allocation.MemoryAllocator
import io.github.charlietap.chasm.runtime.store.Store
import io.github.charlietap.chasm.type.MemoryType

/**
 * Allocates memories that generated code cannot reach past. Its bounds checks should make that impossible, so should one
 * ever be wrong this stops the process where it would otherwise corrupt it.
 */
internal fun guardedMemoryAllocator(
    store: Store,
    type: MemoryType,
    config: LinearMemoryConfig,
): Address.Memory = MemoryAllocator(store, type, config) { pages, maximumPages, memoryConfig ->
    try {
        guardedMemory(pages, maximumPages, memoryConfig)
    } catch (_: OutOfMemoryError) {
        // A process can be limited to less address space than the guard takes.
        LinearMemoryFactory(pages, maximumPages, memoryConfig)
    }
}

/** An address and an offset, each up to 4 GiB, and then the widest access. */
internal const val GUARDED_BYTES = (1L shl 33) + LinearMemory.PAGE_SIZE
