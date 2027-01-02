package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.cir.AdminInstruction
import io.github.charlietap.chasm.cir.AggregateInstruction
import io.github.charlietap.chasm.cir.ControlInstruction
import io.github.charlietap.chasm.cir.ExceptionCatch
import io.github.charlietap.chasm.cir.ExceptionRegion
import io.github.charlietap.chasm.cir.FunctionIndex
import io.github.charlietap.chasm.cir.Instruction
import io.github.charlietap.chasm.cir.InstructionIndex
import io.github.charlietap.chasm.cir.MemoryInstruction
import io.github.charlietap.chasm.cir.NumericCondition
import io.github.charlietap.chasm.cir.NumericInstruction
import io.github.charlietap.chasm.cir.PackedType
import io.github.charlietap.chasm.cir.ParametricInstruction
import io.github.charlietap.chasm.cir.ReferenceInstruction
import io.github.charlietap.chasm.cir.TableIndex
import io.github.charlietap.chasm.cir.TableInstruction
import io.github.charlietap.chasm.cir.VariableInstruction
import io.github.charlietap.chasm.compiler.backend.analysis.form.BulkMemory
import io.github.charlietap.chasm.compiler.backend.analysis.form.CallSite
import io.github.charlietap.chasm.compiler.backend.analysis.form.Comparison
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
import io.github.charlietap.chasm.compiler.backend.analysis.form.tailCallArguments
import io.github.charlietap.chasm.compiler.backend.analysis.frameFacts
import io.github.charlietap.chasm.compiler.backend.analysis.innermostRegions
import io.github.charlietap.chasm.compiler.backend.analysis.jumpTargets
import io.github.charlietap.chasm.runtime.encoder.RV_NULL
import io.github.charlietap.chasm.runtime.encoder.RV_SHIFT_BITS
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_NULL
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.table.TypeWord

/** One function to lower, and what it shares with the rest of its module. */
internal class FunctionTask(
    val forms: InstructionForms,
    val functions: FunctionLabels,
    val exits: Exits,
    val requests: HelperRequests,
    val options: LoweringOptions,
    val allocation: SlotAllocation,
    val facts: ModuleFacts,
    val traceSites: TraceSites.Builder? = null,
    /** The function may be too long for a conditional branch to reach across it, on a machine where that is limited. */
    val far: Boolean = false,
)

internal val Instruction.isCastJump: Boolean
    get() = this is AdminInstruction.JumpOnCastI || this is AdminInstruction.JumpOnCastS ||
        this is AdminInstruction.JumpOnCastFailI || this is AdminInstruction.JumpOnCastFailS

/** What has to be known of a whole module before any of its functions is lowered. */
internal class ModuleFacts(
    /** A frame anywhere in the module can hold a reference, so the collector reads them all. */
    val holdsReferences: Boolean,
    val usesObjects: Boolean,
    /** The most parameters that anything is tail called with. */
    val tailCallWords: Int,
)

/**
 * Lowers one function, an instruction at a time, leaving nothing in a scratch register between instructions. A subclass
 * provides the instructions of its machine; this decides everything else.
 *
 * A frame holds, from the stack pointer up: the area for arguments and results of calls it makes, a copy of the registers
 * that hold slots for the collector to read, its slots, its handler, the registers it saved, the return address, and then
 * its caller's argument area, which is where its own results go. An f32 slot defines only its low 32 bits, and an i32 one
 * is zero as a whole if its low 32 bits are.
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
    private val parameters = facts.type.parameters
    private val results = facts.type.results
    private val positions = Array(forms.size + 1) { Label() }
    private val traps = arrayOfNulls<Label>(NativeAbi.OUTCOMES)
    private val tracedTraps = ArrayList<TracedTrap>()

    // What a trap in the code being emitted would report.
    private var position = NOT_BEGUN

    /** Which of the source instructions fused into the one at [position] can trap next: 0 for the first, 1 for the second. */
    private var fusedPart = 0
    private var access = FailedAccess.NONE
    private var accessBytes = 0
    private val jumpTables = ArrayList<Pair<Label, IntArray>>()

    private val asks = Array(forms.size) { position -> forms.instruction(position).ask(declarations, forms.helperCall(position)) }
    private val regions = function.exceptions?.regions.orEmpty()
    private val innermost = if (regions.isEmpty()) null else innermostRegions(regions, forms.size)
    private val landings = arrayOfNulls<Label>(regions.size)
    private val matchers = arrayOfNulls<Label>(regions.size)
    private val asides = ArrayList<Aside>()
    private val raised = ArrayList<Raised>()

    private val leaf = (0 until forms.size).none { position -> leavesFunction(position) }
    private val outgoingWords = maxOf(
        (0 until forms.size).maxOf { position -> outgoingWords(position) },
        regions.maxOfOrNull { region -> region.catches.maxOfOrNull { handler -> CATCH_WORDS + handler.fields } ?: 0 } ?: 0,
    )
    private val copiedRegisters = if (task.facts.holdsReferences && !leaf) registers.calleeSavedSlots else emptyList()
    private val handlerOffset = (outgoingWords + copiedRegisters.size + facts.frameSlots) * WORD_BYTES
    private val savedBytes = allocation.saved.size * WORD_BYTES
    private val frameBytes = run {
        val content = handlerOffset + if (regions.isEmpty()) 0 else HANDLER_WORDS * WORD_BYTES
        val beneath = WORD_BYTES + savedBytes
        (content + beneath + STACK_ALIGNMENT - 1) / STACK_ALIGNMENT * STACK_ALIGNMENT - beneath
    }

    private val weights = LongArray(facts.frameSlots)
    private var weight = 1L

    fun allocation(): SlotAllocation = allocateSlots(registers, weights, leaf)

    fun lower() {
        prologue()
        val depths = loopDepths()
        for (position in 0 until forms.size) {
            assembler.place(positions[position])
            this.position = position
            fusedPart = 0
            weight = 1L shl (depths[position].coerceAtMost(MAX_WEIGHTED_DEPTH) * LOOP_WEIGHT_SHIFT)
            lower(position)
        }
        assembler.place(positions[forms.size])
        weight = 1L
        for (aside in asides) {
            position = aside.position
            fusedPart = aside.fusedPart
            assembler.place(aside.label)
            aside.lower()
        }
        lowerHandlers()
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

    /** Whether the instruction at [position] can run anything besides its own code. */
    private fun leavesFunction(position: Int): Boolean = when (val instruction = forms.instruction(position)) {
        is AdminInstruction -> instruction.isCastJump
        is TableInstruction -> true
        is AggregateInstruction -> !instruction.staysInside
        is ControlInstruction.ReturnCall -> declarations.isImported(instruction.function)
        is ControlInstruction.FunctionReturn, ControlInstruction.Unreachable -> false
        is ControlInstruction -> true
        is MemoryInstruction -> asks[position] != null || instruction.bulk() != null
        is ReferenceInstruction.RefCastS, is ReferenceInstruction.RefTestS -> true
        is ReferenceInstruction.RefFuncS -> declarations.isImported(instruction.function)
        else -> false
    }

    private val AggregateInstruction.staysInside: Boolean
        get() = when (this) {
            is AggregateInstruction.StructGetS, is AggregateInstruction.StructGetSignedS, is AggregateInstruction.StructGetUnsignedS,
            is AggregateInstruction.StructGetStructGetS, is AggregateInstruction.LocalSetStructGetS,
            is AggregateInstruction.StructSetI, is AggregateInstruction.StructSetS, is AggregateInstruction.ArrayLenS,
            -> true
            else -> false
        }

    private fun outgoingWords(position: Int): Int {
        if (!leavesFunction(position)) return 0
        val instruction = forms.instruction(position)
        val call = forms.callSite(position)
        val tailCall = (instruction as? ControlInstruction)?.tailCallArguments()
        return when {
            call != null -> maxOf(call.type.parameters.size, call.type.results.size, task.facts.tailCallWords)
            tailCall != null -> maxOf(tailCall.size, results.size)
            instruction is ControlInstruction.Throw -> declarations.tagFieldCount(instruction.exceptionTag)
            else -> maxOf(asks[position]?.words?.size ?: 0, OBJECT_ACCESS_WORDS)
        }
    }

    // Slots and operands

    fun location(slot: Int): Location {
        weights[slot] += weight
        val register = allocation.register(slot)
        return if (register == SlotAllocation.NONE) {
            Location.Memory(registers.stackPointer, (outgoingWords + copiedRegisters.size + slot) * WORD_BYTES)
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
        if (regions.isNotEmpty()) {
            assembler.load(registers.result, context(NativeAbi.HANDLER))
            assembler.store(handler(OUTER_HANDLER), registers.result)
        }

        repeat(parameters.size) { index ->
            val to = location(index)
            if (to is Location.Register) {
                assembler.load(to.code, incoming(index))
            } else {
                assembler.load(registers.result, incoming(index))
                assembler.store(to, registers.result)
            }
        }
        for (slot in parameters.size until facts.frameSlots) {
            if (facts.localType(slot) != TypeWord.Absent) put(Operand.Immediate(facts.initialValues[slot]), location(slot))
        }
    }

    private fun returnFrom(values: List<Operand>) {
        if (values.size == 1) {
            load(registers.result, values[0], wide = true)
        } else {
            values.forEachIndexed { index, value -> put(value, incoming(index)) }
        }
        releaseFrame(allocation.saved, frameBytes)
        assembler.ret()
    }

    /** Where to jump to leave with [code], or with the code already in the result register if it is [NativeAbi.PENDING_EXCEPTION]. */
    fun trap(code: Int): Label = when {
        options.traceable -> Label().also { label ->
            val frame = if (position == NOT_BEGUN) unbegunFrameBytes(savedBytes) else savedBytes + frameBytes
            tracedTraps += TracedTrap(label, code, position, fusedPart, frame, access, accessBytes)
        }
        code == NativeAbi.PENDING_EXCEPTION -> exits.plain
        else -> traps[code] ?: Label().also { label -> traps[code] = label }
    }

    private class TracedTrap(
        val label: Label,
        val code: Int,
        val position: Int,
        val fusedPart: Int,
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
        task.traceSites?.add(assembler.size, function.index.index, TraceSites.position(trap.position, trap.fusedPart), trap.frameBytes, trap.access)
    }

    /** Notes that the code so far ends in a call to a generated function. */
    protected fun recordCall() {
        task.traceSites?.add(assembler.size, function.index.index, TraceSites.position(position, fusedPart), savedBytes + frameBytes, FailedAccess.NONE)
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
            is ReferenceInstruction -> lowerReference(instruction)
            is AggregateInstruction -> asks[position]?.let(::request) ?: lowerObjectAccess(instruction)
            is TableInstruction -> request(checkNotNull(asks[position]))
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
            is AdminInstruction.JumpOnNullI -> branchOnNull(immediate(instruction.operand), isNull = true, positions[instruction.target.index])
            is AdminInstruction.JumpOnNullS -> branchOnNull(slot(instruction.operandSlot), isNull = true, positions[instruction.target.index])
            is AdminInstruction.JumpOnNonNullI -> branchOnNull(immediate(instruction.operand), isNull = false, positions[instruction.target.index])
            is AdminInstruction.JumpOnNonNullS -> branchOnNull(slot(instruction.operandSlot), isNull = false, positions[instruction.target.index])
            is AdminInstruction.JumpOnCastI -> branchOnCast(immediate(instruction.operand), instruction.typeTest, holds = true, instruction.target)
            is AdminInstruction.JumpOnCastS -> branchOnCast(slot(instruction.operandSlot), instruction.typeTest, holds = true, instruction.target)
            is AdminInstruction.JumpOnCastFailI -> branchOnCast(immediate(instruction.operand), instruction.typeTest, holds = false, instruction.target)
            is AdminInstruction.JumpOnCastFailS -> branchOnCast(slot(instruction.operandSlot), instruction.typeTest, holds = false, instruction.target)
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
            is ControlInstruction.CallRefS -> lowerCall(checkNotNull(forms.callSite(position))) { site -> callReference(slot(instruction.functionSlot), site) }
            is ControlInstruction.ReturnCall -> tailCall(instruction)
            is ControlInstruction.ReturnCallIndirectI ->
                tailCall(instruction, immediate(instruction.elementIndex), HelperRequest(HelperOperation.CALL_INDIRECT, instruction.table.index, instruction.type.index))
            is ControlInstruction.ReturnCallIndirectS ->
                tailCall(instruction, slot(instruction.elementIndexSlot), HelperRequest(HelperOperation.CALL_INDIRECT, instruction.table.index, instruction.type.index))
            is ControlInstruction.ReturnCallRefS -> tailCall(instruction, slot(instruction.functionSlot), HelperRequest(HelperOperation.CALL_REFERENCE))
            is ControlInstruction.Throw -> {
                val fields = declarations.tagFieldCount(instruction.exceptionTag)
                val words = List(fields) { field -> slot(instruction.firstPayloadSlot + field) }
                request(Ask(HelperRequest(HelperOperation.THROW, instruction.exceptionTag.index, fields), words))
            }
            is ControlInstruction.ThrowRefS -> request(Ask(HelperOperation.THROW_REFERENCE, listOf(slot(instruction.exceptionSlot)), null))
        }
    }

    /** [call] leaves a single result in the result register, and several where the arguments were. */
    private inline fun lowerCall(
        site: CallSite,
        call: (CallSite) -> Unit,
    ) {
        site.arguments().forEachIndexed { index, argument -> put(argument, outgoing(index)) }
        val resultCount = site.type.results.size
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
            arm()
            assembler.call(task.functions[target.index - declarations.importedFunctionCount])
            recordCall()
            disarm()
        }
    }

    private fun callThroughHelper(
        operation: Int,
        site: CallSite,
    ) {
        help(operation)
        if (site.type.results.size == 1) assembler.load(registers.result, outgoing(0))
    }

    private fun callIndirect(
        element: Operand,
        table: TableIndex,
        site: CallSite,
    ) {
        val request = HelperRequest(HelperOperation.CALL_INDIRECT, table.index, site.typeIndex.index)
        callFound(element, request, site)
    }

    private fun callReference(
        reference: Operand,
        site: CallSite,
    ) = callFound(reference, HelperRequest(HelperOperation.CALL_REFERENCE), site)

    /** Calls what [target] picks, directly if it is this module's and through the helper with [request] if not. */
    private fun callFound(
        target: Operand,
        request: HelperRequest,
        site: CallSite,
    ) {
        val throughHelper = Label()
        val done = Label()
        if (canFind(request)) {
            arm()
            find(target, request, throughHelper)
            callAddress()
            recordCall()
            disarm()
            assembler.jump(done)
            assembler.place(throughHelper)
            disarm()
        }
        load(registers.result, target, wide = request.operation == HelperOperation.CALL_REFERENCE)
        assembler.store(context(NativeAbi.CALL_TARGET), registers.result)
        callThroughHelper(task.requests.operation(request), site)
        assembler.place(done)
    }

    private fun canFind(request: HelperRequest) = request.operation == HelperOperation.CALL_REFERENCE || request.first == 0

    /** Leaves the code of the function that [target] picks in the result register, or jumps to [otherwise]. */
    private fun find(
        target: Operand,
        request: HelperRequest,
        otherwise: Label,
    ) {
        if (request.operation == HelperOperation.CALL_REFERENCE) {
            findFunction(target, otherwise)
        } else {
            findTableElement(target, request.second, otherwise)
        }
    }

    /**
     * The arguments go where this function's own came from, which every caller in a module that makes tail calls leaves
     * large enough. The callee then returns to this function's caller.
     */
    private fun tailCall(instruction: ControlInstruction.ReturnCall) {
        if (declarations.isImported(instruction.function)) return tailCallThroughHelper(instruction, instruction.function.index)
        checkNotNull(instruction.tailCallArguments()).forEachIndexed { index, argument -> put(argument, incoming(index)) }
        releaseFrame(allocation.saved, frameBytes)
        assembler.jump(task.functions[instruction.function.index - declarations.importedFunctionCount])
    }

    private fun tailCall(
        instruction: ControlInstruction,
        target: Operand,
        request: HelperRequest,
    ) {
        val throughHelper = Label()
        if (canFind(request)) {
            checkNotNull(instruction.tailCallArguments()).forEachIndexed { index, argument -> put(argument, incoming(index)) }
            find(target, request, throughHelper)
            releaseFrame(allocation.saved, frameBytes)
            jumpToAddress()
        }
        assembler.place(throughHelper)
        load(registers.result, target, wide = request.operation == HelperOperation.CALL_REFERENCE)
        assembler.store(context(NativeAbi.CALL_TARGET), registers.result)
        tailCallThroughHelper(instruction, task.requests.operation(request))
    }

    /** An ordinary call and then a return, so a cycle of these between modules does use up the stack. */
    private fun tailCallThroughHelper(
        instruction: ControlInstruction,
        operation: Int,
    ) {
        checkNotNull(instruction.tailCallArguments()).forEachIndexed { index, argument -> put(argument, outgoing(index)) }
        help(operation)
        assembler.load(registers.result, outgoing(0))
        if (results.size > 1) {
            repeat(results.size) { index ->
                assembler.load(registers.result, outgoing(index))
                assembler.store(incoming(index), registers.result)
            }
        }
        releaseFrame(allocation.saved, frameBytes)
        assembler.ret()
    }

    /** Has [lower] emit what is at [label] after the rest of the function, as it seldom runs. */
    protected fun aside(
        label: Label,
        lower: () -> Unit,
    ) {
        asides += Aside(label, position, fusedPart, lower)
    }

    private class Aside(
        val label: Label,
        val position: Int,
        val fusedPart: Int,
        val lower: () -> Unit,
    )

    // The helper

    private fun request(ask: Ask) {
        ask.words.forEachIndexed { index, word -> put(word, outgoing(index)) }
        help(task.requests.operation(ask.request))
        if (ask.destination != null) {
            assembler.load(registers.result, outgoing(0))
            store(ask.destination, registers.result)
        }
    }

    private fun help(
        operation: Int,
        failed: Label = failed(),
    ) {
        copiedRegisters.forEachIndexed { index, register -> assembler.store(outgoing(outgoingWords + index), register) }
        callHelper(operation, failed)
    }

    /** Where to go when the helper returns anything but [NativeAbi.OK]. */
    private fun failed(): Label {
        val region = region()
        return when {
            region >= 0 -> Label().also { label -> raised += Raised(label, region, position) }
            options.traceable -> trap(NativeAbi.PENDING_EXCEPTION)
            else -> exits.raised
        }
    }

    // Exceptions

    /** The innermost try block around the instruction being lowered, or -1. A tail call has left them all. */
    private fun region(): Int {
        if (innermost == null || (forms.instruction(position) as? ControlInstruction)?.tailCallArguments() != null) return NO_REGION
        return innermost[position]
    }

    private val ExceptionCatch.fields: Int
        get() = if (tag == null) 0 else payloadSlots.size - if (exceptionReference) 1 else 0

    private class Raised(
        val label: Label,
        val region: Int,
        val position: Int,
    )

    private fun handler(word: Int) = Location.Memory(registers.stackPointer, handlerOffset + word * WORD_BYTES)

    /** Makes the try block around a call to generated code the one that an exception out of it goes to. */
    private fun arm() {
        val region = region()
        if (region < 0) return
        val landing = landings[region] ?: Label().also { label -> landings[region] = label }
        assembler.addressOf(registers.result, landing)
        assembler.store(handler(RESUME_ADDRESS), registers.result)
        assembler.addImmediate(registers.result, registers.stackPointer, handlerOffset.toLong())
        assembler.store(context(NativeAbi.HANDLER), registers.result)
    }

    /** Undoes [arm], preserving the result register. */
    private fun disarm() {
        if (region() < 0) return
        assembler.load(registers.scratch, handler(OUTER_HANDLER))
        assembler.store(context(NativeAbi.HANDLER), registers.scratch)
    }

    private fun matcher(region: Int): Label = matchers[region] ?: Label().also { label -> matchers[region] = label }

    private fun lowerHandlers() {
        for (site in raised) {
            assembler.place(site.label)
            branchOnResult(NativeAbi.THROWN, holds = true, matcher(site.region))
            position = site.position
            assembler.jump(trap(NativeAbi.PENDING_EXCEPTION))
        }
        landings.forEachIndexed { region, landing ->
            if (landing != null) {
                assembler.place(landing)
                assembler.load(registers.result, context(NativeAbi.HANDLER))
                assembler.addImmediate(registers.stackPointer, registers.result, -handlerOffset.toLong())
                assembler.load(registers.result, handler(OUTER_HANDLER))
                assembler.store(context(NativeAbi.HANDLER), registers.result)
                assembler.jump(matcher(region))
            }
        }
        // A region's parent comes before it.
        for (region in regions.indices.reversed()) matchers[region]?.let { label -> lowerMatcher(regions[region], label) }
    }

    /** Goes to the first handler of [region] that takes the exception being thrown, or on to the region outside it. */
    private fun lowerMatcher(
        region: ExceptionRegion,
        entry: Label,
    ) {
        assembler.place(entry)
        for (handler in region.catches) {
            val next = Label()
            val request = HelperRequest(HelperOperation.CATCH, handler.tag?.index ?: HelperOperation.ANY_TAG, handler.fields)
            help(task.requests.operation(request), exits.plain)
            assembler.load(registers.result, outgoing(0))
            branchOnResult(0, holds = true, next)
            for (field in 0 until handler.fields) {
                assembler.load(registers.result, outgoing(CATCH_WORDS + field))
                store(handler.payloadSlots[field], registers.result)
            }
            if (handler.exceptionReference) {
                assembler.load(registers.result, outgoing(1))
                store(handler.payloadSlots.last(), registers.result)
            }
            assembler.jump(positions[handler.target.index])
            assembler.place(next)
        }
        val parent = region.parent
        if (parent != null) return assembler.jump(matcher(parent))
        assembler.movImmediate(registers.result, NativeAbi.THROWN.toLong())
        assembler.jump(exits.raised)
    }

    // References

    private fun branchOnNull(
        reference: Operand,
        isNull: Boolean,
        target: Label,
    ) = branchOnTag(reference, RV_TYPE_NULL.toInt(), isNull, target)

    private fun branchOnCast(
        reference: Operand,
        type: TypeWord,
        holds: Boolean,
        target: InstructionIndex,
    ) {
        val done = Label()
        testType(reference, type, if (holds) positions[target.index] else done, if (holds) done else positions[target.index])
        assembler.place(done)
    }

    /** Jumps to [holds] or [fails]. */
    private fun testType(
        reference: Operand,
        type: TypeWord,
        holds: Label,
        fails: Label,
    ) {
        val request = typeTest(HelperOperation.REFERENCE_TEST, type)
        val unknown = Label()
        testObject(reference, task.requests.index(request), type.isNullable, holds, fails, unknown)
        aside(unknown) {
            request(Ask(request, listOf(reference)))
            assembler.load(registers.result, outgoing(0))
            branchOnResult(0, holds = true, fails)
            assembler.jump(holds)
        }
    }

    /** Goes on only if [reference] has [type]. */
    private fun cast(
        reference: Int,
        type: TypeWord,
    ) {
        val request = typeTest(HelperOperation.REFERENCE_CAST, type)
        val holds = Label()
        val unproven = Label()
        testObject(slot(reference), task.requests.index(request), type.isNullable, holds, unproven, unproven)
        aside(unproven) {
            request(Ask(request, listOf(slot(reference))))
            assembler.jump(holds)
        }
        assembler.place(holds)
    }

    /** Puts one in [destination] if [branches] jumps to the label it is given, and zero if it does not. */
    private inline fun storeWhether(
        destination: Int,
        branches: (Label) -> Unit,
    ) {
        val holds = Label()
        val done = Label()
        branches(holds)
        put(Operand.Immediate(0), location(destination))
        assembler.jump(done)
        assembler.place(holds)
        put(Operand.Immediate(1), location(destination))
        assembler.place(done)
    }

    private fun lowerReference(instruction: ReferenceInstruction) {
        when (instruction) {
            is ReferenceInstruction.RefNullS -> put(Operand.Immediate(RV_NULL), location(instruction.destinationSlot))
            is ReferenceInstruction.RefIsNullS -> storeWhether(instruction.destinationSlot) { holds ->
                branchOnNull(slot(instruction.valueSlot), isNull = true, holds)
            }
            is ReferenceInstruction.RefAsNonNullS -> {
                branchOnNull(slot(instruction.valueSlot), isNull = true, trap(NativeAbi.NULL_REFERENCE))
                copy(instruction.destinationSlot, slot(instruction.valueSlot))
            }
            is ReferenceInstruction.RefEqSs -> storeWhether(instruction.destinationSlot) { holds ->
                val first = slot(instruction.reference1Slot)
                val second = slot(instruction.reference2Slot)
                val differ = Label()
                branchOnComparison(ConditionForm.Compare(NumberType.I64, Comparison.Eq, first, second), holds = true, holds)
                // The null references of different types are different words.
                branchOnNull(first, isNull = false, differ)
                branchOnNull(second, isNull = true, holds)
                assembler.place(differ)
            }
            is ReferenceInstruction.RefFuncS -> {
                val own = instruction.function.index - declarations.importedFunctionCount
                if (own < 0) {
                    request(Ask(HelperRequest(HelperOperation.FUNCTION_REFERENCE, instruction.function.index), emptyList(), instruction.destinationSlot))
                } else {
                    val target = target(instruction.destinationSlot)
                    assembler.load(target, context(NativeAbi.FIRST_FUNCTION))
                    assembler.addImmediate(target, target, own.toLong() shl RV_SHIFT_BITS)
                    store(instruction.destinationSlot, target)
                }
            }
            is ReferenceInstruction.RefCastS -> {
                cast(instruction.referenceSlot, instruction.typeTest)
                copy(instruction.destinationSlot, slot(instruction.referenceSlot))
            }
            is ReferenceInstruction.RefTestS -> {
                val fails = Label()
                storeWhether(instruction.destinationSlot) { holds ->
                    testType(slot(instruction.referenceSlot), instruction.typeTest, holds, fails)
                    assembler.place(fails)
                }
            }
        }
    }

    // Structs and arrays

    private fun lowerObjectAccess(instruction: AggregateInstruction) {
        when (val i = instruction) {
            is AggregateInstruction.StructGetS -> getField(i.addressSlot, i.fieldIndex, i.destinationSlot)
            is AggregateInstruction.StructGetSignedS -> getField(i.addressSlot, i.fieldIndex, i.destinationSlot, i.packedType, signed = true)
            is AggregateInstruction.StructGetUnsignedS -> getField(i.addressSlot, i.fieldIndex, i.destinationSlot, i.packedType, signed = false)
            is AggregateInstruction.StructGetStructGetS -> {
                assembler.load(registers.result, fieldOf(slot(i.addressSlot), i.firstFieldIndex))
                fusedPart = 1
                take(i.destinationSlot, fieldOfResult(i.secondFieldIndex, trap(NativeAbi.STRUCT_EXPECTED)))
            }
            is AggregateInstruction.RefCastStructGetS -> {
                cast(i.referenceSlot, i.typeTest)
                fusedPart = 1
                getField(i.referenceSlot, i.fieldIndex, i.destinationSlot)
            }
            is AggregateInstruction.LocalSetStructGetS -> {
                copy(i.localSlot, slot(i.sourceSlot))
                getField(i.sourceSlot, i.fieldIndex, i.destinationSlot)
            }
            is AggregateInstruction.StructSetI -> setField(i.addressSlot, i.fieldIndex, immediate(i.value))
            is AggregateInstruction.StructSetS -> setField(i.addressSlot, i.fieldIndex, slot(i.valueSlot))
            is AggregateInstruction.ArrayGetI -> getElement(i.addressSlot, immediate(i.field), i.destinationSlot)
            is AggregateInstruction.ArrayGetS -> getElement(i.addressSlot, slot(i.fieldSlot), i.destinationSlot)
            is AggregateInstruction.ArrayGetSignedI -> getElement(i.addressSlot, immediate(i.field), i.destinationSlot, i.packedType, signed = true)
            is AggregateInstruction.ArrayGetSignedS -> getElement(i.addressSlot, slot(i.fieldSlot), i.destinationSlot, i.packedType, signed = true)
            is AggregateInstruction.ArrayGetUnsignedI -> getElement(i.addressSlot, immediate(i.field), i.destinationSlot, i.packedType, signed = false)
            is AggregateInstruction.ArrayGetUnsignedS -> getElement(i.addressSlot, slot(i.fieldSlot), i.destinationSlot, i.packedType, signed = false)
            is AggregateInstruction.ArraySetIi -> setElement(i.addressSlot, immediate(i.field), immediate(i.value))
            is AggregateInstruction.ArraySetIs -> setElement(i.addressSlot, slot(i.fieldSlot), immediate(i.value))
            is AggregateInstruction.ArraySetSi -> setElement(i.addressSlot, immediate(i.field), slot(i.valueSlot))
            is AggregateInstruction.ArraySetSs -> setElement(i.addressSlot, slot(i.fieldSlot), slot(i.valueSlot))
            is AggregateInstruction.ArrayLenS -> {
                loadArrayLength(slot(i.addressSlot), trap(NativeAbi.ARRAY_EXPECTED))
                store(i.destinationSlot, registers.result)
            }
            else -> unsupported(instruction)
        }
    }

    private fun getField(
        struct: Int,
        field: Int,
        destination: Int,
        packed: PackedType? = null,
        signed: Boolean = false,
    ) = take(destination, fieldOf(slot(struct), field), packed, signed)

    private fun setField(
        struct: Int,
        field: Int,
        value: Operand,
    ) = storeObjectWord(fieldOf(slot(struct), field), value)

    private fun fieldOf(
        struct: Operand,
        field: Int,
    ): Location.Memory {
        load(registers.result, struct, wide = true)
        return fieldOfResult(field, trap(NativeAbi.STRUCT_EXPECTED))
    }

    private fun getElement(
        array: Int,
        index: Operand,
        destination: Int,
        packed: PackedType? = null,
        signed: Boolean = false,
    ) = atElement(HelperOperation.ARRAY_GET, listOf(slot(array), index)) { element -> take(destination, element, packed, signed) }

    private fun setElement(
        array: Int,
        index: Operand,
        value: Operand,
    ) = atElement(HelperOperation.ARRAY_SET, listOf(slot(array), index, value)) { element -> storeObjectWord(element, value) }

    /** Has the helper report what is wrong if there is no such element. The first two of [words] are the array and the index. */
    private inline fun atElement(
        operation: HelperOperation,
        words: List<Operand>,
        access: (Location.Memory) -> Unit,
    ) {
        val missing = Label()
        access(elementOf(words[0], words[1], missing))
        val done = Label()
        assembler.place(done)
        aside(missing) {
            request(Ask(operation, words, null))
            assembler.jump(done)
        }
    }

    /** Loads the word at [from], or its low bits only if it is [packed]. */
    private fun take(
        destination: Int,
        from: Location.Memory,
        packed: PackedType? = null,
        signed: Boolean = false,
    ) {
        val target = target(destination)
        if (packed == null) assembler.load(target, from) else loadPacked(target, from, packed, signed)
        store(destination, target)
    }

    private fun lowerVariable(instruction: VariableInstruction) {
        when (instruction) {
            is VariableInstruction.GlobalGetS -> {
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
        val ask = asks[position]
        when {
            ask != null -> request(ask)
            access != null -> lowerAccess(access)
            bulk != null -> lowerBulk(bulk)
            instruction is MemoryInstruction.MemorySizeS -> {
                loadMemoryPages(registers.result)
                store(instruction.destinationSlot, registers.result)
            }
            else -> unsupported(instruction)
        }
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

    /** Undoes [enterFrame], preserving the result register. */
    protected abstract fun releaseFrame(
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

    /**
     * Leaves the code of the function at [element] of the table mirror in the result register, or jumps to [otherwise]
     * unless it is there with type [type].
     */
    protected abstract fun findTableElement(
        element: Operand,
        type: Int,
        otherwise: Label,
    )

    /** Leaves the code of the function that [reference] is to in the result register, or jumps to [otherwise] unless it is one of the module's. */
    protected abstract fun findFunction(
        reference: Operand,
        otherwise: Label,
    )

    /** Calls the code whose address is in the result register. */
    protected abstract fun callAddress()

    protected abstract fun jumpToAddress()

    /** Jumps to [target] if the low byte of [reference] is [tag], or if it is not, as [holds] says. */
    protected abstract fun branchOnTag(
        reference: Operand,
        tag: Int,
        holds: Boolean,
        target: Label,
    )

    /** Jumps to [target] if the low half of the result register is [value], or if it is not, as [holds] says. */
    protected abstract fun branchOnResult(
        value: Int,
        holds: Boolean,
        target: Label,
    )

    /** The place of [field] in the struct that the result register refers to, or a jump to [otherwise] if it is not a struct. */
    protected abstract fun fieldOfResult(
        field: Int,
        otherwise: Label,
    ): Location.Memory

    /** The place of the element at [index] of [array], or a jump to [otherwise] if there is none. */
    protected abstract fun elementOf(
        array: Operand,
        index: Operand,
        otherwise: Label,
    ): Location.Memory

    /** Leaves the length of [array] in the result register, or jumps to [otherwise] if it is not an array. */
    protected abstract fun loadArrayLength(
        array: Operand,
        otherwise: Label,
    )

    /** Stores [value] where [fieldOfResult] or [elementOf] said. */
    protected abstract fun storeObjectWord(
        to: Location.Memory,
        value: Operand,
    )

    /**
     * Jumps to [holds] or [fails] as [NativeAbi.TYPE_TESTS] has it for the request at [test], and to [unknown] if that does
     * not say. Null passes if [nullable].
     */
    protected abstract fun testObject(
        reference: Operand,
        test: Int,
        nullable: Boolean,
        holds: Label,
        fails: Label,
        unknown: Label,
    )

    protected abstract fun loadPacked(
        register: Int,
        from: Location.Memory,
        packed: PackedType,
        signed: Boolean,
    )

    /** Asks the helper for [operation], with the outgoing area as its words, and jumps to [failed] with what it returns if that is not [NativeAbi.OK]. */
    protected abstract fun callHelper(
        operation: Int,
        failed: Label,
    )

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

        private const val NO_REGION = -1

        // A handler, as NativeAbi.HANDLER describes it.
        private const val OUTER_HANDLER = 0
        private const val RESUME_ADDRESS = 1
        private const val HANDLER_WORDS = 2

        // What HelperOperation.CATCH returns before the fields.
        private const val CATCH_WORDS = 2

        // The most that one get, set or cast passes.
        private const val OBJECT_ACCESS_WORDS = 3
        private const val MAX_WEIGHTED_DEPTH = 6
        private const val LOOP_WEIGHT_SHIFT = 3
    }
}

internal const val WORD_BYTES = 8
internal const val WORD_SHIFT = 3
internal const val STACK_ALIGNMENT = 16
