package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.native.Assembler
import io.github.charlietap.chasm.compiler.backend.native.FunctionTask
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.Machine
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.Registers
import io.github.charlietap.chasm.compiler.backend.native.STACK_ALIGNMENT
import io.github.charlietap.chasm.compiler.backend.native.WORD_BYTES
import io.github.charlietap.chasm.compiler.backend.native.WORD_SHIFT

/** x86_64. R15 holds the address of memory 0 throughout, and RDX is a third scratch register. */
internal class X64Machine(
    private val convention: X64Convention,
) : Machine {
    override val registers = X64_REGISTERS
    override val maximumCodeBytes = Int.MAX_VALUE
    override val nearFunctionBytes = Int.MAX_VALUE

    override fun assembler() = X64Assembler()

    override fun functionLowerer(
        assembler: Assembler,
        task: FunctionTask,
    ) = X64FunctionLowerer(assembler as X64Assembler, task, convention)

    private fun context(word: Int) = Location.Memory(RBX, word * WORD_BYTES)

    override fun lowerEntry(
        assembler: Assembler,
        exit: Label,
    ) = with(assembler as X64Assembler) {
        val wrongStack = Label()
        val block = convention.arguments[0]
        op(CMP, RSP, Location.Memory(block, NativeAbi.STACK_FLOOR * WORD_BYTES), wide = true)
        jumpIf(Condition.BELOW, wrongStack)
        op(CMP, RSP, Location.Memory(block, NativeAbi.STACK_END * WORD_BYTES), wide = true)
        jumpIf(Condition.ABOVE_OR_EQUAL, wrongStack)
        convention.calleeSaved.forEach(::push)
        takeArguments()
        push(RDX)
        push(R8)
        load(RBX, Location.Register(RDI))
        // An entry can be nested in another through the helper, so what the outer one relies on is saved here.
        load(RAX, context(NativeAbi.ENTRY_STACK_POINTER))
        push(RAX)
        load(RAX, context(NativeAbi.STACK_LIMIT))
        push(RAX)
        load(RAX, context(NativeAbi.HANDLER))
        push(RAX)
        op(0xC7, 0, context(NativeAbi.HANDLER), wide = true)
        int(0)
        store(context(NativeAbi.ENTRY_STACK_POINTER), RSP)
        load(RAX, Location.Register(RSP))
        op(SUB, RAX, context(NativeAbi.STACK_BUDGET), wide = true)
        op(CMP, RAX, context(NativeAbi.STACK_FLOOR), wide = true)
        op(CMOV or Condition.BELOW, RAX, context(NativeAbi.STACK_FLOOR), wide = true, map = X64Assembler.MAP_0F)
        store(context(NativeAbi.STACK_LIMIT), RAX)
        load(R15, context(NativeAbi.MEMORY_BASE))

        // Arguments and results share one area at the bottom of the caller's frame.
        load(RAX, Location.Register(RCX))
        op(CMP, RAX, Location.Register(R8), wide = true)
        op(CMOV or Condition.BELOW, RAX, Location.Register(R8), wide = true, map = X64Assembler.MAP_0F)
        op(SHIFT_IMMEDIATE, SHL, Location.Register(RAX), wide = true)
        byte(WORD_SHIFT)
        op(SUB, RSP, Location.Register(RAX), wide = true)
        arithmeticImmediate(AND_EXTENSION, Location.Register(RSP), -STACK_ALIGNMENT, wide = true)
        copyWords(from = RDX, to = RSP)
        op(INDIRECT, INDIRECT_CALL, Location.Register(RSI))

        val several = Label()
        val done = Label()
        load(RDI, context(NativeAbi.ENTRY_STACK_POINTER))
        load(RCX, Location.Memory(RDI, 3 * WORD_BYTES))
        load(RDX, Location.Memory(RDI, 4 * WORD_BYTES))
        arithmeticImmediate(CMP_EXTENSION, Location.Register(RCX), 1, wide = true)
        jumpIf(Condition.NOT_EQUAL, several)
        store(Location.Memory(RDX, 0), RAX)
        jump(done)
        place(several)
        copyWords(from = RSP, to = RDX)
        place(done)
        movImmediate(RAX, NativeAbi.OK.toLong())

        place(exit)
        load(RSP, context(NativeAbi.ENTRY_STACK_POINTER))
        pop(RCX)
        store(context(NativeAbi.HANDLER), RCX)
        pop(RCX)
        store(context(NativeAbi.STACK_LIMIT), RCX)
        pop(RCX)
        store(context(NativeAbi.ENTRY_STACK_POINTER), RCX)
        arithmeticImmediate(ADD_EXTENSION, Location.Register(RSP), 2 * WORD_BYTES, wide = true)
        convention.calleeSaved.reversed().forEach(::pop)
        ret()

        place(wrongStack)
        movImmediate(RAX, NativeAbi.WRONG_STACK.toLong())
        ret()
    }

    override fun lowerRaise(
        assembler: Assembler,
        exit: Label,
    ) = with(assembler as X64Assembler) {
        arithmeticImmediate(CMP_EXTENSION, Location.Register(RAX), NativeAbi.THROWN, wide = false)
        jumpIf(Condition.NOT_EQUAL, exit)
        load(RCX, context(NativeAbi.HANDLER))
        op(TEST, RCX, Location.Register(RCX), wide = true)
        jumpIf(Condition.EQUAL, exit)
        op(INDIRECT, INDIRECT_JUMP, Location.Memory(RCX, WORD_BYTES))
    }

    override fun lowerTracedExit(
        assembler: Assembler,
        exit: Label,
        raised: Label,
    ) = with(assembler as X64Assembler) {
        arithmeticImmediate(CMP_EXTENSION, Location.Register(RAX), NativeAbi.THROWN, wide = false)
        jumpIf(Condition.EQUAL, raised)
        // Kept in a register the helper preserves. The frames that used it are finished.
        load(R12, Location.Register(RAX))
        val (block, operation, values) = convention.arguments
        load(values, Location.Register(RSP))
        load(block, Location.Register(RBX))
        movImmediate(operation, NativeAbi.TRACE.toLong())
        arithmeticImmediate(AND_EXTENSION, Location.Register(RSP), -STACK_ALIGNMENT, wide = true)
        callOut(convention, context(NativeAbi.HELPER))
        load(RAX, Location.Register(R12))
        jump(exit)
    }

    /** Moves the entry's arguments to where System V has them, once the registers this overwrites are saved. */
    private fun X64Assembler.takeArguments() {
        if (convention == X64Convention.SystemV) return
        // No register is written before it is read.
        convention.arguments.forEachIndexed { index, from -> load(X64Convention.SystemV.arguments[index], Location.Register(from)) }
        val last = convention.arguments.size
        val returnAddress = convention.calleeSaved.size * WORD_BYTES
        load(X64Convention.SystemV.arguments[last], Location.Memory(RSP, returnAddress + WORD_BYTES + convention.shadowBytes))
    }

    /** Copies RCX words, leaving RCX zero. */
    private fun X64Assembler.copyWords(
        from: Int,
        to: Int,
    ) {
        val next = Label()
        val end = Label()
        place(next)
        op(TEST, RCX, Location.Register(RCX), wide = true)
        jumpIf(Condition.EQUAL, end)
        load(R9, Location.Memory(from, -WORD_BYTES, index = RCX, scale = WORD_SHIFT))
        store(Location.Memory(to, -WORD_BYTES, index = RCX, scale = WORD_SHIFT), R9)
        arithmeticImmediate(SUB_EXTENSION, Location.Register(RCX), 1, wide = true)
        jump(next)
        place(end)
    }
}

internal val X64_REGISTERS = Registers(
    result = RAX,
    scratch = RCX,
    stackPointer = RSP,
    context = RBX,
    calleeSavedSlots = listOf(R12, R13, R14, RBP),
    leafSlots = listOf(RSI, RDI, R8, R9, R10, R11),
)
