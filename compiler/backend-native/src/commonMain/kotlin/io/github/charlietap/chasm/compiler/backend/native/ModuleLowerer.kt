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
import io.github.charlietap.chasm.compiler.backend.analysis.form.tailCallArguments
import io.github.charlietap.chasm.parallel.ParallelTaskExecutor
import io.github.charlietap.chasm.parallel.WorkCursor
import io.github.charlietap.chasm.parallel.availableParallelProcessors
import io.github.charlietap.chasm.parallel.claimEach
import io.github.charlietap.chasm.parallel.executeWorkers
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
    val lowering = ModuleLowering(module, code, target, options)
    repeat(lowering.batchCount, lowering::measure)
    if (lowering.plan()) repeat(lowering.batchCount, lowering::generate)
    return lowering.finish()
}

/** Does what [ModuleLowerer] does, on several threads if the module is large enough. The result is the same to the byte. */
suspend fun ParallelModuleLowerer(
    module: Module,
    code: CirModule,
    target: NativeTarget,
    options: LoweringOptions = LoweringOptions(),
    taskExecutor: ParallelTaskExecutor,
    availableProcessors: Int = availableParallelProcessors(),
): NativeLowering {
    val lowering = ModuleLowering(module, code, target, options)
    val workers = lowering.workers(availableProcessors)

    suspend fun forEachBatch(action: (Int) -> Unit) {
        val cursor = WorkCursor(lowering.batchCount)
        taskExecutor.executeWorkers(workers) { claimEach(cursor, action) }
    }
    forEachBatch(lowering::measure)
    if (lowering.plan()) forEachBatch(lowering::generate)
    return lowering.finish()
}

internal fun moduleFacts(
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

/** The start of each function, by its index among those the module defines. */
internal class FunctionLabels {
    private val labels = HashMap<Int, Label>()

    operator fun get(function: Int): Label = labels.getOrPut(function) { Label() }

    fun forEach(action: (function: Int, label: Label) -> Unit) = labels.forEach { (function, label) -> action(function, label) }
}

/**
 * Where traps go: [plain] or, by a call, [traced], both with the outcome in [Registers.result]. A failure of the helper
 * goes to [raised] in case it is a Wasm exception, which is [plain] in a module without handlers.
 */
internal class Exits(
    val plain: Label,
    val raised: Label,
    val traced: Label,
)
