package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.native.Location

/**
 * How C code calls and is called. Generated functions call each other by a convention of their own, so this matters only
 * at the entry stub, the helper, `memmove` and `memset`.
 */
internal enum class X64Convention(
    /** The registers of the first integer arguments. */
    val arguments: List<Int>,
    /** The stack beneath its return address that a function called may write to. */
    val shadowBytes: Int,
    /** What a function must give back as it found it, besides RSP. */
    val calleeSaved: List<Int>,
    /** The stack grows a page at a time, each when the one above it is in use, so none may be skipped. */
    val touchesEachPage: Boolean,
) {
    SystemV(listOf(RDI, RSI, RDX, RCX, R8), shadowBytes = 0, listOf(RBP, RBX, R12, R13, R14, R15), touchesEachPage = false),

    // XMM6 to XMM15 are also preserved, by not being used.
    Windows(listOf(RCX, RDX, R8, R9), shadowBytes = 32, listOf(RBP, RBX, RSI, RDI, R12, R13, R14, R15), touchesEachPage = true),
}

/** Calls the C function whose address is at [function], with RSP already aligned. */
internal fun X64Assembler.callOut(
    convention: X64Convention,
    function: Location,
) {
    val shadow = convention.shadowBytes
    if (shadow > 0) arithmeticImmediate(SUB_EXTENSION, Location.Register(RSP), shadow, wide = true)
    op(INDIRECT, INDIRECT_CALL, function)
    if (shadow > 0) arithmeticImmediate(ADD_EXTENSION, Location.Register(RSP), shadow, wide = true)
}
