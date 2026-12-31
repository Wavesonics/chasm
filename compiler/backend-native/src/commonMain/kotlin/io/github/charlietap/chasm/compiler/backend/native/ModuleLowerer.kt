package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.ast.module.Module
import io.github.charlietap.chasm.cir.AggregateInstruction
import io.github.charlietap.chasm.cir.CirModule
import io.github.charlietap.chasm.cir.ControlInstruction
import io.github.charlietap.chasm.cir.GlobalIndex
import io.github.charlietap.chasm.cir.ReferenceInstruction
import io.github.charlietap.chasm.cir.TableInstruction
import io.github.charlietap.chasm.cir.TypeIndex
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.InstructionForms
import io.github.charlietap.chasm.compiler.backend.analysis.form.tailCallArguments
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.ValueType
import io.github.charlietap.chasm.cir.ValueType as LocalType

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

    val requests = HelperRequests()
    val facts = moduleFacts(code, declarations)
    val exit = Label()
    machine.lowerEntry(assembler, exit)
    val raised = if (code.functions.any { function -> function.exceptions != null }) Label() else exit
    if (raised !== exit) {
        assembler.place(raised)
        machine.lowerRaise(assembler, exit)
    }
    val tracedExit = Label()
    val traceSites = if (options.traceable) TraceSites.Builder() else null
    if (options.traceable) {
        assembler.place(tracedExit)
        machine.lowerTracedExit(assembler, exit, raised)
    }
    val exits = Exits(exit, raised, tracedExit)

    val labels = List(code.functions.size) { Label() }
    // Code emitted only to be weighed must not leave its references on the labels the real code is linked by.
    val sizingLabels = List(code.functions.size) { Label() }
    val offsets = IntArray(code.functions.size)
    code.functions.forEachIndexed { index, function ->
        val forms = InstructionForms(function, declarations)
        val guarded = if (function.exceptions == null) null else SlotAllocation.guarded(machine.registers)
        // Far, so that it can be of any length, and is no shorter than the real code.
        val sizing = machine.functionLowerer(
            machine.assembler(),
            FunctionTask(forms, sizingLabels, exits, requests, options, guarded ?: SlotAllocation.None, facts, far = true),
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
            val allocation = guarded ?: if (options.allocateRegisters) sizing.allocation() else SlotAllocation.None
            val far = sizing.assembler.size > machine.nearFunctionBytes
            machine.functionLowerer(
                assembler,
                FunctionTask(forms, labels, exits, requests, options, allocation, facts, traceSites, far),
            ).lower()
        }
    }

    return if (unsupported.isEmpty()) {
        check(labels.all { label -> label.position != Label.UNPLACED }) { "function was never placed" }
        val types = IntArray(offsets.size) { index -> code.functions[index].type.index }
        NativeLowering.Lowered(
            NativeCode(assembler.toByteArray(), entry = 0, offsets, types, declarations.globalCount - module.globals.size, requests.toList(), facts.holdsReferences, facts.usesObjects, facts.tailCallWords, traceSites?.build()),
        )
    } else {
        NativeLowering.Unsupported(unsupported, unsupportedFunctions)
    }
}

private fun moduleFacts(
    code: CirModule,
    declarations: ModuleIndexSpaces,
): ModuleFacts {
    fun FunctionType.holdsReferences() = params.types.any { type -> type is ValueType.Reference } || results.types.any { type -> type is ValueType.Reference }
    val declared = (0 until declarations.typeCount).any { type ->
        declarations.isFunctionType(TypeIndex(type)) && declarations.functionType(TypeIndex(type)).holdsReferences()
    } || (0 until declarations.globalCount).any { global -> declarations.globalType(GlobalIndex(global)) is ValueType.Reference }
    val used = code.functions.any { function ->
        function.exceptions != null || function.frame.locals.any { local -> local is LocalType.Reference } ||
            function.instructions.any { it is ReferenceInstruction || it is AggregateInstruction || it is TableInstruction }
    }
    val tailCallWords = code.functions.maxOfOrNull { function ->
        function.instructions.maxOfOrNull { (it as? ControlInstruction)?.tailCallArguments()?.size ?: 0 } ?: 0
    } ?: 0
    val usesObjects = code.functions.any { function ->
        function.instructions.any { it is AggregateInstruction || it is ReferenceInstruction.RefTestS || it is ReferenceInstruction.RefCastS || it.isCastJump }
    }
    return ModuleFacts(declared || used, usesObjects, tailCallWords)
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

/**
 * Where traps go: [plain] or, by a call, [traced], both with the outcome in [Registers.result]. A failure of the helper
 * goes to [raised] in case it is a Wasm exception, which is [plain] in a module without handlers.
 */
internal class Exits(
    val plain: Label,
    val raised: Label,
    val traced: Label,
)

private const val FUNCTION_ALIGNMENT = 16
