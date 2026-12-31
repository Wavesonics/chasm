package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.cir.AbstractHeapType
import io.github.charlietap.chasm.cir.AggregateInstruction
import io.github.charlietap.chasm.cir.HeapType
import io.github.charlietap.chasm.cir.Instruction
import io.github.charlietap.chasm.cir.MemoryInstruction
import io.github.charlietap.chasm.cir.ReferenceType
import io.github.charlietap.chasm.cir.TypeIndex
import io.github.charlietap.chasm.compiler.backend.abi.ANY_CONVERT_EXTERN
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_FILL
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_INIT_DATA
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_INIT_ELEMENT
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_NEW
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_NEW_DATA
import io.github.charlietap.chasm.compiler.backend.abi.ARRAY_NEW_ELEMENT
import io.github.charlietap.chasm.compiler.backend.abi.DATA_DROP
import io.github.charlietap.chasm.compiler.backend.abi.ELEM_DROP
import io.github.charlietap.chasm.compiler.backend.abi.EXTERN_CONVERT_ANY
import io.github.charlietap.chasm.compiler.backend.abi.MEMORY_INIT
import io.github.charlietap.chasm.compiler.backend.abi.Resource
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_COPY
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_FILL
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_GET
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_GROW
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_INIT
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_SET
import io.github.charlietap.chasm.compiler.backend.abi.TABLE_SIZE
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.HelperArgument
import io.github.charlietap.chasm.compiler.backend.analysis.form.HelperCall
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.arrayCopy
import io.github.charlietap.chasm.compiler.backend.analysis.form.immediate
import io.github.charlietap.chasm.compiler.backend.analysis.form.slot

/** A [request], the words to make it with, and the slot for its result if it has one. */
internal class Ask(
    val request: HelperRequest,
    val words: List<Operand>,
    val destination: Int? = null,
) {
    constructor(operation: HelperOperation, words: List<Operand>, destination: Int?) : this(HelperRequest(operation), words, destination)
}

/** What to ask for to carry out [this], for the instructions that are nothing more than that. */
internal fun Instruction.ask(
    declarations: ModuleIndexSpaces,
    helperCall: HelperCall?,
): Ask? = when (this) {
    is MemoryInstruction.MemoryGrowI -> Ask(HelperOperation.MEMORY_GROW, listOf(immediate(pagesToAdd)), destinationSlot)
    is MemoryInstruction.MemoryGrowS -> Ask(HelperOperation.MEMORY_GROW, listOf(slot(pagesToAddSlot)), destinationSlot)
    is AggregateInstruction -> ask(declarations) ?: helperCall?.ask()
    else -> helperCall?.ask()
}

private fun AggregateInstruction.ask(declarations: ModuleIndexSpaces): Ask? = when (val i = this) {
    is AggregateInstruction.StructNewS -> {
        val fields = declarations.structFields(i.type).size
        Ask(HelperRequest(HelperOperation.STRUCT_NEW, i.type.index, fields), List(fields) { field -> slot(i.firstFieldSlot + field) }, i.destinationSlot)
    }
    is AggregateInstruction.StructNewDefaultS -> {
        val fields = declarations.structDefaultValues(i.type)
        Ask(HelperRequest(HelperOperation.STRUCT_NEW, i.type.index, fields.size), fields.map { value -> Operand.Immediate(value) }, i.destinationSlot)
    }
    is AggregateInstruction.ArrayNewDefaultI -> arrayNew(i.type.index, immediate(i.size), declarations.arrayDefault(i.type), i.destinationSlot)
    is AggregateInstruction.ArrayNewDefaultS -> arrayNew(i.type.index, slot(i.sizeSlot), declarations.arrayDefault(i.type), i.destinationSlot)
    is AggregateInstruction.ArrayNewFixedS ->
        Ask(HelperRequest(HelperOperation.ARRAY_NEW_FIXED, i.type.index, i.size), List(i.size) { element -> slot(i.firstElementSlot + element) }, i.destinationSlot)
    is AggregateInstruction.RefI31I -> Ask(HelperOperation.I31_NEW, listOf(immediate(i.value)), i.destinationSlot)
    is AggregateInstruction.RefI31S -> Ask(HelperOperation.I31_NEW, listOf(slot(i.valueSlot)), i.destinationSlot)
    is AggregateInstruction.I31GetSignedS -> Ask(HelperOperation.I31_GET_SIGNED, listOf(slot(i.valueSlot)), i.destinationSlot)
    is AggregateInstruction.I31GetUnsignedS -> Ask(HelperOperation.I31_GET_UNSIGNED, listOf(slot(i.valueSlot)), i.destinationSlot)
    else -> i.arrayCopy()?.let { copy ->
        Ask(
            HelperOperation.ARRAY_COPY,
            listOf(slot(copy.sourceSlot), copy.sourceOffset, slot(copy.destinationSlot), copy.destinationOffset, copy.count),
            null,
        )
    }
}

private fun arrayNew(
    type: Int,
    size: Operand,
    value: Long,
    destination: Int,
) = Ask(HelperRequest(HelperOperation.ARRAY_NEW, type), listOf(size, Operand.Immediate(value)), destination)

private fun HelperCall.ask(): Ask? {
    val operation = OPERATIONS[method] ?: return null
    val fixed = arguments.mapNotNull { argument ->
        when (argument) {
            is HelperArgument.RuntimeType -> argument.type.index
            is HelperArgument.Object -> when (val resource = argument.resource) {
                is Resource.Table -> resource.index
                is Resource.Data -> resource.index
                is Resource.Element -> resource.index
                // There is only one.
                else -> null
            }
            else -> null
        }
    }
    val words = arguments.mapNotNull { argument ->
        when (argument) {
            is HelperArgument.I32 -> argument.operand
            is HelperArgument.Encoded -> argument.operand
            else -> null
        }
    }
    return Ask(HelperRequest(operation, fixed.getOrElse(0) { 0 }, fixed.getOrElse(1) { 0 }), words, destination)
}

private val OPERATIONS = mapOf(
    MEMORY_INIT to HelperOperation.MEMORY_INIT,
    DATA_DROP to HelperOperation.DATA_DROP,
    TABLE_GET to HelperOperation.TABLE_GET,
    TABLE_SET to HelperOperation.TABLE_SET,
    TABLE_SIZE to HelperOperation.TABLE_SIZE,
    TABLE_GROW to HelperOperation.TABLE_GROW,
    TABLE_FILL to HelperOperation.TABLE_FILL,
    TABLE_COPY to HelperOperation.TABLE_COPY,
    TABLE_INIT to HelperOperation.TABLE_INIT,
    ELEM_DROP to HelperOperation.ELEMENT_DROP,
    ARRAY_NEW to HelperOperation.ARRAY_NEW,
    ARRAY_NEW_DATA to HelperOperation.ARRAY_NEW_DATA,
    ARRAY_NEW_ELEMENT to HelperOperation.ARRAY_NEW_ELEMENT,
    ARRAY_FILL to HelperOperation.ARRAY_FILL,
    ARRAY_INIT_DATA to HelperOperation.ARRAY_INIT_DATA,
    ARRAY_INIT_ELEMENT to HelperOperation.ARRAY_INIT_ELEMENT,
    ANY_CONVERT_EXTERN to HelperOperation.ANY_CONVERT_EXTERN,
    EXTERN_CONVERT_ANY to HelperOperation.EXTERN_CONVERT_ANY,
)

internal fun typeTest(
    operation: HelperOperation,
    type: ReferenceType,
) = HelperRequest(operation, heapTypeNumber(type.heapType), if (type.nullable) 1 else 0)

/** A defined type's index, or below zero for the others. */
internal fun heapTypeNumber(type: HeapType): Int = when (type) {
    is HeapType.Concrete -> type.type.index
    is HeapType.Abstract -> -1 - type.type.ordinal
}

/** The heap type that generated code calls [number]. */
fun heapType(number: Int): HeapType =
    if (number >= 0) {
        HeapType.Concrete(TypeIndex(number))
    } else {
        HeapType.Abstract(AbstractHeapType.entries[-1 - number])
    }
