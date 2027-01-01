package io.github.charlietap.chasm.compiler.backend.native

/**
 * Something generated code asks the helper for. What is fixed when it is compiled is here; the rest are words the code
 * passes, listed after each operation, where the helper puts a result over the first.
 */
data class HelperRequest(
    val operation: HelperOperation,
    val first: Int = 0,
    val second: Int = 0,
)

/** In each comment, first the meaning of the request's own numbers, and then the words. */
enum class HelperOperation {
    /** Table, type: the arguments, with the element in [NativeAbi.CALL_TARGET]. */
    CALL_INDIRECT,

    /** The arguments, with the function's reference in [NativeAbi.CALL_TARGET]. */
    CALL_REFERENCE,

    /** Pages. */
    MEMORY_GROW,

    /** Data segment: source offset, destination offset, count. */
    MEMORY_INIT,

    /** Data segment. */
    DATA_DROP,

    /** Table: element. */
    TABLE_GET,

    /** Table: element, value. */
    TABLE_SET,

    /** Table. */
    TABLE_SIZE,

    /** Table: count, value. */
    TABLE_GROW,

    /** Table: offset, value, count. */
    TABLE_FILL,

    /** Source table, destination table: source offset, destination offset, count. */
    TABLE_COPY,

    /** Table, element segment: source offset, destination offset, count. */
    TABLE_INIT,

    /** Element segment. */
    ELEMENT_DROP,

    /** Type, field count: the fields. */
    STRUCT_NEW,

    /** Type: length, value. */
    ARRAY_NEW,

    /** Type, length: the elements. */
    ARRAY_NEW_FIXED,

    /** Type, data segment: source offset, length, element width. */
    ARRAY_NEW_DATA,

    /** Type, element segment: source offset, length. */
    ARRAY_NEW_ELEMENT,

    /** Array, index. */
    ARRAY_GET,

    /** Array, index, value. */
    ARRAY_SET,

    /** Array, offset, value, count. */
    ARRAY_FILL,

    /** Source, source offset, destination, destination offset, count. */
    ARRAY_COPY,

    /** Data segment: array, offset, source offset, count, element width. */
    ARRAY_INIT_DATA,

    /** Element segment: array, offset, source offset, count. */
    ARRAY_INIT_ELEMENT,

    /** Value. */
    I31_NEW,

    /** Reference. */
    I31_GET_SIGNED,

    /** Reference. */
    I31_GET_UNSIGNED,

    /** Reference. */
    ANY_CONVERT_EXTERN,

    /** Reference. */
    EXTERN_CONVERT_ANY,

    /** Function. */
    FUNCTION_REFERENCE,

    /** Heap type, one if null passes: reference. The result is one or zero. */
    REFERENCE_TEST,

    /** Heap type, one if null passes: reference, which is left as it is. */
    REFERENCE_CAST,

    /** Tag, field count: the fields. Never succeeds. */
    THROW,

    /** Exception. Never succeeds. */
    THROW_REFERENCE,

    /**
     * Tag or [ANY_TAG], field count. The result is one if the exception being thrown matches, and it is then no longer
     * being thrown. After that come its reference and its fields.
     */
    CATCH,
    ;

    companion object {
        const val ANY_TAG = -1
    }
}

/** The distinct requests a module makes. */
internal class HelperRequests {
    private val operations = LinkedHashMap<HelperRequest, Int>()

    val count: Int get() = operations.size

    /** What to pass the helper for [request]. */
    fun operation(request: HelperRequest): Int = NativeAbi.FIRST_REQUEST - index(request)

    fun index(request: HelperRequest): Int = operations.getOrPut(request) { operations.size }

    fun toList(): List<HelperRequest> = operations.keys.toList()
}
