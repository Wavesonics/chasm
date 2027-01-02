package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout.JAVA_LONG

internal class Linux : Posix(anonymous = MAP_PRIVATE or MAP_ANONYMOUS) {
    private val self = optional("pthread_self")
    private val readAttributes = optional("pthread_getattr_np")
    private val attributesStack = optional("pthread_attr_getstack")
    private val destroyAttributes = optional("pthread_attr_destroy")

    // On arm64 the kernel makes instruction caches see a page's contents when the page becomes executable.
    override fun mapCode(code: ByteArray): Long = mapThenProtect(code) { address, bytes ->
        ForeignCalls.mprotect(mprotect, address, bytes, PROT_READ or PROT_EXEC) == 0
    }

    override fun currentStack(): ThreadStack {
        if (self == null || readAttributes == null || attributesStack == null || destroyAttributes == null) return ThreadStack.Unknown
        Arena.ofConfined().use { arena ->
            val attributes = arena.allocate(THREAD_ATTRIBUTES_BYTES.toLong(), Long.SIZE_BYTES.toLong()).address()
            val found = arena.allocate(JAVA_LONG, 2)
            if (ForeignCalls.readAttributes(readAttributes, ForeignCalls.pthreadSelf(self), attributes) != 0) return ThreadStack.Unknown
            val outcome = ForeignCalls.attributesStack(attributesStack, attributes, found.address(), found.address() + Long.SIZE_BYTES)
            ForeignCalls.destroyAttributes(destroyAttributes, attributes)
            if (outcome != 0) return ThreadStack.Unknown
            return ThreadStack.of(found.getAtIndex(JAVA_LONG, 0), found.getAtIndex(JAVA_LONG, 1))
        }
    }

    private companion object {
        const val MAP_ANONYMOUS = 0x20
    }
}
