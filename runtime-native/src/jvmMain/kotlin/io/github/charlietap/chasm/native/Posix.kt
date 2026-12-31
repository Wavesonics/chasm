package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment

internal abstract class Posix(
    /** What this system calls memory that is private and not backed by a file. */
    protected val anonymous: Int,
) : OperatingSystem {
    protected val mmap = function("mmap")
    protected val mprotect = function("mprotect")
    private val munmap = function("munmap")

    override fun reserve(bytes: Long): Long = map(bytes, PROT_NONE, anonymous)

    protected fun map(
        bytes: Long,
        protection: Int,
        flags: Int,
    ): Long {
        val address = ForeignCalls.mmap(mmap, bytes, protection, flags)
        return if (address == MAP_FAILED) OperatingSystem.FAILED else address
    }

    override fun commit(
        address: Long,
        bytes: Long,
    ): Boolean = ForeignCalls.mprotect(mprotect, address, bytes, PROT_READ or PROT_WRITE) == 0

    override fun release(
        address: Long,
        bytes: Long,
    ) {
        ForeignCalls.munmap(munmap, address, bytes)
    }

    protected fun optional(name: String): MemorySegment? = Linker.nativeLinker().defaultLookup().find(name).orElse(null)

    protected fun function(name: String): MemorySegment = checkNotNull(optional(name)) { "$name not found" }

    protected companion object {
        const val PROT_NONE = 0
        const val PROT_READ = 1
        const val PROT_WRITE = 2
        const val PROT_EXEC = 4
        const val MAP_PRIVATE = 2
        private const val MAP_FAILED = -1L
    }
}
