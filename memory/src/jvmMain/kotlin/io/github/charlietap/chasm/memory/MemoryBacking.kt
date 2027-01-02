package io.github.charlietap.chasm.memory

import io.github.charlietap.chasm.InternalChasmApi
import java.nio.ByteBuffer

/** Where the bytes of a [ByteBufferLinearMemory] come from. Either function may throw an OutOfMemoryError. */
@InternalChasmApi
interface MemoryBacking {

    /** Finds room for a memory of up to [maximumBytes], none of which is used until it is committed. */
    fun map(maximumBytes: Int): ByteBuffer

    /** Makes [bytes] zeros usable from [offset] in [mapping]. */
    fun commit(
        mapping: ByteBuffer,
        offset: Int,
        bytes: Int,
    )
}
