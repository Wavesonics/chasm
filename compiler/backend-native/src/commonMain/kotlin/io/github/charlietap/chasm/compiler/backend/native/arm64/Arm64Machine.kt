package io.github.charlietap.chasm.compiler.backend.native.arm64

import io.github.charlietap.chasm.compiler.backend.native.Assembler
import io.github.charlietap.chasm.compiler.backend.native.FunctionTask
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.Machine
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.Registers
import io.github.charlietap.chasm.compiler.backend.native.WORD_BYTES
import io.github.charlietap.chasm.compiler.backend.native.WORD_SHIFT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.ADD
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.AND
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT

internal const val X0 = 0
internal const val X1 = 1
internal const val X2 = 2
internal const val X3 = 3
internal const val X4 = 4

/** What a call out through a register holds its target in. */
internal const val CALLEE = 16
internal const val CONTEXT = 19

/** The address of memory 0, and its size in bytes, which every return from the helper brings up to date. */
internal const val MEMORY_BASE = 20
internal const val MEMORY_BYTES = 21

/**
 * 64-bit Arm. X2 is a third scratch register. X18 belongs to the system on macOS, and X29 keeps the entry stub's frame,
 * so that a stack can be walked past generated code.
 */
internal object Arm64Machine : Machine {
    override val registers = Registers(
        result = X0,
        scratch = X1,
        stackPointer = SP,
        context = CONTEXT,
        calleeSavedSlots = (22..28).toList(),
        leafSlots = (3..15).toList(),
    )

    // A call reaches 128 MB. A conditional branch reaches 1 MB, and registers could make a function longer than its sizing said.
    override val maximumCodeBytes = 120 shl 20
    override val nearFunctionBytes = 768 shl 10

    private const val FRAME_POINTER = 29

    // The entry stub's frame, in words from the stack pointer.
    private const val OUTER_LIMIT = 0
    private const val OUTER_ENTRY = 1
    private const val RESULT_COUNT = 2
    private const val VALUES = 3
    private const val OUTER_HANDLER = 4
    private const val SAVED = 6
    private val CALLEE_SAVED = CONTEXT..28
    private const val FRAME_RECORD = 16
    private const val FRAME_WORDS = 18

    override fun assembler() = Arm64Assembler()

    override fun functionLowerer(
        assembler: Assembler,
        task: FunctionTask,
    ) = Arm64FunctionLowerer((assembler as Arm64Assembler).also { it.far = task.far }, task)

    private fun context(word: Int) = Location.Memory(CONTEXT, word * WORD_BYTES)

    private fun frame(word: Int) = Location.Memory(SP, word * WORD_BYTES)

    override fun lowerEntry(
        assembler: Assembler,
        exit: Label,
    ) = with(assembler as Arm64Assembler) {
        val wrongStack = Label()
        addImmediate(9, SP, 0)
        load(10, Location.Memory(X0, NativeAbi.STACK_FLOOR * WORD_BYTES))
        compare(9, 10)
        jumpIf(Condition.BELOW, wrongStack)
        load(10, Location.Memory(X0, NativeAbi.STACK_END * WORD_BYTES))
        compare(9, 10)
        jumpIf(Condition.ABOVE_OR_EQUAL, wrongStack)

        addImmediate(SP, SP, -FRAME_WORDS.toLong() * WORD_BYTES)
        CALLEE_SAVED.forEachIndexed { index, register -> store(frame(SAVED + index), register) }
        store(frame(FRAME_RECORD), FRAME_POINTER)
        store(frame(FRAME_RECORD + 1), LINK)
        addImmediate(FRAME_POINTER, SP, FRAME_RECORD.toLong() * WORD_BYTES)
        store(frame(VALUES), X2)
        store(frame(RESULT_COUNT), X4)
        move(CONTEXT, X0)
        // An entry can be nested in another through the helper, so what the outer one relies on is saved here.
        load(9, context(NativeAbi.ENTRY_STACK_POINTER))
        store(frame(OUTER_ENTRY), 9)
        load(9, context(NativeAbi.STACK_LIMIT))
        store(frame(OUTER_LIMIT), 9)
        load(9, context(NativeAbi.HANDLER))
        store(frame(OUTER_HANDLER), 9)
        store(context(NativeAbi.HANDLER), ZERO)
        addImmediate(9, SP, 0)
        store(context(NativeAbi.ENTRY_STACK_POINTER), 9)
        load(10, context(NativeAbi.STACK_BUDGET))
        operate(SUBTRACT, 10, 9, 10)
        load(11, context(NativeAbi.STACK_FLOOR))
        compare(10, 11)
        select(10, Condition.BELOW, 11, 10)
        store(context(NativeAbi.STACK_LIMIT), 10)
        load(MEMORY_BASE, context(NativeAbi.MEMORY_BASE))
        load(MEMORY_BYTES, context(NativeAbi.MEMORY_BYTES))

        // Arguments and results share one area at the bottom of the caller's frame.
        compare(X3, X4)
        select(10, Condition.BELOW, X4, X3)
        addImmediate(10, 10, 1)
        logicalImmediate(AND, 10, 10, -2, wide = true)
        operate(SUBTRACT, 9, 9, 10, shift = WORD_SHIFT)
        addImmediate(SP, 9, 0)
        copyWords(from = X2, to = 9, count = X3)
        callAt(X1)

        val several = Label()
        val done = Label()
        load(9, context(NativeAbi.ENTRY_STACK_POINTER))
        load(X3, Location.Memory(9, RESULT_COUNT * WORD_BYTES))
        load(X2, Location.Memory(9, VALUES * WORD_BYTES))
        compareImmediate(X3, 1, wide = true)
        jumpIf(Condition.NOT_EQUAL, several)
        store(Location.Memory(X2, 0), X0)
        jump(done)
        place(several)
        addImmediate(9, SP, 0)
        copyWords(from = 9, to = X2, count = X3)
        place(done)
        movImmediate(X0, NativeAbi.OK.toLong())

        place(exit)
        load(9, context(NativeAbi.ENTRY_STACK_POINTER))
        addImmediate(SP, 9, 0)
        load(9, frame(OUTER_LIMIT))
        store(context(NativeAbi.STACK_LIMIT), 9)
        load(9, frame(OUTER_ENTRY))
        store(context(NativeAbi.ENTRY_STACK_POINTER), 9)
        load(9, frame(OUTER_HANDLER))
        store(context(NativeAbi.HANDLER), 9)
        load(FRAME_POINTER, frame(FRAME_RECORD))
        load(LINK, frame(FRAME_RECORD + 1))
        CALLEE_SAVED.forEachIndexed { index, register -> load(register, frame(SAVED + index)) }
        addImmediate(SP, SP, FRAME_WORDS.toLong() * WORD_BYTES)
        ret()

        place(wrongStack)
        movImmediate(X0, NativeAbi.WRONG_STACK.toLong())
        ret()
    }

    override fun lowerRaise(
        assembler: Assembler,
        exit: Label,
    ) = with(assembler as Arm64Assembler) {
        compareImmediate(X0, NativeAbi.THROWN.toLong(), wide = false)
        jumpIf(Condition.NOT_EQUAL, exit)
        load(X1, context(NativeAbi.HANDLER))
        jumpIfZero(X1, zero = true, wide = true, exit)
        load(X1, Location.Memory(X1, WORD_BYTES))
        jumpTo(X1)
    }

    override fun lowerTracedExit(
        assembler: Assembler,
        exit: Label,
        raised: Label,
    ) = with(assembler as Arm64Assembler) {
        compareImmediate(X0, NativeAbi.THROWN.toLong(), wide = false)
        jumpIf(Condition.EQUAL, raised)
        // Kept in a register the helper preserves. The frames that used it are finished.
        move(registers.calleeSavedSlots[0], X0)
        // Just beneath the frame, where a function called instead would have put it.
        addImmediate(SP, SP, -2L * WORD_BYTES)
        store(frame(1), LINK)
        addImmediate(X2, SP, WORD_BYTES.toLong())
        move(X0, CONTEXT)
        movImmediate(X1, NativeAbi.TRACE.toLong())
        load(CALLEE, context(NativeAbi.HELPER))
        callAt(CALLEE)
        move(X0, registers.calleeSavedSlots[0])
        jump(exit)
    }

    /** Copies [count] words, which leaves it zero. */
    private fun Arm64Assembler.copyWords(
        from: Int,
        to: Int,
        count: Int,
    ) {
        val next = Label()
        val end = Label()
        place(next)
        jumpIfZero(count, zero = true, wide = true, end)
        addImmediate(count, count, -1)
        operate(ADD, 11, from, count, shift = WORD_SHIFT)
        load(12, Location.Memory(11, 0))
        store(Location.Memory(to, 0, index = count, scale = WORD_SHIFT), 12)
        jump(next)
        place(end)
    }
}
