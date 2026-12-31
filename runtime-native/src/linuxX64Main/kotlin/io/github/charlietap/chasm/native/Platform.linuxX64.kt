package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.memory.nativeMemoryAddress
import io.github.charlietap.chasm.runtime.memory.LinearMemory
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.pointed
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import platform.posix.calloc
import platform.posix.dlsym
import platform.posix.free
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.ref.createCleaner

internal actual val unsupportedHost: String? get() = null

@ThreadLocal
internal actual var active: Activation? = null

internal actual val helperAddress: Long = staticCFunction { _: Long, operation: Int, values: Long -> help(operation, values) }.toLong()

internal actual fun librarySymbol(name: String): Long = checkNotNull(dlsym(null, name)) { "$name not found" }.toLong()

internal actual fun memoryAddress(memory: LinearMemory): Long = nativeMemoryAddress(memory)

internal actual fun enter(
    entry: Long,
    context: Long,
    code: Long,
    values: Long,
    parameterCount: Long,
    resultCount: Long,
): Int = checkNotNull(entry.toCPointer<CFunction<(Long, Long, Long, Long, Long) -> Int>>())(context, code, values, parameterCount, resultCount)

internal actual fun readWord(address: Long): Long = checkNotNull(address.toCPointer<LongVar>()).pointed.value

internal actual fun writeWord(
    address: Long,
    value: Long,
) {
    checkNotNull(address.toCPointer<LongVar>()).pointed.value = value
}

internal actual class NativeWords actual constructor(count: Int) {
    private val words = checkNotNull(calloc(count.convert(), Long.SIZE_BYTES.convert())) { "cannot allocate $count words" }

    actual val address: Long = words.toLong()

    @Suppress("unused")
    private val cleaner = createCleaner(words) { allocated -> free(allocated) }
}
