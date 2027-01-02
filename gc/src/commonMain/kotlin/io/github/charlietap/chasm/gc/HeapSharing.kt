package io.github.charlietap.chasm.gc

import io.github.charlietap.chasm.InternalChasmApi

/**
 * Where a [GarbageCollectedHeap] keeps its objects, for machine code that reads and writes them itself.
 *
 * A reference is a tag in its low byte and then an address, which has [DEDICATED_ADDRESS_BIT] for an array with words of
 * its own. Any other is a word's place after [payloadAddress], with a page of [PAGE_WORDS] that holds one type. Allocating
 * moves any of this.
 */
@InternalChasmApi
class HeapSharing internal constructor(
    private val addressOf: (HeapWords) -> Long,
) {
    /** The address of address zero. A struct is its fields, and an array its length and then its elements. */
    var payloadAddress = 0L
        private set

    /** The semantic ID of each page's objects, by the page's number. */
    var pageTypesAddress = 0L
        private set

    val pageTypesSize: Int get() = pageTypes.size

    /** Two words for each array with words of its own: the address of those, where elements start at the second, and its length. */
    var dedicatedArraysAddress = 0L
        private set

    private var pageTypes = HeapWords(0)
    private var dedicatedArrays = HeapWords(0)

    internal fun newWords(size: Int): HeapWords {
        if (size > MAXIMUM_STATIONARY_WORDS) throw GuestHeapOutOfMemoryException("$size words are too many to keep in one place")
        return stationaryWords(size)
    }

    internal fun describePayload(words: HeapWords) {
        payloadAddress = if (words.size == 0) 0L else addressOf(words) - PAGE_WORDS * Long.SIZE_BYTES
    }

    internal fun preparePage(pageId: Int) {
        if (pageId < pageTypes.size) return
        pageTypes = grown(pageTypes, pageId + 1)
        pageTypesAddress = addressOf(pageTypes)
    }

    internal fun describePage(
        pageId: Int,
        semanticId: Int,
    ) {
        pageTypes[pageId] = semanticId.toLong()
    }

    internal fun describeDedicatedArray(
        dedicatedId: Int,
        words: HeapWords,
    ) {
        val entry = dedicatedId * DEDICATED_ARRAY_WORDS
        if (entry >= dedicatedArrays.size) {
            dedicatedArrays = grown(dedicatedArrays, entry + DEDICATED_ARRAY_WORDS)
            dedicatedArraysAddress = addressOf(dedicatedArrays)
        }
        dedicatedArrays[entry] = addressOf(words)
        dedicatedArrays[entry + 1] = words.size - 1L
    }

    private fun grown(
        words: HeapWords,
        size: Int,
    ): HeapWords {
        val grown = newWords(maxOf(size, words.size * 2, MINIMUM_DIRECTORY_WORDS))
        words.copyWords(grown, 0, 0, words.size)
        return grown
    }

    companion object {
        const val PAGE_SHIFT = 11
        const val PAGE_WORDS = 1 shl PAGE_SHIFT
        const val DEDICATED_ADDRESS_BIT = 1 shl 30
        const val DEDICATED_ARRAY_WORDS = 2

        private const val MINIMUM_DIRECTORY_WORDS = 64
    }
}
