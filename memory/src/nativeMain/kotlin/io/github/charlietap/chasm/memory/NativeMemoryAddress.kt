package io.github.charlietap.chasm.memory

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.runtime.memory.LinearMemory

/** The address of [memory]'s first byte, which growing it never changes. It is only valid while [memory] is reachable. */
@InternalChasmApi
fun nativeMemoryAddress(
    memory: LinearMemory,
): Long = (memory as NativeMappedLinearMemory).baseAddress
