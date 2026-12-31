package io.github.charlietap.chasm.integration

const val INTERPRETER = "interpreter"
const val AOT = "aot"
const val JIT = "jit"
const val NATIVE = "native"

val EXCLUSIONS: Map<String, Set<String>> = mapOf(
    JIT to setOf(
        "store_limits_deep_stack",
        "trap_diagnostics_deep_trace",
    ),
    // Machine code keeps no record of the functions running when it traps.
    NATIVE to setOf(
        "trap_diagnostics_deep_trace",
        "trap_diagnostics_start",
    ),
)
