package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.type.NumberType

internal val NumberType.isFloat: Boolean get() = this == NumberType.F32 || this == NumberType.F64

internal val NumberType.isWide: Boolean get() = this == NumberType.I64 || this == NumberType.F64
