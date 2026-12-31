package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_LONG

internal class Windows : OperatingSystem {
    private val kernel = SymbolLookup.libraryLookup("kernel32", Arena.global())
    private val allocate = function("VirtualAlloc")
    private val protect = function("VirtualProtect")
    private val free = function("VirtualFree")
    private val stackLimits = function("GetCurrentThreadStackLimits")

    override fun reserve(bytes: Long): Long = ForeignCalls.virtualAlloc(allocate, 0L, bytes, MEM_RESERVE, PAGE_NOACCESS)

    override fun commit(
        address: Long,
        bytes: Long,
    ): Boolean = ForeignCalls.virtualAlloc(allocate, address, bytes, MEM_COMMIT, PAGE_READWRITE) != OperatingSystem.FAILED

    override fun mapCode(code: ByteArray): Long = mapThenProtect(code) { address, bytes ->
        Arena.ofConfined().use { arena ->
            val previous = arena.allocate(JAVA_LONG)
            ForeignCalls.virtualProtect(protect, address, bytes, PAGE_EXECUTE_READ, previous.address()) != 0
        }
    }

    override fun release(
        address: Long,
        bytes: Long,
    ) {
        // Everything reserved together is freed together, and a size may not be given.
        ForeignCalls.virtualFree(free, address, 0L, MEM_RELEASE)
    }

    override fun currentStack(): ThreadStack = Arena.ofConfined().use { arena ->
        val limits = arena.allocate(JAVA_LONG, 2)
        ForeignCalls.stackLimits(stackLimits, limits.address(), limits.address() + Long.SIZE_BYTES)
        val lowest = limits.getAtIndex(JAVA_LONG, 0)
        ThreadStack.of(lowest, limits.getAtIndex(JAVA_LONG, 1) - lowest)
    }

    private fun function(name: String): MemorySegment = kernel.find(name).orElseThrow { IllegalStateException("$name not found") }

    private companion object {
        const val MEM_COMMIT = 0x1000
        const val MEM_RESERVE = 0x2000
        const val MEM_RELEASE = 0x8000
        const val PAGE_NOACCESS = 0x01
        const val PAGE_READWRITE = 0x04
        const val PAGE_EXECUTE_READ = 0x20
    }
}
