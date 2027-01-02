package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.runtime.store.Interrupt
import io.github.charlietap.chasm.runtime.store.InterruptSignal

/** The int that a store's machine code reads to see whether it should stop: the low half of a word. */
internal class NativeInterruptSignal : InterruptSignal {
    private val word = NativeWords(1)

    val address: Long get() = word.address

    override fun set(raised: Boolean) {
        word[0] = if (raised) 1L else 0L
    }
}

/** This interrupt's signal, which every module in the store shares. */
internal fun Interrupt.nativeSignal(): NativeInterruptSignal =
    signal as NativeInterruptSignal? ?: NativeInterruptSignal().also { created ->
        signal = created
        created.set(requested)
    }
