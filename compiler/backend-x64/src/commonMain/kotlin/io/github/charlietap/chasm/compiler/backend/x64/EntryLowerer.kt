package io.github.charlietap.chasm.compiler.backend.x64

private val CALLEE_SAVED = intArrayOf(RBP, RBX, R12, R13, R14, R15)

internal fun context(word: Int): Location.Memory = Location.Memory(RBX, word * WORD_BYTES)

/**
 * Emits `enter(context, code, values, parameterCount, resultCount)`, and places [exit], where a trap arrives with its
 * code in EAX from however many frames deep.
 */
internal fun lowerEntry(
    assembler: Assembler,
    exit: Label,
) = with(assembler) {
    val wrongStack = Label()
    op(CMP, RSP, Location.Memory(RDI, NativeAbi.STACK_FLOOR * WORD_BYTES), wide = true)
    jumpIf(Condition.BELOW, wrongStack)
    op(CMP, RSP, Location.Memory(RDI, NativeAbi.STACK_END * WORD_BYTES), wide = true)
    jumpIf(Condition.ABOVE_OR_EQUAL, wrongStack)
    CALLEE_SAVED.forEach(::push)
    push(RDX)
    push(R8)
    load(RBX, Location.Register(RDI))
    // An entry can be nested in another through the helper, so what the outer one relies on is saved here.
    load(RAX, context(NativeAbi.ENTRY_STACK_POINTER))
    push(RAX)
    load(RAX, context(NativeAbi.STACK_LIMIT))
    push(RAX)
    store(context(NativeAbi.ENTRY_STACK_POINTER), RSP)
    load(RAX, Location.Register(RSP))
    op(SUB, RAX, context(NativeAbi.STACK_BUDGET), wide = true)
    op(CMP, RAX, context(NativeAbi.STACK_FLOOR), wide = true)
    op(CMOV or Condition.BELOW, RAX, context(NativeAbi.STACK_FLOOR), wide = true, map = Assembler.MAP_0F)
    store(context(NativeAbi.STACK_LIMIT), RAX)
    load(R15, context(NativeAbi.MEMORY_BASE))

    // Arguments and results share one area at the bottom of the caller's frame.
    load(RAX, Location.Register(RCX))
    op(CMP, RAX, Location.Register(R8), wide = true)
    op(CMOV or Condition.BELOW, RAX, Location.Register(R8), wide = true, map = Assembler.MAP_0F)
    op(SHIFT_IMMEDIATE, SHL, Location.Register(RAX), wide = true)
    byte(WORD_SHIFT)
    op(SUB, RSP, Location.Register(RAX), wide = true)
    arithmeticImmediate(AND_EXTENSION, Location.Register(RSP), -STACK_ALIGNMENT, wide = true)
    copyWords(from = RDX, to = RSP)
    op(INDIRECT, INDIRECT_CALL, Location.Register(RSI))

    val several = Label()
    val done = Label()
    load(RDI, context(NativeAbi.ENTRY_STACK_POINTER))
    load(RCX, Location.Memory(RDI, 2 * WORD_BYTES))
    load(RDX, Location.Memory(RDI, 3 * WORD_BYTES))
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
    store(context(NativeAbi.STACK_LIMIT), RCX)
    pop(RCX)
    store(context(NativeAbi.ENTRY_STACK_POINTER), RCX)
    arithmeticImmediate(ADD_EXTENSION, Location.Register(RSP), 2 * WORD_BYTES, wide = true)
    CALLEE_SAVED.reversed().forEach(::pop)
    ret()

    place(wrongStack)
    movImmediate(RAX, NativeAbi.WRONG_STACK.toLong())
    ret()
}

/**
 * Emits where a trap in traceable code arrives instead, by a call so that the return address says where it was. The
 * helper reads the frames before [exit] discards them.
 */
internal fun lowerTracedExit(
    assembler: Assembler,
    exit: Label,
) = with(assembler) {
    // Kept in a register the helper preserves. The frames that used it are finished.
    load(R12, Location.Register(RAX))
    load(RDX, Location.Register(RSP))
    load(RDI, Location.Register(RBX))
    movImmediate(RSI, NativeAbi.TRACE.toLong())
    arithmeticImmediate(AND_EXTENSION, Location.Register(RSP), -STACK_ALIGNMENT, wide = true)
    op(INDIRECT, INDIRECT_CALL, context(NativeAbi.HELPER))
    load(RAX, Location.Register(R12))
    jump(exit)
}

/** Copies RCX words, leaving RCX zero. */
private fun Assembler.copyWords(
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

internal const val WORD_BYTES = 8
internal const val WORD_SHIFT = 3
internal const val STACK_ALIGNMENT = 16

internal const val ADD = 0x03
internal const val OR = 0x0B
internal const val AND = 0x23
internal const val SUB = 0x2B
internal const val XOR = 0x33
internal const val CMP = 0x3B
internal const val TEST = 0x85
internal const val CMOV = 0x40

internal const val ADD_EXTENSION = 0
internal const val OR_EXTENSION = 1
internal const val AND_EXTENSION = 4
internal const val SUB_EXTENSION = 5
internal const val XOR_EXTENSION = 6
internal const val CMP_EXTENSION = 7

internal const val SHIFT_IMMEDIATE = 0xC1
internal const val SHIFT_CL = 0xD3
internal const val ROL = 0
internal const val ROR = 1
internal const val SHL = 4
internal const val SHR = 5
internal const val SAR = 7

internal const val INDIRECT = 0xFF
internal const val INDIRECT_CALL = 2
internal const val INDIRECT_JUMP = 4
