package io.github.charlietap.chasm.gc

import io.github.charlietap.chasm.InternalChasmApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer

/** An array, which is quicker, or a direct buffer for words that have to stay where they are. */
@InternalChasmApi
actual class HeapWords private constructor(
    private val array: LongArray?,
    /** The words, if they are outside the JVM's heap. */
    val buffer: LongBuffer?,
) {
    actual constructor(size: Int) : this(LongArray(size), null)

    internal constructor(buffer: LongBuffer) : this(null, buffer)

    actual val size: Int get() = array?.size ?: direct().capacity()

    actual operator fun get(index: Int): Long = if (array != null) array[index] else direct().get(index)

    actual operator fun set(
        index: Int,
        value: Long,
    ) {
        if (array != null) array[index] = value else direct().put(index, value)
    }

    private fun direct(): LongBuffer = checkNotNull(buffer)

    internal fun fill(
        value: Long,
        startIndex: Int,
        endIndex: Int,
    ) {
        if (array != null) return array.fill(value, startIndex, endIndex)
        val buffer = direct()
        for (index in startIndex until endIndex) buffer.put(index, value)
    }

    internal fun copyTo(
        destination: HeapWords,
        destinationOffset: Int,
        startIndex: Int,
        count: Int,
    ) {
        when {
            destination.array != null -> read(destination.array, destinationOffset, startIndex, count)
            array != null -> destination.write(array, destinationOffset, startIndex, count)
            else -> destination.direct().put(destinationOffset, direct(), startIndex, count)
        }
    }

    internal fun read(
        destination: LongArray,
        destinationOffset: Int,
        startIndex: Int,
        count: Int,
    ) {
        if (array != null) {
            System.arraycopy(array, startIndex, destination, destinationOffset, count)
        } else {
            direct().get(startIndex, destination, destinationOffset, count)
        }
    }

    internal fun write(
        source: LongArray,
        destinationOffset: Int,
        startIndex: Int,
        count: Int,
    ) {
        if (array != null) {
            System.arraycopy(source, startIndex, array, destinationOffset, count)
        } else {
            direct().put(destinationOffset, source, startIndex, count)
        }
    }
}

internal actual val MAXIMUM_STATIONARY_WORDS: Int get() = Int.MAX_VALUE / Long.SIZE_BYTES

internal actual fun stationaryWords(size: Int): HeapWords =
    HeapWords(ByteBuffer.allocateDirect(size * Long.SIZE_BYTES).order(ByteOrder.nativeOrder()).asLongBuffer())

internal actual fun HeapWords.fillWords(
    value: Long,
    startIndex: Int,
    endIndex: Int,
) = fill(value, startIndex, endIndex)

internal actual fun HeapWords.copyWords(
    destination: HeapWords,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
) = copyTo(destination, destinationOffset, startIndex, endIndex - startIndex)

internal actual fun HeapWords.readWords(
    destination: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
) = read(destination, destinationOffset, startIndex, endIndex - startIndex)

internal actual fun HeapWords.writeWords(
    source: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
) = write(source, destinationOffset, startIndex, endIndex - startIndex)
