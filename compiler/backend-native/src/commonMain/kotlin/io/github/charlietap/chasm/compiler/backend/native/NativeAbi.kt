package io.github.charlietap.chasm.compiler.backend.native

/**
 * The contract between generated code and the runtime that hosts it.
 *
 * Code reaches everything outside itself through one block of 8 byte words, the module context, whose address stays in
 * a register. Nothing else about the process is baked in, so the bytes can be cached and mapped anywhere.
 */
object NativeAbi {

    /** Bumped whenever the generated code or this contract changes, so cached code is never run against another version. */
    const val VERSION = 3

    /** The first byte of memory 0, which must not move while the module is instantiated. */
    const val MEMORY_BASE = 0

    const val MEMORY_BYTES = 1

    /** The runtime's `int helper(context, operation, values)`, which returns [OK] or a trap code. */
    const val HELPER = 2

    /** How many bytes of stack the next entry may use. */
    const val STACK_BUDGET = 3

    const val STACK_LIMIT = 4

    /** Where a trap unwinds to. */
    const val ENTRY_STACK_POINTER = 5

    /** The addresses of the C library's `memmove` and `memset`. */
    const val MEMMOVE = 6
    const val MEMSET = 7

    /**
     * A mirror of table 0, if the module makes indirect calls: its address, and how many elements it has. Each element is
     * a code address and then the function's type index, or [NO_TYPE] to send the call through the helper. Generated code
     * never writes to a table, so the mirror need only be brought up to date when it is entered or a helper returns.
     */
    const val TABLE = 8
    const val TABLE_SIZE = 9
    const val TABLE_ELEMENT_WORDS = 2
    const val NO_TYPE = -1L

    /** The table element an indirect call through the helper is for. */
    const val INDIRECT_ELEMENT = 10

    /** How many more checkpoints metered code may pass. Below zero once it has run out. */
    const val FUEL = 11

    /** The address of an int that is not zero once a call should stop, for code that checks for interrupts. */
    const val INTERRUPT = 12

    /**
     * The lowest address the next entry's stack may reach whatever its budget, and the end of that stack. An entry from
     * outside these does nothing but return [WRONG_STACK].
     */
    const val STACK_FLOOR = 13
    const val STACK_END = 14

    /** Where the range that traceable code just failed to access ends, and its length. */
    const val FAILED_END = 15
    const val FAILED_BYTES = 16

    /** Mirrors of the module's globals, the first at this index. */
    const val GLOBALS = 17

    const val OK = 0
    const val UNREACHABLE = 1
    const val MEMORY_OUT_OF_BOUNDS = 2
    const val DIVIDE_BY_ZERO = 3
    const val INTEGER_OVERFLOW = 4
    const val CONVERSION_FAILED = 5
    const val CALL_STACK_EXHAUSTED = 6

    const val FUEL_EXHAUSTED = 7

    /** The helper kept an exception to rethrow once the generated frames are gone. */
    const val PENDING_EXCEPTION = 8

    const val INTERRUPTED = 9

    /** The caller was not on the stack it described, or was already past its floor. */
    const val WRONG_STACK = 10

    /** How many of these codes there are. */
    internal const val OUTCOMES = 11

    /** Helper operations. Zero and above call the function of that index. */
    const val MEMORY_GROW = -1

    /** This and below make the indirect call at [NativeCode.indirectCalls]' first entry, second entry, and so on. */
    const val CALL_INDIRECT = -2

    /**
     * Traceable code asks for this before it unwinds, with the address of the innermost return address in place of
     * values. It cannot fail.
     */
    const val TRACE = Int.MIN_VALUE
}
