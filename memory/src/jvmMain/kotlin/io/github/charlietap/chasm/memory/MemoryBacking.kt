package io.github.charlietap.chasm.memory

import java.nio.ByteBuffer

/** Where the bytes of a [ByteBufferLinearMemory] come from. Either function may throw an OutOfMemoryError. */
interface MemoryBacking {

    /** Finds room for a memory of up to [maximumBytes], none of which is used until it is committed. */
    fun map(maximumBytes: Int): ByteBuffer

    /** Makes [bytes] zeros usable from [offset] in [mapping], and gives them physical memory now if [prefault]. */
    fun commit(
        mapping: ByteBuffer,
        offset: Int,
        bytes: Int,
        prefault: Boolean,
    )
}
