package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.gc.HeapWords
import io.github.charlietap.chasm.memory.GuardedLinearMemory
import io.github.charlietap.chasm.memory.nativeMemoryAddress
import io.github.charlietap.chasm.runtime.memory.LinearMemory
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.calloc
import platform.posix.dlsym
import platform.posix.free
import platform.posix.getenv
import platform.posix.pthread_attr_destroy
import platform.posix.pthread_attr_getstack
import platform.posix.pthread_attr_t
import platform.posix.pthread_self
import platform.posix.pthread_t
import platform.posix.size_tVar
import kotlin.native.CpuArchitecture
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.ref.createCleaner

internal actual val hostName: String get() = "Linux ${Platform.cpuArchitecture.name}"

internal actual val hostTarget: NativeTarget? get() = when (Platform.cpuArchitecture) {
    CpuArchitecture.X64 -> NativeTarget.X64_SYSTEM_V
    CpuArchitecture.ARM64 -> NativeTarget.ARM64
    else -> null
}

internal actual fun setting(name: String): String? = getenv(name.uppercase().replace('.', '_'))?.toKString()

@ThreadLocal
private var ownStack: ThreadStack? = null

internal actual fun lastKnownStack(): ThreadStack = ownStack ?: measureStack().also { stack -> ownStack = stack }

// Not among the functions Kotlin declares for Linux.
private val readAttributes = dlsym(null, "pthread_getattr_np")?.reinterpret<CFunction<(pthread_t, CPointer<pthread_attr_t>) -> Int>>()

internal actual fun measureStack(): ThreadStack = memScoped {
    val attributes = allocArray<ByteVar>(THREAD_ATTRIBUTES_BYTES).reinterpret<pthread_attr_t>()
    if (readAttributes == null || readAttributes(pthread_self(), attributes) != 0) return ThreadStack.Unknown
    val lowest = alloc<COpaquePointerVar>()
    val bytes = alloc<size_tVar>()
    val found = pthread_attr_getstack(attributes, lowest.ptr, bytes.ptr) == 0
    pthread_attr_destroy(attributes)
    if (found) ThreadStack.of(lowest.value.toLong(), bytes.value.toLong()) else ThreadStack.Unknown
}

internal actual fun guardedMemory(
    pages: LinearMemory.Pages,
    maximumPages: LinearMemory.Pages?,
    config: LinearMemoryConfig,
): LinearMemory = GuardedLinearMemory(pages, maximumPages, config, GUARDED_BYTES)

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

internal actual fun addressOf(words: HeapWords): Long = if (words.size == 0) 0L else words.usePinned { pinned -> pinned.addressOf(0).toLong() }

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
