package io.github.charlietap.chasm.compiler.backend.x64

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
import io.github.charlietap.chasm.compiler.backend.analysis.form.MemoryOperation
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
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ValueType

/**
 * Lowers one function, an instruction at a time, with RAX, RCX, RDX, XMM0 and XMM1 as scratch between instructions.
 *
 * A frame holds, from the stack pointer up: the area for arguments and results of calls it makes, its slots, the
 * registers it saved, the return address, and then its caller's argument area, which is where its own results go. An i32
 * or f32 slot defines only its low 32 bits.
 */
internal class FunctionLowerer(
    val assembler: Assembler,
    private val forms: InstructionForms,
    private val functions: List<Label>,
    private val exits: Exits,
    private val indirectCalls: IndirectCalls,
    private val options: LoweringOptions,
    private val allocation: SlotAllocation,
    private val traceSites: TraceSites.Builder? = null,
) {
    val unsupported = HashMap<String, Int>()

    private val function = forms.function
    private val declarations = forms.declarations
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

    fun allocation(): SlotAllocation = allocateSlots(weights, leaf)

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
                assembler.movImmediate(RAX, code.toLong())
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
            Location.Memory(RSP, (outgoingWords + slot) * WORD_BYTES)
        } else {
            Location.Register(register)
        }
    }

    private fun outgoing(index: Int) = Location.Memory(RSP, index * WORD_BYTES)

    private fun incoming(index: Int) = Location.Memory(RSP, frameBytes + savedBytes + WORD_BYTES + index * WORD_BYTES)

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
        return if (register == SlotAllocation.NONE || operand is Operand.Slot && operand.slot == slot) RAX else register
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
            operand is Operand.Immediate && to is Location.Memory && operand.bits in INT_RANGE -> {
                assembler.op(0xC7, 0, to, wide = true)
                assembler.int(operand.bits.toInt())
            }
            to is Location.Register -> load(to.code, operand, wide = true)
            else -> {
                val from = (operand as? Operand.Slot)?.let { source -> location(source.slot) }
                if (from is Location.Register) {
                    assembler.store(to, from.code)
                } else {
                    load(RAX, operand, wide = true)
                    assembler.store(to, RAX)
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
        // The slot whose value now lives in RCX because its own was overwritten to break a cycle.
        var displaced = SlotAllocation.NONE
        while (pendingTo.isNotEmpty()) {
            val ready = pendingTo.indices.firstOrNull { index ->
                pendingFrom.none { source -> source is Operand.Slot && source.slot != displaced && source.slot == pendingTo[index] }
            }
            if (ready == null) {
                check(displaced == SlotAllocation.NONE || pendingFrom.none { (it as? Operand.Slot)?.slot == displaced }) { "nested copy cycle" }
                displaced = pendingTo[0]
                assembler.load(RCX, location(displaced))
                continue
            }
            val source = pendingFrom[ready]
            if (source is Operand.Slot && source.slot == displaced) {
                store(pendingTo[ready], RCX)
            } else {
                copy(pendingTo[ready], source)
            }
            pendingTo.removeAt(ready)
            pendingFrom.removeAt(ready)
        }
    }

    // Entry, exit and traps

    private fun prologue() {
        allocation.saved.forEach(assembler::push)
        assembler.load(RAX, Location.Register(RSP))
        if (frameBytes > 0) assembler.arithmeticImmediate(SUB_EXTENSION, Location.Register(RAX), frameBytes, wide = true)
        // Checked before the frame is touched, however large it is.
        assembler.op(CMP, RAX, context(NativeAbi.STACK_LIMIT), wide = true)
        assembler.jumpIf(Condition.BELOW, trap(NativeAbi.CALL_STACK_EXHAUSTED))
        assembler.load(RSP, Location.Register(RAX))

        parameters.indices.forEach { index ->
            val to = location(index)
            if (to is Location.Register) {
                assembler.load(to.code, incoming(index))
            } else {
                assembler.load(RAX, incoming(index))
                assembler.store(to, RAX)
            }
        }
        for (slot in parameters.size until facts.frameSlots) {
            if (facts.localTypes[slot] != null) put(Operand.Immediate(facts.initialValues[slot]), location(slot))
        }
    }

    private fun returnFrom(values: List<Operand>) {
        if (values.size == 1) {
            load(RAX, values[0], wide = true)
        } else {
            values.forEachIndexed { index, value -> put(value, incoming(index)) }
        }
        if (frameBytes > 0) assembler.arithmeticImmediate(ADD_EXTENSION, Location.Register(RSP), frameBytes, wide = true)
        allocation.saved.reversed().forEach(assembler::pop)
        assembler.ret()
    }

    /** Where to jump to leave with [code], or with the code already in EAX if it is [NativeAbi.PENDING_EXCEPTION]. */
    fun trap(code: Int): Label = when {
        options.traceable -> Label().also { label ->
            val frame = if (position == NOT_BEGUN) savedBytes else savedBytes + frameBytes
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

    /** The checks of a load or store leave the end of its range in RCX, and those of a bulk operation in RAX with its length in RDX. */
    private fun lowerTracedTrap(trap: TracedTrap) {
        assembler.place(trap.label)
        when (trap.access) {
            FailedAccess.NONE -> Unit
            FailedAccess.READ, FailedAccess.WRITE -> {
                assembler.store(context(NativeAbi.FAILED_END), RCX)
                assembler.movImmediate(RDX, trap.accessBytes.toLong())
                assembler.store(context(NativeAbi.FAILED_BYTES), RDX)
            }
            FailedAccess.COPY_SOURCE, FailedAccess.COPY_DESTINATION, FailedAccess.FILL -> {
                assembler.store(context(NativeAbi.FAILED_END), RAX)
                assembler.store(context(NativeAbi.FAILED_BYTES), RDX)
            }
        }
        if (trap.code != NativeAbi.PENDING_EXCEPTION) assembler.movImmediate(RAX, trap.code.toLong())
        assembler.call(exits.traced)
        traceSites?.add(assembler.size, function.index.index, trap.position, trap.frameBytes, trap.access)
    }

    private fun recordCall() {
        traceSites?.add(assembler.size, function.index.index, position, savedBytes + frameBytes, FailedAccess.NONE)
    }

    private inline fun <T> accessing(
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
            is AdminInstruction.JumpIfS -> {
                compareWithZero(slot(instruction.operandSlot), wide = false)
                assembler.jumpIf(Condition.NOT_EQUAL, positions[instruction.target.index])
            }
            is AdminInstruction.JumpIfZeroS -> {
                compareWithZero(slot(instruction.operandSlot), wide = false)
                assembler.jumpIf(Condition.EQUAL, positions[instruction.target.index])
            }
            is AdminInstruction.JumpIfCopyI -> if (instruction.operand.toInt() != 0) {
                copy(instruction.destinationSlot, slot(instruction.sourceSlot))
                assembler.jump(positions[instruction.target.index])
            }
            is AdminInstruction.JumpIfCopyS -> {
                val skip = Label()
                compareWithZero(slot(instruction.operandSlot), wide = false)
                assembler.jumpIf(Condition.EQUAL, skip)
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
        if (options.interruptible) {
            assembler.load(RAX, context(NativeAbi.INTERRUPT), wide = true)
            assembler.arithmeticImmediate(CMP_EXTENSION, Location.Memory(RAX, 0), 0, wide = false)
            assembler.jumpIf(Condition.NOT_EQUAL, trap(NativeAbi.INTERRUPTED))
        }
        if (options.meterFuel) {
            assembler.arithmeticImmediate(SUB_EXTENSION, context(NativeAbi.FUEL), 1, wide = true)
            assembler.jumpIf(Condition.BELOW, trap(NativeAbi.FUEL_EXHAUSTED))
        }
    }

    private fun branch(
        condition: NumericCondition,
        holds: Boolean,
        target: Label,
    ) {
        when (val form = condition.form()) {
            is ConditionForm.And -> {
                load(RAX, form.left, wide = false)
                val right = readable(form.right, RCX, wide = false)
                assembler.op(TEST, RAX, right)
                assembler.jumpIf(if (holds) Condition.NOT_EQUAL else Condition.EQUAL, target)
            }
            is ConditionForm.Compare -> branchOnComparison(form, holds, target)
        }
    }

    private fun jumpTable(instruction: AdminInstruction.JumpTableS) {
        val cases = instruction.targets.size - 1
        val table = Label()
        load(RAX, slot(instruction.operandSlot), wide = false)
        assembler.arithmeticImmediate(CMP_EXTENSION, Location.Register(RAX), cases, wide = false)
        assembler.jumpIf(Condition.ABOVE_OR_EQUAL, positions[instruction.targets.last()])
        assembler.leaRelative(RCX, table)
        assembler.op(MOVSXD, RAX, Location.Memory(RCX, 0, index = RAX, scale = 2), wide = true)
        assembler.op(ADD, RAX, Location.Register(RCX), wide = true)
        assembler.op(INDIRECT, INDIRECT_JUMP, Location.Register(RAX))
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

    /** [call] leaves a single result in RAX, and several where the arguments were. */
    private inline fun lowerCall(
        site: CallSite,
        call: (CallSite) -> Unit,
    ) {
        if (holdsReferences(site.type)) unsupported(REFERENCES)
        site.arguments().forEachIndexed { index, argument -> put(argument, outgoing(index)) }
        val resultCount = site.type.results.types.size
        call(site)
        if (resultCount == 1) {
            store(site.resultBase, RAX)
        } else {
            repeat(resultCount) { index ->
                assembler.load(RAX, outgoing(index))
                store(site.resultBase + index, RAX)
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
            assembler.call(functions[target.index - declarations.importedFunctionCount])
            recordCall()
        }
    }

    private fun callThroughHelper(
        operation: Int,
        site: CallSite,
    ) {
        callHelper(operation)
        if (site.type.results.types.size == 1) assembler.load(RAX, outgoing(0))
    }

    private fun callIndirect(
        element: Operand,
        table: TableIndex,
        site: CallSite,
    ) {
        val throughHelper = Label()
        val done = Label()
        if (table.index == 0) {
            load(RAX, element, wide = false)
            assembler.op(CMP, RAX, context(NativeAbi.TABLE_SIZE), wide = true)
            assembler.jumpIf(Condition.ABOVE_OR_EQUAL, throughHelper)
            assembler.op(SHIFT_IMMEDIATE, SHL, Location.Register(RAX), wide = true)
            assembler.byte(TABLE_ELEMENT_SHIFT)
            assembler.op(ADD, RAX, context(NativeAbi.TABLE), wide = true)
            assembler.arithmeticImmediate(CMP_EXTENSION, Location.Memory(RAX, WORD_BYTES), site.typeIndex.index, wide = true)
            assembler.jumpIf(Condition.NOT_EQUAL, throughHelper)
            assembler.op(INDIRECT, INDIRECT_CALL, Location.Memory(RAX, 0))
            recordCall()
            assembler.jump(done)
        }
        assembler.place(throughHelper)
        load(RAX, element, wide = false)
        assembler.store(context(NativeAbi.INDIRECT_ELEMENT), RAX)
        callThroughHelper(indirectCalls.operation(table.index, site.typeIndex.index), site)
        assembler.place(done)
    }

    private fun callHelper(operation: Int) {
        assembler.load(RDI, Location.Register(RBX))
        assembler.movImmediate(RSI, operation.toLong())
        assembler.load(RDX, Location.Register(RSP))
        assembler.op(INDIRECT, INDIRECT_CALL, context(NativeAbi.HELPER))
        assembler.op(TEST, RAX, Location.Register(RAX))
        assembler.jumpIf(Condition.NOT_EQUAL, trap(NativeAbi.PENDING_EXCEPTION))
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

    private fun lowerSelect(form: SelectForm) {
        load(RAX, form.second, wide = true)
        load(RCX, form.first, wide = true)
        when (val condition = form.condition) {
            is Operand.Slot -> compareWithZero(condition, wide = false)
            is Operand.Immediate -> {
                load(RDX, condition, wide = false)
                assembler.op(TEST, RDX, Location.Register(RDX))
            }
        }
        assembler.op(CMOV or Condition.NOT_EQUAL, RAX, Location.Register(RCX), wide = true, map = Assembler.MAP_0F)
        store(form.destination, RAX)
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
                assembler.load(RAX, context(NativeAbi.MEMORY_BYTES))
                assembler.op(SHIFT_IMMEDIATE, SHR, Location.Register(RAX), wide = true)
                assembler.byte(PAGE_SHIFT)
                store(instruction.destinationSlot, RAX)
            }
            instruction is MemoryInstruction.MemoryGrowI -> grow(Operand.Immediate(instruction.pagesToAdd.toLong()), instruction.destinationSlot)
            instruction is MemoryInstruction.MemoryGrowS -> grow(slot(instruction.pagesToAddSlot), instruction.destinationSlot)
            else -> unsupported(instruction)
        }
    }

    // The functions called here preserve no argument register, but one that calls out keeps nothing in those.
    private fun lowerBulk(bulk: BulkMemory) {
        when (bulk) {
            is BulkMemory.Copy -> {
                load(RDX, bulk.count, wide = false)
                // The interpreter also reports the source when both ranges are outside.
                accessing(FailedAccess.COPY_SOURCE) { rangeAddress(RSI, bulk.sourceOffset) }
                accessing(FailedAccess.COPY_DESTINATION) { rangeAddress(RDI, bulk.destinationOffset) }
                assembler.op(INDIRECT, INDIRECT_CALL, context(NativeAbi.MEMMOVE))
            }
            is BulkMemory.Fill -> {
                load(RDX, bulk.count, wide = false)
                accessing(FailedAccess.FILL) { rangeAddress(RDI, bulk.offset) }
                load(RSI, bulk.value, wide = false)
                assembler.op(INDIRECT, INDIRECT_CALL, context(NativeAbi.MEMSET))
            }
        }
    }

    /** Puts [offset]'s address in [register] after trapping unless the RDX bytes from there are all inside the memory. */
    private fun rangeAddress(
        register: Int,
        offset: Operand,
    ) {
        load(register, offset, wide = false)
        assembler.op(LEA, RAX, Location.Memory(register, 0, index = RDX), wide = true)
        assembler.op(CMP, RAX, context(NativeAbi.MEMORY_BYTES), wide = true)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        assembler.op(ADD, register, Location.Register(R15), wide = true)
    }

    private fun grow(
        pages: Operand,
        destination: Int,
    ) {
        put(pages, outgoing(0))
        callHelper(NativeAbi.MEMORY_GROW)
        assembler.load(RAX, outgoing(0))
        store(destination, RAX)
    }

    /** Leaves the access's address in the returned location after trapping if any byte of it is outside the memory. */
    private fun checkedAddress(access: MemoryAccess): Location.Memory {
        load(RAX, access.address, wide = false)
        val offset = access.offset.toLong() and UNSIGNED_INT
        val end = offset + access.operation.width
        var displacement = offset.toInt()
        if (end <= Int.MAX_VALUE) {
            assembler.op(LEA, RCX, Location.Memory(RAX, end.toInt()), wide = true)
        } else {
            assembler.movImmediate(RCX, offset)
            assembler.op(ADD, RAX, Location.Register(RCX), wide = true)
            assembler.op(LEA, RCX, Location.Memory(RAX, access.operation.width), wide = true)
            displacement = 0
        }
        assembler.op(CMP, RCX, context(NativeAbi.MEMORY_BYTES), wide = true)
        assembler.jumpIf(Condition.ABOVE, trap(NativeAbi.MEMORY_OUT_OF_BOUNDS))
        return Location.Memory(R15, displacement, index = RAX)
    }

    private fun lowerAccess(access: MemoryAccess) {
        val operation = access.operation
        val from = accessing(if (access.value == null) FailedAccess.READ else FailedAccess.WRITE, operation.width) { checkedAddress(access) }
        val value = access.value
        if (value != null) {
            val register = (value as? Operand.Slot)?.let { slot -> allocation.register(slot.slot) }
            val source = if (register == null || register == SlotAllocation.NONE) {
                RDX.also { load(RDX, value, wide = operation.width == Long.SIZE_BYTES) }
            } else {
                weights[value.slot] += weight
                register
            }
            when (operation.width) {
                1 -> assembler.op(0x88, source, from, byteRegister = true)
                2 -> assembler.op(0x89, source, from, prefix = 0x66)
                else -> assembler.store(from, source, wide = operation.width == Long.SIZE_BYTES)
            }
            return
        }
        val target = target(access.destination)
        val wide = operation.type == NumberType.I64 && operation.signed
        when (operation) {
            MemoryOperation.I32Load8S, MemoryOperation.I64Load8S -> assembler.op(0xBE, target, from, wide, map = Assembler.MAP_0F)
            MemoryOperation.I32Load8U, MemoryOperation.I64Load8U -> assembler.op(0xB6, target, from, map = Assembler.MAP_0F)
            MemoryOperation.I32Load16S, MemoryOperation.I64Load16S -> assembler.op(0xBF, target, from, wide, map = Assembler.MAP_0F)
            MemoryOperation.I32Load16U, MemoryOperation.I64Load16U -> assembler.op(0xB7, target, from, map = Assembler.MAP_0F)
            MemoryOperation.I64Load32S -> assembler.op(MOVSXD, target, from, wide = true)
            else -> assembler.load(target, from, wide = operation.width == Long.SIZE_BYTES)
        }
        store(access.destination, target)
    }

    fun compareWithZero(
        operand: Operand,
        wide: Boolean,
    ) {
        val location = readable(operand, RAX, wide)
        if (location is Location.Register) {
            assembler.op(TEST, location.code, location, wide)
        } else {
            assembler.arithmeticImmediate(CMP_EXTENSION, location, 0, wide)
        }
    }

    companion object {
        const val UNSIGNED_INT = 0xFFFFFFFFL
        val INT_RANGE = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()

        // Before the first instruction, where the frame has yet to be made.
        private const val NOT_BEGUN = -1

        private const val REFERENCES = "reference values"
        private const val LEA = 0x8D
        private const val PAGE_SHIFT = 16
        private const val TABLE_ELEMENT_SHIFT = 4
        private const val MAX_WEIGHTED_DEPTH = 6
        private const val LOOP_WEIGHT_SHIFT = 3
    }
}

internal const val MOVSXD = 0x63
