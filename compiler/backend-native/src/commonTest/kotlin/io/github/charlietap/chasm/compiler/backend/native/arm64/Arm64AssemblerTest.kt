package io.github.charlietap.chasm.compiler.backend.native.arm64

import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ADD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ADD_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.AND
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.COUNT_LEADING_ZEROS
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.DEMOTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.DIVIDE_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.DIVIDE_SIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.DIVIDE_UNSIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.FROM_SIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.FROM_UNSIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_DOUBLE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_BYTE_NARROW
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_HALF_NARROW
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_WORD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.MAXIMUM
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.MINIMUM
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.MULTIPLY
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.MULTIPLY_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.OR
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.PROMOTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.REVERSE_BITS
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ROTATE_RIGHT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ROUND_DOWN
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ROUND_NEAREST
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ROUND_TOWARDS_ZERO
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ROUND_UP
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SHIFT_LEFT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SHIFT_RIGHT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SHIFT_RIGHT_SIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SQUARE_ROOT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_DOUBLE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TEST
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TO_SIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TO_UNSIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.XOR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The expected words are what LLVM's assembler makes of the text beside them. */
class Arm64AssemblerTest {

    @Test
    fun `instructions are encoded as another assembler does`() {
        assertCode("add x1, x2, x3", "8b030041") { operate(ADD, 1, 2, 3) }
        assertCode("add x1, x2, x3, lsl #4", "8b031041") { operate(ADD, 1, 2, 3, shift = 4) }
        assertCode("sub w1, w2, w3", "4b030041") { operate(SUBTRACT, 1, 2, 3, wide = false) }
        assertCode("cmp x4, x5", "eb05009f") { compare(4, 5) }
        assertCode("cmp w4, w5", "6b05009f") { compare(4, 5, wide = false) }
        assertCode("and w1, w2, w3", "0a030041") { operate(AND, 1, 2, 3, wide = false) }
        assertCode("orr x1, x2, x3", "aa030041") { operate(OR, 1, 2, 3) }
        assertCode("eor x1, x2, x3", "ca030041") { operate(XOR, 1, 2, 3) }
        assertCode("tst w1, w2", "6a02003f") { operate(TEST, ZERO, 1, 2, wide = false) }
        assertCode("mul x1, x2, x3", "9b037c41") { operate(MULTIPLY, 1, 2, 3) }
        assertCode("msub w1, w2, w3, w4", "1b039041") { multiplySubtract(1, 2, 3, 4, wide = false) }
        assertCode("udiv w1, w2, w3", "1ac30841") { operate(DIVIDE_UNSIGNED, 1, 2, 3, wide = false) }
        assertCode("sdiv x1, x2, x3", "9ac30c41") { operate(DIVIDE_SIGNED, 1, 2, 3) }
        assertCode("lsl x1, x2, x3", "9ac32041") { operate(SHIFT_LEFT, 1, 2, 3) }
        assertCode("lsr w1, w2, w3", "1ac32441") { operate(SHIFT_RIGHT, 1, 2, 3, wide = false) }
        assertCode("asr x1, x2, x3", "9ac32841") { operate(SHIFT_RIGHT_SIGNED, 1, 2, 3) }
        assertCode("ror w1, w2, w3", "1ac32c41") { operate(ROTATE_RIGHT, 1, 2, 3, wide = false) }
        assertCode("rbit x1, x2", "dac00041") { operate(REVERSE_BITS, 1, 2, wide = true) }
        assertCode("clz w1, w2", "5ac01041") { operate(COUNT_LEADING_ZEROS, 1, 2, wide = false) }
        assertCode("mov x1, x2", "aa0203e1") { move(1, 2) }
        assertCode("mov w1, w2", "2a0203e1") { move(1, 2, wide = false) }
        assertCode("lsl x1, x2, #5", "d37be841") { shiftImmediate(SHIFT_LEFT, 1, 2, 5, wide = true) }
        assertCode("lsl w1, w2, #31", "53010041") { shiftImmediate(SHIFT_LEFT, 1, 2, 31, wide = false) }
        assertCode("lsl w1, w2, #0", "53007c41") { shiftImmediate(SHIFT_LEFT, 1, 2, 0, wide = false) }
        assertCode("lsr x1, x2, #63", "d37ffc41") { shiftImmediate(SHIFT_RIGHT, 1, 2, 63, wide = true) }
        assertCode("lsr w1, w2, #7", "53077c41") { shiftImmediate(SHIFT_RIGHT, 1, 2, 7, wide = false) }
        assertCode("asr x1, x2, #9", "9349fc41") { shiftImmediate(SHIFT_RIGHT_SIGNED, 1, 2, 9, wide = true) }
        assertCode("asr w1, w2, #9", "13097c41") { shiftImmediate(SHIFT_RIGHT_SIGNED, 1, 2, 9, wide = false) }
        assertCode("ror x1, x2, #40", "93c2a041") { shiftImmediate(ROTATE_RIGHT, 1, 2, 40, wide = true) }
        assertCode("ror w1, w2, #3", "13820c41") { shiftImmediate(ROTATE_RIGHT, 1, 2, 3, wide = false) }
        assertCode("sxtb w1, w2", "13001c41") { signExtend(1, 2, 8, wide = false) }
        assertCode("sxth x1, w2", "93403c41") { signExtend(1, 2, 16, wide = true) }
        assertCode("sxtw x1, w2", "93407c41") { signExtend(1, 2, 32, wide = true) }
        assertCode("mov x1, #0", "d2800001") { movImmediate(1, 0) }
        assertCode("mov x1, #-1", "92800001") { movImmediate(1, -1) }
        assertCode("mov x1, #0x12340000", "d2a24681") { movImmediate(1, 0x12340000) }
        assertCode("mov x1, #-3", "92800041") { movImmediate(1, -3) }
        assertCode("movz x1, #0x5678; movk x1, #0x1234, lsl #16; movk x1, #0x9abc, lsl #48", "d28acf01 f2a24681 f2f35781") { movImmediate(1, 0x9abc000012345678uL.toLong()) }
        assertCode("movn x1, #0x5678; movk x1, #0x1234, lsl #16", "928acf01 f2a24681") { movImmediate(1, 0xffffffff1234a987uL.toLong()) }
        assertCode("add x1, x2, #4095", "913ffc41") { addImmediate(1, 2, 4095) }
        assertCode("add x1, x2, #8192", "91400841") { addImmediate(1, 2, 8192) }
        assertCode("sub w1, w2, #7", "51001c41") { addImmediate(1, 2, -7, wide = false) }
        assertCode("mov x9, sp", "910003e9") { addImmediate(9, SP, 0) }
        assertCode("sub sp, sp, #128", "d10203ff") { addImmediate(SP, SP, -128) }
        assertCode("mov x17, #0x1001; add sp, x0, x17", "d2820031 8b31601f") { addImmediate(SP, 0, 0x1001) }
        assertCode("mov x17, #-0x1001; add w3, w4, w17, uxtw", "92820011 0b314083") { addImmediate(3, 4, -0x1001, wide = false) }
        assertCode("cmp w3, #12", "7100307f") { compareImmediate(3, 12, wide = false) }
        assertCode("cmn x3, #12", "b100307f") { compareImmediate(3, -12, wide = true) }
        assertCode("and x1, x2, #0xff", "92401c41") { logicalImmediate(AND, 1, 2, 0xff, wide = true) }
        assertCode("orr w1, w2, #0x80000000", "32010041") { logicalImmediate(OR, 1, 2, 0x80000000, wide = false) }
        assertCode("eor x1, x2, #0x5555555555555555", "d200f041") { logicalImmediate(XOR, 1, 2, 0x5555555555555555, wide = true) }
        assertCode("tst w1, #0xf0f0f0f0", "7204cc3f") { logicalImmediate(TEST, ZERO, 1, 0xf0f0f0f0, wide = false) }
        assertCode("and x1, x2, #0x7fffffffffffffff", "9240f841") { logicalImmediate(AND, 1, 2, Long.MAX_VALUE, wide = true) }
        assertCode("and x1, x2, #0xfffffffffffffffe", "927ff841") { logicalImmediate(AND, 1, 2, -2, wide = true) }
        assertCode("and w1, w2, #0xc003c003", "12028c41") { logicalImmediate(AND, 1, 2, 0xc003c003, wide = false) }
        assertCode("mov x17, #5; and w1, w2, w17", "d28000b1 0a110041") { logicalImmediate(AND, 1, 2, 5, wide = false) }
        assertCode("csel x1, x2, x3, lo", "9a833041") { select(1, Condition.BELOW, 2, 3) }
        assertCode("cset w1, mi", "1a9f57e1") { set(1, Condition.NEGATIVE) }
        assertCode("ldr x1, [sp, #32760]", "f97fffe1") { load(1, Location.Memory(SP, 32760)) }
        assertCode("mov x17, #0x8000; ldr x1, [sp, x17]", "d2900011 f8716be1") { load(1, Location.Memory(SP, 32768)) }
        assertCode("str w1, [x2, #4]", "b9000441") { store(Location.Memory(2, 4), 1, wide = false) }
        assertCode("ldur x1, [x2, #-8]", "f85f8041") { load(1, Location.Memory(2, -8)) }
        assertCode("ldur x1, [x2, #3]", "f8403041") { load(1, Location.Memory(2, 3)) }
        assertCode("str x1, [x2, x3, lsl #3]", "f8237841") { store(Location.Memory(2, 0, index = 3, scale = 3), 1) }
        assertCode("ldrb w1, [x2, x3]", "38636841") { load(LOAD_BYTE, 1, Location.Memory(2, 0, index = 3)) }
        assertCode("strh w1, [x2, #6]", "79000c41") { load(STORE_HALF, 1, Location.Memory(2, 6)) }
        assertCode("strb w1, [x2, #6]", "39001841") { load(STORE_BYTE, 1, Location.Memory(2, 6)) }
        assertCode("ldrh w1, [x2, #6]", "79400c41") { load(LOAD_HALF, 1, Location.Memory(2, 6)) }
        assertCode("ldrsb x1, [x2]", "39800041") { load(LOAD_SIGNED_BYTE, 1, Location.Memory(2, 0)) }
        assertCode("ldrsb w1, [x2]", "39c00041") { load(LOAD_SIGNED_BYTE_NARROW, 1, Location.Memory(2, 0)) }
        assertCode("ldrsh x1, [x2]", "79800041") { load(LOAD_SIGNED_HALF, 1, Location.Memory(2, 0)) }
        assertCode("ldrsh w1, [x2]", "79c00041") { load(LOAD_SIGNED_HALF_NARROW, 1, Location.Memory(2, 0)) }
        assertCode("ldrsw x1, [x2, x3, lsl #2]", "b8a37841") { load(LOAD_SIGNED_WORD, 1, Location.Memory(2, 0, index = 3, scale = 2)) }
        assertCode("ldr s1, [x2, #4]", "bd400441") { load(LOAD_FLOAT, 1, Location.Memory(2, 4)) }
        assertCode("ldr d1, [x2, #8]", "fd400441") { load(LOAD_DOUBLE, 1, Location.Memory(2, 8)) }
        assertCode("str d1, [x2, #8]", "fd000441") { load(STORE_DOUBLE, 1, Location.Memory(2, 8)) }
        assertCode("fadd s1, s2, s3", "1e232841") { float(ADD_FLOAT, 1, 2, 3, double = false) }
        assertCode("fsub d1, d2, d3", "1e633841") { float(SUBTRACT_FLOAT, 1, 2, 3, double = true) }
        assertCode("fmul d1, d2, d3", "1e630841") { float(MULTIPLY_FLOAT, 1, 2, 3, double = true) }
        assertCode("fdiv s1, s2, s3", "1e231841") { float(DIVIDE_FLOAT, 1, 2, 3, double = false) }
        assertCode("fmax d1, d2, d3", "1e634841") { float(MAXIMUM, 1, 2, 3, double = true) }
        assertCode("fmin s1, s2, s3", "1e235841") { float(MINIMUM, 1, 2, 3, double = false) }
        assertCode("fsqrt d1, d2", "1e61c041") { float(SQUARE_ROOT, 1, 2, double = true) }
        assertCode("frintn s1, s2", "1e244041") { float(ROUND_NEAREST, 1, 2, double = false) }
        assertCode("frintp d1, d2", "1e64c041") { float(ROUND_UP, 1, 2, double = true) }
        assertCode("frintm d1, d2", "1e654041") { float(ROUND_DOWN, 1, 2, double = true) }
        assertCode("frintz s1, s2", "1e25c041") { float(ROUND_TOWARDS_ZERO, 1, 2, double = false) }
        assertCode("fcvt d1, s2", "1e22c041") { float(PROMOTE, 1, 2, double = false) }
        assertCode("fcvt s1, d2", "1e624041") { float(DEMOTE, 1, 2, double = true) }
        assertCode("fcmp d1, d2", "1e622020") { compareFloats(1, 2, double = true) }
        assertCode("scvtf s1, x2", "9e220041") { convert(FROM_SIGNED, 1, 2, wide = true, double = false) }
        assertCode("ucvtf d1, w2", "1e630041") { convert(FROM_UNSIGNED, 1, 2, wide = false, double = true) }
        assertCode("fcvtzs w1, d2", "1e780041") { convert(TO_SIGNED, 1, 2, wide = false, double = true) }
        assertCode("fcvtzu x1, s2", "9e390041") { convert(TO_UNSIGNED, 1, 2, wide = true, double = false) }
        assertCode("fmov s1, w2", "1e270041") { moveToFloat(1, 2, wide = false) }
        assertCode("fmov d1, x2", "9e670041") { moveToFloat(1, 2, wide = true) }
        assertCode("fmov w1, s2", "1e260041") { moveFromFloat(1, 2, wide = false) }
        assertCode("fmov x1, d2", "9e660041") { moveFromFloat(1, 2, wide = true) }
        assertCode("cnt v0.8b, v0.8b; addv b0, v0.8b", "0e205800 0e31b800") { countBits(0) }
        assertCode("blr x16", "d63f0200") { callAt(16) }
        assertCode("br x0", "d61f0000") { jumpTo(0) }
        assertCode("ret", "d65f03c0") { ret() }
        assertCode("movz x17, #0x2345; movk x17, #1, lsl #16; cmp x3, x17", "d28468b1 f2a00031 eb11007f") { compareImmediate(3, 0x12345, wide = true) }
    }

    @Test
    fun `references are linked both ways`() {
        assertCode("b.lo #8; brk #0; cbnz x3, #-8", "54000043 d4200000 b5ffffc3") {
            val start = here()
            val end = Label()
            jumpIf(Condition.BELOW, end)
            align(8)
            place(end)
            jumpIfZero(3, zero = false, wide = true, start)
        }
        assertCode("b #8; brk #0; bl #-8; b #4", "14000002 d4200000 97fffffe 14000001") {
            val start = here()
            val end = Label()
            val next = Label()
            jump(end)
            align(8)
            place(end)
            call(start)
            jump(next)
            place(next)
        }
        assertCode("adr x1, #4; b.eq #-4", "10000021 54ffffe0") {
            val start = here()
            val table = Label()
            addressOf(1, table)
            place(table)
            jumpIf(Condition.EQUAL, start)
        }
    }

    @Test
    fun `far references go through ones that reach further`() {
        assertCode("b.hs #8; b #12; cbnz w3, #8; b #-12", "54000042 14000003 35000043 17fffffd") {
            far = true
            val start = here()
            val end = Label()
            jumpIf(Condition.BELOW, end)
            jumpIfZero(3, zero = true, wide = false, start)
            place(end)
        }
        assertCode("adr x1, #12; ldrsw x17, [x1]; b #8; .word 8; add x1, x1, x17", "10000061 b9800031 14000002 00000008 8b110021") {
            far = true
            val table = Label()
            addressOf(1, table)
            place(table)
        }
    }

    @Test
    fun `a branch that cannot reach its target is refused`() {
        val assembler = Arm64Assembler()
        val end = Label()
        assembler.jumpIf(Condition.EQUAL, end)
        repeat(1 shl 18) { assembler.ret() }
        assertFailsWith<IllegalStateException> { assembler.place(end) }
    }

    @Test
    fun `a conditional branch to a distant label goes through one that reaches further`() {
        val assembler = Arm64Assembler()
        val start = Label(distant = true).also(assembler::place)
        repeat(1 shl 18) { assembler.ret() }
        assembler.ret()
        assembler.jumpIf(Condition.EQUAL, start)

        // b.ne #8; b #-0x100008
        assertEquals("54000041 17fbfffe", assembler.words().takeLast(2).joinToString(" "))
    }

    @Test
    fun `appended code is linked to where its labels turn out to be`() {
        val appended = Arm64Assembler()
        val outside = Label()
        appended.jump(outside)
        appended.jumpIf(Condition.EQUAL, outside)

        val assembler = Arm64Assembler()
        repeat(2) { assembler.ret() }
        val start = assembler.append(appended)
        assembler.linkAppended(start, outside, target = 0)

        // ret; ret; b #-8; b.eq #-12
        assertEquals("d65f03c0 d65f03c0 17fffffe 54ffffa0", assembler.words().joinToString(" "))
    }

    private fun Arm64Assembler.here() = Label().also(::place)

    private fun assertCode(
        text: String,
        expected: String,
        emit: Arm64Assembler.() -> Unit,
    ) {
        assertEquals(expected, Arm64Assembler().apply(emit).words().joinToString(" "), text)
    }

    private fun Arm64Assembler.words(): List<String> = toByteArray().toList().chunked(Int.SIZE_BYTES) { word ->
        word.reversed().joinToString("") { byte -> (byte.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }
}
