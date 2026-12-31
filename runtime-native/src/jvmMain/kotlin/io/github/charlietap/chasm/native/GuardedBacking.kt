package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls
import io.github.charlietap.chasm.memory.MemoryBacking
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Anonymous memory at the start of [GUARDED_BYTES] of reserved addresses, which are freed once no buffer refers to it. */
internal object GuardedBacking : MemoryBacking {
    private val mmap = function("mmap")
    private val mprotect = function("mprotect")
    private val munmap = function("munmap")

    override fun map(maximumBytes: Int): ByteBuffer {
        val address = ForeignCalls.mmap(mmap, GUARDED_BYTES, PROT_NONE, MAP_PRIVATE or MAP_ANONYMOUS)
        if (address == MAP_FAILED) throw OutOfMemoryError("cannot reserve $GUARDED_BYTES bytes of addresses")
        return MemorySegment.ofAddress(address)
            .reinterpret(maximumBytes.toLong(), Arena.ofAuto()) { ForeignCalls.munmap(munmap, address, GUARDED_BYTES) }
            .asByteBuffer()
            .order(ByteOrder.LITTLE_ENDIAN)
    }

    override fun commit(
        mapping: ByteBuffer,
        offset: Int,
        bytes: Int,
        prefault: Boolean,
    ) {
        if (bytes == 0) return
        val start = MemorySegment.ofBuffer(mapping).address() + offset
        if (ForeignCalls.mprotect(mprotect, start, bytes.toLong(), PROT_READ or PROT_WRITE) != 0) {
            throw OutOfMemoryError("cannot commit $bytes bytes of memory")
        }
        if (prefault) for (page in offset until offset + bytes step SMALLEST_PAGE) mapping.put(page, 0)
    }

    private const val SMALLEST_PAGE = 4096
}
