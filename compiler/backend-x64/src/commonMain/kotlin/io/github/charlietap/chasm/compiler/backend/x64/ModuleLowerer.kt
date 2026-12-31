package io.github.charlietap.chasm.compiler.backend.x64

import io.github.charlietap.chasm.ast.module.Module
import io.github.charlietap.chasm.cir.CirModule
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.InstructionForms

/** Lowers [code] to x86_64 for the System V convention, or reports everything in it that this backend does not support. */
fun ModuleLowerer(
    module: Module,
    code: CirModule,
    options: LoweringOptions = LoweringOptions(),
): NativeLowering {
    val declarations = ModuleIndexSpaces(module)
    val assembler = Assembler()
    val unsupported = HashMap<String, Int>()
    var unsupportedFunctions = 0

    if (declarations.memoryCount > 1) unsupported["multiple memories"] = 1

    val indirectCalls = IndirectCalls()
    val exit = Label()
    lowerEntry(assembler, exit)

    val labels = List(code.functions.size) { Label() }
    // Code emitted only to be weighed must not leave its references on the labels the real code is linked by.
    val sizingLabels = List(code.functions.size) { Label() }
    val offsets = IntArray(code.functions.size)
    code.functions.forEachIndexed { index, function ->
        val forms = InstructionForms(function, declarations)
        val sizing = FunctionLowerer(Assembler(), forms, sizingLabels, exit, indirectCalls, options, SlotAllocation.None)
        sizing.lower()
        if (sizing.unsupported.isNotEmpty()) {
            unsupportedFunctions++
            sizing.unsupported.forEach { (reason, count) -> unsupported[reason] = (unsupported[reason] ?: 0) + count }
        }
        if (unsupported.isEmpty()) {
            assembler.align(FUNCTION_ALIGNMENT)
            offsets[index] = assembler.size
            assembler.place(labels[index])
            val allocation = if (options.allocateRegisters) sizing.allocation() else SlotAllocation.None
            FunctionLowerer(assembler, forms, labels, exit, indirectCalls, options, allocation).lower()
        }
    }

    return if (unsupported.isEmpty()) {
        check(labels.all { label -> label.position != Label.UNPLACED }) { "function was never placed" }
        NativeLowering.Lowered(NativeCode(assembler.toByteArray(), entry = 0, offsets, IntArray(offsets.size) { index -> code.functions[index].type.index }, indirectCalls.toIntArray()))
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
)

private const val FUNCTION_ALIGNMENT = 16
