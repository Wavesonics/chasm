package io.github.charlietap.chasm.compiler.backend.native.arm64

import io.github.charlietap.chasm.compiler.backend.analysis.form.BinaryOperation
import io.github.charlietap.chasm.compiler.backend.analysis.form.Comparison
import io.github.charlietap.chasm.compiler.backend.analysis.form.ConditionForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Conversion
import io.github.charlietap.chasm.compiler.backend.analysis.form.NumericForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.Ordering
import io.github.charlietap.chasm.compiler.backend.analysis.form.UnaryOperation
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.TRUNCATIONS
import io.github.charlietap.chasm.compiler.backend.native.Truncation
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
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_DOUBLE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.LOAD_FLOAT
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
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.STORE_DOUBLE
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.SUBTRACT_FLOAT
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TO_SIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.TO_UNSIGNED
import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler.Companion.XOR
import io.github.charlietap.chasm.compiler.backend.native.isFloat
import io.github.charlietap.chasm.compiler.backend.native.isWide
import io.github.charlietap.chasm.type.NumberType

/** The float registers used as scratch. */
private const val V0 = 0
private const val V1 = 1

internal fun Arm64FunctionLowerer.lowerForm(form: NumericForm) {
    when (form) {
        is NumericForm.Constant -> {
            val target = target(form.destination)
            assembler.movImmediate(target, form.bits)
            store(form.destination, target)
        }
        is NumericForm.BitFieldExtract -> {
            val target = target(form.destination)
            val shift = form.shift and Int.SIZE_BITS - 1
            assembler.shiftImmediate(SHIFT_RIGHT, target, register(form.operand, X0, wide = false), shift, wide = false)
            assembler.logicalImmediate(AND, target, target, form.mask.toLong(), wide = false)
            store(form.destination, target)
        }
        is NumericForm.Unary -> if (form.type.isFloat) floatUnary(form) else integerUnary(form)
        is NumericForm.Binary -> if (form.type.isFloat) floatBinary(form) else integerBinary(form)
        is NumericForm.Compare -> {
            assembler.set(X0, compare(form.type, form.comparison, form.left, form.right))
            store(form.destination, X0)
        }
        is NumericForm.Convert -> lowerConversion(form)
        is NumericForm.Wide -> unsupported("I64${form.operation}")
    }
}

// Integers

private fun Arm64FunctionLowerer.integerUnary(form: NumericForm.Unary) {
    val wide = form.type.isWide
    val target = target(form.destination)
    val operand = register(form.operand, X0, wide)
    when (form.operation) {
        UnaryOperation.Clz -> assembler.operate(COUNT_LEADING_ZEROS, target, operand, wide)
        UnaryOperation.Ctz -> {
            assembler.operate(REVERSE_BITS, target, operand, wide)
            assembler.operate(COUNT_LEADING_ZEROS, target, target, wide)
        }
        UnaryOperation.Popcnt -> {
            assembler.moveToFloat(V0, operand, wide)
            assembler.countBits(V0)
            assembler.moveFromFloat(target, V0, wide = false)
        }
        UnaryOperation.Extend8S -> assembler.signExtend(target, operand, Byte.SIZE_BITS, wide)
        UnaryOperation.Extend16S -> assembler.signExtend(target, operand, Short.SIZE_BITS, wide)
        UnaryOperation.Extend32S -> assembler.signExtend(target, operand, Int.SIZE_BITS, wide)
        else -> error("${form.operation} is not an integer operation")
    }
    store(form.destination, target)
}

private fun Arm64FunctionLowerer.integerBinary(form: NumericForm.Binary) {
    when (form.operation) {
        BinaryOperation.Add -> add(form, negated = false)
        BinaryOperation.Sub -> add(form, negated = true)
        BinaryOperation.And -> logical(form, AND)
        BinaryOperation.Or -> logical(form, OR)
        BinaryOperation.Xor -> logical(form, XOR)
        BinaryOperation.Mul -> operate(form, MULTIPLY)
        BinaryOperation.Shl -> shift(form, SHIFT_LEFT)
        BinaryOperation.ShrS -> shift(form, SHIFT_RIGHT_SIGNED)
        BinaryOperation.ShrU -> shift(form, SHIFT_RIGHT)
        BinaryOperation.Rotr -> shift(form, ROTATE_RIGHT)
        BinaryOperation.Rotl -> rotateLeft(form)
        BinaryOperation.DivS -> divide(form, signed = true, remainder = false)
        BinaryOperation.DivU -> divide(form, signed = false, remainder = false)
        BinaryOperation.RemS -> divide(form, signed = true, remainder = true)
        BinaryOperation.RemU -> divide(form, signed = false, remainder = true)
        else -> error("${form.operation} is not an integer operation")
    }
}

private fun Arm64FunctionLowerer.operate(
    form: NumericForm.Binary,
    instruction: Int,
) {
    val wide = form.type.isWide
    val left = register(form.left, X0, wide)
    val right = register(form.right, X1, wide)
    val target = target(form.destination)
    assembler.operate(instruction, target, left, right, wide)
    store(form.destination, target)
}

/** The value of [operand] as a constant, sign extended if it is not wide. */
private fun constant(
    operand: Operand,
    wide: Boolean,
): Long? = (operand as? Operand.Immediate)?.bits?.let { bits -> if (wide) bits else bits.toInt().toLong() }

private fun Arm64FunctionLowerer.add(
    form: NumericForm.Binary,
    negated: Boolean,
) {
    val wide = form.type.isWide
    val swap = !negated && form.left is Operand.Immediate
    val value = constant(if (swap) form.left else form.right, wide) ?: return operate(form, if (negated) SUBTRACT else ADD)
    val target = target(form.destination)
    assembler.addImmediate(target, register(if (swap) form.right else form.left, X0, wide), if (negated) -value else value, wide)
    store(form.destination, target)
}

private fun Arm64FunctionLowerer.logical(
    form: NumericForm.Binary,
    instruction: Int,
) {
    val wide = form.type.isWide
    val swap = form.left is Operand.Immediate
    val value = constant(if (swap) form.left else form.right, wide) ?: return operate(form, instruction)
    val target = target(form.destination)
    assembler.logicalImmediate(instruction, target, register(if (swap) form.right else form.left, X0, wide), value, wide)
    store(form.destination, target)
}

// Every shift and rotation by a register takes its count modulo the width, as WebAssembly does.
private fun Arm64FunctionLowerer.shift(
    form: NumericForm.Binary,
    instruction: Int,
) {
    val wide = form.type.isWide
    val count = form.right as? Operand.Immediate ?: return operate(form, instruction)
    shiftBy(form, instruction, count.bits.toInt() and bits(wide) - 1)
}

private fun Arm64FunctionLowerer.shiftBy(
    form: NumericForm.Binary,
    instruction: Int,
    count: Int,
) {
    val wide = form.type.isWide
    val target = target(form.destination)
    assembler.shiftImmediate(instruction, target, register(form.left, X0, wide), count, wide)
    store(form.destination, target)
}

private fun Arm64FunctionLowerer.rotateLeft(form: NumericForm.Binary) {
    val wide = form.type.isWide
    val count = form.right
    if (count is Operand.Immediate) return shiftBy(form, ROTATE_RIGHT, -count.bits.toInt() and bits(wide) - 1)
    assembler.operate(SUBTRACT, X1, ZERO, register(count, X1, wide = false), wide = false)
    val left = register(form.left, X0, wide)
    val target = target(form.destination)
    assembler.operate(ROTATE_RIGHT, target, left, X1, wide)
    store(form.destination, target)
}

private fun bits(wide: Boolean) = if (wide) Long.SIZE_BITS else Int.SIZE_BITS

private fun Arm64FunctionLowerer.divide(
    form: NumericForm.Binary,
    signed: Boolean,
    remainder: Boolean,
) {
    val wide = form.type.isWide
    val constant = constant(form.right, wide)
    val divisor = register(form.right, X1, wide)
    val dividend = register(form.left, X0, wide)
    // Division never traps: by zero it gives zero, and the one quotient that does not fit wraps around.
    if (constant == null || constant == 0L) assembler.jumpIfZero(divisor, zero = true, wide, trap(NativeAbi.DIVIDE_BY_ZERO))
    if (signed && !remainder && (constant == null || constant == -1L)) {
        val safe = Label()
        assembler.compareImmediate(divisor, -1, wide)
        assembler.jumpIf(Condition.NOT_EQUAL, safe)
        // Only the most negative value overflows when one is taken from it.
        assembler.compareImmediate(dividend, 1, wide)
        assembler.jumpIf(Condition.OVERFLOW, trap(NativeAbi.INTEGER_OVERFLOW))
        assembler.place(safe)
    }
    val target = target(form.destination)
    val quotient = if (remainder) X2 else target
    assembler.operate(if (signed) DIVIDE_SIGNED else DIVIDE_UNSIGNED, quotient, dividend, divisor, wide)
    if (remainder) assembler.multiplySubtract(target, quotient, divisor, dividend, wide)
    store(form.destination, target)
}

// Comparisons

/** Sets the flags for [comparison] and returns the condition that then holds, whose opposite holds otherwise, NaNs included. */
private fun Arm64FunctionLowerer.compare(
    type: NumberType,
    comparison: Comparison,
    left: Operand,
    right: Operand,
): Int {
    val wide = type.isWide
    if (type.isFloat) {
        loadFloat(V0, left, type)
        loadFloat(V1, right, type)
        assembler.compareFloats(V0, V1, double = wide)
        return when (comparison.ordering) {
            Ordering.Equal -> Condition.EQUAL
            Ordering.NotEqual -> Condition.NOT_EQUAL
            Ordering.Less -> Condition.NEGATIVE
            Ordering.Greater -> Condition.GREATER
            Ordering.LessOrEqual -> Condition.BELOW_OR_EQUAL
            Ordering.GreaterOrEqual -> Condition.GREATER_OR_EQUAL
        }
    }
    val value = constant(right, wide)
    val first = register(left, X0, wide)
    if (value != null) assembler.compareImmediate(first, value, wide) else assembler.compare(first, register(right, X1, wide), wide)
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

internal fun Arm64FunctionLowerer.lowerBranch(
    form: ConditionForm.Compare,
    holds: Boolean,
    target: Label,
) {
    val ordering = form.comparison.ordering
    val equality = ordering == Ordering.Equal || ordering == Ordering.NotEqual
    val wide = form.type.isWide
    if (equality && !form.type.isFloat && constant(form.right, wide) == 0L) {
        return assembler.jumpIfZero(register(form.left, X0, wide), zero = (ordering == Ordering.Equal) == holds, wide, target)
    }
    val condition = compare(form.type, form.comparison, form.left, form.right)
    assembler.jumpIf(if (holds) condition else Condition.negate(condition), target)
}

// Floats

private fun Arm64FunctionLowerer.loadFloat(
    register: Int,
    operand: Operand,
    type: NumberType,
) {
    val location = readable(operand, X0, type.isWide)
    when (location) {
        is Location.Register -> assembler.moveToFloat(register, location.code, type.isWide)
        is Location.Memory -> assembler.load(if (type.isWide) LOAD_DOUBLE else LOAD_FLOAT, register, location)
    }
}

private fun Arm64FunctionLowerer.storeFloat(
    slot: Int,
    register: Int,
    type: NumberType,
) {
    when (val location = location(slot)) {
        is Location.Register -> assembler.moveFromFloat(location.code, register, type.isWide)
        // All 64 bits, so that a later copy of the whole slot is forwarded from this store.
        is Location.Memory -> assembler.load(STORE_DOUBLE, register, location)
    }
}

private fun signBit(type: NumberType): Long = if (type.isWide) Long.MIN_VALUE else Int.MIN_VALUE.toLong()

private fun Arm64FunctionLowerer.floatUnary(form: NumericForm.Unary) {
    val type = form.type
    val instruction = when (form.operation) {
        UnaryOperation.Abs, UnaryOperation.Neg -> {
            val target = target(form.destination)
            val operand = register(form.operand, X0, type.isWide)
            if (form.operation == UnaryOperation.Abs) {
                assembler.logicalImmediate(AND, target, operand, signBit(type).inv(), type.isWide)
            } else {
                assembler.logicalImmediate(XOR, target, operand, signBit(type), type.isWide)
            }
            return store(form.destination, target)
        }
        UnaryOperation.Sqrt -> SQUARE_ROOT
        UnaryOperation.Nearest -> ROUND_NEAREST
        UnaryOperation.Floor -> ROUND_DOWN
        UnaryOperation.Ceil -> ROUND_UP
        UnaryOperation.Trunc -> ROUND_TOWARDS_ZERO
        else -> error("${form.operation} is not a float operation")
    }
    loadFloat(V0, form.operand, type)
    assembler.float(instruction, V0, V0, double = type.isWide)
    storeFloat(form.destination, V0, type)
}

private fun Arm64FunctionLowerer.floatBinary(form: NumericForm.Binary) {
    val type = form.type
    val instruction = when (form.operation) {
        BinaryOperation.Copysign -> return copySign(form)
        BinaryOperation.Add -> ADD_FLOAT
        BinaryOperation.Sub -> SUBTRACT_FLOAT
        BinaryOperation.Mul -> MULTIPLY_FLOAT
        BinaryOperation.Div -> DIVIDE_FLOAT
        BinaryOperation.Min -> MINIMUM
        BinaryOperation.Max -> MAXIMUM
        else -> error("${form.operation} is not a float operation")
    }
    loadFloat(V0, form.left, type)
    loadFloat(V1, form.right, type)
    assembler.float(instruction, V0, V0, V1, double = type.isWide)
    storeFloat(form.destination, V0, type)
}

private fun Arm64FunctionLowerer.copySign(form: NumericForm.Binary) {
    val wide = form.type.isWide
    val sign = signBit(form.type)
    assembler.logicalImmediate(AND, X0, register(form.left, X0, wide), sign.inv(), wide)
    assembler.logicalImmediate(AND, X1, register(form.right, X1, wide), sign, wide)
    val target = target(form.destination)
    assembler.operate(OR, target, X0, X1, wide)
    store(form.destination, target)
}

// Conversions

private fun Arm64FunctionLowerer.lowerConversion(form: NumericForm.Convert) {
    val destination = form.destination
    val conversion = form.conversion
    val source = conversion.source
    val result = conversion.result
    when (conversion) {
        Conversion.I32WrapI64, Conversion.I64ExtendI32U -> {
            val target = target(destination)
            load(target, form.operand, wide = false)
            store(destination, target)
        }
        Conversion.I64ExtendI32S -> {
            val target = target(destination)
            assembler.signExtend(target, register(form.operand, X0, wide = false), Int.SIZE_BITS, wide = true)
            store(destination, target)
        }
        Conversion.F32DemoteF64, Conversion.F64PromoteF32 -> {
            loadFloat(V0, form.operand, source)
            assembler.float(if (source.isWide) DEMOTE else PROMOTE, V0, V0, double = source.isWide)
            storeFloat(destination, V0, result)
        }
        Conversion.F32ConvertI32S, Conversion.F64ConvertI32S, Conversion.F32ConvertI64S, Conversion.F64ConvertI64S,
        Conversion.F32ConvertI32U, Conversion.F64ConvertI32U, Conversion.F32ConvertI64U, Conversion.F64ConvertI64U,
        -> {
            val instruction = if (conversion in FROM_UNSIGNED_INTEGERS) FROM_UNSIGNED else FROM_SIGNED
            assembler.convert(instruction, V0, register(form.operand, X0, source.isWide), source.isWide, result.isWide)
            storeFloat(destination, V0, result)
        }
        else -> truncate(form, checkNotNull(TRUNCATIONS[conversion]) { "$conversion is not a truncation" })
    }
}

/** The instruction saturates, with zero for a NaN, so only a conversion that traps instead needs its range checked. */
private fun Arm64FunctionLowerer.truncate(
    form: NumericForm.Convert,
    truncation: Truncation,
) {
    val source = form.conversion.source
    loadFloat(V0, form.operand, source)
    if (!truncation.saturates) {
        val failed = trap(NativeAbi.CONVERSION_FAILED)
        if (!source.isWide) assembler.float(PROMOTE, V0, V0, double = false)
        loadFloat(V1, Operand.Immediate(truncation.low.toRawBits()), NumberType.F64)
        assembler.compareFloats(V0, V1, double = true)
        // The opposite of what must hold, which is also so of a NaN.
        assembler.jumpIf(Condition.negate(if (truncation.lowIncluded) Condition.GREATER_OR_EQUAL else Condition.GREATER), failed)
        loadFloat(V1, Operand.Immediate(truncation.high.toRawBits()), NumberType.F64)
        assembler.compareFloats(V0, V1, double = true)
        assembler.jumpIf(Condition.GREATER_OR_EQUAL, failed)
    }
    val target = target(form.destination)
    val instruction = if (truncation.minimum == 0L) TO_UNSIGNED else TO_SIGNED
    assembler.convert(instruction, target, V0, form.conversion.result.isWide, double = source.isWide || !truncation.saturates)
    store(form.destination, target)
}

private val FROM_UNSIGNED_INTEGERS =
    setOf(Conversion.F32ConvertI32U, Conversion.F64ConvertI32U, Conversion.F32ConvertI64U, Conversion.F64ConvertI64U)
