package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.runtime.store.Interrupt
import io.github.charlietap.chasm.runtime.store.InterruptSignal
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import kotlin.native.ref.createCleaner

/** The int that a store's machine code reads to see whether it should stop. */
internal class NativeInterruptSignal : InterruptSignal {
    private val word = nativeHeap.alloc<IntVar>().apply { value = 0 }

    val address: Long get() = word.ptr.toLong()

    @Suppress("unused")
    private val cleaner = createCleaner(word) { allocated -> nativeHeap.free(allocated) }

    override fun set(raised: Boolean) {
        word.value = if (raised) 1 else 0
    }
}

/** This interrupt's signal, which every module in the store shares. */
internal fun Interrupt.nativeSignal(): NativeInterruptSignal =
    signal as NativeInterruptSignal? ?: NativeInterruptSignal().also { created ->
        signal = created
        created.set(requested)
    }
