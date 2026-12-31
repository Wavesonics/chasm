package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.x64.CpuFeatures

/** Why [compile] should produce nothing for this process, or null if it should. */
internal fun obstacle(): String? = unsupportedHost ?: when {
    setting(SWITCH)?.lowercase() in OFF -> "machine code is switched off by $SWITCH"
    else -> machineProblem
}

/** What a run of a few instructions finds wrong, which includes that they were not allowed to run. */
private val machineProblem: String? by lazy {
    try {
        val probe = ExecutableMemory(CpuFeatures.probe)
        val missing = CpuFeatures.missing(enter(probe.address, 0, 0, 0, 0, 0))
        if (missing.isEmpty()) null else "a processor without ${missing.joinToString()}"
    } catch (failure: IllegalStateException) {
        failure.message
    }
}

private const val SWITCH = "chasm.native"
private val OFF = setOf("off", "false", "0")
