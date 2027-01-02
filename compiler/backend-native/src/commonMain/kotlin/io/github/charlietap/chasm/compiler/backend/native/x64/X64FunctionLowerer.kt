package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.cir.PackedType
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
import io.github.charlietap.chasm.compiler.backend.native.WORD_SHIFT
import io.github.charlietap.chasm.gc.HeapSharing
import io.github.charlietap.chasm.runtime.encoder.RV_SHIFT_BITS
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_ARRAY
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_NULL
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_STRUCT
import io.github.charlietap.chasm.type.NumberType

/** Uses RAX, RCX, RDX, XMM0 and XMM1 as scratch. */
internal class X64FunctionLowerer(
    override val assembler: X64Assembler,
    task: FunctionTask,
    private val convention: X64Convention,
) : FunctionLowerer(X64_REGISTERS, task) {

    override fun enterFrame(
        saved: List<Int>,
        frameBytes: Int,
    ) {
        saved.forEach(assembler::push)
        assembler.load(RAX, Location.Register(RSP))
        if (frameBytes > 0) assembler.arithmeticImmediate(SUB_EXTENSION, Location.Register(RAX), frameBytes, wide = true)
        assembler.op(CMP, RAX, context(NativeAbi.STACK_LIMIT), wide = true)
        assembler.jumpIf(Condition.BELOW, trap(NativeAbi.CALL_STACK_EXHAUSTED))
        if (convention.touchesEachPage && frameBytes > UNTOUCHED_BYTES) touchPages()
        assembler.load(RSP, Location.Register(RAX))
    }

    /** Reads from each page from RSP down to RAX. */
    private fun touchPages() {
        val next = Label()
        val last = Label()
        assembler.load(RCX, Location.Register(RSP))
        assembler.place(next)
        assembler.arithmeticImmediate(SUB_EXTENSION, Location.Register(RCX), STACK_PAGE, wide = true)
        assembler.op(CMP, RCX, Location.Register(RAX), wide = true)
        assembler.jumpIf(Condition.BELOW_OR_EQUAL, last)
        assembler.op(TEST, RCX, Location.Memory(RCX, 0))
        assembler.jump(next)
        assembler.place(last)
        assembler.op(TEST, RCX, Location.Memory(RAX, 0))
    }

    // The call that led here put it there.
    override fun unbegunFrameBytes(savedBytes: Int) = savedBytes

    override fun keepReturnAddress() = Unit

    override fun releaseFrame(
        saved: List<Int>,
        frameBytes: Int,
    ) {
        if (frameBytes > 0) assembler.arithmeticImmediate(ADD_EXTENSION, Location.Register(RSP), frameBytes, wide = true)
        saved.reversed().forEach(assembler::pop)
    }

    override fun storeImmediate(
        to: Location.Memory,
        bits: Long,
    ) {
        if (bits in INT_RANGE) {
            assembler.op(0xC7, 0, to, wide = true)
            assembler.int(bits.toInt())
        } else {
            assembler.movImmediate(RAX, bits)
            assembler.store(to, RAX)
        }
    }

    override fun checkInterrupt() {
        assembler.load(RAX, context(NativeAbi.INTERRUPT), wide = true)
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Memory(RAX, 0), 0, wide = false)
        assembler.jumpIf(Condition.NOT_EQUAL, trap(NativeAbi.INTERRUPTED))
    }

    override fun takeFuel() {
        assembler.arithmeticImmediate(SUB_EXTENSION, context(NativeAbi.FUEL), 1, wide = true)
        assembler.jumpIf(Condition.BELOW, trap(NativeAbi.FUEL_EXHAUSTED))
    }

    override fun branchOnZero(
        operand: Operand,
        zero: Boolean,
        target: Label,
    ) {
        compareWithZero(operand, wide = false)
        assembler.jumpIf(if (zero) Condition.EQUAL else Condition.NOT_EQUAL, target)
    }

    override fun branchOnBits(
        form: ConditionForm.And,
        holds: Boolean,
        target: Label,
    ) {
        load(RAX, form.left, wide = false)
        assembler.op(TEST, RAX, readable(form.right, RCX, wide = false))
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
        load(RAX, selector, wide = false)
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Register(RAX), cases, wide = false)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.addressOf(RCX, table)
        assembler.op(MOVSXD, RAX, Location.Memory(RCX, 0, index = RAX, scale = 2), wide = true)
        assembler.op(ADD, RAX, Location.Register(RCX), wide = true)
        assembler.op(INDIRECT, INDIRECT_JUMP, Location.Register(RAX))
    }

    override fun findTableElement(
        element: Operand,
        type: Int,
        otherwise: Label,
    ) {
        load(RAX, element, wide = false)
        assembler.op(CMP, RAX, context(NativeAbi.TABLE_SIZE), wide = true)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.op(SHIFT_IMMEDIATE, SHL, Location.Register(RAX), wide = true)
        assembler.byte(TABLE_ELEMENT_SHIFT)
        assembler.op(ADD, RAX, context(NativeAbi.TABLE), wide = true)
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Memory(RAX, WORD_BYTES), type, wide = true)
        assembler.jumpIf(Condition.NOT_EQUAL, otherwise)
        assembler.load(RAX, Location.Memory(RAX, 0))
    }

    override fun findFunction(
        reference: Operand,
        otherwise: Label,
    ) {
        load(RAX, reference, wide = true)
        // Leaves the function's place in the module, or far more if the low byte says it is not a function.
        assembler.op(SUB, RAX, context(NativeAbi.FIRST_FUNCTION), wide = true)
        assembler.op(SHIFT_IMMEDIATE, ROR, Location.Register(RAX), wide = true)
        assembler.byte(RV_SHIFT_BITS)
        assembler.op(CMP, RAX, context(NativeAbi.FUNCTION_COUNT), wide = true)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.load(RCX, context(NativeAbi.FUNCTIONS))
        assembler.load(RAX, Location.Memory(RCX, 0, index = RAX, scale = WORD_SHIFT))
    }

    override fun callAddress() = assembler.op(INDIRECT, INDIRECT_CALL, Location.Register(RAX))

    override fun jumpToAddress() = assembler.op(INDIRECT, INDIRECT_JUMP, Location.Register(RAX))

    override fun branchOnTag(
        reference: Operand,
        tag: Int,
        holds: Boolean,
        target: Label,
    ) {
        assembler.op(MOVE_BYTE, RAX, readable(reference, RAX, wide = false), map = X64Assembler.MAP_0F, byteRegister = true)
        branchOnResult(tag, holds, target)
    }

    override fun branchOnResult(
        value: Int,
        holds: Boolean,
        target: Label,
    ) {
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Register(RAX), value, wide = false)
        assembler.jumpIf(if (holds) Condition.EQUAL else Condition.NOT_EQUAL, target)
    }

    override fun fieldOfResult(
        field: Int,
        otherwise: Label,
    ): Location.Memory {
        requireTag(RV_TYPE_STRUCT, otherwise)
        scaleAddress()
        assembler.load(RCX, context(NativeAbi.HEAP))
        return Location.Memory(RAX, field * WORD_BYTES, index = RCX)
    }

    override fun elementOf(
        array: Operand,
        index: Operand,
        otherwise: Label,
    ): Location.Memory {
        val dedicated = Label()
        val found = Label()
        loadArray(array, dedicated, otherwise)
        load(RCX, index, wide = false)
        assembler.op(CMP, RCX, Location.Memory(RAX, 0))
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
        assembler.place(found)
        aside(dedicated) {
            findDedicatedArray()
            load(RCX, index, wide = false)
            assembler.op(CMP, RCX, Location.Memory(RAX, WORD_BYTES))
            assembler.jumpIf(Condition.ABOVE_OR_EQUAL, otherwise)
            assembler.load(RAX, Location.Memory(RAX, 0))
            assembler.jump(found)
        }
        return Location.Memory(RAX, WORD_BYTES, index = RCX, scale = WORD_SHIFT)
    }

    override fun loadArrayLength(
        array: Operand,
        otherwise: Label,
    ) {
        val dedicated = Label()
        val found = Label()
        loadArray(array, dedicated, otherwise)
        assembler.load(RAX, Location.Memory(RAX, 0))
        assembler.place(found)
        aside(dedicated) {
            findDedicatedArray()
            assembler.load(RAX, Location.Memory(RAX, WORD_BYTES))
            assembler.jump(found)
        }
    }

    /** Leaves the address of [array] in RAX, or only the reference if it jumps to [dedicated]. */
    private fun loadArray(
        array: Operand,
        dedicated: Label,
        otherwise: Label,
    ) {
        load(RAX, array, wide = true)
        requireTag(RV_TYPE_ARRAY, otherwise)
        assembler.op(TEST_BIT, TEST_BIT_EXTENSION, Location.Register(RAX), wide = true, map = X64Assembler.MAP_0F)
        assembler.byte(DEDICATED_BIT)
        assembler.jumpIf(Condition.BELOW, dedicated)
        scaleAddress()
        assembler.op(ADD, RAX, context(NativeAbi.HEAP), wide = true)
    }

    private fun requireTag(
        tag: Long,
        otherwise: Label,
    ) {
        assembler.byte(COMPARE_AL)
        assembler.byte(tag.toInt())
        assembler.jumpIf(Condition.NOT_EQUAL, otherwise)
    }

    /** Turns the reference in RAX into how many bytes its address is from address zero. The tag is too small to matter. */
    private fun scaleAddress() {
        assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(RAX), wide = true)
        assembler.byte(RV_SHIFT_BITS - WORD_SHIFT)
    }

    /** Turns the reference in RAX into the address of its array's entry in [NativeAbi.DEDICATED_ARRAYS]. */
    private fun findDedicatedArray() {
        assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(RAX), wide = true)
        assembler.byte(RV_SHIFT_BITS)
        assembler.arithmeticImmediate(AND_EXTENSION, Location.Register(RAX), HeapSharing.DEDICATED_ADDRESS_BIT - 1, wide = false)
        assembler.op(SHIFT_IMMEDIATE, SHL, Location.Register(RAX), wide = true)
        assembler.byte(DEDICATED_ARRAY_SHIFT)
        assembler.op(ADD, RAX, context(NativeAbi.DEDICATED_ARRAYS), wide = true)
    }

    override fun storeObjectWord(
        to: Location.Memory,
        value: Operand,
    ) {
        val held = registerHolding(value)
        val register = if (held != SlotAllocation.NONE) held else RDX.also { load(RDX, value, wide = true) }
        assembler.store(to, register)
    }

    override fun testObject(
        reference: Operand,
        test: Int,
        nullable: Boolean,
        holds: Label,
        fails: Label,
        unknown: Label,
    ) {
        val other = Label()
        load(RAX, reference, wide = true)
        assembler.op(MOVE_BYTE, RCX, Location.Register(RAX), map = X64Assembler.MAP_0F, byteRegister = true)
        assembler.arithmeticImmediate(SUB_EXTENSION, Location.Register(RCX), RV_TYPE_STRUCT.toInt(), wide = false)
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Register(RCX), (RV_TYPE_ARRAY - RV_TYPE_STRUCT).toInt(), wide = false)
        assembler.jumpIf(Condition.ABOVE, other)
        // A dedicated array is far past the last page.
        assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(RAX), wide = true)
        assembler.byte(RV_SHIFT_BITS + HeapSharing.PAGE_SHIFT)
        assembler.op(CMP, RAX, context(NativeAbi.PAGE_COUNT), wide = true)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, unknown)
        assembler.load(RCX, context(NativeAbi.PAGE_TYPES))
        assembler.load(RAX, Location.Memory(RCX, 0, index = RAX, scale = WORD_SHIFT))
        assembler.op(CMP, RAX, context(NativeAbi.TYPE_COUNT), wide = true)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, unknown)
        assembler.load(RCX, context(NativeAbi.TYPE_TESTS))
        assembler.load(RCX, Location.Memory(RCX, test * WORD_BYTES))
        assembler.op(MOVE_BYTE, RAX, Location.Memory(RCX, 0, index = RAX), map = X64Assembler.MAP_0F)
        branchOnResult(NativeAbi.TEST_HOLDS, holds = true, holds)
        if (fails !== unknown) branchOnResult(NativeAbi.TEST_FAILS, holds = true, fails)
        assembler.jump(unknown)
        aside(other) {
            branchOnTag(reference, RV_TYPE_NULL.toInt(), holds = true, if (nullable) holds else fails)
            assembler.jump(unknown)
        }
    }

    override fun loadPacked(
        register: Int,
        from: Location.Memory,
        packed: PackedType,
        signed: Boolean,
    ) {
        val opcode = when (packed) {
            PackedType.I8 -> if (signed) MOVE_SIGNED_BYTE else MOVE_BYTE
            PackedType.I16 -> if (signed) MOVE_SIGNED_HALF else MOVE_HALF
        }
        assembler.op(opcode, register, from, map = X64Assembler.MAP_0F)
    }

    override fun callHelper(
        operation: Int,
        failed: Label,
    ) {
        val (block, request, values) = convention.arguments
        assembler.load(block, Location.Register(RBX))
        assembler.movImmediate(request, operation.toLong())
        assembler.load(values, Location.Register(RSP))
        assembler.callOut(convention, context(NativeAbi.HELPER))
        assembler.op(TEST, RAX, Location.Register(RAX))
        assembler.jumpIf(Condition.NOT_EQUAL, failed)
    }

    override fun lowerNumeric(form: NumericForm) = lowerForm(form)

    override fun lowerSelect(form: SelectForm) {
        load(RAX, form.second, wide = true)
        load(RCX, form.first, wide = true)
        when (val condition = form.condition) {
            is Operand.Slot -> compareWithZero(condition, wide = false)
            is Operand.Immediate -> {
                load(RDX, condition, wide = false)
                assembler.op(TEST, RDX, Location.Register(RDX))
            }
        }
        assembler.op(CMOV or Condition.NOT_EQUAL, RAX, Location.Register(RCX), wide = true, map = X64Assembler.MAP_0F)
        store(form.destination, RAX)
    }

    override fun loadMemoryPages(register: Int) {
        assembler.load(register, context(NativeAbi.MEMORY_BYTES))
        assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(register), wide = true)
        assembler.byte(PAGE_SHIFT)
    }

    // The functions called here preserve no argument register, but one that calls out keeps nothing in those.
    override fun lowerBulk(bulk: BulkMemory) {
        when (bulk) {
            is BulkMemory.Copy -> {
                load(RDX, bulk.count, wide = false)
                // The interpreter also reports the source when both ranges are outside.
                accessing(FailedAccess.COPY_SOURCE) { rangeAddress(RSI, bulk.sourceOffset) }
                accessing(FailedAccess.COPY_DESTINATION) { rangeAddress(RDI, bulk.destinationOffset) }
                callLibrary(NativeAbi.MEMMOVE)
            }
            is BulkMemory.Fill -> {
                load(RDX, bulk.count, wide = false)
                accessing(FailedAccess.FILL) { rangeAddress(RDI, bulk.offset) }
                load(RSI, bulk.value, wide = false)
                callLibrary(NativeAbi.MEMSET)
            }
        }
    }

    /** Calls a function of three arguments, which are where System V has them. */
    private fun callLibrary(function: Int) {
        if (convention != X64Convention.SystemV) {
            // The last first, because its source is the destination of the one before.
            for (index in 2 downTo 0) {
                assembler.load(convention.arguments[index], Location.Register(X64Convention.SystemV.arguments[index]))
            }
        }
        assembler.callOut(convention, context(function))
    }

    /** Puts [offset]'s address in [register] after trapping unless the RDX bytes from there are all inside the memory. */
    private fun rangeAddress(
        register: Int,
        offset: Operand,
    ) {
        load(register, offset, wide = false)
        assembler.op(LEA, RAX, Location.Memory(register, 0, index = RDX), wide = true)
        assembler.op(CMP, RAX, context(NativeAbi.MEMORY_BYTES), wide = true)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        assembler.op(ADD, register, Location.Register(R15), wide = true)
    }

    /** Leaves the access's address in the returned location after trapping if any byte of it is outside the memory. */
    private fun checkedAddress(access: MemoryAccess): Location.Memory {
        load(RAX, access.address, wide = false)
        val offset = access.offset.toLong() and UNSIGNED_INT
        val end = offset + access.operation.width
        var displacement = offset.toInt()
        if (end <= Int.MAX_VALUE) {
            assembler.op(LEA, RCX, Location.Memory(RAX, end.toInt()), wide = true)
        } else {
            assembler.movImmediate(RCX, offset)
            assembler.op(ADD, RAX, Location.Register(RCX), wide = true)
            assembler.op(LEA, RCX, Location.Memory(RAX, access.operation.width), wide = true)
            displacement = 0
        }
        assembler.op(CMP, RCX, context(NativeAbi.MEMORY_BYTES), wide = true)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        return Location.Memory(R15, displacement, index = RAX)
    }

    override fun lowerAccess(access: MemoryAccess) {
        val operation = access.operation
        val from = accessing(if (access.value == null) FailedAccess.READ else FailedAccess.WRITE, operation.width) { checkedAddress(access) }
        val value = access.value
        if (value != null) {
            val register = registerHolding(value)
            val source = if (register != SlotAllocation.NONE) register else RDX.also { load(RDX, value, wide = operation.width == Long.SIZE_BYTES) }
            when (operation.width) {
                1 -> assembler.op(0x88, source, from, byteRegister = true)
                2 -> assembler.op(0x89, source, from, prefix = 0x66)
                else -> assembler.store(from, source, wide = operation.width == Long.SIZE_BYTES)
            }
            return
        }
        val target = target(access.destination)
        val wide = operation.type == NumberType.I64 && operation.signed
        when (operation) {
            MemoryOperation.I32Load8S, MemoryOperation.I64Load8S -> assembler.op(0xBE, target, from, wide, map = X64Assembler.MAP_0F)
            MemoryOperation.I32Load8U, MemoryOperation.I64Load8U -> assembler.op(0xB6, target, from, map = X64Assembler.MAP_0F)
            MemoryOperation.I32Load16S, MemoryOperation.I64Load16S -> assembler.op(0xBF, target, from, wide, map = X64Assembler.MAP_0F)
            MemoryOperation.I32Load16U, MemoryOperation.I64Load16U -> assembler.op(0xB7, target, from, map = X64Assembler.MAP_0F)
            MemoryOperation.I64Load32S -> assembler.op(MOVSXD, target, from, wide = true)
            else -> assembler.load(target, from, wide = operation.width == Long.SIZE_BYTES)
        }
        store(access.destination, target)
    }

    override fun keepFailedAccess(
        access: FailedAccess,
        bytes: Int,
    ) {
        val bulk = access != FailedAccess.READ && access != FailedAccess.WRITE
        assembler.store(context(NativeAbi.FAILED_END), if (bulk) RAX else RCX)
        if (!bulk) assembler.movImmediate(RDX, bytes.toLong())
        assembler.store(context(NativeAbi.FAILED_BYTES), RDX)
    }

    fun compareWithZero(
        operand: Operand,
        wide: Boolean,
    ) {
        val location = readable(operand, RAX, wide)
        if (location is Location.Register) {
            assembler.op(TEST, location.code, location, wide)
        } else {
            assembler.arithmeticImmediate(CMP_EXTENSION, location, 0, wide)
        }
    }

    private companion object {
        const val PAGE_SHIFT = 16
        const val TABLE_ELEMENT_SHIFT = 4

        const val DEDICATED_ARRAY_SHIFT = 4
        const val DEDICATED_BIT = RV_SHIFT_BITS + 30

        const val TEST_BIT = 0xBA
        const val TEST_BIT_EXTENSION = 4
        const val COMPARE_AL = 0x3C

        const val MOVE_BYTE = 0xB6
        const val MOVE_HALF = 0xB7
        const val MOVE_SIGNED_BYTE = 0xBE
        const val MOVE_SIGNED_HALF = 0xBF
        const val STACK_PAGE = 4096

        // Less than a page by more than a function touches on its own: what it saves, and the return address of what it calls.
        const val UNTOUCHED_BYTES = STACK_PAGE - 256
    }
}
