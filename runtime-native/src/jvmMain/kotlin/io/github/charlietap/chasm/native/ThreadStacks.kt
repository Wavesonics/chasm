package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_LONG

internal object ThreadStacks {
    private val self = optional("pthread_self")
    private val read = optional("pthread_getattr_np")
    private val stack = optional("pthread_attr_getstack")
    private val destroy = optional("pthread_attr_destroy")

    private val known = ThreadLocal.withInitial { find() }

    fun lastKnown(): ThreadStack = known.get()

    fun measure(): ThreadStack = find().also(known::set)

    private fun find(): ThreadStack {
        if (self == null || read == null || stack == null || destroy == null) return ThreadStack.Unknown
        Arena.ofConfined().use { arena ->
            val attributes = arena.allocate(THREAD_ATTRIBUTES_BYTES.toLong(), Long.SIZE_BYTES.toLong()).address()
            val found = arena.allocate(JAVA_LONG, 2)
            if (ForeignCalls.readAttributes(read, ForeignCalls.pthreadSelf(self), attributes) != 0) return ThreadStack.Unknown
            val outcome = ForeignCalls.attributesStack(stack, attributes, found.address(), found.address() + Long.SIZE_BYTES)
            ForeignCalls.destroyAttributes(destroy, attributes)
            if (outcome != 0) return ThreadStack.Unknown
            return ThreadStack.of(found.getAtIndex(JAVA_LONG, 0), found.getAtIndex(JAVA_LONG, 1))
        }
    }

    private fun optional(name: String): MemorySegment? = Linker.nativeLinker().defaultLookup().find(name).orElse(null)
}
