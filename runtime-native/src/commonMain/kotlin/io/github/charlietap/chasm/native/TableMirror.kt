package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.runtime.ext.isNullableReference
import io.github.charlietap.chasm.runtime.ext.toFunctionAddress
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.store.Store

/** What generated code sees of an instance's first table: see [NativeAbi.TABLE]. */
internal class TableMirror(
    compilation: NativeCompilation.Compiled,
    store: Store,
    instance: ModuleInstance,
) {
    private val code = compilation.code
    private val base = compilation.memory.address
    private val table = store.tables[instance.tableAddresses[0].address]
    private val own = HashMap<Int, Int>().apply {
        val imported = instance.functionAddresses.size - code.functions.size
        for (index in code.functions.indices) put(instance.functionAddresses[imported + index].address, index)
    }
    private var mirrored: LongArray? = null
    private var elements: NativeWords? = null

    val address: Long get() = elements?.address ?: 0L
    val size: Long get() = mirrored?.size?.toLong() ?: 0L

    // Hosts and other modules write to tables without a trace, so the only way to notice is to compare.
    fun update() {
        val current = table.elements
        if (mirrored?.contentEquals(current) == true) return
        if (mirrored?.size != current.size) elements = if (current.isEmpty()) null else NativeWords(current.size * NativeAbi.TABLE_ELEMENT_WORDS)
        current.forEachIndexed { element, reference ->
            val index = if (reference.isNullableReference()) null else own[reference.toFunctionAddress().address]
            val elements = checkNotNull(elements)
            val at = element * NativeAbi.TABLE_ELEMENT_WORDS
            elements[at] = if (index == null) 0L else base + code.functions[index]
            elements[at + 1] = if (index == null) NativeAbi.NO_TYPE else code.functionTypes[index].toLong()
        }
        mirrored = current.copyOf()
    }
}
