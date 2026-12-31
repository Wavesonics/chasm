package io.github.charlietap.chasm.compiler.backend.native.x64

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

internal const val LEA = 0x8D
internal const val MOVSXD = 0x63
