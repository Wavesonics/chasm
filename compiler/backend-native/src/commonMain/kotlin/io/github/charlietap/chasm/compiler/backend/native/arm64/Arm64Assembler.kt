package io.github.charlietap.chasm.compiler.backend.native.arm64

import io.github.charlietap.chasm.compiler.backend.native.Assembler
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location

/** Register 31 is the stack pointer as a base or in [Arm64Assembler.addImmediate], and [ZERO] everywhere else. */
internal const val SP = 31
internal const val ZERO = 31

/** Where a call leaves its return address. */
internal const val LINK = 30

/** What [Arm64Assembler] itself uses, for an offset or immediate that does not fit its instruction. */
private const val SPILL = 17

internal object Condition {
    const val EQUAL = 0
    const val NOT_EQUAL = 1
    const val ABOVE_OR_EQUAL = 2
    const val BELOW = 3

    /** Less, between floats: false if either is a NaN. */
    const val NEGATIVE = 4
    const val OVERFLOW = 6
    const val ABOVE = 8
    const val BELOW_OR_EQUAL = 9
    const val GREATER_OR_EQUAL = 10
    const val LESS = 11
    const val GREATER = 12
    const val LESS_OR_EQUAL = 13

    fun negate(condition: Int): Int = condition xor 1
}

/** Encodes the subset of A64 the lowering uses. With [far], conditional branches reach as far as others. */
internal class Arm64Assembler(
    var far: Boolean = false,
) : Assembler() {

    override fun align(boundary: Int) {
        while (size % boundary != 0) int(BREAKPOINT)
    }

    // References

    /** An unlinked reference is an instruction without its offset, or a zero for a word that holds the offset itself. */
    override fun link(
        use: Int,
        target: Int,
    ) = patch(use, reaching(read(use), target - use))

    private fun reaching(
        instruction: Int,
        offset: Int,
    ): Int = when {
        instruction == 0 -> offset
        instruction and 0x7C000000 == JUMP -> instruction or (words(offset, 26) and 0x03FFFFFF)
        instruction and 0x1F000000 == ADDRESS -> {
            check(offset in -(1 shl 20) until (1 shl 20)) { "reference out of reach" }
            instruction or ((offset and 3) shl 29) or (((offset shr 2) and 0x7FFFF) shl 5)
        }
        else -> instruction or ((words(offset, 19) and 0x7FFFF) shl 5)
    }

    private fun words(
        offset: Int,
        bits: Int,
    ): Int {
        val words = offset shr 2
        check(words in -(1 shl (bits - 1)) until (1 shl (bits - 1))) { "branch out of reach" }
        return words
    }

    private fun refer(
        instruction: Int,
        label: Label,
    ) {
        if (label.position == Label.UNPLACED) {
            label.uses += size
            int(instruction)
        } else {
            int(reaching(instruction, label.position - size))
        }
    }

    override fun jump(label: Label) = refer(JUMP, label)

    override fun call(label: Label) = refer(CALL, label)

    fun jumpIf(
        condition: Int,
        label: Label,
    ) = jumpOn(0x54000000 or condition, opposite = 1, label)

    /** Jumps if [register] is zero, or if it is not, as [zero] says. */
    fun jumpIfZero(
        register: Int,
        zero: Boolean,
        wide: Boolean,
        label: Label,
    ) = jumpOn(sized(if (zero) 0x34000000 else 0x35000000, wide) or register, opposite = 1 shl 24, label)

    private fun jumpOn(
        instruction: Int,
        opposite: Int,
        label: Label,
    ) {
        // What every function shares is at the start of the code, so it can be out of reach of a short function too.
        val outOfReach = label.position != Label.UNPLACED && label.position - size < -CONDITIONAL_REACH
        if (far || outOfReach) {
            int(reaching(instruction xor opposite, 2 * Int.SIZE_BYTES))
            jump(label)
        } else {
            refer(instruction, label)
        }
    }

    /** Puts the address of [label] in [register]. If [far], also uses the spill register. */
    fun addressOf(
        register: Int,
        label: Label,
    ) {
        if (!far) return refer(ADDRESS or register, label)
        // The word the address is relative to follows, and is jumped over.
        int(reaching(ADDRESS or register, 3 * Int.SIZE_BYTES))
        load(LOAD_SIGNED_WORD, SPILL, Location.Memory(register, 0))
        int(reaching(JUMP, 2 * Int.SIZE_BYTES))
        refer(0, label)
        operate(ADD, register, register, SPILL)
    }

    fun jumpTo(register: Int) = int(0xD61F0000.toInt() or (register shl 5))

    fun callAt(register: Int) = int(0xD63F0000.toInt() or (register shl 5))

    fun ret() = int(0xD65F03C0.toInt())

    // Integers

    private fun sized(
        instruction: Int,
        wide: Boolean,
    ) = if (wide) instruction or (1 shl 31) else instruction

    /** The instructions of three registers. [shift] moves the second operand left, for those that can. */
    fun operate(
        instruction: Int,
        to: Int,
        left: Int,
        right: Int,
        wide: Boolean = true,
        shift: Int = 0,
    ) = int(sized(instruction, wide) or (right shl 16) or (shift shl 10) or (left shl 5) or to)

    fun operate(
        instruction: Int,
        to: Int,
        from: Int,
        wide: Boolean,
    ) = int(sized(instruction, wide) or (from shl 5) or to)

    /** Computes [from] minus the product of [left] and [right]. */
    fun multiplySubtract(
        to: Int,
        left: Int,
        right: Int,
        from: Int,
        wide: Boolean,
    ) = operate(0x1B008000 or (from shl 10), to, left, right, wide)

    fun move(
        to: Int,
        from: Int,
        wide: Boolean = true,
    ) = operate(OR, to, ZERO, from, wide)

    override fun movImmediate(
        register: Int,
        value: Long,
    ) {
        val parts = List(4) { index -> (value ushr (index * 16)).toInt() and 0xFFFF }
        val inverted = parts.count { part -> part == 0xFFFF } > parts.count { part -> part == 0 }
        val filler = if (inverted) 0xFFFF else 0
        val first = parts.indexOfFirst { part -> part != filler }.coerceAtLeast(0)
        val start = if (inverted) MOVE_INVERTED else MOVE_WIDE
        int(start or (first shl 21) or ((if (inverted) parts[first] xor 0xFFFF else parts[first]) shl 5) or register)
        for (index in first + 1 until parts.size) {
            if (parts[index] != filler) int(MOVE_KEEPING or (index shl 21) or (parts[index] shl 5) or register)
        }
    }

    /** Adds [value]. Either register can be [SP]. */
    fun addImmediate(
        to: Int,
        from: Int,
        value: Long,
        wide: Boolean = true,
    ) {
        val magnitude = if (value < 0) -value else value
        val instruction = sized(if (value < 0) 0x51000000 else 0x11000000, wide)
        val short = shortImmediate(magnitude)
        if (short >= 0) return int(instruction or short or (from shl 5) or to)
        movImmediate(SPILL, value)
        // The form that extends its operand is the one that takes the stack pointer.
        int((if (wide) 0x8B206000.toInt() else 0x0B204000) or (SPILL shl 16) or (from shl 5) or to)
    }

    /** Sets the flags for [register] against [value], which is sign extended if not [wide]. */
    fun compareImmediate(
        register: Int,
        value: Long,
        wide: Boolean,
    ) {
        val short = shortImmediate(if (value < 0) -value else value)
        if (short >= 0) return int(sized(if (value < 0) 0x31000000 else 0x71000000, wide) or short or (register shl 5) or ZERO)
        movImmediate(SPILL, value)
        compare(register, SPILL, wide)
    }

    private fun shortImmediate(value: Long): Int = when {
        value in 0 until 4096 -> value.toInt() shl 10
        value in 0 until (1 shl 24) && value % 4096 == 0L -> (1 shl 22) or ((value shr 12).toInt() shl 10)
        else -> -1
    }

    fun compare(
        left: Int,
        right: Int,
        wide: Boolean = true,
    ) = operate(SUBTRACT_SETTING_FLAGS, ZERO, left, right, wide)

    /** [AND], [OR], [XOR] or [TEST] with a constant. */
    fun logicalImmediate(
        instruction: Int,
        to: Int,
        from: Int,
        value: Long,
        wide: Boolean,
    ) {
        val pattern = bitPattern(value, wide)
        if (pattern >= 0) {
            // The immediate forms differ from those of three registers in the same few bits.
            int(sized((instruction xor 0x18000000), wide) or (pattern shl 10) or (from shl 5) or to)
        } else {
            movImmediate(SPILL, value)
            operate(instruction, to, from, SPILL, wide)
        }
    }

    /** Selects [holds] if [condition] does, and [otherwise] if not. */
    fun select(
        to: Int,
        condition: Int,
        holds: Int,
        otherwise: Int,
    ) = operate(0x1A800000 or (condition shl 12), to, holds, otherwise)

    /** Puts one in [to] if [condition] holds, and zero if not. */
    fun set(
        to: Int,
        condition: Int,
    ) = operate(0x1A800400 or (Condition.negate(condition) shl 12), to, ZERO, ZERO, wide = false)

    fun shiftImmediate(
        instruction: Int,
        to: Int,
        from: Int,
        count: Int,
        wide: Boolean,
    ) {
        val last = if (wide) Long.SIZE_BITS - 1 else Int.SIZE_BITS - 1
        when (instruction) {
            SHIFT_LEFT -> bitField(MOVE_BITS, to, from, -count and last, last - count, wide)
            SHIFT_RIGHT -> bitField(MOVE_BITS, to, from, count, last, wide)
            SHIFT_RIGHT_SIGNED -> bitField(MOVE_BITS_SIGNED, to, from, count, last, wide)
            else -> operate((if (wide) 0x13C00000 else 0x13800000) or (count shl 10), to, from, from, wide)
        }
    }

    /** Sign extends the low [bits] of [from]. */
    fun signExtend(
        to: Int,
        from: Int,
        bits: Int,
        wide: Boolean,
    ) = bitField(MOVE_BITS_SIGNED, to, from, 0, bits - 1, wide)

    private fun bitField(
        instruction: Int,
        to: Int,
        from: Int,
        rotation: Int,
        last: Int,
        wide: Boolean,
    ) = operate(instruction or (if (wide) 1 shl 22 else 0) or (rotation shl 16) or (last shl 10), to, from, wide)

    // Memory

    override fun load(
        register: Int,
        from: Location,
        wide: Boolean,
    ) = when (from) {
        is Location.Register -> move(register, from.code, wide)
        is Location.Memory -> load(if (wide) LOAD else LOAD_WORD, register, from)
    }

    override fun store(
        to: Location,
        register: Int,
        wide: Boolean,
    ) = when (to) {
        is Location.Register -> move(to.code, register, wide)
        is Location.Memory -> load(if (wide) STORE else STORE_WORD, register, to)
    }

    /** Any load or store [instruction], given in its form with an unsigned offset. */
    fun load(
        instruction: Int,
        register: Int,
        at: Location.Memory,
    ) {
        val scale = instruction ushr 30
        val offset = at.displacement
        val other = instruction and 0x01000000.inv() or (at.base shl 5) or register
        when {
            at.index != Location.NO_INDEX -> {
                check(offset == 0 && (at.scale == 0 || at.scale == scale)) { "no such address" }
                int(other or INDEXED or (at.index shl 16) or (if (at.scale == 0) 0 else 1 shl 12))
            }
            offset >= 0 && offset and ((1 shl scale) - 1) == 0 && offset shr scale < 4096 ->
                int(instruction or ((offset shr scale) shl 10) or (at.base shl 5) or register)
            offset in -256 until 256 -> int(other or ((offset and 0x1FF) shl 12))
            else -> {
                movImmediate(SPILL, offset.toLong())
                int(other or INDEXED or (SPILL shl 16))
            }
        }
    }

    // Floats

    /** The floating point instructions, on doubles if [double]. */
    fun float(
        instruction: Int,
        to: Int,
        left: Int,
        right: Int = 0,
        double: Boolean,
    ) = int(instruction or (if (double) 1 shl 22 else 0) or (right shl 16) or (left shl 5) or to)

    fun compareFloats(
        left: Int,
        right: Int,
        double: Boolean,
    ) = float(0x1E202000, 0, left, right, double)

    /** Conversions between an integer register, [wide] or not, and a float one, [double] or not. */
    fun convert(
        instruction: Int,
        to: Int,
        from: Int,
        wide: Boolean,
        double: Boolean,
    ) = float(sized(instruction, wide), to, from, double = double)

    /** Copies bits from an integer register to a float one. */
    fun moveToFloat(
        to: Int,
        from: Int,
        wide: Boolean,
    ) = convert(0x1E270000, to, from, wide, wide)

    fun moveFromFloat(
        to: Int,
        from: Int,
        wide: Boolean,
    ) = convert(0x1E260000, to, from, wide, wide)

    /** Counts the bits set in float register [register], leaving the count there. */
    fun countBits(register: Int) {
        int(0x0E205800 or (register shl 5) or register)
        int(0x0E31B800 or (register shl 5) or register)
    }

    companion object {
        const val ADD = 0x0B000000
        const val SUBTRACT = 0x4B000000
        const val SUBTRACT_SETTING_FLAGS = 0x6B000000
        const val AND = 0x0A000000
        const val OR = 0x2A000000
        const val XOR = 0x4A000000
        const val TEST = 0x6A000000
        const val MULTIPLY = 0x1B007C00
        const val DIVIDE_UNSIGNED = 0x1AC00800
        const val DIVIDE_SIGNED = 0x1AC00C00
        const val SHIFT_LEFT = 0x1AC02000
        const val SHIFT_RIGHT = 0x1AC02400
        const val SHIFT_RIGHT_SIGNED = 0x1AC02800
        const val ROTATE_RIGHT = 0x1AC02C00
        const val REVERSE_BITS = 0x5AC00000
        const val COUNT_LEADING_ZEROS = 0x5AC01000

        const val STORE_BYTE = 0x39000000
        const val STORE_HALF = 0x79000000
        const val STORE_WORD = 0xB9000000.toInt()
        const val STORE = 0xF9000000.toInt()
        const val STORE_DOUBLE = 0xFD000000.toInt()
        const val LOAD_BYTE = 0x39400000
        const val LOAD_HALF = 0x79400000
        const val LOAD_WORD = 0xB9400000.toInt()
        const val LOAD = 0xF9400000.toInt()
        const val LOAD_FLOAT = 0xBD400000.toInt()
        const val LOAD_DOUBLE = 0xFD400000.toInt()

        // To 64 bits, and to 32.
        const val LOAD_SIGNED_BYTE = 0x39800000
        const val LOAD_SIGNED_HALF = 0x79800000
        const val LOAD_SIGNED_WORD = 0xB9800000.toInt()
        const val LOAD_SIGNED_BYTE_NARROW = 0x39C00000
        const val LOAD_SIGNED_HALF_NARROW = 0x79C00000

        const val ADD_FLOAT = 0x1E202800
        const val SUBTRACT_FLOAT = 0x1E203800
        const val MULTIPLY_FLOAT = 0x1E200800
        const val DIVIDE_FLOAT = 0x1E201800
        const val MAXIMUM = 0x1E204800
        const val MINIMUM = 0x1E205800
        const val SQUARE_ROOT = 0x1E21C000
        const val ROUND_NEAREST = 0x1E244000
        const val ROUND_UP = 0x1E24C000
        const val ROUND_DOWN = 0x1E254000
        const val ROUND_TOWARDS_ZERO = 0x1E25C000
        const val PROMOTE = 0x1E22C000

        // Of a double, as [float] is told.
        const val DEMOTE = 0x1E224000
        const val FROM_SIGNED = 0x1E220000
        const val FROM_UNSIGNED = 0x1E230000
        const val TO_SIGNED = 0x1E380000
        const val TO_UNSIGNED = 0x1E390000

        private const val BREAKPOINT = 0xD4200000.toInt()
        private const val JUMP = 0x14000000
        private const val CALL = 0x94000000.toInt()
        private const val CONDITIONAL_REACH = 1 shl 20
        private const val ADDRESS = 0x10000000
        private const val MOVE_WIDE = 0xD2800000.toInt()
        private const val MOVE_INVERTED = 0x92800000.toInt()
        private const val MOVE_KEEPING = 0xF2800000.toInt()
        private const val MOVE_BITS = 0x53000000
        private const val MOVE_BITS_SIGNED = 0x13000000
        private const val INDEXED = 0x00206800

        /**
         * The encoding of [value] as a run of ones, rotated, and repeated across the register in pieces of a power of two
         * bits, or -1 if it is not one. Zero and all ones are not.
         */
        fun bitPattern(
            value: Long,
            wide: Boolean,
        ): Int {
            val whole = if (wide) value else (value and 0xFFFFFFFFL) or (value shl Int.SIZE_BITS)
            if (whole == 0L || whole == -1L) return -1
            var piece = Long.SIZE_BITS
            while (piece > 2 && whole == whole.rotateRight(piece / 2)) piece /= 2
            val ones = whole.countOneBits() / (Long.SIZE_BITS / piece)
            var run = 0L
            for (start in 0 until Long.SIZE_BITS step piece) run = run or (((1L shl ones) - 1) shl start)
            for (rotation in 0 until piece) {
                if (run.rotateRight(rotation) == whole) {
                    val length = ((2 * piece - 1).inv() and 0x3F) or (ones - 1)
                    return (if (piece == Long.SIZE_BITS) 1 shl 12 else 0) or (rotation shl 6) or length
                }
            }
            return -1
        }
    }
}
