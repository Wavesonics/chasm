package io.github.charlietap.chasm.compiler.backend.native

/**
 * A module's machine code.
 *
 * [entry] is the offset of `int enter(context, code, values, parameterCount, resultCount)`, which follows the target's
 * C convention. It passes [values] to the function at `code`, writes the results back over them, and returns a trap code.
 */
class NativeCode(
    val bytes: ByteArray,
    val entry: Int,
    /** Offsets of the module's own functions, in order. */
    val functions: IntArray,
    /** The type indices of the same functions. */
    val functionTypes: IntArray,
    /** The table index and then the type index of each kind of indirect call that the helper can be asked to make. */
    val indirectCalls: IntArray,
    /** Null unless the code is traceable. */
    val traceSites: TraceSites?,
)

sealed interface NativeLowering {

    class Lowered(
        val code: NativeCode,
    ) : NativeLowering

    /** What the backend cannot lower, and how many times each occurs. */
    class Unsupported(
        val reasons: Map<String, Int>,
        val functions: Int,
    ) : NativeLowering
}
