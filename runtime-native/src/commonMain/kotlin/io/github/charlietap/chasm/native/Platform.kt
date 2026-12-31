package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.gc.HeapWords
import io.github.charlietap.chasm.runtime.memory.LinearMemory

/** The operating system and processor, for people to read. */
internal expect val hostName: String

/** The kind of code this process can run, or null if the backend has none for it. */
internal expect val hostTarget: NativeTarget?

/** A setting of the process called [name], from the environment as `CHASM_NATIVE` if [name] is `chasm.native`. */
internal expect fun setting(name: String): String?

/**
 * The stack this thread was last found to be on. A virtual thread can have moved to another since, even just after this
 * returns.
 */
internal expect fun lastKnownStack(): ThreadStack

/** Finds the stack this thread is on now. */
internal expect fun measureStack(): ThreadStack

/** A memory with nothing accessible in the [GUARDED_BYTES] from its start but the memory itself. */
internal expect fun guardedMemory(
    pages: LinearMemory.Pages,
    maximumPages: LinearMemory.Pages?,
    config: LinearMemoryConfig,
): LinearMemory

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

/** Where [words] are, which has to be for good. */
internal expect fun addressOf(words: HeapWords): Long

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
