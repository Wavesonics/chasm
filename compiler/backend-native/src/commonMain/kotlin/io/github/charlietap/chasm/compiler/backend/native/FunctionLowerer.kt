package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.cir.AdminInstruction
import io.github.charlietap.chasm.cir.ControlInstruction
import io.github.charlietap.chasm.cir.FunctionIndex
import io.github.charlietap.chasm.cir.Instruction
import io.github.charlietap.chasm.cir.MemoryInstruction
import io.github.charlietap.chasm.cir.NumericCondition
import io.github.charlietap.chasm.cir.NumericInstruction
import io.github.charlietap.chasm.cir.ParametricInstruction
import io.github.charlietap.chasm.cir.TableIndex
import io.github.charlietap.chasm.cir.VariableInstruction
import io.github.charlietap.chasm.compiler.backend.analysis.form.BulkMemory
import io.github.charlietap.chasm.compiler.backend.analysis.form.CallSite
import io.github.charlietap.chasm.compiler.backend.analysis.form.ConditionForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.InstructionForms
import io.github.charlietap.chasm.compiler.backend.analysis.form.MemoryAccess
import io.github.charlietap.chasm.compiler.backend.analysis.form.NumericForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.SelectForm
import io.github.charlietap.chasm.compiler.backend.analysis.form.bulk
import io.github.charlietap.chasm.compiler.backend.analysis.form.form
import io.github.charlietap.chasm.compiler.backend.analysis.form.immediate
import io.github.charlietap.chasm.compiler.backend.analysis.form.operands
import io.github.charlietap.chasm.compiler.backend.analysis.form.select
import io.github.charlietap.chasm.compiler.backend.analysis.form.slot
import io.github.charlietap.chasm.compiler.backend.analysis.frameFacts
import io.github.charlietap.chasm.compiler.backend.analysis.jumpTargets
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.ValueType

/** One function to lower, and what it shares with the rest of its module. */
internal class FunctionTask(
    val forms: InstructionForms,
    val functions: List<Label>,
    val exits: Exits,
    val indirectCalls: IndirectCalls,
    val options: LoweringOptions,
    val allocation: SlotAllocation,
    val traceSites: TraceSites.Builder? = null,
    /** The function may be too long for a conditional branch to reach across it, on a machine where that is limited. */
    val far: Boolean = false,
)

/**
 * Lowers one function, an instruction at a time, leaving nothing in a scratch register between instructions. A subclass
 * provides the instructions of its machine; this decides everything else.
 *
 * A frame holds, from the stack pointer up: the area for arguments and results of calls it makes, its slots, the
 * registers it saved, the return address, and then its caller's argument area, which is where its own results go. An i32
 * or f32 slot defines only its low 32 bits.
 */
internal abstract class FunctionLowerer(
    private val registers: Registers,
    private val task: FunctionTask,
) {
    abstract val assembler: Assembler

    val unsupported = HashMap<String, Int>()

    private val forms = task.forms
    private val options = task.options
    private val allocation = task.allocation
    private val exits = task.exits
    private val function = forms.function
    protected val declarations = forms.declarations
    private val facts = frameFacts(forms)
    private val parameters = facts.type.params.types
    private val results = facts.type.results.types
    private val positions = Array(forms.size + 1) { Label() }
    private val traps = arrayOfNulls<Label>(NativeAbi.OUTCOMES)
    private val tracedTraps = ArrayList<TracedTrap>()

    // What a trap in the code being emitted would report.
    private var position = NOT_BEGUN
    private var access = FailedAccess.NONE
    private var accessBytes = 0
    private val jumpTables = ArrayList<Pair<Label, IntArray>>()

    private val leaf = (0 until forms.size).none { position -> forms.instruction(position).leavesFunction() }
    private val outgoingWords = (0 until forms.size).maxOf { position -> outgoingWords(position) }
    private val savedBytes = allocation.saved.size * WORD_BYTES
    private val frameBytes = run {
        val content = (outgoingWords + facts.frameSlots) * WORD_BYTES
        val beneath = WORD_BYTES + savedBytes
        (content + beneath + STACK_ALIGNMENT - 1) / STACK_ALIGNMENT * STACK_ALIGNMENT - beneath
    }

    private val weights = LongArray(facts.frameSlots)
    private var weight = 1L

    fun allocation(): SlotAllocation = allocateSlots(registers, weights, leaf)

    fun lower() {
        if (holdsReferences(facts.type) || facts.localTypes.any { type -> type is ValueType.Reference }) unsupported(REFERENCES)
        // No instruction marks a try block, only this table.
        if (function.exceptions != null) unsupported("exception handlers")
        prologue()
        val depths = loopDepths()
        for (position in 0 until forms.size) {
            assembler.place(positions[position])
            this.position = position
            weight = 1L shl (depths[position].coerceAtMost(MAX_WEIGHTED_DEPTH) * LOOP_WEIGHT_SHIFT)
            lower(position)
        }
        assembler.place(positions[forms.size])
        traps.forEachIndexed { code, label ->
            if (label != null) {
                assembler.place(label)
                assembler.movImmediate(registers.result, code.toLong())
                assembler.jump(exits.plain)
            }
        }
        tracedTraps.forEach(::lowerTracedTrap)
        jumpTables.forEach { (table, targets) -> assembler.jumpTable(table, targets.map { target -> positions[target] }) }
    }

    private fun loopDepths(): IntArray {
        val furthest = IntArray(forms.size) { -1 }
        for (source in 0 until forms.size) {
            for (target in forms.instruction(source).jumpTargets()) {
                if (target <= source) furthest[target] = maxOf(furthest[target], source)
            }
        }
        val changes = IntArray(forms.size + 1)
        furthest.forEachIndexed { target, source ->
            if (source >= 0) {
                changes[target]++
                changes[source + 1]--
            }
        }
        var depth = 0
        return IntArray(forms.size) { position ->
            depth += changes[position]
            depth
        }
    }

    private fun Instruction.leavesFunction(): Boolean =
        this is ControlInstruction.Call || this is ControlInstruction.CallIndirectI || this is ControlInstruction.CallIndirectS ||
            this is MemoryInstruction && (this is MemoryInstruction.MemoryGrowI || this is MemoryInstruction.MemoryGrowS || bulk() != null)

    private fun outgoingWords(position: Int): Int {
        val call = forms.callSite(position)
        return when {
            call != null -> maxOf(call.type.params.types.size, call.type.results.types.size)
            forms.instruction(position).leavesFunction() -> 1
            else -> 0
        }
    }

    // Slots and operands

    fun location(slot: Int): Location {
        weights[slot] += weight
        val register = allocation.register(slot)
        return if (register == SlotAllocation.NONE) {
            Location.Memory(registers.stackPointer, (outgoingWords + slot) * WORD_BYTES)
        } else {
            Location.Register(register)
        }
    }

    protected fun context(word: Int) = Location.Memory(registers.context, word * WORD_BYTES)

    protected fun outgoing(index: Int) = Location.Memory(registers.stackPointer, index * WORD_BYTES)

    private fun incoming(index: Int) = Location.Memory(registers.stackPointer, frameBytes + savedBytes + WORD_BYTES + index * WORD_BYTES)

    fun load(
        register: Int,
        operand: Operand,
        wide: Boolean,
    ) {
        when (operand) {
            is Operand.Immediate -> assembler.movImmediate(register, if (wide) operand.bits else operand.bits and UNSIGNED_INT)
            is Operand.Slot -> {
                val from = location(operand.slot)
                // A narrow move to itself still clears the upper half, which the callers that ask for one rely on.
                if (!wide || from !is Location.Register || from.code != register) assembler.load(register, from, wide)
            }
        }
    }

    /** The register to compute [slot]'s new value in, unless [operand] still has to be read from it first. */
    fun target(
        slot: Int,
        operand: Operand? = null,
    ): Int {
        val register = allocation.register(slot)
        return if (register == SlotAllocation.NONE || operand is Operand.Slot && operand.slot == slot) registers.result else register
    }

    /** The register that holds [operand]'s slot, to use it in place, or [SlotAllocation.NONE]. */
    protected fun registerHolding(operand: Operand): Int {
        val slot = (operand as? Operand.Slot)?.slot ?: return SlotAllocation.NONE
        return allocation.register(slot).also { register -> if (register != SlotAllocation.NONE) weights[slot] += weight }
    }

    fun store(
        slot: Int,
        register: Int,
    ) {
        val to = location(slot)
        if (to !is Location.Register || to.code != register) assembler.store(to, register)
    }

    /** [operand] as the right hand side of an instruction, through [scratch] if it is an immediate. */
    fun readable(
        operand: Operand,
        scratch: Int,
        wide: Boolean,
    ): Location = when (operand) {
        is Operand.Slot -> location(operand.slot)
        is Operand.Immediate -> {
            load(scratch, operand, wide)
            Location.Register(scratch)
        }
    }

    private fun put(
        operand: Operand,
        to: Location,
    ) {
        when {
            operand is Operand.Immediate && to is Location.Memory -> storeImmediate(to, operand.bits)
            to is Location.Register -> load(to.code, operand, wide = true)
            else -> {
                val from = (operand as? Operand.Slot)?.let { source -> location(source.slot) }
                if (from is Location.Register) {
                    assembler.store(to, from.code)
                } else {
                    load(registers.result, operand, wide = true)
                    assembler.store(to, registers.result)
                }
            }
        }
    }

    private fun copy(
        destination: Int,
        source: Operand,
    ) {
        if (source is Operand.Slot && source.slot == destination) return
        put(source, location(destination))
    }

    /** Assigns every destination as if all the sources were read first. */
    private fun copyTogether(
        destinations: List<Int>,
        sources: List<Operand>,
    ) {
        val pendingTo = destinations.toMutableList()
        val pendingFrom = sources.toMutableList()
        for (index in pendingTo.indices.reversed()) {
            if ((pendingFrom[index] as? Operand.Slot)?.slot == pendingTo[index]) {
                pendingTo.removeAt(index)
                pendingFrom.removeAt(index)
            }
        }
        // The slot whose value now lives in scratch because its own was overwritten to break a cycle.
        var displaced = SlotAllocation.NONE
        while (pendingTo.isNotEmpty()) {
            val ready = pendingTo.indices.firstOrNull { index ->
                pendingFrom.none { source -> source is Operand.Slot && source.slot != displaced && source.slot == pendingTo[index] }
            }
            if (ready == null) {
                check(displaced == SlotAllocation.NONE || pendingFrom.none { (it as? Operand.Slot)?.slot == displaced }) { "nested copy cycle" }
                displaced = pendingTo[0]
                assembler.load(registers.scratch, location(displaced))
                continue
            }
            val source = pendingFrom[ready]
            if (source is Operand.Slot && source.slot == displaced) {
                store(pendingTo[ready], registers.scratch)
            } else {
                copy(pendingTo[ready], source)
            }
            pendingTo.removeAt(ready)
            pendingFrom.removeAt(ready)
        }
    }

    // Entry, exit and traps

    private fun prologue() {
        enterFrame(allocation.saved, frameBytes)

        parameters.indices.forEach { index ->
            val to = location(index)
            if (to is Location.Register) {
                assembler.load(to.code, incoming(index))
            } else {
                assembler.load(registers.result, incoming(index))
                assembler.store(to, registers.result)
            }
        }
        for (slot in parameters.size until facts.frameSlots) {
            if (facts.localTypes[slot] != null) put(Operand.Immediate(facts.initialValues[slot]), location(slot))
        }
    }

    private fun returnFrom(values: List<Operand>) {
        if (values.size == 1) {
            load(registers.result, values[0], wide = true)
        } else {
            values.forEachIndexed { index, value -> put(value, incoming(index)) }
        }
        leaveFrame(allocation.saved, frameBytes)
    }

    /** Where to jump to leave with [code], or with the code already in the result register if it is [NativeAbi.PENDING_EXCEPTION]. */
    fun trap(code: Int): Label = when {
        options.traceable -> Label().also { label ->
            val frame = if (position == NOT_BEGUN) unbegunFrameBytes(savedBytes) else savedBytes + frameBytes
            tracedTraps += TracedTrap(label, code, position, frame, access, accessBytes)
        }
        code == NativeAbi.PENDING_EXCEPTION -> exits.plain
        else -> traps[code] ?: Label().also { label -> traps[code] = label }
    }

    private class TracedTrap(
        val label: Label,
        val code: Int,
        val position: Int,
        val frameBytes: Int,
        val access: FailedAccess,
        val accessBytes: Int,
    )

    private fun lowerTracedTrap(trap: TracedTrap) {
        assembler.place(trap.label)
        if (trap.position == NOT_BEGUN) keepReturnAddress()
        if (trap.access != FailedAccess.NONE) keepFailedAccess(trap.access, trap.accessBytes)
        if (trap.code != NativeAbi.PENDING_EXCEPTION) assembler.movImmediate(registers.result, trap.code.toLong())
        assembler.call(exits.traced)
        task.traceSites?.add(assembler.size, function.index.index, trap.position, trap.frameBytes, trap.access)
    }

    /** Notes that the code so far ends in a call to a generated function. */
    protected fun recordCall() {
        task.traceSites?.add(assembler.size, function.index.index, position, savedBytes + frameBytes, FailedAccess.NONE)
    }

    /** Runs [check], in which a trap means that an access of [bytes] failed. A bulk operation knows its length only as it runs. */
    protected inline fun <T> accessing(
        access: FailedAccess,
        bytes: Int = 0,
        check: () -> T,
    ): T {
        this.access = access
        accessBytes = bytes
        return check().also { this.access = FailedAccess.NONE }
    }

    fun unsupported(reason: String) {
        unsupported[reason] = (unsupported[reason] ?: 0) + 1
    }

    // Instructions

    private fun lower(position: Int) {
        when (val instruction = forms.instruction(position)) {
            is NumericInstruction -> lowerNumeric(forms.numeric(position))
            is AdminInstruction -> lowerAdmin(instruction)
            is ControlInstruction -> lowerControl(instruction, position)
            is MemoryInstruction -> lowerMemory(instruction, position)
            is ParametricInstruction -> lowerSelect(instruction.select())
            is VariableInstruction -> lowerVariable(instruction)
            else -> unsupported(instruction)
        }
    }

    private fun unsupported(instruction: Instruction) = unsupported(instruction::class.simpleName ?: "unknown instruction")

    private fun lowerAdmin(instruction: AdminInstruction) {
        when (instruction) {
            is AdminInstruction.EndFunction -> returnFrom(List(results.size) { index -> slot(index) })
            is AdminInstruction.CopySlot -> copy(instruction.destinationSlot, slot(instruction.sourceSlot))
            is AdminInstruction.CopySlots -> copyTogether(instruction.destinationSlots.asList(), instruction.sourceSlots.map(::slot))
            is AdminInstruction.CopySlotSequence -> instruction.sourceSlots.forEachIndexed { index, source ->
                copy(instruction.destinationSlots[index], slot(source))
            }
            is AdminInstruction.Jump -> assembler.jump(positions[instruction.target.index])
            is AdminInstruction.JumpCopies -> {
                val sources = instruction.operands.operands()
                copyTogether(List(sources.size) { index -> instruction.operands.destinationSlotBase + index }, sources)
                assembler.jump(positions[instruction.target.index])
            }
            is AdminInstruction.JumpIfI -> if (instruction.operand.toInt() != 0) assembler.jump(positions[instruction.target.index])
            is AdminInstruction.JumpIfZeroI -> if (instruction.operand.toInt() == 0) assembler.jump(positions[instruction.target.index])
            is AdminInstruction.JumpIfS -> branchOnZero(slot(instruction.operandSlot), zero = false, positions[instruction.target.index])
            is AdminInstruction.JumpIfZeroS -> branchOnZero(slot(instruction.operandSlot), zero = true, positions[instruction.target.index])
            is AdminInstruction.JumpIfCopyI -> if (instruction.operand.toInt() != 0) {
                copy(instruction.destinationSlot, slot(instruction.sourceSlot))
                assembler.jump(positions[instruction.target.index])
            }
            is AdminInstruction.JumpIfCopyS -> {
                val skip = Label()
                branchOnZero(slot(instruction.operandSlot), zero = true, skip)
                copy(instruction.destinationSlot, slot(instruction.sourceSlot))
                assembler.jump(positions[instruction.target.index])
                assembler.place(skip)
            }
            is AdminInstruction.JumpIfCondition -> branch(instruction.condition, holds = true, positions[instruction.target.index])
            is AdminInstruction.JumpIfConditionMismatch -> branch(instruction.condition, holds = false, positions[instruction.target.index])
            is AdminInstruction.JumpTableS -> jumpTable(instruction)
            AdminInstruction.Checkpoint -> checkpoint()
            else -> unsupported(instruction)
        }
    }

    private fun checkpoint() {
        if (options.interruptible) checkInterrupt()
        if (options.meterFuel) takeFuel()
    }

    private fun branch(
        condition: NumericCondition,
        holds: Boolean,
        target: Label,
    ) {
        when (val form = condition.form()) {
            is ConditionForm.And -> branchOnBits(form, holds, target)
            is ConditionForm.Compare -> branchOnComparison(form, holds, target)
        }
    }

    private fun jumpTable(instruction: AdminInstruction.JumpTableS) {
        val cases = instruction.targets.size - 1
        val table = Label()
        jumpThrough(table, slot(instruction.operandSlot), cases, otherwise = positions[instruction.targets.last()])
        jumpTables += table to instruction.targets.copyOf(cases)
    }

    private fun lowerControl(
        instruction: ControlInstruction,
        position: Int,
    ) {
        when (instruction) {
            ControlInstruction.Unreachable -> assembler.jump(trap(NativeAbi.UNREACHABLE))
            is ControlInstruction.FunctionReturn -> returnFrom(instruction.results.operands())
            is ControlInstruction.Call -> lowerCall(checkNotNull(forms.callSite(position))) { site -> callFunction(instruction.function, site) }
            is ControlInstruction.CallIndirectI -> lowerCall(checkNotNull(forms.callSite(position))) { site ->
                callIndirect(immediate(instruction.elementIndex), instruction.table, site)
            }
            is ControlInstruction.CallIndirectS -> lowerCall(checkNotNull(forms.callSite(position))) { site ->
                callIndirect(slot(instruction.elementIndexSlot), instruction.table, site)
            }
            else -> unsupported(instruction)
        }
    }

    /** The collector finds references on the value stack, and would miss any held in a machine frame. */
    private fun holdsReferences(type: FunctionType): Boolean =
        type.params.types.any { it is ValueType.Reference } || type.results.types.any { it is ValueType.Reference }

    /** [call] leaves a single result in the result register, and several where the arguments were. */
    private inline fun lowerCall(
        site: CallSite,
        call: (CallSite) -> Unit,
    ) {
        if (holdsReferences(site.type)) unsupported(REFERENCES)
        site.arguments().forEachIndexed { index, argument -> put(argument, outgoing(index)) }
        val resultCount = site.type.results.types.size
        call(site)
        if (resultCount == 1) {
            store(site.resultBase, registers.result)
        } else {
            repeat(resultCount) { index ->
                assembler.load(registers.result, outgoing(index))
                store(site.resultBase + index, registers.result)
            }
        }
    }

    private fun callFunction(
        target: FunctionIndex,
        site: CallSite,
    ) {
        if (declarations.isImported(target)) {
            callThroughHelper(target.index, site)
        } else {
            assembler.call(task.functions[target.index - declarations.importedFunctionCount])
            recordCall()
        }
    }

    private fun callThroughHelper(
        operation: Int,
        site: CallSite,
    ) {
        callHelper(operation)
        if (site.type.results.types.size == 1) assembler.load(registers.result, outgoing(0))
    }

    private fun callIndirect(
        element: Operand,
        table: TableIndex,
        site: CallSite,
    ) {
        val throughHelper = Label()
        val done = Label()
        if (table.index == 0) {
            callTableElement(element, site.typeIndex.index, throughHelper)
            recordCall()
            assembler.jump(done)
        }
        assembler.place(throughHelper)
        load(registers.result, element, wide = false)
        assembler.store(context(NativeAbi.INDIRECT_ELEMENT), registers.result)
        callThroughHelper(task.indirectCalls.operation(table.index, site.typeIndex.index), site)
        assembler.place(done)
    }

    private fun lowerVariable(instruction: VariableInstruction) {
        when (instruction) {
            is VariableInstruction.GlobalGetS -> {
                if (declarations.globalType(instruction.global) is ValueType.Reference) unsupported(REFERENCES)
                val target = target(instruction.destinationSlot)
                assembler.load(target, context(NativeAbi.GLOBALS + instruction.global.index))
                store(instruction.destinationSlot, target)
            }
            is VariableInstruction.GlobalSetI ->
                put(Operand.Immediate(instruction.value), context(NativeAbi.GLOBALS + instruction.global.index))
            is VariableInstruction.GlobalSetS ->
                put(slot(instruction.sourceSlot), context(NativeAbi.GLOBALS + instruction.global.index))
        }
    }

    // Memory

    private fun lowerMemory(
        instruction: MemoryInstruction,
        position: Int,
    ) {
        val access = forms.access(position)
        val bulk = instruction.bulk()
        when {
            access != null -> lowerAccess(access)
            bulk != null -> lowerBulk(bulk)
            instruction is MemoryInstruction.MemorySizeS -> {
                loadMemoryPages(registers.result)
                store(instruction.destinationSlot, registers.result)
            }
            instruction is MemoryInstruction.MemoryGrowI -> grow(Operand.Immediate(instruction.pagesToAdd.toLong()), instruction.destinationSlot)
            instruction is MemoryInstruction.MemoryGrowS -> grow(slot(instruction.pagesToAddSlot), instruction.destinationSlot)
            else -> unsupported(instruction)
        }
    }

    private fun grow(
        pages: Operand,
        destination: Int,
    ) {
        put(pages, outgoing(0))
        callHelper(NativeAbi.MEMORY_GROW)
        assembler.load(registers.result, outgoing(0))
        store(destination, registers.result)
    }

    // What each machine provides. All of these may use every scratch register.

    /**
     * Saves [saved] and makes room for [frameBytes] below them, after trapping with [NativeAbi.CALL_STACK_EXHAUSTED] if that
     * would pass [NativeAbi.STACK_LIMIT]. The check comes before the frame is touched, however large it is.
     */
    protected abstract fun enterFrame(
        saved: List<Int>,
        frameBytes: Int,
    )

    /** How far above the stack pointer the return address is at the trap in [enterFrame], once [keepReturnAddress] has run. */
    protected abstract fun unbegunFrameBytes(savedBytes: Int): Int

    /** Puts the return address on the stack at that trap, if it is not there yet. */
    protected abstract fun keepReturnAddress()

    /** Undoes [enterFrame] and returns, preserving the result register. */
    protected abstract fun leaveFrame(
        saved: List<Int>,
        frameBytes: Int,
    )

    protected abstract fun storeImmediate(
        to: Location.Memory,
        bits: Long,
    )

    /** Traps if the int at [NativeAbi.INTERRUPT] is not zero. */
    protected abstract fun checkInterrupt()

    /** Takes one from [NativeAbi.FUEL], and traps if there was none. */
    protected abstract fun takeFuel()

    /** Jumps to [target] if the i32 [operand] is zero, or if it is not, as [zero] says. */
    protected abstract fun branchOnZero(
        operand: Operand,
        zero: Boolean,
        target: Label,
    )

    /** Jumps to [target] if the operands have a bit in common, or if they do not, as [holds] says. */
    protected abstract fun branchOnBits(
        form: ConditionForm.And,
        holds: Boolean,
        target: Label,
    )

    protected abstract fun branchOnComparison(
        form: ConditionForm.Compare,
        holds: Boolean,
        target: Label,
    )

    /** Jumps to the entry of [table] that [selector] picks, or [otherwise] unless it is below [cases]. */
    protected abstract fun jumpThrough(
        table: Label,
        selector: Operand,
        cases: Int,
        otherwise: Label,
    )

    /** Calls the function at [element] of the table mirror, or jumps to [otherwise] unless it is there with type [type]. */
    protected abstract fun callTableElement(
        element: Operand,
        type: Int,
        otherwise: Label,
    )

    /** Asks the helper for [operation], with the outgoing area as its values, and traps if it says to. */
    protected abstract fun callHelper(operation: Int)

    protected abstract fun lowerNumeric(form: NumericForm)

    protected abstract fun lowerSelect(form: SelectForm)

    protected abstract fun loadMemoryPages(register: Int)

    /** Checks and performs a load or store. The check goes in [accessing]. */
    protected abstract fun lowerAccess(access: MemoryAccess)

    /** Checks and performs a copy or fill. The checks go in [accessing]. */
    protected abstract fun lowerBulk(bulk: BulkMemory)

    /** Stores [NativeAbi.FAILED_END] and [NativeAbi.FAILED_BYTES], from wherever the check left them. */
    protected abstract fun keepFailedAccess(
        access: FailedAccess,
        bytes: Int,
    )

    companion object {
        const val UNSIGNED_INT = 0xFFFFFFFFL
        val INT_RANGE = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()

        // Before the first instruction, where the frame has yet to be made.
        private const val NOT_BEGUN = -1

        private const val REFERENCES = "reference values"
        private const val MAX_WEIGHTED_DEPTH = 6
        private const val LOOP_WEIGHT_SHIFT = 3
    }
}

internal const val WORD_BYTES = 8
internal const val WORD_SHIFT = 3
internal const val STACK_ALIGNMENT = 16
