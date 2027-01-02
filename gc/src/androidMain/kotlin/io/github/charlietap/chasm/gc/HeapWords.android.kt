package io.github.charlietap.chasm.gc

import io.github.charlietap.chasm.InternalChasmApi

@InternalChasmApi
actual typealias HeapWords = LongArray

internal actual val MAXIMUM_STATIONARY_WORDS: Int get() = Int.MAX_VALUE

// Nothing on Android asks for these to stay where they are.
internal actual fun stationaryWords(size: Int): HeapWords = LongArray(size)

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
) {
    copyInto(destination, destinationOffset, startIndex, endIndex)
}

internal actual fun HeapWords.readWords(
    destination: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
) {
    copyInto(destination, destinationOffset, startIndex, endIndex)
}

internal actual fun HeapWords.writeWords(
    source: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
) {
    source.copyInto(this, destinationOffset, startIndex, endIndex)
}
