package io.github.charlietap.chasm.compiler.backend.native.x64

import io.github.charlietap.chasm.compiler.backend.native.Location

/** The instructions generated code uses that not every x86_64 processor has. */
internal object X64Features {

    /** Machine code for a function that takes nothing and returns what [missing] reads. */
    val probe: ByteArray = X64Assembler().run {
        push(RBX)
        movImmediate(RAX, FEATURE_LEAF)
        movImmediate(RCX, 0)
        byte(0x0F)
        byte(CPUID)
        load(RAX, Location.Register(RCX), wide = false)
        pop(RBX)
        ret()
        toByteArray()
    }

    /** The names of the features a processor for which the probe returned [features] lacks. */
    fun missing(features: Int): List<String> = REQUIRED.filter { (_, bit) -> features and (1 shl bit) == 0 }.map { (name, _) -> name }

    private const val CPUID = 0xA2
    private const val FEATURE_LEAF = 1L
    private val REQUIRED = listOf("SSE4.1" to 19, "POPCNT" to 23)
}
