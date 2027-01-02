package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls

internal class MacOs : Posix(anonymous = MAP_PRIVATE or MAP_ANONYMOUS) {
    private val self = function("pthread_self")
    private val stackEnd = function("pthread_get_stackaddr_np")
    private val stackBytes = function("pthread_get_stacksize_np")

    private val invalidateInstructions = function("sys_icache_invalidate")

    /**
     * MAP_JIT would not do in a JVM. Its own code is in such memory, which stops being executable for a thread while that
     * thread can write to any of it. A hardened app needs `allow-unsigned-executable-memory` for memory without the flag.
     */
    override fun mapCode(code: ByteArray): Long = mapThenProtect(code) { address, bytes ->
        ForeignCalls.invalidateInstructions(invalidateInstructions, address, bytes)
        ForeignCalls.mprotect(mprotect, address, bytes, PROT_READ or PROT_EXEC) == 0
    }

    override fun currentStack(): ThreadStack {
        val thread = ForeignCalls.pthreadSelf(self)
        val end = ForeignCalls.ofThread(stackEnd, thread)
        val bytes = ForeignCalls.ofThread(stackBytes, thread)
        return ThreadStack.of(end - bytes, bytes)
    }

    private companion object {
        const val MAP_ANONYMOUS = 0x1000
    }
}
