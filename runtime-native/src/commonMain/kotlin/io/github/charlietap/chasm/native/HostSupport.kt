package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.CpuFeatures
import io.github.charlietap.chasm.compiler.backend.native.NativeTarget

/** Why [compile] should produce nothing for this process, or null if it should. */
internal fun obstacle(): String? = when {
    hostTarget == null -> "machine code for $hostName"
    setting(SWITCH)?.lowercase() in OFF -> "machine code is switched off by $SWITCH"
    else -> machineProblem
}

/** What a run of a few instructions finds wrong, which includes that they were not allowed to run. */
private val machineProblem: String? by lazy {
    try {
        val target = checkNotNull(hostTarget)
        val probe = ExecutableMemory(CpuFeatures.probe(target))
        val missing = CpuFeatures.missing(target, enter(probe.address, 0, 0, 0, 0, 0))
        if (missing.isEmpty()) null else "a processor without ${missing.joinToString()}"
    } catch (failure: IllegalStateException) {
        failure.message
    }
}

/** Lets this host run code for [target], which follows another calling convention than its own. Only tests use one. */
internal interface ConventionBridge {
    val target: NativeTarget

    /** A function that this host can call in place of the entry stub at [address]. */
    fun entry(address: Long): Long

    /** A function that the code can call in place of this host's at [address]. */
    fun function(address: Long): Long
}

internal var conventionBridge: ConventionBridge? = null

private const val SWITCH = "chasm.native"
private val OFF = setOf("off", "false", "0")
