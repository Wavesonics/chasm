package io.github.charlietap.chasm.compiler.backend.native

/**
 * The contract between generated code and the runtime that hosts it.
 *
 * Code reaches everything outside itself through one block of 8 byte words, the module context, whose address stays in
 * a register. Nothing else about the process is baked in, so the bytes can be cached and mapped anywhere.
 */
object NativeAbi {

    /** Bumped whenever the generated code or this contract changes, so cached code is never run against another version. */
    const val VERSION = 5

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

    /** The table element or the reference that a call through the helper is to. */
    const val CALL_TARGET = 10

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

    /**
     * The innermost handler in the frames since the entry, or zero. It is two words in its function's frame: the handler
     * outside it, and the address to go on at. The code there finds its frame from this.
     */
    const val HANDLER = 17

    /**
     * The code of the module's own functions, how many there are, and a reference to the first of them. The rest have the
     * references that follow. Generated code sends a call to any other reference through the helper.
     */
    const val FUNCTIONS = 18
    const val FUNCTION_COUNT = 19
    const val FIRST_FUNCTION = 20

    /**
     * Where the heap has its objects, if the module uses any, as its `HeapSharing` describes: the address of address zero,
     * the arrays with words of their own, and the types of pages and how many of those there are.
     */
    const val HEAP = 21
    const val DEDICATED_ARRAYS = 22
    const val PAGE_TYPES = 23
    const val PAGE_COUNT = 24

    /**
     * What is known of type tests, and how many types that covers. There is an address for each of [NativeCode.requests],
     * of a byte for each type of object: [TEST_HOLDS], [TEST_FAILS], or zero until the helper has been asked.
     */
    const val TYPE_TESTS = 25
    const val TYPE_COUNT = 26
    const val TEST_HOLDS = 1
    const val TEST_FAILS = 2

    /** Mirrors of the module's globals, the first at this index. */
    const val GLOBALS = 27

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

    /** The helper kept a Wasm exception, for a handler if there is one, and otherwise as for [PENDING_EXCEPTION]. */
    const val THROWN = 11

    const val NULL_REFERENCE = 12

    /** There was null, or a reference to something else, where a struct or an array had to be. */
    const val STRUCT_EXPECTED = 13
    const val ARRAY_EXPECTED = 14

    /** How many of these codes there are. */
    internal const val OUTCOMES = 15

    /**
     * What the helper is asked for. Zero and above call the function of that index, and this and below are for the first of
     * [NativeCode.requests], the second, and so on.
     */
    const val FIRST_REQUEST = -1

    /**
     * Traceable code asks for this before it unwinds, with the address of the innermost return address in place of
     * values. It cannot fail.
     */
    const val TRACE = Int.MIN_VALUE
}
