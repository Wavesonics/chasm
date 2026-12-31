package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.x64.NativeAbi
import io.github.charlietap.chasm.runtime.ext.isNullableReference
import io.github.charlietap.chasm.runtime.ext.toFunctionAddress
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.store.Store
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlin.native.ref.createCleaner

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
    private val storage = Storage()

    @Suppress("unused")
    private val cleaner = createCleaner(storage) { storage -> storage.resize(0) }

    val address: Long get() = storage.elements?.toLong() ?: 0L
    val size: Long get() = mirrored?.size?.toLong() ?: 0L

    // Hosts and other modules write to tables without a trace, so the only way to notice is to compare.
    fun update() {
        val current = table.elements
        if (mirrored?.contentEquals(current) == true) return
        if (mirrored?.size != current.size) storage.resize(current.size)
        current.forEachIndexed { element, reference ->
            val index = if (reference.isNullableReference()) null else own[reference.toFunctionAddress().address]
            val elements = checkNotNull(storage.elements)
            val at = element * NativeAbi.TABLE_ELEMENT_WORDS
            elements[at] = if (index == null) 0L else checkNotNull(base + code.functions[index]).toLong()
            elements[at + 1] = if (index == null) NativeAbi.NO_TYPE else code.functionTypes[index].toLong()
        }
        mirrored = current.copyOf()
    }

    private class Storage {
        var elements: CPointer<LongVar>? = null

        fun resize(size: Int) {
            elements?.let { nativeHeap.free(it) }
            elements = if (size == 0) null else nativeHeap.allocArray(size * NativeAbi.TABLE_ELEMENT_WORDS)
        }
    }
}
