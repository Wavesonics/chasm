package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.ast.module.Module
import io.github.charlietap.chasm.cir.CirModule
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.InstructionForms

/** Lowers [code] to machine code for [target], or reports everything in it that this backend does not support. */
fun ModuleLowerer(
    module: Module,
    code: CirModule,
    target: NativeTarget,
    options: LoweringOptions = LoweringOptions(),
): NativeLowering {
    val declarations = ModuleIndexSpaces(module)
    val machine = machine(target)
    val assembler = machine.assembler()
    val unsupported = HashMap<String, Int>()
    var unsupportedFunctions = 0

    if (declarations.memoryCount > 1) unsupported["multiple memories"] = 1

    val indirectCalls = IndirectCalls()
    val exit = Label()
    machine.lowerEntry(assembler, exit)
    val tracedExit = Label()
    val traceSites = if (options.traceable) TraceSites.Builder() else null
    if (options.traceable) {
        assembler.place(tracedExit)
        machine.lowerTracedExit(assembler, exit)
    }
    val exits = Exits(exit, tracedExit)

    val labels = List(code.functions.size) { Label() }
    // Code emitted only to be weighed must not leave its references on the labels the real code is linked by.
    val sizingLabels = List(code.functions.size) { Label() }
    val offsets = IntArray(code.functions.size)
    code.functions.forEachIndexed { index, function ->
        val forms = InstructionForms(function, declarations)
        // Far, so that it can be of any length, and is no shorter than the real code.
        val sizing = machine.functionLowerer(
            machine.assembler(),
            FunctionTask(forms, sizingLabels, exits, indirectCalls, options, SlotAllocation.None, far = true),
        )
        sizing.lower()
        if (sizing.unsupported.isNotEmpty()) {
            unsupportedFunctions++
            sizing.unsupported.forEach { (reason, count) -> unsupported[reason] = (unsupported[reason] ?: 0) + count }
        }
        if (assembler.size > machine.maximumCodeBytes - sizing.assembler.size) unsupported["too much code"] = 1
        if (unsupported.isEmpty()) {
            assembler.align(FUNCTION_ALIGNMENT)
            offsets[index] = assembler.size
            assembler.place(labels[index])
            val allocation = if (options.allocateRegisters) sizing.allocation() else SlotAllocation.None
            val far = sizing.assembler.size > machine.nearFunctionBytes
            machine.functionLowerer(
                assembler,
                FunctionTask(forms, labels, exits, indirectCalls, options, allocation, traceSites, far),
            ).lower()
        }
    }

    return if (unsupported.isEmpty()) {
        check(labels.all { label -> label.position != Label.UNPLACED }) { "function was never placed" }
        val types = IntArray(offsets.size) { index -> code.functions[index].type.index }
        NativeLowering.Lowered(NativeCode(assembler.toByteArray(), entry = 0, offsets, types, indirectCalls.toIntArray(), traceSites?.build()))
    } else {
        NativeLowering.Unsupported(unsupported, unsupportedFunctions)
    }
}

class LoweringOptions(
    /** Keeps the most used slots of each function in registers. Without it every value lives on the stack. */
    val allocateRegisters: Boolean = true,
    /** Takes a unit of [NativeAbi.FUEL] at every function entry and loop iteration. */
    val meterFuel: Boolean = false,
    /** Reads [NativeAbi.INTERRUPT] at every function entry and loop iteration, before taking fuel. */
    val interruptible: Boolean = false,
    /** Lets the host read which functions were running when the code traps, at the cost of more code. */
    val traceable: Boolean = false,
)

/** Where traps go: [plain] or, by a call, [traced], both with the outcome in [Registers.result]. */
internal class Exits(
    val plain: Label,
    val traced: Label,
)

private const val FUNCTION_ALIGNMENT = 16
