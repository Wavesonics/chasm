package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Assembler
import io.github.charlietap.chasm.compiler.backend.native.x64.X64Features

/** What generated code needs of a processor besides what every one of its kind has. */
object CpuFeatures {

    /** Machine code for a function that takes nothing and returns what [missing] reads. */
    fun probe(target: NativeTarget): ByteArray = when (target) {
        NativeTarget.X64_SYSTEM_V, NativeTarget.X64_WINDOWS -> X64Features.probe
        NativeTarget.ARM64 -> Arm64Assembler().run {
            movImmediate(0, 0)
            ret()
            toByteArray()
        }
    }

    /** The names of the features a processor for which the probe returned [features] lacks. */
    fun missing(
        target: NativeTarget,
        features: Int,
    ): List<String> = if (target == NativeTarget.ARM64) emptyList() else X64Features.missing(features)
}
