package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.analysis.form.Conversion
import io.github.charlietap.chasm.compiler.backend.analysis.form.NumericForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.native.Label
import io.github.charlietap.chasm.compiler.backend.native.Location
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.type.NumberType

internal fun X64FunctionLowerer.lowerConversion(form: NumericForm.Convert) {
    val destination = form.destination
    when (val conversion = form.conversion) {
        Conversion.I32WrapI64, Conversion.I64ExtendI32U -> {
            val target = target(destination)
            load(target, form.operand, wide = false)
            store(destination, target)
        }
        Conversion.I64ExtendI32S -> {
            val target = target(destination)
            assembler.op(MOVSXD, target, readable(form.operand, RAX, wide = false), wide = true)
            store(destination, target)
        }
        Conversion.F32DemoteF64, Conversion.F64PromoteF32 -> {
            loadFloat(XMM0, form.operand, conversion.source)
            changePrecision(XMM0, conversion.source)
            storeFloat(destination, XMM0, conversion.result)
        }
        Conversion.F32ConvertI32S, Conversion.F64ConvertI32S -> {
            assembler.op(MOVSXD, RAX, readable(form.operand, RAX, wide = false), wide = true)
            convertSigned(conversion.result)
            storeFloat(destination, XMM0, conversion.result)
        }
        Conversion.F32ConvertI32U, Conversion.F64ConvertI32U -> {
            load(RAX, form.operand, wide = false)
            convertSigned(conversion.result)
            storeFloat(destination, XMM0, conversion.result)
        }
        Conversion.F32ConvertI64S, Conversion.F64ConvertI64S -> {
            load(RAX, form.operand, wide = true)
            convertSigned(conversion.result)
            storeFloat(destination, XMM0, conversion.result)
        }
        Conversion.F32ConvertI64U, Conversion.F64ConvertI64U -> {
            convertUnsignedLong(form.operand, conversion.result)
            storeFloat(destination, XMM0, conversion.result)
        }
        else -> truncate(form, checkNotNull(TRUNCATIONS[conversion]) { "$conversion is not a truncation" })
    }
}

private fun X64FunctionLowerer.changePrecision(
    register: Int,
    from: NumberType,
) = assembler.op(0x5A, register, Location.Register(register), prefix = scalar(from), map = X64Assembler.MAP_0F)

private fun X64FunctionLowerer.convertSigned(type: NumberType) {
    // The conversion writes only the low bits; clearing the rest first avoids waiting for whatever last wrote them.
    assembler.op(0x57, XMM0, Location.Register(XMM0), map = X64Assembler.MAP_0F)
    assembler.op(0x2A, XMM0, Location.Register(RAX), wide = true, prefix = scalar(type), map = X64Assembler.MAP_0F)
}

/** Halves a value too large to be a signed long, keeping the bit shifted out so that rounding is unaffected, then doubles it. */
private fun X64FunctionLowerer.convertUnsignedLong(
    operand: Operand,
    type: NumberType,
) {
    val large = Label()
    val done = Label()
    load(RAX, operand, wide = true)
    assembler.op(TEST, RAX, Location.Register(RAX), wide = true)
    assembler.jumpIf(Condition.LESS, large)
    convertSigned(type)
    assembler.jump(done)
    assembler.place(large)
    assembler.load(RCX, Location.Register(RAX))
    assembler.arithmeticImmediate(AND_EXTENSION, Location.Register(RCX), 1, wide = true)
    assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(RAX), wide = true)
    assembler.byte(1)
    assembler.op(OR, RAX, Location.Register(RCX), wide = true)
    convertSigned(type)
    assembler.op(0x58, XMM0, Location.Register(XMM0), prefix = scalar(type), map = X64Assembler.MAP_0F)
    assembler.place(done)
}

/**
 * A float to integer conversion, checked as a double, which holds every float exactly.
 *
 * In range means above [low], or at it if [lowIncluded], and below [high].
 */
private class Truncation(
    val low: Double,
    val lowIncluded: Boolean,
    val high: Double,
    val minimum: Long,
    val maximum: Long,
    val saturates: Boolean,
)

private fun X64FunctionLowerer.truncate(
    form: NumericForm.Convert,
    truncation: Truncation,
) {
    val done = Label()
    val unordered = Label()
    val tooLow = Label()
    val tooHigh = Label()
    val failed = if (truncation.saturates) null else trap(NativeAbi.CONVERSION_FAILED)

    loadFloat(XMM0, form.operand, form.conversion.source)
    if (form.conversion.source == NumberType.F32) changePrecision(XMM0, NumberType.F32)

    constant(XMM1, truncation.low)
    compareUnordered(XMM0, XMM1, NumberType.F64)
    assembler.jumpIf(Condition.PARITY, failed ?: unordered)
    assembler.jumpIf(if (truncation.lowIncluded) Condition.BELOW else Condition.BELOW_OR_EQUAL, failed ?: tooLow)
    constant(XMM1, truncation.high)
    compareUnordered(XMM0, XMM1, NumberType.F64)
    assembler.jumpIf(Condition.ABOVE_OR_EQUAL, failed ?: tooHigh)

    if (truncation.high == UNSIGNED_LONG_LIMIT) {
        val small = Label()
        constant(XMM1, SIGNED_LONG_LIMIT)
        compareUnordered(XMM0, XMM1, NumberType.F64)
        assembler.jumpIf(Condition.BELOW, small)
        assembler.op(0x5C, XMM0, Location.Register(XMM1), prefix = scalar(NumberType.F64), map = X64Assembler.MAP_0F)
        truncateSigned()
        assembler.op(BIT_IMMEDIATE, BIT_FLIP, Location.Register(RAX), wide = true, map = X64Assembler.MAP_0F)
        assembler.byte(Long.SIZE_BITS - 1)
        assembler.jump(done)
        assembler.place(small)
    }
    truncateSigned()

    if (truncation.saturates) {
        assembler.jump(done)
        assembler.place(unordered)
        assembler.movImmediate(RAX, 0)
        assembler.jump(done)
        assembler.place(tooLow)
        assembler.movImmediate(RAX, truncation.minimum)
        assembler.jump(done)
        assembler.place(tooHigh)
        assembler.movImmediate(RAX, truncation.maximum)
    }
    assembler.place(done)
    store(form.destination, RAX)
}

private fun X64FunctionLowerer.truncateSigned() =
    assembler.op(0x2C, RAX, Location.Register(XMM0), wide = true, prefix = scalar(NumberType.F64), map = X64Assembler.MAP_0F)

private fun X64FunctionLowerer.constant(
    register: Int,
    value: Double,
) = loadFloat(register, Operand.Immediate(value.toRawBits()), NumberType.F64)

private const val SIGNED_LONG_LIMIT = 9223372036854775808.0
private const val UNSIGNED_LONG_LIMIT = 18446744073709551616.0

private fun truncations(
    f32: Conversion,
    f64: Conversion,
    low: Double,
    lowIncluded: Boolean,
    high: Double,
    minimum: Long,
    maximum: Long,
    saturates: Boolean,
) = Truncation(low, lowIncluded, high, minimum, maximum, saturates).let { truncation -> listOf(f32 to truncation, f64 to truncation) }

private val TRUNCATIONS: Map<Conversion, Truncation> = listOf(false, true).flatMap { saturates ->
    truncations(
        if (saturates) Conversion.I32TruncSatF32S else Conversion.I32TruncF32S,
        if (saturates) Conversion.I32TruncSatF64S else Conversion.I32TruncF64S,
        low = -2147483649.0,
        lowIncluded = false,
        high = 2147483648.0,
        minimum = Int.MIN_VALUE.toLong(),
        maximum = Int.MAX_VALUE.toLong(),
        saturates,
    ) + truncations(
        if (saturates) Conversion.I32TruncSatF32U else Conversion.I32TruncF32U,
        if (saturates) Conversion.I32TruncSatF64U else Conversion.I32TruncF64U,
        low = -1.0,
        lowIncluded = false,
        high = 4294967296.0,
        minimum = 0,
        maximum = -1,
        saturates,
    ) + truncations(
        if (saturates) Conversion.I64TruncSatF32S else Conversion.I64TruncF32S,
        if (saturates) Conversion.I64TruncSatF64S else Conversion.I64TruncF64S,
        low = -SIGNED_LONG_LIMIT,
        lowIncluded = true,
        high = SIGNED_LONG_LIMIT,
        minimum = Long.MIN_VALUE,
        maximum = Long.MAX_VALUE,
        saturates,
    ) + truncations(
        if (saturates) Conversion.I64TruncSatF32U else Conversion.I64TruncF32U,
        if (saturates) Conversion.I64TruncSatF64U else Conversion.I64TruncF64U,
        low = -1.0,
        lowIncluded = false,
        high = UNSIGNED_LONG_LIMIT,
        minimum = 0,
        maximum = -1,
        saturates,
    )
}.toMap()
