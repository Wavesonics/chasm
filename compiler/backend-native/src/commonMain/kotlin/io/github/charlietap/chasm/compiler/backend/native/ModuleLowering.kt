package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.ast.module.Module
import io.github.charlietap.chasm.cir.CirModule
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.InstructionForms
import io.github.charlietap.chasm.parallel.ParallelismPolicy
import io.github.charlietap.chasm.parallel.selectWorkerCount
import io.github.charlietap.chasm.parallel.workBatches

/**
 * The steps of lowering a module: [measure] every batch of its functions, [plan], [generate] every batch, and [finish].
 * Batches can be done at the same time and in any order. What is generated for a function depends only on what was planned.
 */
internal class ModuleLowering(
    private val module: Module,
    private val code: CirModule,
    target: NativeTarget,
    private val options: LoweringOptions,
) {
    private val declarations = ModuleIndexSpaces(module)
    private val machine = machine(target)
    private val facts = moduleFacts(code, declarations)
    private val functionCount = code.functions.size
    private val batches = workBatches(functionCount, BATCH_INSTRUCTIONS) { function -> code.functions[function].instructions.size }

    private val measured = arrayOfNulls<MeasuredFunction>(functionCount)
    private val generated = arrayOfNulls<GeneratedBatch>(batches.count)
    private val offsets = IntArray(functionCount)

    private val unsupported = HashMap<String, Int>()
    private var unsupportedFunctions = 0
    private val requests = HelperRequests()
    private var plannedRequests = 0

    private val shared = machine.assembler()
    private val sharedExits: Exits
    private val traceSites = if (options.traceable) TraceSites.Builder() else null

    init {
        val exit = Label()
        machine.lowerEntry(shared, exit)
        val raised = if (code.functions.any { function -> function.exceptions != null }) Label() else exit
        if (raised !== exit) {
            shared.place(raised)
            machine.lowerRaise(shared, exit)
        }
        val tracedExit = Label()
        if (options.traceable) {
            shared.place(tracedExit)
            machine.lowerTracedExit(shared, exit, raised)
        }
        shared.align(FUNCTION_ALIGNMENT)
        sharedExits = Exits(exit, raised, tracedExit)
        if (declarations.memoryCount > 1) unsupported["multiple memories"] = 1
    }

    val batchCount: Int get() = batches.count

    fun workers(availableProcessors: Int): Int {
        val work = LongArray(functionCount) { function -> code.functions[function].instructions.size.toLong() }
        return selectWorkerCount(work.sum(), work.maxOrNull() ?: 0, batches.count, PARALLELISM, availableProcessors)
    }

    /** Emits the functions of [batch] once to weigh them, which is also what finds everything unsupported. */
    fun measure(batch: Int) {
        for (function in batches.start(batch) until batches.end(batch)) {
            val forms = InstructionForms(code.functions[function], declarations)
            val guarded = if (code.functions[function].exceptions == null) null else SlotAllocation.guarded(machine.registers)
            val requests = HelperRequests()
            // Far, so that it can be of any length, and is no shorter than the real code.
            val sizing = machine.functionLowerer(
                machine.assembler(),
                FunctionTask(forms, FunctionLabels(), exits(distant = true), requests, options, guarded ?: SlotAllocation.None, facts, far = true),
            )
            sizing.lower()
            val allocation = guarded ?: if (options.allocateRegisters) sizing.allocation() else SlotAllocation.None
            measured[function] = MeasuredFunction(forms, sizing.assembler.size, allocation, requests.toList(), sizing.unsupported)
        }
    }

    /** Settles what the functions share. False if the module cannot be lowered, so that there is nothing to generate. */
    fun plan(): Boolean {
        var end = shared.size.toLong()
        for (function in measured) {
            checkNotNull(function) { "function was never measured" }
            if (function.unsupported.isNotEmpty()) {
                unsupportedFunctions++
                function.unsupported.forEach { (reason, count) -> unsupported[reason] = (unsupported[reason] ?: 0) + count }
            }
            function.requests.forEach { request -> requests.index(request) }
            end += function.bytes + FUNCTION_ALIGNMENT
            function.distant = end > machine.conditionalReach
        }
        plannedRequests = requests.count
        return unsupported.isEmpty()
    }

    fun generate(batch: Int) {
        val assembler = machine.assembler()
        val labels = FunctionLabels()
        val near = exits(distant = false)
        val distant = exits(distant = true)
        val sites = if (options.traceable) TraceSites.Builder() else null
        for (index in batches.start(batch) until batches.end(batch)) {
            val function = checkNotNull(measured[index])
            assembler.align(FUNCTION_ALIGNMENT)
            offsets[index] = assembler.size
            assembler.place(labels[index])
            val far = function.bytes > machine.conditionalReach
            machine.functionLowerer(
                assembler,
                FunctionTask(function.forms, labels, if (function.distant) distant else near, requests, options, function.allocation, facts, sites, far),
            ).lower()
            measured[index] = null
        }
        if (batch != batches.count - 1) assembler.align(FUNCTION_ALIGNMENT)
        generated[batch] = GeneratedBatch(assembler, labels, listOf(near, distant), sites)
    }

    fun finish(): NativeLowering {
        if (unsupported.isNotEmpty()) return NativeLowering.Unsupported(unsupported, unsupportedFunctions)
        check(requests.count == plannedRequests) { "generating a function made requests that measuring it did not" }
        val batches = generated.map { batch -> checkNotNull(batch) { "batch was never generated" } }
        val bytes = shared.size + batches.sumOf { batch -> batch.assembler.size.toLong() }
        if (bytes > machine.maximumCodeBytes) return NativeLowering.Unsupported(mapOf("too much code" to 1), functions = 0)

        shared.reserve((bytes - shared.size).toInt())
        val starts = IntArray(batches.size) { batch -> append(batch, batches[batch]) }
        batches.forEachIndexed { batch, code -> link(starts[batch], code) }

        val types = IntArray(functionCount) { index -> code.functions[index].type.index }
        return NativeLowering.Lowered(
            NativeCode(shared.toByteArray(), entry = 0, offsets, types, declarations.globalCount - module.globals.size, requests.toList(), facts.holdsReferences, facts.usesObjects, facts.tailCallWords, traceSites?.build()),
        )
    }

    private fun append(
        batch: Int,
        code: GeneratedBatch,
    ): Int {
        val start = shared.append(code.assembler)
        for (function in batches.start(batch) until batches.end(batch)) offsets[function] += start
        code.traceSites?.let { sites -> traceSites?.append(sites, start) }
        return start
    }

    private fun link(
        start: Int,
        batch: GeneratedBatch,
    ) {
        batch.functions.forEach { function, label -> shared.linkAppended(start, label, offsets[function]) }
        for (exits in batch.exits) {
            shared.linkAppended(start, exits.plain, sharedExits.plain.position)
            if (exits.raised !== exits.plain) shared.linkAppended(start, exits.raised, sharedExits.raised.position)
            shared.linkAppended(start, exits.traced, sharedExits.traced.position)
        }
    }

    /** Stands in for the shared exits in code that is not yet where it will be. */
    private fun exits(distant: Boolean): Exits {
        val plain = Label(distant)
        return Exits(plain, if (sharedExits.raised === sharedExits.plain) plain else Label(distant), Label(distant))
    }

    private class MeasuredFunction(
        val forms: InstructionForms,
        /** At least as many as the real code will have. */
        val bytes: Int,
        val allocation: SlotAllocation,
        val requests: List<HelperRequest>,
        val unsupported: Map<String, Int>,
    ) {
        var distant = false
    }

    private class GeneratedBatch(
        val assembler: Assembler,
        val functions: FunctionLabels,
        val exits: List<Exits>,
        val traceSites: TraceSites.Builder?,
    )

    private companion object {
        const val FUNCTION_ALIGNMENT = 16
        const val BATCH_INSTRUCTIONS = 2_000
        val PARALLELISM = ParallelismPolicy(minimumWork = 8_000, workPerWorker = 2_000)
    }
}
