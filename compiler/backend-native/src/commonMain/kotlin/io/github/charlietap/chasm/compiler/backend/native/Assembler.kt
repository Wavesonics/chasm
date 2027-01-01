package io.github.charlietap.chasm.compiler.backend.native

/** Where a value is: a register, by the number its machine gives it, or an address. */
internal sealed interface Location {

    class Register(
        val code: Int,
    ) : Location

    class Memory(
        val base: Int,
        val displacement: Int,
        val index: Int = NO_INDEX,
        /** The power of two the index is multiplied by. */
        val scale: Int = 0,
    ) : Location

    companion object {
        const val NO_INDEX = -1
    }
}

internal class Label(
    /** May end up too far away for a conditional branch, on a machine where that is limited. */
    val distant: Boolean = false,
) {
    var position: Int = UNPLACED

    /** Where the code refers to this label, until it is placed. */
    val uses = ArrayList<Int>(2)

    companion object {
        const val UNPLACED = -1
    }
}

/** Machine code being written, and the instructions every machine has. All references in it are relative, so it can be placed anywhere. */
internal abstract class Assembler {

    private var bytes = ByteArray(INITIAL_BYTES)

    var size = 0
        private set

    fun toByteArray(): ByteArray = if (size == bytes.size) bytes else bytes.copyOf(size)

    /** Makes room for [count] more bytes, and no more than that. */
    fun reserve(count: Int) {
        if (bytes.size < size + count) bytes = bytes.copyOf(size + count)
    }

    /** Copies what [other] holds, whose labels are not moved with it, and returns where it begins here. */
    fun append(other: Assembler): Int {
        reserve(other.size)
        val start = size
        other.bytes.copyInto(bytes, start, 0, other.size)
        size += other.size
        return start
    }

    /** Links what code appended at [start] refers to by [label] to [target]. */
    fun linkAppended(
        start: Int,
        label: Label,
        target: Int,
    ) {
        for (use in label.uses) link(start + use, target)
    }

    fun byte(value: Int) {
        if (size == bytes.size) bytes = bytes.copyOf(size * 2)
        bytes[size++] = value.toByte()
    }

    fun int(value: Int) {
        for (shift in 0 until Int.SIZE_BITS step Byte.SIZE_BITS) byte(value ushr shift)
    }

    fun long(value: Long) {
        int(value.toInt())
        int((value ushr Int.SIZE_BITS).toInt())
    }

    protected fun patch(
        position: Int,
        value: Int,
    ) {
        for (index in 0 until Int.SIZE_BYTES) bytes[position + index] = (value ushr (index * Byte.SIZE_BITS)).toByte()
    }

    protected fun read(position: Int): Int {
        var value = 0
        for (index in 0 until Int.SIZE_BYTES) value = value or ((bytes[position + index].toInt() and 0xFF) shl (index * Byte.SIZE_BITS))
        return value
    }

    fun place(label: Label) {
        check(label.position == Label.UNPLACED) { "label placed twice" }
        label.position = size
        for (use in label.uses) link(use, size)
        label.uses.clear()
    }

    /** Emits a table of [targets], each relative to the table's own start. All of them must already be placed. */
    fun jumpTable(
        table: Label,
        targets: List<Label>,
    ) {
        align(Int.SIZE_BYTES)
        place(table)
        val start = size
        for (target in targets) {
            check(target.position != Label.UNPLACED) { "jump table target was never placed" }
            int(target.position - start)
        }
    }

    /** Completes the reference at [use], now that the label is known to be at [target]. */
    protected abstract fun link(
        use: Int,
        target: Int,
    )

    /** Pads to a multiple of [boundary] with something that traps if it is run. */
    abstract fun align(boundary: Int)

    abstract fun movImmediate(
        register: Int,
        value: Long,
    )

    /** Without [wide], reads 32 bits and clears the upper half of [register]. */
    abstract fun load(
        register: Int,
        from: Location,
        wide: Boolean = true,
    )

    abstract fun store(
        to: Location,
        register: Int,
        wide: Boolean = true,
    )

    abstract fun jump(label: Label)

    abstract fun call(label: Label)

    abstract fun ret()

    abstract fun addressOf(
        register: Int,
        label: Label,
    )

    /** Adds [value], which fits an int. Either register can be the stack pointer. */
    abstract fun addImmediate(
        to: Int,
        from: Int,
        value: Long,
        wide: Boolean = true,
    )

    private companion object {
        const val INITIAL_BYTES = 4096
    }
}
