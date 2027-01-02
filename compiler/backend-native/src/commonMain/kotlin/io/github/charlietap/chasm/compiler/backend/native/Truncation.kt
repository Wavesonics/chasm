package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.compiler.backend.analysis.form.Conversion

/**
 * A float to integer conversion, checked as a double, which holds every float exactly.
 *
 * In range means above [low], or at it if [lowIncluded], and below [high].
 */
internal class Truncation(
    val low: Double,
    val lowIncluded: Boolean,
    val high: Double,
    val minimum: Long,
    val maximum: Long,
    val saturates: Boolean,
)

internal const val SIGNED_LONG_LIMIT = 9223372036854775808.0
internal const val UNSIGNED_LONG_LIMIT = 18446744073709551616.0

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

internal val TRUNCATIONS: Map<Conversion, Truncation> = listOf(false, true).flatMap { saturates ->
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
