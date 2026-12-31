package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Arena

internal class MacOs : Posix(anonymous = MAP_PRIVATE or MAP_ANONYMOUS) {
    private val self = function("pthread_self")
    private val stackEnd = function("pthread_get_stackaddr_np")
    private val stackBytes = function("pthread_get_stacksize_np")

    private val writeCode = function("pthread_jit_write_with_callback_np")
    private val invalidateInstructions = function("sys_icache_invalidate")
    private val openMemory = function("fmemopen")
    private val setBuffer = function("setvbuf")
    private val write = function("fwrite")
    private val flush = function("fflush")
    private val close = function("fclose")

    /**
     * Each thread sees code memory as either writable or executable, and a JVM's own code is in such memory too. So none of
     * it may run while a thread can write, and the copy has to be made by a C function that the system calls in between.
     * That is `fflush`, for a stream onto the code memory with all of the code waiting in its buffer.
     */
    override fun mapCode(code: ByteArray): Long {
        val bytes = code.size.toLong()
        val address = map(bytes, PROT_READ or PROT_WRITE or PROT_EXEC, anonymous or MAP_JIT)
        if (address == OperatingSystem.FAILED) return OperatingSystem.FAILED
        if (copy(code, address)) {
            ForeignCalls.invalidateInstructions(invalidateInstructions, address, bytes)
            return address
        }
        release(address, bytes)
        return OperatingSystem.FAILED
    }

    private fun copy(
        code: ByteArray,
        address: Long,
    ): Boolean = Arena.ofConfined().use { arena ->
        val bytes = code.size.toLong()
        val source = arena.allocate(bytes)
        ForeignCalls.copy(code, source.address())
        // A stream writes what would fill its buffer straight away, so that must have room to spare.
        val buffer = arena.allocate(bytes + 1)
        // Opened for reading too, as one only for writing starts by clearing the memory. It is binary, so adds no terminator.
        val stream = ForeignCalls.openMemory(openMemory, address, bytes, arena.allocateFrom("r+b").address())
        if (stream == 0L) return false
        val copied = ForeignCalls.setBuffer(setBuffer, stream, buffer.address(), FULL_BUFFERING, bytes + 1) == 0 &&
            ForeignCalls.write(write, source.address(), bytes, stream) == bytes &&
            ForeignCalls.callWritingCode(writeCode, flush, stream) == 0
        ForeignCalls.close(close, stream)
        copied
    }

    override fun currentStack(): ThreadStack {
        val thread = ForeignCalls.pthreadSelf(self)
        val end = ForeignCalls.ofThread(stackEnd, thread)
        val bytes = ForeignCalls.ofThread(stackBytes, thread)
        return ThreadStack.of(end - bytes, bytes)
    }

    private companion object {
        const val MAP_ANONYMOUS = 0x1000
        const val MAP_JIT = 0x800
        const val FULL_BUFFERING = 0
    }
}
