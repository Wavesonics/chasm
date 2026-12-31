package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.analysis.form.BinaryOperation
import io.github.charlietap.chasm.compiler.backend.analysis.form.Comparison
import io.github.charlietap.chasm.compiler.backend.analysis.form.ConditionForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.NumericForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.Ordering
import io.github.charlietap.chasm.compiler.backend.analysis.form.UnaryOperation
import io.github.charlietap.chasm.compiler.backend.native.FunctionLowerer
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.type.NumberType

private val NumberType.isFloat: Boolean get() = this == NumberType.F32 || this == NumberType.F64

private val NumberType.isWide: Boolean get() = this == NumberType.I64 || this == NumberType.F64

internal fun X64FunctionLowerer.lowerForm(form: NumericForm) {
    when (form) {
        is NumericForm.Constant -> {
            val target = target(form.destination)
            assembler.movImmediate(target, form.bits)
            store(form.destination, target)
        }
        is NumericForm.BitFieldExtract -> {
            val target = target(form.destination)
            load(target, form.operand, wide = false)
            shiftImmediate(SHR, target, form.shift, wide = false)
            assembler.arithmeticImmediate(AND_EXTENSION, Location.Register(target), form.mask, wide = false)
            store(form.destination, target)
        }
        is NumericForm.Unary -> if (form.type.isFloat) floatUnary(form) else integerUnary(form)
        is NumericForm.Binary -> if (form.type.isFloat) floatBinary(form) else integerBinary(form)
        is NumericForm.Compare -> compare(form)
        is NumericForm.Convert -> lowerConversion(form)
        is NumericForm.Wide -> unsupported("I64${form.operation}")
    }
}

// Integers

private fun X64FunctionLowerer.integerUnary(form: NumericForm.Unary) {
    val wide = form.type.isWide
    val target = target(form.destination)
    val bits = if (wide) Long.SIZE_BITS else Int.SIZE_BITS
    when (form.operation) {
        // BSR and BSF leave their destination undefined for zero, so a flag they do define picks the answer instead.
        UnaryOperation.Clz -> {
            load(RAX, form.operand, wide)
            assembler.movImmediate(RCX, (2 * bits - 1).toLong())
            assembler.op(0xBD, RAX, Location.Register(RAX), wide, map = X64Assembler.MAP_0F)
            assembler.op(CMOV or Condition.EQUAL, RAX, Location.Register(RCX), wide, map = X64Assembler.MAP_0F)
            assembler.arithmeticImmediate(XOR_EXTENSION, Location.Register(RAX), bits - 1, wide)
            return store(form.destination, RAX)
        }
        UnaryOperation.Ctz -> {
            load(RAX, form.operand, wide)
            assembler.movImmediate(RCX, bits.toLong())
            assembler.op(0xBC, RAX, Location.Register(RAX), wide, map = X64Assembler.MAP_0F)
            assembler.op(CMOV or Condition.EQUAL, RAX, Location.Register(RCX), wide, map = X64Assembler.MAP_0F)
            return store(form.destination, RAX)
        }
        UnaryOperation.Popcnt ->
            assembler.op(0xB8, target, readable(form.operand, RAX, wide), wide, prefix = 0xF3, map = X64Assembler.MAP_0F)
        UnaryOperation.Extend8S ->
            assembler.op(0xBE, target, readable(form.operand, RAX, wide), wide, map = X64Assembler.MAP_0F, byteRegister = true)
        UnaryOperation.Extend16S -> assembler.op(0xBF, target, readable(form.operand, RAX, wide), wide, map = X64Assembler.MAP_0F)
        UnaryOperation.Extend32S -> assembler.op(MOVSXD, target, readable(form.operand, RAX, wide), wide = true)
        else -> error("${form.operation} is not an integer operation")
    }
    store(form.destination, target)
}

private fun X64FunctionLowerer.integerBinary(form: NumericForm.Binary) {
    val wide = form.type.isWide
    when (form.operation) {
        BinaryOperation.Add -> arithmetic(form, ADD, ADD_EXTENSION, commutative = true)
        BinaryOperation.Sub -> arithmetic(form, SUB, SUB_EXTENSION, commutative = false)
        BinaryOperation.And -> arithmetic(form, AND, AND_EXTENSION, commutative = true)
        BinaryOperation.Or -> arithmetic(form, OR, OR_EXTENSION, commutative = true)
        BinaryOperation.Xor -> arithmetic(form, XOR, XOR_EXTENSION, commutative = true)
        BinaryOperation.Mul -> {
            val target = target(form.destination, form.right)
            load(target, form.left, wide)
            assembler.op(0xAF, target, readable(form.right, RCX, wide), wide, map = X64Assembler.MAP_0F)
            store(form.destination, target)
        }
        BinaryOperation.Shl -> shift(form, SHL)
        BinaryOperation.ShrS -> shift(form, SAR)
        BinaryOperation.ShrU -> shift(form, SHR)
        BinaryOperation.Rotl -> shift(form, ROL)
        BinaryOperation.Rotr -> shift(form, ROR)
        BinaryOperation.DivS -> divide(form, signed = true, remainder = false)
        BinaryOperation.DivU -> divide(form, signed = false, remainder = false)
        BinaryOperation.RemS -> divide(form, signed = true, remainder = true)
        BinaryOperation.RemU -> divide(form, signed = false, remainder = true)
        else -> error("${form.operation} is not an integer operation")
    }
}

private fun X64FunctionLowerer.arithmetic(
    form: NumericForm.Binary,
    opcode: Int,
    extension: Int,
    commutative: Boolean,
) {
    val wide = form.type.isWide
    val swap = commutative && (form.left is Operand.Immediate || form.right == Operand.Slot(form.destination))
    val left = if (swap) form.right else form.left
    val right = if (swap) form.left else form.right
    val target = target(form.destination, right)
    load(target, left, wide)
    if (right is Operand.Immediate && right.bits in FunctionLowerer.INT_RANGE) {
        assembler.arithmeticImmediate(extension, Location.Register(target), right.bits.toInt(), wide)
    } else {
        assembler.op(opcode, target, readable(right, RCX, wide), wide)
    }
    store(form.destination, target)
}

private fun X64FunctionLowerer.shift(
    form: NumericForm.Binary,
    extension: Int,
) {
    val wide = form.type.isWide
    val target = target(form.destination, form.right)
    val count = form.right
    if (count is Operand.Immediate) {
        load(target, form.left, wide)
        shiftImmediate(extension, target, count.bits.toInt(), wide)
    } else {
        load(RCX, count, wide = false)
        load(target, form.left, wide)
        assembler.op(SHIFT_CL, extension, Location.Register(target), wide)
    }
    store(form.destination, target)
}

private fun X64FunctionLowerer.shiftImmediate(
    extension: Int,
    register: Int,
    count: Int,
    wide: Boolean,
) {
    val masked = count and if (wide) Long.SIZE_BITS - 1 else Int.SIZE_BITS - 1
    if (masked == 0) return
    assembler.op(SHIFT_IMMEDIATE, extension, Location.Register(register), wide)
    assembler.byte(masked)
}

private fun X64FunctionLowerer.divide(
    form: NumericForm.Binary,
    signed: Boolean,
    remainder: Boolean,
) {
    val wide = form.type.isWide
    val divisor = (form.right as? Operand.Immediate)?.bits?.let { bits -> if (wide) bits else bits.toInt().toLong() }
    val rcx = Location.Register(RCX)
    load(RCX, form.right, wide)
    load(RAX, form.left, wide)
    if (divisor == null || divisor == 0L) {
        assembler.op(TEST, RCX, rcx, wide)
        assembler.jumpIf(Condition.EQUAL, trap(NativeAbi.DIVIDE_BY_ZERO))
    }
    val done = Label()
    if (!signed) {
        assembler.op(XOR, RDX, Location.Register(RDX))
        assembler.op(DIVIDE, UNSIGNED_DIVIDE, rcx, wide)
    } else {
        // IDIV faults on the one quotient that does not fit, the most negative value divided by minus one.
        if (divisor == null || divisor == -1L) {
            val safe = Label()
            assembler.arithmeticImmediate(CMP_EXTENSION, rcx, -1, wide)
            assembler.jumpIf(Condition.NOT_EQUAL, safe)
            if (remainder) {
                assembler.movImmediate(RDX, 0)
                assembler.jump(done)
            } else {
                assembler.op(DIVIDE, NEGATE, Location.Register(RAX), wide)
                assembler.jumpIf(OVERFLOW, trap(NativeAbi.INTEGER_OVERFLOW))
                assembler.jump(done)
            }
            assembler.place(safe)
        }
        if (wide) assembler.byte(REX_WIDE)
        assembler.byte(SIGN_EXTEND_RAX)
        assembler.op(DIVIDE, SIGNED_DIVIDE, rcx, wide)
    }
    assembler.place(done)
    store(form.destination, if (remainder) RDX else RAX)
}

// Comparisons

/** Sets the flags for [comparison] and returns the condition that then holds. */
private fun X64FunctionLowerer.compareIntegers(
    type: NumberType,
    comparison: Comparison,
    left: Operand,
    right: Operand,
): Int {
    val wide = type.isWide
    if (right is Operand.Immediate && right.bits == 0L && comparison.ordering in EQUALITY) {
        compareWithZero(left, wide)
    } else {
        val location = readable(left, RAX, wide)
        when {
            right is Operand.Immediate && right.bits in FunctionLowerer.INT_RANGE ->
                assembler.arithmeticImmediate(CMP_EXTENSION, location, right.bits.toInt(), wide)
            location is Location.Register -> assembler.op(CMP, location.code, readable(right, RCX, wide), wide)
            else -> {
                assembler.load(RAX, location, wide)
                assembler.op(CMP, RAX, readable(right, RCX, wide), wide)
            }
        }
    }
    val unsigned = comparison.unsigned
    return when (comparison.ordering) {
        Ordering.Equal -> Condition.EQUAL
        Ordering.NotEqual -> Condition.NOT_EQUAL
        Ordering.Less -> if (unsigned) Condition.BELOW else Condition.LESS
        Ordering.Greater -> if (unsigned) Condition.ABOVE else Condition.GREATER
        Ordering.LessOrEqual -> if (unsigned) Condition.BELOW_OR_EQUAL else Condition.LESS_OR_EQUAL
        Ordering.GreaterOrEqual -> if (unsigned) Condition.ABOVE_OR_EQUAL else Condition.GREATER_OR_EQUAL
    }
}

/**
 * Sets the flags for an ordering, and returns the condition that then holds. A NaN sets every flag UCOMIS defines, so
 * operands are ordered to test "above", which it makes false. Equality also needs the parity flag.
 */
private fun X64FunctionLowerer.compareFloats(
    type: NumberType,
    comparison: Comparison,
    left: Operand,
    right: Operand,
): Int {
    val reversed = comparison.ordering == Ordering.Less || comparison.ordering == Ordering.LessOrEqual
    loadFloat(XMM0, if (reversed) right else left, type)
    loadFloat(XMM1, if (reversed) left else right, type)
    compareUnordered(XMM0, XMM1, type)
    return when (comparison.ordering) {
        Ordering.Equal -> Condition.EQUAL
        Ordering.NotEqual -> Condition.NOT_EQUAL
        Ordering.Less, Ordering.Greater -> Condition.ABOVE
        Ordering.LessOrEqual, Ordering.GreaterOrEqual -> Condition.ABOVE_OR_EQUAL
    }
}

internal fun X64FunctionLowerer.lowerBranch(
    form: ConditionForm.Compare,
    holds: Boolean,
    target: Label,
) {
    if (!form.type.isFloat) {
        val condition = compareIntegers(form.type, form.comparison, form.left, form.right)
        return assembler.jumpIf(if (holds) condition else Condition.negate(condition), target)
    }
    val condition = compareFloats(form.type, form.comparison, form.left, form.right)
    if (form.comparison.ordering !in EQUALITY) {
        return assembler.jumpIf(if (holds) condition else Condition.negate(condition), target)
    }
    val whenEqual = (form.comparison.ordering == Ordering.Equal) == holds
    if (whenEqual) {
        val unordered = Label()
        assembler.jumpIf(Condition.PARITY, unordered)
        assembler.jumpIf(Condition.EQUAL, target)
        assembler.place(unordered)
    } else {
        assembler.jumpIf(Condition.PARITY, target)
        assembler.jumpIf(Condition.NOT_EQUAL, target)
    }
}

private fun X64FunctionLowerer.compare(form: NumericForm.Compare) {
    val rax = Location.Register(RAX)
    if (form.type.isFloat) {
        val condition = compareFloats(form.type, form.comparison, form.left, form.right)
        set(condition, RAX)
        when (form.comparison.ordering) {
            Ordering.Equal -> {
                set(Condition.NOT_PARITY, RCX)
                assembler.op(AND, RAX, Location.Register(RCX))
            }
            Ordering.NotEqual -> {
                set(Condition.PARITY, RCX)
                assembler.op(OR, RAX, Location.Register(RCX))
            }
            else -> Unit
        }
    } else {
        set(compareIntegers(form.type, form.comparison, form.left, form.right), RAX)
    }
    assembler.op(0xB6, RAX, rax, map = X64Assembler.MAP_0F, byteRegister = true)
    store(form.destination, RAX)
}

private fun X64FunctionLowerer.set(
    condition: Int,
    register: Int,
) = assembler.op(0x90 or condition, 0, Location.Register(register), map = X64Assembler.MAP_0F, byteRegister = true)

// Floats

internal fun X64FunctionLowerer.loadFloat(
    register: Int,
    operand: Operand,
    type: NumberType,
) {
    val location = readable(operand, RAX, type.isWide)
    if (location is Location.Register) {
        assembler.op(0x6E, register, location, wide = type.isWide, prefix = 0x66, map = X64Assembler.MAP_0F)
    } else {
        assembler.op(0x10, register, location, prefix = scalar(type), map = X64Assembler.MAP_0F)
    }
}

internal fun X64FunctionLowerer.storeFloat(
    slot: Int,
    register: Int,
    type: NumberType,
) {
    val location = location(slot)
    if (location is Location.Register) {
        assembler.op(0x7E, register, location, wide = type.isWide, prefix = 0x66, map = X64Assembler.MAP_0F)
    } else {
        // All 64 bits, so that a later copy of the whole slot is forwarded from this store.
        assembler.op(0xD6, register, location, prefix = 0x66, map = X64Assembler.MAP_0F)
    }
}

/** The prefix that makes an SSE instruction work on one float or one double. */
internal fun scalar(type: NumberType): Int = if (type == NumberType.F32) 0xF3 else 0xF2

internal fun X64FunctionLowerer.compareUnordered(
    left: Int,
    right: Int,
    type: NumberType,
) = assembler.op(
    0x2E,
    left,
    Location.Register(right),
    prefix = if (type == NumberType.F32) X64Assembler.NO_PREFIX else 0x66,
    map = X64Assembler.MAP_0F,
)

private fun X64FunctionLowerer.floatUnary(form: NumericForm.Unary) {
    val type = form.type
    val wide = type.isWide
    val sign = if (wide) Long.SIZE_BITS - 1 else Int.SIZE_BITS - 1
    when (form.operation) {
        UnaryOperation.Abs, UnaryOperation.Neg -> {
            val target = target(form.destination)
            load(target, form.operand, wide)
            assembler.op(BIT_IMMEDIATE, if (form.operation == UnaryOperation.Abs) BIT_RESET else BIT_FLIP, Location.Register(target), wide, map = X64Assembler.MAP_0F)
            assembler.byte(sign)
            return store(form.destination, target)
        }
        UnaryOperation.Sqrt -> {
            loadFloat(XMM0, form.operand, type)
            assembler.op(0x51, XMM0, Location.Register(XMM0), prefix = scalar(type), map = X64Assembler.MAP_0F)
        }
        UnaryOperation.Nearest -> round(form, ROUND_NEAREST)
        UnaryOperation.Floor -> round(form, ROUND_DOWN)
        UnaryOperation.Ceil -> round(form, ROUND_UP)
        UnaryOperation.Trunc -> round(form, ROUND_TOWARDS_ZERO)
        else -> error("${form.operation} is not a float operation")
    }
    storeFloat(form.destination, XMM0, type)
}

private fun X64FunctionLowerer.round(
    form: NumericForm.Unary,
    mode: Int,
) {
    loadFloat(XMM0, form.operand, form.type)
    val opcode = if (form.type == NumberType.F32) 0x0A else 0x0B
    assembler.op(opcode, XMM0, Location.Register(XMM0), prefix = 0x66, map = X64Assembler.MAP_0F3A)
    assembler.byte(mode)
}

private fun X64FunctionLowerer.floatBinary(form: NumericForm.Binary) {
    val type = form.type
    if (form.operation == BinaryOperation.Copysign) return copySign(form)
    loadFloat(XMM0, form.left, type)
    loadFloat(XMM1, form.right, type)
    when (form.operation) {
        BinaryOperation.Add -> scalarOp(ADD_FLOAT, type)
        BinaryOperation.Mul -> scalarOp(0x59, type)
        BinaryOperation.Sub -> scalarOp(0x5C, type)
        BinaryOperation.Div -> scalarOp(0x5E, type)
        BinaryOperation.Min -> extreme(type, opcode = 0x5D, zeros = 0x56)
        BinaryOperation.Max -> extreme(type, opcode = 0x5F, zeros = 0x54)
        else -> error("${form.operation} is not a float operation")
    }
    storeFloat(form.destination, XMM0, type)
}

private fun X64FunctionLowerer.scalarOp(
    opcode: Int,
    type: NumberType,
) = assembler.op(opcode, XMM0, Location.Register(XMM1), prefix = scalar(type), map = X64Assembler.MAP_0F)

/**
 * MINSS and its relatives return their second operand for a NaN or for zeros of either sign. An addition propagates the
 * NaN, and [zeros], an OR or an AND of the bits, picks the zero with the right sign.
 */
private fun X64FunctionLowerer.extreme(
    type: NumberType,
    opcode: Int,
    zeros: Int,
) {
    val unordered = Label()
    val different = Label()
    val done = Label()
    compareUnordered(XMM0, XMM1, type)
    assembler.jumpIf(Condition.PARITY, unordered)
    assembler.jumpIf(Condition.NOT_EQUAL, different)
    assembler.op(zeros, XMM0, Location.Register(XMM1), map = X64Assembler.MAP_0F)
    assembler.jump(done)
    assembler.place(unordered)
    scalarOp(ADD_FLOAT, type)
    assembler.jump(done)
    assembler.place(different)
    scalarOp(opcode, type)
    assembler.place(done)
}

private fun X64FunctionLowerer.copySign(form: NumericForm.Binary) {
    val wide = form.type.isWide
    val sign = if (wide) Long.SIZE_BITS - 1 else Int.SIZE_BITS - 1
    val rax = Location.Register(RAX)
    val rcx = Location.Register(RCX)
    load(RAX, form.left, wide)
    load(RCX, form.right, wide)
    assembler.op(BIT_IMMEDIATE, BIT_RESET, rax, wide, map = X64Assembler.MAP_0F)
    assembler.byte(sign)
    shiftImmediate(SHR, RCX, sign, wide)
    shiftImmediate(SHL, RCX, sign, wide)
    assembler.op(OR, RAX, rcx, wide)
    store(form.destination, RAX)
}

private val EQUALITY = setOf(Ordering.Equal, Ordering.NotEqual)

private const val ADD_FLOAT = 0x58
private const val DIVIDE = 0xF7
private const val NEGATE = 3
private const val UNSIGNED_DIVIDE = 6
private const val SIGNED_DIVIDE = 7
private const val REX_WIDE = 0x48
private const val SIGN_EXTEND_RAX = 0x99
private const val OVERFLOW = 0x0

internal const val BIT_IMMEDIATE = 0xBA
private const val BIT_RESET = 6
internal const val BIT_FLIP = 7

// The rounding control, with the precision exception suppressed.
private const val ROUND_NEAREST = 8
private const val ROUND_DOWN = 9
private const val ROUND_UP = 10
private const val ROUND_TOWARDS_ZERO = 11
