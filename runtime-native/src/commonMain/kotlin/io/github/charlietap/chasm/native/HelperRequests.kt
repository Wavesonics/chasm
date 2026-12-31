package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.analysis.ext.toType
import io.github.charlietap.chasm.compiler.backend.native.HelperOperation
import io.github.charlietap.chasm.compiler.backend.native.HelperRequest
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.heapType
import io.github.charlietap.chasm.memory.init.LinearMemoryInitialiser
import io.github.charlietap.chasm.runtime.diagnostic.FailedMemoryAccess
import io.github.charlietap.chasm.runtime.error.InvocationError
import io.github.charlietap.chasm.runtime.exception.HostRaisedWasmException
import io.github.charlietap.chasm.runtime.exception.InvocationException
import io.github.charlietap.chasm.runtime.execution.ExecutionContext
import io.github.charlietap.chasm.runtime.ext.element
import io.github.charlietap.chasm.runtime.ext.extendSigned
import io.github.charlietap.chasm.runtime.ext.extendUnsigned
import io.github.charlietap.chasm.runtime.ext.isExternReference
import io.github.charlietap.chasm.runtime.ext.isNullableReference
import io.github.charlietap.chasm.runtime.ext.toExternReference
import io.github.charlietap.chasm.runtime.ext.toI31
import io.github.charlietap.chasm.runtime.ext.toLong
import io.github.charlietap.chasm.runtime.ext.toLongFromBoxed
import io.github.charlietap.chasm.runtime.ext.toReferenceValue
import io.github.charlietap.chasm.runtime.ext.wrapI31
import io.github.charlietap.chasm.runtime.instance.DataInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.instance.TableInstance
import io.github.charlietap.chasm.runtime.operations.Caster
import io.github.charlietap.chasm.runtime.store.Store
import io.github.charlietap.chasm.runtime.type.RTT
import io.github.charlietap.chasm.runtime.type.ReferenceTypeTest
import io.github.charlietap.chasm.runtime.value.ReferenceValue
import io.github.charlietap.chasm.type.AbstractHeapType
import io.github.charlietap.chasm.type.ReferenceType

/** What a module's code asks for besides calls, carried out on one of its instances. */
internal class HelperRequests(
    private val requests: List<HelperRequest>,
    private val store: Store,
    private val instance: ModuleInstance,
) {
    private val heap = store.heap

    // By request, for those that test a type.
    private val typeTests = Array(requests.size) { index ->
        val request = requests[index]
        if (request.operation == HelperOperation.REFERENCE_TEST || request.operation == HelperOperation.REFERENCE_CAST) {
            val type = heapType(request.first).toType()
            ReferenceTypeTest.from(if (request.second != 0) ReferenceType.RefNull(type) else ReferenceType.Ref(type), instance.runtimeTypes)
        } else {
            null
        }
    }

    private val testCount = typeTests.count { test -> test != null }

    val typeCount = if (testCount == 0) 0 else heap.runtimeTypeCount

    // Every test starts with the same bytes, all unknown, and gets its own once it has something to remember.
    private val nothingKnown = NativeWords(typeCount / Long.SIZE_BYTES + 1)
    private val known = arrayOfNulls<NativeWords>(requests.size)
    private val knownAddresses = NativeWords(maxOf(requests.size, 1)).also { addresses ->
        for (index in requests.indices) addresses[index] = nothingKnown.address
    }

    /** See [NativeAbi.TYPE_TESTS]. */
    val typeTestsAddress: Long get() = knownAddresses.address

    /** Whether the code reads the mirror of the first table. */
    val useFirstTable = requests.any { request -> request.operation == HelperOperation.CALL_INDIRECT && request.first == 0 }

    operator fun get(index: Int): HelperRequest = requests[index]

    fun serve(
        context: ExecutionContext,
        index: Int,
        values: Long,
    ) {
        val request = requests[index]
        val words = Words(values)
        when (request.operation) {
            HelperOperation.CALL_INDIRECT, HelperOperation.CALL_REFERENCE -> error("the module makes calls itself")
            HelperOperation.MEMORY_GROW -> {
                val previous = store.memories[instance.memAddresses[0].address].grow(words.int(0))
                if (previous < 0 && store.config.limits.trapOnGrowFailure) throw InvocationException(InvocationError.MemoryGrowFailed)
                words[0] = previous.toLong()
            }
            HelperOperation.MEMORY_INIT -> initializeMemory(data(request.first).bytes, words)
            HelperOperation.DATA_DROP -> data(request.first).bytes = DataInstance.EMPTY
            HelperOperation.TABLE_GET -> words[0] = table(request.first).element(words.int(0))
            HelperOperation.TABLE_SET -> tableBounds { table(request.first).elements[words.int(0)] = words[1] }
            HelperOperation.TABLE_SIZE -> words[0] = table(request.first).elements.size.toLong()
            HelperOperation.TABLE_GROW -> {
                val previous = table(request.first).grow(words.int(0), words[1])
                if (previous < 0 && store.config.limits.trapOnGrowFailure) throw InvocationException(InvocationError.TableGrowFailed)
                words[0] = previous.toLong()
            }
            HelperOperation.TABLE_FILL -> tableBounds {
                table(request.first).elements.fill(words[1], words.int(0), words.int(0) + words.int(2))
            }
            HelperOperation.TABLE_COPY -> tableBounds {
                copy(table(request.first).elements, table(request.second), words)
            }
            HelperOperation.TABLE_INIT -> tableBounds {
                copy(elements(request.second).elements, table(request.first), words)
            }
            HelperOperation.ELEMENT_DROP -> elements(request.first).elements = longArrayOf()
            HelperOperation.STRUCT_NEW -> words[0] = heap.allocateStruct(context, type(request.first), words.toArray(request.second), 0)
            HelperOperation.I31_NEW -> words[0] = words.int(0).wrapI31().toLong()
            HelperOperation.I31_GET_SIGNED -> words[0] = words[0].toI31().extendSigned().toLong()
            HelperOperation.I31_GET_UNSIGNED -> words[0] = words[0].toI31().extendUnsigned().toLong()
            HelperOperation.ANY_CONVERT_EXTERN -> words[0] = anyConvertExtern(words[0])
            HelperOperation.EXTERN_CONVERT_ANY -> words[0] = externConvertAny(words[0])
            HelperOperation.FUNCTION_REFERENCE -> words[0] = ReferenceValue.Function(instance.functionAddresses[request.first]).toLong()
            HelperOperation.REFERENCE_TEST -> words[0] = if (test(context, index, words[0])) 1L else 0L
            HelperOperation.REFERENCE_CAST ->
                if (!test(context, index, words[0])) throw InvocationException(InvocationError.FailedToCastReference)
            HelperOperation.THROW -> {
                heap.setPendingException(heap.allocateException(context, instance.tagAddresses[request.first], words.toArray(request.second)))
                throw HostRaisedWasmException.instance
            }
            HelperOperation.THROW_REFERENCE -> {
                if (words[0].isNullableReference()) throw InvocationException(InvocationError.UnexpectedReferenceValue)
                heap.setPendingException(words[0])
                throw HostRaisedWasmException.instance
            }
            HelperOperation.CATCH -> catch(request, words)
            else -> arrayBounds { serveArray(context, request, words) }
        }
    }

    private fun test(
        context: ExecutionContext,
        index: Int,
        reference: Long,
    ): Boolean {
        val holds = Caster(reference, checkNotNull(typeTests[index]), context)
        val type = maxOf(heap.structRuntimeTypeIdOrNegative(reference), heap.arrayRuntimeTypeIdOrNegative(reference))
        if (type in 0 until typeCount) {
            val bytes = known[index] ?: NativeWords(typeCount / Long.SIZE_BYTES + 1).also { created ->
                known[index] = created
                knownAddresses[index] = created.address
            }
            val answer = if (holds) NativeAbi.TEST_HOLDS else NativeAbi.TEST_FAILS
            val at = bytes.address + type / Long.SIZE_BYTES * Long.SIZE_BYTES
            writeWord(at, readWord(at) or (answer.toLong() shl type % Long.SIZE_BYTES * Byte.SIZE_BITS))
        }
        return holds
    }

    private fun initializeMemory(
        bytes: UByteArray,
        words: Words,
    ) {
        val memory = store.memories[instance.memAddresses[0].address]
        try {
            LinearMemoryInitialiser(bytes, memory.data, words.int(0), words.int(1), words.int(2), bytes.size, memory.size)
        } catch (failure: InvocationException) {
            val count = words[2] and UNSIGNED_INT
            // The segment's range is checked first, and is no memory access.
            if ((words[0] and UNSIGNED_INT) + count <= bytes.size) {
                failure.failedAccess(FailedMemoryAccess(FailedMemoryAccess.Kind.INIT, memory, words[1] and UNSIGNED_INT, count))
            }
            throw failure
        }
    }

    private fun serveArray(
        context: ExecutionContext,
        request: HelperRequest,
        words: Words,
    ) {
        when (request.operation) {
            HelperOperation.ARRAY_NEW -> words[0] = heap.allocateArrayFilled(context, type(request.first), words.int(0), words[1])
            HelperOperation.ARRAY_NEW_FIXED ->
                words[0] = heap.allocateArrayFromElements(context, type(request.first), words.toArray(request.second), 0, request.second)
            HelperOperation.ARRAY_NEW_DATA ->
                words[0] = heap.allocateArrayFromData(context, type(request.first), data(request.second).bytes, words.int(0), words.int(1), words.int(2))
            HelperOperation.ARRAY_NEW_ELEMENT ->
                words[0] = heap.allocateArrayFromElements(context, type(request.first), elements(request.second).elements, words.int(0), words.int(1))
            HelperOperation.ARRAY_GET -> words[0] = heap.getArrayElementTrusted(words[0], words.int(1))
            HelperOperation.ARRAY_SET -> heap.setArrayElementTrusted(words[0], words.int(1), words[2])
            HelperOperation.ARRAY_FILL -> heap.fillArrayChecked(words[0], words.int(1), words.int(3), words[2])
            HelperOperation.ARRAY_COPY -> heap.copyArrayChecked(words[0], words.int(1), words[2], words.int(3), words.int(4))
            HelperOperation.ARRAY_INIT_DATA ->
                heap.initializeArrayFromData(words[0], words.int(1), data(request.first).bytes, words.int(2), words.int(3), words.int(4))
            HelperOperation.ARRAY_INIT_ELEMENT ->
                heap.initializeArrayFromElements(words[0], words.int(1), elements(request.first).elements, words.int(2), words.int(3))
            else -> error("no such request: ${request.operation}")
        }
    }

    private fun catch(
        request: HelperRequest,
        words: Words,
    ) {
        val exception = heap.takePendingExceptionReference()
        if (request.first != HelperOperation.ANY_TAG && heap.exceptionTagAddress(exception) != instance.tagAddresses[request.first]) {
            heap.setPendingException(exception)
            words[0] = 0L
            return
        }
        words[0] = 1L
        words[1] = exception
        for (field in 0 until request.second) words[2 + field] = heap.getExceptionFieldTrusted(exception, field)
    }

    private fun type(index: Int): RTT = instance.runtimeTypes[index]

    private fun table(index: Int) = store.tables[instance.tableAddresses[index].address]

    private fun elements(index: Int) = store.elements[instance.elemAddresses[index].address]

    private fun data(index: Int) = store.data[instance.dataAddresses[index].address]
}

private const val UNSIGNED_INT = 0xFFFFFFFFL

/** The words generated code passed at [address], which is also where results go. */
private class Words(
    private val address: Long,
) {
    operator fun get(index: Int): Long = readWord(address + index * Long.SIZE_BYTES)

    operator fun set(
        index: Int,
        value: Long,
    ) = writeWord(address + index * Long.SIZE_BYTES, value)

    fun int(index: Int): Int = this[index].toInt()

    fun toArray(size: Int) = LongArray(size) { index -> this[index] }
}

private fun copy(
    source: LongArray,
    destination: TableInstance,
    words: Words,
) {
    source.copyInto(destination.elements, words.int(1), words.int(0), words.int(0) + words.int(2))
}

private inline fun tableBounds(operation: () -> Unit) = try {
    operation()
} catch (_: IndexOutOfBoundsException) {
    throw InvocationException(InvocationError.TableOperationOutOfBounds)
} catch (_: IllegalArgumentException) {
    throw InvocationException(InvocationError.TableOperationOutOfBounds)
}

private inline fun arrayBounds(operation: () -> Unit) = try {
    operation()
} catch (_: IllegalArgumentException) {
    throw InvocationException(InvocationError.ArrayOperationOutOfBounds)
}

private fun anyConvertExtern(reference: Long): Long = when {
    reference.isNullableReference() -> ReferenceValue.Null(AbstractHeapType.Any).toLong()
    reference.isExternReference() -> reference.toExternReference().referenceValue.toLongFromBoxed()
    else -> throw InvocationException(InvocationError.UnexpectedReferenceValue)
}

private fun externConvertAny(reference: Long): Long = if (reference.isNullableReference()) {
    ReferenceValue.Null(AbstractHeapType.Extern).toLong()
} else {
    ReferenceValue.Extern(reference.toReferenceValue()).toLongFromBoxed()
}
