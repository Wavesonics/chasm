package io.github.charlietap.chasm.compiler.backend.native.arm64

import io.github.charlietap.chasm.compiler.backend.analysis.form.BulkMemory
import io.github.charlietap.chasm.compiler.backend.analysis.form.ConditionForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.MemoryAccess
import io.github.charlietap.chasm.compiler.backend.analysis.form.MemoryOperation
import io.github.charlietap.chasm.compiler.backend.analysis.form.NumericForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.SelectForm
import io.github.charlietap.chasm.compiler.backend.native.FailedAccess
import io.github.charlietap.chasm.compiler.backend.native.FunctionLowerer
import io.github.charlietap.chasm.compiler.backend.native.FunctionTask
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.SlotAllocation
import io.github.charlietap.chasm.compiler.backend.native.WORD_BYTES
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ADD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_BYTE_NARROW
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_HALF_NARROW
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_SIGNED_WORD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_WORD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SHIFT_RIGHT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_BYTE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_HALF
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_WORD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT_SETTING_FLAGS
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TEST

/** Uses X0 to X2 and the first two float registers as scratch. */
internal class Arm64FunctionLowerer(
    override val assembler: Arm64Assembler,
    task: FunctionTask,
) : FunctionLowerer(Arm64Machine.registers, task) {

    // The return address is the frame's highest word, which is where a call that pushed it would have put it.
    override fun enterFrame(
        saved: List<Int>,
        frameBytes: Int,
    ) {
        val whole = frameBytes + (saved.size + 1) * WORD_BYTES
        assembler.addImmediate(X0, SP, -whole.toLong())
        assembler.load(X1, context(NativeAbi.STACK_LIMIT))
        assembler.compare(X0, X1)
        assembler.jumpIf(Condition.BELOW, trap(NativeAbi.CALL_STACK_EXHAUSTED))
        assembler.addImmediate(SP, X0, 0)
        assembler.store(Location.Memory(SP, whole - WORD_BYTES), LINK)
        saved.forEachIndexed { index, register -> assembler.store(Location.Memory(SP, frameBytes + index * WORD_BYTES), register) }
    }

    override fun unbegunFrameBytes(savedBytes: Int) = WORD_BYTES

    override fun keepReturnAddress() {
        assembler.addImmediate(SP, SP, -2L * WORD_BYTES)
        assembler.store(Location.Memory(SP, WORD_BYTES), LINK)
    }

    override fun leaveFrame(
        saved: List<Int>,
        frameBytes: Int,
    ) {
        val whole = frameBytes + (saved.size + 1) * WORD_BYTES
        saved.forEachIndexed { index, register -> assembler.load(register, Location.Memory(SP, frameBytes + index * WORD_BYTES)) }
        assembler.load(LINK, Location.Memory(SP, whole - WORD_BYTES))
        assembler.addImmediate(SP, SP, whole.toLong())
        assembler.ret()
    }

    /** The register that holds [operand], which is [scratch] unless its slot has one. */
    fun register(
        operand: Operand,
        scratch: Int,
        wide: Boolean,
    ): Int {
        val held = registerHolding(operand)
        return if (held != SlotAllocation.NONE) held else scratch.also { load(scratch, operand, wide) }
    }

    override fun storeImmediate(
        to: Location.Memory,
        bits: Long,
    ) {
        if (bits == 0L) return assembler.store(to, ZERO)
        assembler.movImmediate(X0, bits)
        assembler.store(to, X0)
    }

    override fun checkInterrupt() {
        assembler.load(X0, context(NativeAbi.INTERRUPT))
        assembler.load(X0, Location.Memory(X0, 0), wide = false)
        assembler.jumpIfZero(X0, zero = false, wide = false, trap(NativeAbi.INTERRUPTED))
    }

    override fun takeFuel() {
        assembler.load(X0, context(NativeAbi.FUEL))
        assembler.movImmediate(X1, 1)
        assembler.operate(SUBTRACT_SETTING_FLAGS, X0, X0, X1)
        assembler.store(context(NativeAbi.FUEL), X0)
        assembler.jumpIf(Condition.BELOW, trap(NativeAbi.FUEL_EXHAUSTED))
    }

    override fun branchOnZero(
        operand: Operand,
        zero: Boolean,
        target: Label,
    ) = assembler.jumpIfZero(register(operand, X0, wide = false), zero, wide = false, target)

    override fun branchOnBits(
        form: ConditionForm.And,
        holds: Boolean,
        target: Label,
    ) {
        val left = register(form.left, X0, wide = false)
        when (val right = form.right) {
            is Operand.Immediate -> assembler.logicalImmediate(TEST, ZERO, left, right.bits, wide = false)
            is Operand.Slot -> assembler.operate(TEST, ZERO, left, register(right, X1, wide = false), wide = false)
        }
        assembler.jumpIf(if (holds) Condition.NOT_EQUAL else Condition.EQUAL, target)
    }

    override fun branchOnComparison(
        form: ConditionForm.Compare,
        holds: Boolean,
        target: Label,
    ) = lowerBranch(form, holds, target)

    override fun jumpThrough(
        table: Label,
        selector: Operand,
        cases: Int,
        otherwise: Label,
    ) {
        load(X0, selector, wide = false)
        assembler.compareImmediate(X0, cases.toLong(), wide = false)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.addressOf(X1, table)
        assembler.load(LOAD_SIGNED_WORD, X0, Location.Memory(X1, 0, index = X0, scale = 2))
        assembler.operate(ADD, X0, X0, X1)
        assembler.jumpTo(X0)
    }

    override fun callTableElement(
        element: Operand,
        type: Int,
        otherwise: Label,
    ) {
        load(X0, element, wide = false)
        assembler.load(X1, context(NativeAbi.TABLE_SIZE))
        assembler.compare(X0, X1)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.load(X1, context(NativeAbi.TABLE))
        assembler.operate(ADD, X0, X1, X0, shift = TABLE_ELEMENT_SHIFT)
        assembler.load(X1, Location.Memory(X0, WORD_BYTES))
        assembler.compareImmediate(X1, type.toLong(), wide = true)
        assembler.jumpIf(Condition.NOT_EQUAL, otherwise)
        assembler.load(X0, Location.Memory(X0, 0))
        assembler.callAt(X0)
    }

    override fun callHelper(operation: Int) {
        assembler.move(X0, CONTEXT)
        assembler.movImmediate(X1, operation.toLong())
        assembler.addImmediate(X2, SP, 0)
        callOut(NativeAbi.HELPER)
        assembler.jumpIfZero(X0, zero = false, wide = false, trap(NativeAbi.PENDING_EXCEPTION))
        assembler.load(MEMORY_BYTES, context(NativeAbi.MEMORY_BYTES))
    }

    private fun callOut(function: Int) {
        assembler.load(CALLEE, context(function))
        assembler.callAt(CALLEE)
    }

    override fun lowerNumeric(form: NumericForm) = lowerForm(form)

    override fun lowerSelect(form: SelectForm) {
        val otherwise = register(form.second, X0, wide = true)
        val chosen = register(form.first, X1, wide = true)
        assembler.compareImmediate(register(form.condition, X2, wide = false), 0, wide = false)
        val target = target(form.destination)
        assembler.select(target, Condition.NOT_EQUAL, chosen, otherwise)
        store(form.destination, target)
    }

    override fun loadMemoryPages(register: Int) =
        assembler.shiftImmediate(SHIFT_RIGHT, register, MEMORY_BYTES, PAGE_SHIFT, wide = true)

    override fun lowerBulk(bulk: BulkMemory) {
        when (bulk) {
            is BulkMemory.Copy -> {
                load(X2, bulk.count, wide = false)
                // The interpreter also reports the source when both ranges are outside.
                accessing(FailedAccess.COPY_SOURCE) { rangeAddress(X1, bulk.sourceOffset) }
                accessing(FailedAccess.COPY_DESTINATION) { rangeAddress(X0, bulk.destinationOffset) }
                callOut(NativeAbi.MEMMOVE)
            }
            is BulkMemory.Fill -> {
                load(X2, bulk.count, wide = false)
                accessing(FailedAccess.FILL) { rangeAddress(X0, bulk.offset) }
                load(X1, bulk.value, wide = false)
                callOut(NativeAbi.MEMSET)
            }
        }
    }

    /**
     * Puts [offset]'s address in [register] after trapping unless the X2 bytes from there are all inside the memory. X3 is
     * free, as a function that calls out has no slots there.
     */
    private fun rangeAddress(
        register: Int,
        offset: Operand,
    ) {
        load(register, offset, wide = false)
        assembler.operate(ADD, X3, register, X2)
        assembler.compare(X3, MEMORY_BYTES)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        assembler.operate(ADD, register, register, MEMORY_BASE)
    }

    /** Leaves the access's address in the returned location after trapping if any byte of it is outside the memory. */
    private fun checkedAddress(access: MemoryAccess): Location.Memory {
        load(X0, access.address, wide = false)
        val offset = access.offset.toLong() and UNSIGNED_INT
        assembler.addImmediate(X1, X0, offset + access.operation.width)
        assembler.compare(X1, MEMORY_BYTES)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        if (offset == 0L) return Location.Memory(MEMORY_BASE, 0, index = X0)
        if (offset <= Int.MAX_VALUE) {
            assembler.operate(ADD, X0, X0, MEMORY_BASE)
            return Location.Memory(X0, offset.toInt())
        }
        assembler.addImmediate(X0, X0, offset)
        return Location.Memory(MEMORY_BASE, 0, index = X0)
    }

    override fun lowerAccess(access: MemoryAccess) {
        val operation = access.operation
        val at = accessing(if (access.value == null) FailedAccess.READ else FailedAccess.WRITE, operation.width) { checkedAddress(access) }
        val value = access.value
        if (value != null) {
            val instruction = when (operation.width) {
                1 -> STORE_BYTE
                2 -> STORE_HALF
                4 -> STORE_WORD
                else -> STORE
            }
            return assembler.load(instruction, register(value, X2, wide = operation.width == Long.SIZE_BYTES), at)
        }
        val target = target(access.destination)
        val instruction = when (operation) {
            MemoryOperation.I32Load8S -> LOAD_SIGNED_BYTE_NARROW
            MemoryOperation.I64Load8S -> LOAD_SIGNED_BYTE
            MemoryOperation.I32Load16S -> LOAD_SIGNED_HALF_NARROW
            MemoryOperation.I64Load16S -> LOAD_SIGNED_HALF
            MemoryOperation.I64Load32S -> LOAD_SIGNED_WORD
            else -> when (operation.width) {
                1 -> LOAD_BYTE
                2 -> LOAD_HALF
                4 -> LOAD_WORD
                else -> LOAD
            }
        }
        assembler.load(instruction, target, at)
        store(access.destination, target)
    }

    override fun keepFailedAccess(
        access: FailedAccess,
        bytes: Int,
    ) {
        val bulk = access != FailedAccess.READ && access != FailedAccess.WRITE
        assembler.store(context(NativeAbi.FAILED_END), if (bulk) X3 else X1)
        if (!bulk) assembler.movImmediate(X2, bytes.toLong())
        assembler.store(context(NativeAbi.FAILED_BYTES), X2)
    }

    private companion object {
        const val PAGE_SHIFT = 16
        const val TABLE_ELEMENT_SHIFT = 4
    }
}
