package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.SlotAllocation
import io.github.charlietap.chasm.compiler.backend.native.allocateSlots
import kotlin.test.Test
import kotlin.test.assertEquals

class X64AssemblerTest {

    private fun assertEncodes(
        expected: String,
        emit: X64Assembler.() -> Unit,
    ) {
        val bytes = X64Assembler().apply(emit).toByteArray()
        assertEquals(expected, bytes.joinToString(" ") { byte -> byte.toUByte().toString(16).padStart(2, '0') })
    }

    // What GNU as emits for the same instructions.
    @Test
    fun `encodes what the GNU assembler does`() {
        assertEncodes("4c 8b 64 24 08") { load(R12, Location.Memory(RSP, 8)) }
        assertEncodes("49 89 45 00") { store(Location.Memory(R13, 0), RAX) }
        assertEncodes("4d 89 34 24") { store(Location.Memory(R12, 0), R14) }
        assertEncodes("48 8b 44 cb f8") { load(RAX, Location.Memory(RBX, -8, index = RCX, scale = 3)) }
        assertEncodes("41 8b 8c 07 45 23 01 00") { load(RCX, Location.Memory(R15, 0x12345, index = RAX), wide = false) }
        assertEncodes("4d 03 cc") { op(ADD, R9, Location.Register(R12), wide = true) }
        assertEncodes("41 88 34 07") { op(0x88, RSI, Location.Memory(R15, 0, index = RAX), byteRegister = true) }
        assertEncodes("48 81 7d 00 2c 01 00 00") { arithmeticImmediate(CMP_EXTENSION, Location.Memory(RBP, 0), 300, wide = true) }
        assertEncodes("b8 ff ff ff ff") { movImmediate(RAX, 0xFFFFFFFF) }
        assertEncodes("48 c7 c0 ff ff ff ff") { movImmediate(RAX, -1) }
        assertEncodes("49 b9 f0 de bc 9a 78 56 34 12") { movImmediate(R9, 0x123456789ABCDEF0) }
        assertEncodes("41 54") { push(R12) }
        assertEncodes("5d") { pop(RBP) }
    }

    @Test
    fun `a byte store names the low byte of a register that needs a prefix to`() {
        assertEncodes("40 88 37") { op(0x88, RSI, Location.Memory(RDI, 0), byteRegister = true) }
    }

    @Test
    fun `branches reach labels placed before and after them`() {
        assertEncodes("e9 05 00 00 00 e9 fb ff ff ff c3") {
            val before = Label()
            val after = Label()
            jump(after)
            place(before)
            jump(before)
            place(after)
            ret()
        }
    }

    @Test
    fun `the most used slots get registers and only a leaf uses the ones a call destroys`() {
        val weights = longArrayOf(1, 100, 50, 2, 3)

        val caller = allocateSlots(X64Machine.registers, weights, leaf = false)
        assertEquals(listOf(SlotAllocation.NONE, R12, R13, SlotAllocation.NONE, R14), weights.indices.map(caller::register))
        assertEquals(listOf(R12, R13, R14), caller.saved)

        val leaf = allocateSlots(X64Machine.registers, weights, leaf = true)
        assertEquals(listOf(SlotAllocation.NONE, RSI, RDI, SlotAllocation.NONE, R8), weights.indices.map(leaf::register))
        assertEquals(emptyList(), leaf.saved)
    }
}
