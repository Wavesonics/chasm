package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.runtime.memory.LinearMemory

/** Why this machine cannot run the backend's code, or null if it can. */
internal expect val unsupportedHost: String?

/** The innermost entry into generated code on this thread. */
internal expect var active: Activation?

/** The address of a C function that passes its last two arguments to [help]. */
internal expect val helperAddress: Long

/** The address of a function in the C library. */
internal expect fun librarySymbol(name: String): Long

/** The address of [memory]'s first byte, which growing it never changes. It is only valid while [memory] is reachable. */
internal expect fun memoryAddress(memory: LinearMemory): Long

/** Calls the machine code at [entry], the module's entry stub. */
internal expect fun enter(
    entry: Long,
    context: Long,
    code: Long,
    values: Long,
    parameterCount: Long,
    resultCount: Long,
): Int

internal expect fun readWord(address: Long): Long

internal expect fun writeWord(
    address: Long,
    value: Long,
)

/** [count] 8 byte words outside the Kotlin heap, all zero, which are freed some time after this is unreachable. */
internal expect class NativeWords(count: Int) {
    val address: Long
}

internal operator fun NativeWords.get(index: Int): Long = readWord(address + index * Long.SIZE_BYTES)

internal operator fun NativeWords.set(
    index: Int,
    value: Long,
) = writeWord(address + index * Long.SIZE_BYTES, value)

/** A copy of [code] that can be run, unmapped some time after this is unreachable. It is never writable and executable at once. */
internal expect class ExecutableMemory(code: ByteArray) {
    val address: Long
}
