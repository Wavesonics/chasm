package io.github.charlietap.chasm.compiler.backend.native

/**
 * The return addresses in a module's traceable code, by which a stack of generated frames can be read. A site is the
 * offset just after a call, whether to another function or into the trap path.
 */
class TraceSites internal constructor(
    private val offsets: IntArray,
    private val functions: IntArray,
    private val positions: IntArray,
    private val frameBytes: IntArray,
    private val accesses: ByteArray,
) {
    /** The site at [offset], or -1 if the code there is not one of the module's functions. */
    fun find(offset: Long): Int {
        var low = 0
        var high = offsets.size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = offsets[middle].toLong()
            when {
                candidate < offset -> low = middle + 1
                candidate > offset -> high = middle - 1
                else -> return middle
            }
        }
        return NONE
    }

    /** The index of the function that [site] is in. */
    fun function(site: Int): Int = functions[site]

    /** The [position] of what trapped or called at [site], or -1 if the function had not begun. */
    fun position(site: Int): Int = positions[site]

    /** How far the function's own return address is above the word after the one that led to [site]. */
    fun frameBytes(site: Int): Int = frameBytes[site]

    /** What kind of memory access failed at [site], if that is why it trapped. */
    fun access(site: Int): FailedAccess = FailedAccess.entries[accesses[site].toInt()]

    internal fun write(writer: Writer) {
        for (values in listOf(offsets, functions, positions, frameBytes)) writer.ints(values)
        writer.bytes(accesses)
    }

    internal class Builder {
        private val offsets = ArrayList<Int>()
        private val functions = ArrayList<Int>()
        private val positions = ArrayList<Int>()
        private val frameBytes = ArrayList<Int>()
        private val accesses = ArrayList<Byte>()

        fun add(
            offset: Int,
            function: Int,
            position: Int,
            frame: Int,
            access: FailedAccess,
        ) {
            check(offsets.isEmpty() || offset > offsets.last()) { "trace sites out of order" }
            offsets += offset
            functions += function
            positions += position
            frameBytes += frame
            accesses += access.ordinal.toByte()
        }

        /** Adds the sites of code that was appended at [start]. */
        fun append(
            other: Builder,
            start: Int,
        ) {
            for (site in other.offsets.indices) {
                add(start + other.offsets[site], other.functions[site], other.positions[site], other.frameBytes[site], FailedAccess.entries[other.accesses[site].toInt()])
            }
        }

        fun build() = TraceSites(
            offsets.toIntArray(),
            functions.toIntArray(),
            positions.toIntArray(),
            frameBytes.toIntArray(),
            accesses.toByteArray(),
        )
    }

    companion object {
        /** Names part [fusedPart], 0 or 1, of the compiled [instruction], which several source instructions may be fused into. */
        fun position(
            instruction: Int,
            fusedPart: Int,
        ): Int = if (instruction < 0) -1 else 2 * instruction + fusedPart

        const val NONE = -1

        /** What [write] wrote, or null if it cannot have. */
        internal fun read(reader: Reader): TraceSites? {
            val columns = List(4) { reader.ints() }
            val accesses = reader.bytes()
            val fits = columns.all { column -> column.size == accesses.size } && accesses.all { access -> access in FailedAccess.entries.indices }
            return if (fits) TraceSites(columns[0], columns[1], columns[2], columns[3], accesses) else null
        }
    }
}

enum class FailedAccess { NONE, READ, WRITE, COPY_SOURCE, COPY_DESTINATION, FILL }
