package io.github.charlietap.chasm.compiler.backend.native

import io.github.charlietap.chasm.cir.AggregateInstruction
import io.github.charlietap.chasm.cir.Instruction
import io.github.charlietap.chasm.cir.MemoryInstruction
import io.github.charlietap.chasm.cir.TableInstruction
import io.github.charlietap.chasm.cir.TypeIndex
import io.github.charlietap.chasm.compiler.backend.abi.Resource
import io.github.charlietap.chasm.compiler.backend.analysis.ModuleIndexSpaces
import io.github.charlietap.chasm.compiler.backend.analysis.form.HelperArgument
import io.github.charlietap.chasm.compiler.backend.analysis.form.HelperCall
import io.github.charlietap.chasm.compiler.backend.analysis.form.Operand
import io.github.charlietap.chasm.compiler.backend.analysis.form.arrayCopy
import io.github.charlietap.chasm.compiler.backend.analysis.form.immediate
import io.github.charlietap.chasm.compiler.backend.analysis.form.slot
import io.github.charlietap.chasm.runtime.ext.defaultBits
import io.github.charlietap.chasm.type.table.TypeWord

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
    is AggregateInstruction -> ask(declarations) ?: helperCall?.ask(operation())
    else -> helperCall?.ask(operation())
}

private fun AggregateInstruction.ask(declarations: ModuleIndexSpaces): Ask? = when (val i = this) {
    is AggregateInstruction.StructNewS -> {
        val fields = declarations.structFieldCount(i.type)
        Ask(HelperRequest(HelperOperation.STRUCT_NEW, i.type.index, fields), List(fields) { field -> slot(i.firstFieldSlot + field) }, i.destinationSlot)
    }
    is AggregateInstruction.StructNewDefaultS -> {
        val fields = declarations.structFieldCount(i.type)
        Ask(HelperRequest(HelperOperation.STRUCT_NEW, i.type.index, fields), List(fields) { field -> Operand.Immediate(declarations.structFieldType(i.type, field).defaultBits) }, i.destinationSlot)
    }
    is AggregateInstruction.ArrayNewDefaultI -> arrayNew(i.type.index, immediate(i.size), declarations.arrayElementType(i.type).defaultBits, i.destinationSlot)
    is AggregateInstruction.ArrayNewDefaultS -> arrayNew(i.type.index, slot(i.sizeSlot), declarations.arrayElementType(i.type).defaultBits, i.destinationSlot)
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

private fun HelperCall.ask(operation: HelperOperation?): Ask? {
    if (operation == null) return null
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

private fun Instruction.operation(): HelperOperation? = when (this) {
    is MemoryInstruction.MemoryInitIii,
    is MemoryInstruction.MemoryInitIis,
    is MemoryInstruction.MemoryInitIsi,
    is MemoryInstruction.MemoryInitIss,
    is MemoryInstruction.MemoryInitSii,
    is MemoryInstruction.MemoryInitSis,
    is MemoryInstruction.MemoryInitSsi,
    is MemoryInstruction.MemoryInitSss,
    -> HelperOperation.MEMORY_INIT
    is MemoryInstruction.DataDrop -> HelperOperation.DATA_DROP
    is TableInstruction.TableGetI,
    is TableInstruction.TableGetS,
    -> HelperOperation.TABLE_GET
    is TableInstruction.TableSetSi,
    is TableInstruction.TableSetSs,
    -> HelperOperation.TABLE_SET
    is TableInstruction.TableSizeS -> HelperOperation.TABLE_SIZE
    is TableInstruction.TableGrowIs,
    is TableInstruction.TableGrowSs,
    -> HelperOperation.TABLE_GROW
    is TableInstruction.TableFillIsi,
    is TableInstruction.TableFillIss,
    is TableInstruction.TableFillSsi,
    is TableInstruction.TableFillSss,
    -> HelperOperation.TABLE_FILL
    is TableInstruction.TableCopyIii,
    is TableInstruction.TableCopyIis,
    is TableInstruction.TableCopyIsi,
    is TableInstruction.TableCopyIss,
    is TableInstruction.TableCopySii,
    is TableInstruction.TableCopySis,
    is TableInstruction.TableCopySsi,
    is TableInstruction.TableCopySss,
    -> HelperOperation.TABLE_COPY
    is TableInstruction.TableInitIii,
    is TableInstruction.TableInitIis,
    is TableInstruction.TableInitIsi,
    is TableInstruction.TableInitIss,
    is TableInstruction.TableInitSii,
    is TableInstruction.TableInitSis,
    is TableInstruction.TableInitSsi,
    is TableInstruction.TableInitSss,
    -> HelperOperation.TABLE_INIT
    is TableInstruction.ElemDrop -> HelperOperation.ELEMENT_DROP
    is AggregateInstruction.ArrayNewIi,
    is AggregateInstruction.ArrayNewIs,
    is AggregateInstruction.ArrayNewSi,
    is AggregateInstruction.ArrayNewSs,
    -> HelperOperation.ARRAY_NEW
    is AggregateInstruction.ArrayNewDataIi,
    is AggregateInstruction.ArrayNewDataIs,
    is AggregateInstruction.ArrayNewDataSi,
    is AggregateInstruction.ArrayNewDataSs,
    -> HelperOperation.ARRAY_NEW_DATA
    is AggregateInstruction.ArrayNewElementIi,
    is AggregateInstruction.ArrayNewElementIs,
    is AggregateInstruction.ArrayNewElementSi,
    is AggregateInstruction.ArrayNewElementSs,
    -> HelperOperation.ARRAY_NEW_ELEMENT
    is AggregateInstruction.ArrayFillIii,
    is AggregateInstruction.ArrayFillIis,
    is AggregateInstruction.ArrayFillIsi,
    is AggregateInstruction.ArrayFillIss,
    is AggregateInstruction.ArrayFillSii,
    is AggregateInstruction.ArrayFillSis,
    is AggregateInstruction.ArrayFillSsi,
    is AggregateInstruction.ArrayFillSss,
    -> HelperOperation.ARRAY_FILL
    is AggregateInstruction.ArrayInitDataIii,
    is AggregateInstruction.ArrayInitDataIis,
    is AggregateInstruction.ArrayInitDataIsi,
    is AggregateInstruction.ArrayInitDataIss,
    is AggregateInstruction.ArrayInitDataSii,
    is AggregateInstruction.ArrayInitDataSis,
    is AggregateInstruction.ArrayInitDataSsi,
    is AggregateInstruction.ArrayInitDataSss,
    -> HelperOperation.ARRAY_INIT_DATA
    is AggregateInstruction.ArrayInitElementIii,
    is AggregateInstruction.ArrayInitElementIis,
    is AggregateInstruction.ArrayInitElementIsi,
    is AggregateInstruction.ArrayInitElementIss,
    is AggregateInstruction.ArrayInitElementSii,
    is AggregateInstruction.ArrayInitElementSis,
    is AggregateInstruction.ArrayInitElementSsi,
    is AggregateInstruction.ArrayInitElementSss,
    -> HelperOperation.ARRAY_INIT_ELEMENT
    is AggregateInstruction.AnyConvertExternS -> HelperOperation.ANY_CONVERT_EXTERN
    is AggregateInstruction.ExternConvertAnyS -> HelperOperation.EXTERN_CONVERT_ANY
    else -> null
}

/** Asks whether a reference has [type], whose own types are numbered as in the module's type table. */
internal fun typeTest(
    operation: HelperOperation,
    type: TypeWord,
) = HelperRequest(operation, type.bits)
