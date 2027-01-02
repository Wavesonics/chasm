package io.github.charlietap.chasm.gc

import io.github.charlietap.chasm.InternalChasmApi

/** The words a [GarbageCollectedHeap] keeps objects in, all zero at first. */
@InternalChasmApi
expect class HeapWords(size: Int) {
    val size: Int

    operator fun get(index: Int): Long

    operator fun set(
        index: Int,
        value: Long,
    )
}

/** The most words that [stationaryWords] can make. */
internal expect val MAXIMUM_STATIONARY_WORDS: Int

/** Words that the platform's own collector never moves. */
internal expect fun stationaryWords(size: Int): HeapWords

internal expect fun HeapWords.fillWords(
    value: Long,
    startIndex: Int,
    endIndex: Int,
)

/** The ranges may overlap. */
internal expect fun HeapWords.copyWords(
    destination: HeapWords,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
)

internal expect fun HeapWords.readWords(
    destination: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
)

internal expect fun HeapWords.writeWords(
    source: LongArray,
    destinationOffset: Int,
    startIndex: Int,
    endIndex: Int,
)
