@file:JvmName("NativePlatform")

package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.ffm.ForeignCalls
import io.github.charlietap.chasm.gc.HeapWords
import io.github.charlietap.chasm.host.ByteBufferHostMemory
import io.github.charlietap.chasm.host.UnsafeHostApi
import io.github.charlietap.chasm.memory.ByteBufferLinearMemory
import io.github.charlietap.chasm.runtime.memory.LinearMemory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.ref.Cleaner

internal actual val hostName: String = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"

internal actual val hostTarget: NativeTarget? = run {
    val linux = System.getProperty("os.name") == "Linux"
    when (System.getProperty("os.arch")) {
        "amd64" -> if (isWindows) NativeTarget.X64_WINDOWS else NativeTarget.X64_SYSTEM_V.takeIf { linux }
        "aarch64" -> NativeTarget.ARM64.takeIf { linux || isMac }
        else -> null
    }
}

internal actual fun setting(name: String): String? = System.getProperty(name) ?: System.getenv(name.uppercase().replace('.', '_'))

internal actual fun lastKnownStack(): ThreadStack = ThreadStacks.lastKnown()

internal actual fun measureStack(): ThreadStack = ThreadStacks.measure()

internal actual fun guardedMemory(
    pages: LinearMemory.Pages,
    maximumPages: LinearMemory.Pages?,
    config: LinearMemoryConfig,
): LinearMemory = ByteBufferLinearMemory(pages, maximumPages, config, GuardedBacking)

private val innermost = ThreadLocal<Activation?>()

internal actual var active: Activation?
    get() = innermost.get()
    set(value) = innermost.set(value)

// The arguments and the name of this function are repeated in reachability-metadata.json.
@Suppress("unused", "UNUSED_PARAMETER")
private fun helper(
    context: Long,
    operation: Int,
    values: Long,
): Int = help(operation, values)

internal actual val helperAddress: Long by lazy {
    val lookup = MethodHandles.lookup()
    val type = MethodType.methodType(Int::class.java, Long::class.java, Int::class.java, Long::class.java)
    val target = lookup.findStatic(lookup.lookupClass(), "helper", type)
    Linker.nativeLinker().upcallStub(target, FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_LONG), Arena.global()).address()
}

internal actual fun librarySymbol(name: String): Long =
    Linker.nativeLinker().defaultLookup().find(name).orElseThrow { IllegalStateException("$name not found") }.address()

@OptIn(UnsafeHostApi::class)
internal actual fun memoryAddress(memory: LinearMemory): Long =
    MemorySegment.ofBuffer((memory as ByteBufferHostMemory).unsafeBorrowByteBuffer()).address()

internal actual fun enter(
    entry: Long,
    context: Long,
    code: Long,
    values: Long,
    parameterCount: Long,
    resultCount: Long,
): Int = ForeignCalls.enter(entry, context, code, values, parameterCount, resultCount)

internal actual fun readWord(address: Long): Long = ForeignCalls.readWord(address)

internal actual fun addressOf(words: HeapWords): Long = MemorySegment.ofBuffer(checkNotNull(words.buffer)).address()

internal actual fun writeWord(
    address: Long,
    value: Long,
) = ForeignCalls.writeWord(address, value)

internal actual class NativeWords actual constructor(count: Int) {
    // Reachable, it keeps the words allocated.
    private val segment = Arena.ofAuto().allocate(JAVA_LONG, count.toLong())

    actual val address: Long = segment.address()
}

private val cleaner = Cleaner.create()

internal actual class ExecutableMemory actual constructor(
    code: ByteArray,
) {
    actual val address: Long

    init {
        val system = operatingSystem
        val size = code.size.toLong()
        val mapping = system.mapCode(code)
        check(mapping != OperatingSystem.FAILED) { "cannot make $size bytes of code executable" }
        address = mapping
        cleaner.register(this) { system.release(mapping, size) }
    }
}
