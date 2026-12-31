package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_LONG

internal class Posix : OperatingSystem {
    private val mmap = function("mmap")
    private val mprotect = function("mprotect")
    private val munmap = function("munmap")

    private val self = optional("pthread_self")
    private val readAttributes = optional("pthread_getattr_np")
    private val attributesStack = optional("pthread_attr_getstack")
    private val destroyAttributes = optional("pthread_attr_destroy")

    override fun reserve(bytes: Long): Long {
        val address = ForeignCalls.mmap(mmap, bytes, PROT_NONE, MAP_PRIVATE or MAP_ANONYMOUS)
        return if (address == MAP_FAILED) OperatingSystem.FAILED else address
    }

    override fun commit(
        address: Long,
        bytes: Long,
    ): Boolean = ForeignCalls.mprotect(mprotect, address, bytes, PROT_READ or PROT_WRITE) == 0

    override fun makeExecutable(
        address: Long,
        bytes: Long,
    ): Boolean = ForeignCalls.mprotect(mprotect, address, bytes, PROT_READ or PROT_EXEC) == 0

    override fun release(
        address: Long,
        bytes: Long,
    ) {
        ForeignCalls.munmap(munmap, address, bytes)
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

    private fun optional(name: String): MemorySegment? = Linker.nativeLinker().defaultLookup().find(name).orElse(null)

    private fun function(name: String): MemorySegment = checkNotNull(optional(name)) { "$name not found" }

    private companion object {
        const val PROT_NONE = 0
        const val PROT_READ = 1
        const val PROT_WRITE = 2
        const val PROT_EXEC = 4
        const val MAP_PRIVATE = 2
        const val MAP_ANONYMOUS = 0x20
        const val MAP_FAILED = -1L
    }
}
