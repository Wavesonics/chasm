@file:JvmName("NativePlatform")

package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.config.LinearMemoryConfig
import io.github.charlietap.chasm.ffm.ForeignCalls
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

internal const val PROT_NONE = 0
internal const val PROT_READ = 1
internal const val PROT_WRITE = 2
private const val PROT_EXEC = 4
internal const val MAP_PRIVATE = 2
internal const val MAP_ANONYMOUS = 0x20
internal const val MAP_FAILED = -1L

internal actual val unsupportedHost: String? = run {
    val host = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
    if (host == "Linux amd64") null else "machine code for $host"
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

internal fun function(name: String): MemorySegment =
    Linker.nativeLinker().defaultLookup().find(name).orElseThrow { IllegalStateException("$name not found") }

internal actual fun librarySymbol(name: String): Long = function(name).address()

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
        val size = code.size.toLong()
        val unmap = function("munmap")
        val mapping = ForeignCalls.mmap(function("mmap"), size, PROT_READ or PROT_WRITE, MAP_PRIVATE or MAP_ANONYMOUS)
        check(mapping != MAP_FAILED) { "cannot map $size bytes for code" }
        ForeignCalls.copy(code, mapping)
        if (ForeignCalls.mprotect(function("mprotect"), mapping, size, PROT_READ or PROT_EXEC) != 0) {
            ForeignCalls.munmap(unmap, mapping, size)
            error("cannot make code executable")
        }
        address = mapping
        cleaner.register(this) { ForeignCalls.munmap(unmap, mapping, size) }
    }
}
