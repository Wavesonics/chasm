package io.github.charlietap.chasm.compiler.backend.x64

internal const val RAX = 0
internal const val RCX = 1
internal const val RDX = 2
internal const val RBX = 3
internal const val RSP = 4
internal const val RBP = 5
internal const val RSI = 6
internal const val RDI = 7
internal const val R8 = 8
internal const val R9 = 9
internal const val R10 = 10
internal const val R11 = 11
internal const val R12 = 12
internal const val R13 = 13
internal const val R14 = 14
internal const val R15 = 15

internal const val XMM0 = 0
internal const val XMM1 = 1

/** The low nibble of the Jcc, SETcc and CMOVcc opcodes. */
internal object Condition {
    const val BELOW = 0x2
    const val ABOVE_OR_EQUAL = 0x3
    const val EQUAL = 0x4
    const val NOT_EQUAL = 0x5
    const val BELOW_OR_EQUAL = 0x6
    const val ABOVE = 0x7
    const val PARITY = 0xA
    const val NOT_PARITY = 0xB
    const val LESS = 0xC
    const val GREATER_OR_EQUAL = 0xD
    const val LESS_OR_EQUAL = 0xE
    const val GREATER = 0xF

    fun negate(condition: Int): Int = condition xor 1
}

/** Where the r/m half of an instruction reads or writes. */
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

internal class Label {
    var position: Int = UNPLACED
    val uses = ArrayList<Int>(2)

    companion object {
        const val UNPLACED = -1
    }
}

/** Encodes the subset of x86_64 the lowering uses. Every branch and data reference is relative, so the code can be placed anywhere. */
internal class Assembler {

    private var bytes = ByteArray(INITIAL_BYTES)

    var size = 0
        private set

    fun toByteArray(): ByteArray = bytes.copyOf(size)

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

    fun align(boundary: Int) {
        while (size % boundary != 0) byte(INT3)
    }

    private fun patch(
        position: Int,
        value: Int,
    ) {
        for (index in 0 until Int.SIZE_BYTES) bytes[position + index] = (value ushr (index * Byte.SIZE_BITS)).toByte()
    }

    fun place(label: Label) {
        check(label.position == Label.UNPLACED) { "label placed twice" }
        label.position = size
        for (use in label.uses) patch(use, size - (use + Int.SIZE_BYTES))
        label.uses.clear()
    }

    private fun relative(label: Label) {
        if (label.position == Label.UNPLACED) {
            label.uses += size
            int(0)
        } else {
            int(label.position - (size + Int.SIZE_BYTES))
        }
    }

    fun op(
        opcode: Int,
        register: Int,
        location: Location,
        wide: Boolean = false,
        prefix: Int = NO_PREFIX,
        map: Int = MAP_LEGACY,
        byteRegister: Boolean = false,
    ) {
        if (prefix != NO_PREFIX) byte(prefix)
        var rex = 0
        if (wide) rex = rex or REX_W
        if (register >= R8) rex = rex or REX_R
        when (location) {
            is Location.Register -> if (location.code >= R8) rex = rex or REX_B
            is Location.Memory -> {
                if (location.base >= R8) rex = rex or REX_B
                if (location.index >= R8) rex = rex or REX_X
            }
        }
        // Without a REX prefix, byte registers 4 to 7 are AH, CH, DH and BH.
        val needsRex = byteRegister &&
            (register in RSP..RDI || location is Location.Register && location.code in RSP..RDI)
        if (rex != 0 || needsRex) byte(REX or rex)
        when (map) {
            MAP_0F -> byte(ESCAPE)
            MAP_0F3A -> {
                byte(ESCAPE)
                byte(ESCAPE_3A)
            }
        }
        byte(opcode)
        modrm(register, location)
    }

    private fun modrm(
        register: Int,
        location: Location,
    ) {
        val field = (register and LOW_THREE) shl 3
        when (location) {
            is Location.Register -> byte(MOD_REGISTER or field or (location.code and LOW_THREE))
            is Location.Memory -> {
                val base = location.base and LOW_THREE
                val displacement = location.displacement
                // RBP and R13 as a base with no displacement encode RIP-relative or absolute addresses instead.
                val mode = when {
                    displacement == 0 && base != RBP -> 0
                    displacement in Byte.MIN_VALUE..Byte.MAX_VALUE -> MOD_DISPLACEMENT_8
                    else -> MOD_DISPLACEMENT_32
                }
                if (location.index != Location.NO_INDEX || base == RSP) {
                    check(location.index != RSP) { "RSP cannot index" }
                    byte(mode or field or RSP)
                    val index = if (location.index == Location.NO_INDEX) RSP else location.index and LOW_THREE
                    byte((location.scale shl 6) or (index shl 3) or base)
                } else {
                    byte(mode or field or base)
                }
                when (mode) {
                    MOD_DISPLACEMENT_8 -> byte(displacement)
                    MOD_DISPLACEMENT_32 -> int(displacement)
                }
            }
        }
    }

    fun movImmediate(
        register: Int,
        value: Long,
    ) {
        when (value) {
            in 0..UNSIGNED_INT_MAX -> {
                if (register >= R8) byte(REX or REX_B)
                byte(0xB8 or (register and LOW_THREE))
                int(value.toInt())
            }
            in Int.MIN_VALUE.toLong()..-1L -> {
                op(0xC7, 0, Location.Register(register), wide = true)
                int(value.toInt())
            }
            else -> {
                byte(REX or REX_W or if (register >= R8) REX_B else 0)
                byte(0xB8 or (register and LOW_THREE))
                long(value)
            }
        }
    }

    fun load(
        register: Int,
        from: Location,
        wide: Boolean = true,
    ) = op(0x8B, register, from, wide)

    fun store(
        to: Location,
        register: Int,
        wide: Boolean = true,
    ) = op(0x89, register, to, wide)

    /** [extension] selects the operation: add 0, or 1, and 4, sub 5, xor 6, cmp 7. */
    fun arithmeticImmediate(
        extension: Int,
        location: Location,
        value: Int,
        wide: Boolean,
    ) {
        if (value in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            op(0x83, extension, location, wide)
            byte(value)
        } else {
            op(0x81, extension, location, wide)
            int(value)
        }
    }

    fun push(register: Int) {
        if (register >= R8) byte(REX or REX_B)
        byte(0x50 or (register and LOW_THREE))
    }

    fun pop(register: Int) {
        if (register >= R8) byte(REX or REX_B)
        byte(0x58 or (register and LOW_THREE))
    }

    fun ret() = byte(0xC3)

    fun jump(label: Label) {
        byte(0xE9)
        relative(label)
    }

    fun jumpIf(
        condition: Int,
        label: Label,
    ) {
        byte(ESCAPE)
        byte(0x80 or condition)
        relative(label)
    }

    fun call(label: Label) {
        byte(0xE8)
        relative(label)
    }

    fun leaRelative(
        register: Int,
        label: Label,
    ) {
        byte(REX or REX_W or if (register >= R8) REX_R else 0)
        byte(0x8D)
        byte(((register and LOW_THREE) shl 3) or RBP)
        relative(label)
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

    companion object {
        const val NO_PREFIX = -1
        const val MAP_LEGACY = 0
        const val MAP_0F = 1
        const val MAP_0F3A = 2

        private const val INITIAL_BYTES = 4096
        private const val INT3 = 0xCC
        private const val REX = 0x40
        private const val REX_W = 0x08
        private const val REX_R = 0x04
        private const val REX_X = 0x02
        private const val REX_B = 0x01
        private const val ESCAPE = 0x0F
        private const val ESCAPE_3A = 0x3A
        private const val LOW_THREE = 7
        private const val MOD_DISPLACEMENT_8 = 0x40
        private const val MOD_DISPLACEMENT_32 = 0x80
        private const val MOD_REGISTER = 0xC0
        private const val UNSIGNED_INT_MAX = 0xFFFFFFFFL
    }
}
