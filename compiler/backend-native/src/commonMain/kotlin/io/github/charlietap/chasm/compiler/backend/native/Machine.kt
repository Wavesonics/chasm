package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.compiler.backend.native.arm64.Arm64Machine
import io.github.charlietap.chasm.compiler.backend.native.x64.X64Convention
import io.github.charlietap.chasm.compiler.backend.native.x64.X64Machine

/** What code can be generated for: a processor, and the calling convention of the C code around it. */
enum class NativeTarget {
    /** x86_64 on Linux. */
    X64_SYSTEM_V,

    /** x86_64 on Windows. */
    X64_WINDOWS,

    /** 64-bit Arm on Linux and macOS. */
    ARM64,
}

/** Everything that differs between targets. */
internal interface Machine {
    val registers: Registers

    /** The most code that calls can reach across. */
    val maximumCodeBytes: Int

    /** The longest function whose conditional branches need not be [FunctionTask.far]. */
    val nearFunctionBytes: Int

    fun assembler(): Assembler

    /**
     * Emits `enter(context, code, values, parameterCount, resultCount)`, and places [exit], where a trap arrives with its
     * code in [Registers.result] from however many frames deep.
     */
    fun lowerEntry(
        assembler: Assembler,
        exit: Label,
    )

    /**
     * Emits where every failure of the helper arrives, with what it returned in [Registers.result]. A Wasm exception goes on
     * at the innermost handler, and anything else, or an exception that has none, at [exit].
     */
    fun lowerRaise(
        assembler: Assembler,
        exit: Label,
    )

    /**
     * Emits where a trap in traceable code arrives instead, by a call so that the return address says where it was. The
     * helper reads the frames before [exit] discards them. A Wasm exception goes to [raised] at once.
     */
    fun lowerTracedExit(
        assembler: Assembler,
        exit: Label,
        raised: Label,
    )

    fun functionLowerer(
        assembler: Assembler,
        task: FunctionTask,
    ): FunctionLowerer
}

/** The roles registers have in every function. Those that hold slots and those named here are all different. */
internal class Registers(
    /** A single result, a trap's code, and scratch. */
    val result: Int,
    val scratch: Int,
    val stackPointer: Int,
    /** The address of the module context that [NativeAbi] describes. */
    val context: Int,
    /** Can hold slots, in functions that save them first. */
    val calleeSavedSlots: List<Int>,
    /** Can hold slots without being saved, in a leaf: a function that calls nothing. */
    val leafSlots: List<Int>,
)

internal fun machine(target: NativeTarget): Machine = when (target) {
    NativeTarget.X64_SYSTEM_V -> X64Machine(X64Convention.SystemV)
    NativeTarget.X64_WINDOWS -> X64Machine(X64Convention.Windows)
    NativeTarget.ARM64 -> Arm64Machine
}
