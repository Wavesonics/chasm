package io.github.charlietap.chasm.compiler.backend.native

/** The distinct kinds of indirect call in a module. */
internal class IndirectCalls {
    private val operations = LinkedHashMap<Pair<Int, Int>, Int>()

    /** The helper operation that calls through [table] expecting [type]. */
    fun operation(
        table: Int,
        type: Int,
    ): Int = operations.getOrPut(table to type) { NativeAbi.CALL_INDIRECT - operations.size }

    fun toIntArray(): IntArray = operations.keys.flatMap { (table, type) -> listOf(table, type) }.toIntArray()
}
