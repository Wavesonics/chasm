package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.FailedAccess
import io.github.charlietap.chasm.compiler.backend.native.HelperOperation
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.TraceSites
import io.github.charlietap.chasm.executor.invoker.compiled.callFunction
import io.github.charlietap.chasm.executor.invoker.compiled.raiseUnwinding
import io.github.charlietap.chasm.gc.GcRootMarker
import io.github.charlietap.chasm.gc.GuestHeapOutOfMemoryException
import io.github.charlietap.chasm.host.UnsafeHostApi
import io.github.charlietap.chasm.runtime.diagnostic.FailedMemoryAccess
import io.github.charlietap.chasm.runtime.error.InvocationError
import io.github.charlietap.chasm.runtime.exception.HostRaisedWasmException
import io.github.charlietap.chasm.runtime.exception.InvocationException
import io.github.charlietap.chasm.runtime.execution.CompiledStack
import io.github.charlietap.chasm.runtime.execution.ExecutionContext
import io.github.charlietap.chasm.runtime.ext.element
import io.github.charlietap.chasm.runtime.ext.function
import io.github.charlietap.chasm.runtime.ext.toFunctionAddress
import io.github.charlietap.chasm.runtime.ext.toLong
import io.github.charlietap.chasm.runtime.function.CompiledFunction
import io.github.charlietap.chasm.runtime.heap.GcRootSource
import io.github.charlietap.chasm.runtime.instance.ExternalValue
import io.github.charlietap.chasm.runtime.instance.FunctionInstance
import io.github.charlietap.chasm.runtime.instance.GlobalInstance
import io.github.charlietap.chasm.runtime.instance.MemoryInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.instance.TableInstance
import io.github.charlietap.chasm.runtime.store.Store
import io.github.charlietap.chasm.runtime.value.ReferenceValue
import io.github.charlietap.chasm.type.table.CanonicalFunctionType
import io.github.charlietap.chasm.type.table.RTT
import io.github.charlietap.chasm.type.table.TypeWord

/** One instance's binding to a module's machine code: the context block the code runs against, and the way in and out. */
internal class NativeModule(
    private val compilation: NativeCompilation.Compiled,
    private val store: Store,
    private val instance: ModuleInstance,
) {
    private val memory: MemoryInstance? = instance.memAddresses.firstOrNull()?.let { address -> store.memories[address.address] }
    private val globals: Array<GlobalInstance> = Array(instance.globalAddresses.size) { index ->
        store.globals[instance.globalAddresses[index].address]
    }

    /**
     * The variable ones that something else can see, which are only current in [block] while generated code runs. The private
     * ones are current there all the time once [initialized], and seldom put back, as there can be thousands.
     */
    private var sharedGlobals = intArrayOf()
    private var privateGlobals = intArrayOf()
    private var initialized = false
    private val block = NativeWords(NativeAbi.GLOBALS + globals.size)
    private val bridge = conventionBridge
    private val entry = (compilation.memory.address + compilation.code.entry).let { address -> bridge?.entry(address) ?: address }

    // An entry copies its arguments out before it runs anything and its results in after, so nested entries can share this.
    private val values = NativeWords(
        instance.functionAddresses.maxOfOrNull { address ->
            val function = store.functions[address.address]
            maxOf(function.parameterCount, function.resultCount)
        }?.coerceAtLeast(maxOf(compilation.code.minimumParameters, 1)) ?: 1,
    )
    private val requests = HelperRequests(compilation.code.requests, store, instance)
    private val sharing = if (compilation.code.usesObjects) store.heap.share(::addressOf) else null
    private val functions = NativeWords(maxOf(compilation.code.functions.size, 1))

    // On a thread whose stack is known only the store's own limit is needed besides.
    private val ownStackLimit = store.stackBytes ?: MAXIMUM_STACK_BYTES

    private val tableMirror = if (requests.useFirstTable) TableMirror(compilation, store, instance) else null

    init {
        block[NativeAbi.MEMORY_BASE] = memory?.let { memory -> memoryAddress(memory.data) } ?: 0L
        block[NativeAbi.HELPER] = callable(helperAddress)
        block[NativeAbi.MEMMOVE] = callable(librarySymbol("memmove"))
        block[NativeAbi.MEMSET] = callable(librarySymbol("memset"))
        compilation.code.functions.forEachIndexed { index, offset -> functions[index] = compilation.memory.address + offset }
        block[NativeAbi.FUNCTIONS] = functions.address
        block[NativeAbi.FUNCTION_COUNT] = compilation.code.functions.size.toLong()
        val firstFunction = instance.functionAddresses.getOrNull(instance.functionAddresses.size - compilation.code.functions.size)
        if (firstFunction != null) block[NativeAbi.FIRST_FUNCTION] = ReferenceValue.Function(firstFunction).toLong()
        block[NativeAbi.TYPE_TESTS] = requests.typeTestsAddress
        block[NativeAbi.TYPE_COUNT] = requests.typeCount.toLong()
        instance.beforeGlobalAccess = ::shareGlobals
        block[NativeAbi.INTERRUPT] = if (compilation.interruptible) store.interrupt.nativeSignal().address else 0L
    }

    fun function(
        index: Int,
        type: CanonicalFunctionType,
    ): CompiledFunction = NativeFunction(this, compilation.memory.address + compilation.code.functions[index], type)

    private fun callable(function: Long): Long = bridge?.function(function) ?: function

    /** Generated code sees the memory's size and the shared globals through copies, which are current whenever it is running. */
    private fun publish() {
        publishMemorySize()
        block[NativeAbi.FUEL] = store.fuel.remaining
        if (!initialized) initialize()
        for (index in sharedGlobals) block[NativeAbi.GLOBALS + index] = globals[index].value
        publishTable()
        publishHeap()
    }

    private fun publishHeap() {
        if (sharing == null) return
        block[NativeAbi.HEAP] = sharing.payloadAddress
        block[NativeAbi.DEDICATED_ARRAYS] = sharing.dedicatedArraysAddress
        block[NativeAbi.PAGE_TYPES] = sharing.pageTypesAddress
        block[NativeAbi.PAGE_COUNT] = sharing.pageTypesSize.toLong()
    }

    private fun publishMemorySize() {
        block[NativeAbi.MEMORY_BYTES] = memory?.size?.toLong() ?: 0L
    }

    private fun publishTable() {
        tableMirror?.let { mirror ->
            mirror.update()
            block[NativeAbi.TABLE] = mirror.address
            block[NativeAbi.TABLE_SIZE] = mirror.size
        }
    }

    private fun collect() {
        store.fuel.remaining = maxOf(block[NativeAbi.FUEL], 0L)
        sharedGlobals.forEach(::keepGlobal)
    }

    private fun keepGlobal(index: Int) {
        val value = block[NativeAbi.GLOBALS + index]
        globals[index].value = if (globals[index].type.isHalfWord) value.toInt().toLong() else value
    }

    private fun initialize() {
        val visible = instance.exports.mapNotNullTo(HashSet()) { export -> (export.value as? ExternalValue.Global)?.address }
        val variable = globals.indices.filter { index -> globals[index].type.isMutable }
        val (shared, private) = variable.partition { index -> index < compilation.code.importedGlobals || instance.globalAddresses[index] in visible }
        sharedGlobals = shared.toIntArray()
        privateGlobals = private.toIntArray()
        for (index in globals.indices) block[NativeAbi.GLOBALS + index] = globals[index].value
        initialized = true
        if (compilation.code.holdsReferences) store.heap.beforeCollection { privateGlobals.forEach(::keepGlobal) }
    }

    private fun shareGlobals() {
        if (!initialized) initialize()
        if (privateGlobals.isEmpty()) return
        privateGlobals.forEach(::keepGlobal)
        sharedGlobals += privateGlobals
        privateGlobals = intArrayOf()
    }

    fun run(
        context: ExecutionContext,
        code: Long,
        type: CanonicalFunctionType,
        depth: Int,
        arguments: LongArray,
        argumentsStart: Int,
        results: (Int, Long) -> Unit,
    ) {
        useStack(lastKnownStack(), context, depth)
        val parameterCount = type.parameters.size
        val resultTypes = type.results
        val outer = active
        val heap = store.heap
        val outerRoots = heap.compiledRoots
        val activation = Activation(this, context, depth, outerRoots)
        for (index in 0 until parameterCount) values[index] = arguments[argumentsStart + index]
        publish()
        active = activation
        heap.compiledRoots = activation
        val outcome = try {
            var outcome: Int
            do {
                outcome = enter(entry, block.address, code, values.address, maxOf(parameterCount, compilation.code.minimumParameters).toLong(), resultTypes.size.toLong())
            } while (outcome == NativeAbi.WRONG_STACK && foundAnotherStack(context, depth))
            outcome
        } finally {
            active = outer
            heap.compiledRoots = outerRoots
            collect()
        }
        if (outcome != NativeAbi.OK) throw activation.failure(outcome)
        for (index in 0 until resultTypes.size) results(index, canonical(values[index], resultTypes[index]))
    }

    private fun useStack(
        stack: ThreadStack,
        context: ExecutionContext,
        depth: Int,
    ) {
        val limit = if (stack.isKnown) ownStackLimit else context.compiledStackLimit * CompiledStack.UNIT_BYTES
        val budget = limit - depth * CompiledStack.UNIT_BYTES
        if (budget <= 0) throw InvocationException(InvocationError.CallStackExhausted)
        block[NativeAbi.STACK_BUDGET] = budget
        block[NativeAbi.STACK_FLOOR] = stack.floor
        block[NativeAbi.STACK_END] = stack.end
    }

    /** False if the code was given the right stack, and so had no room left on it. */
    private fun foundAnotherStack(
        context: ExecutionContext,
        depth: Int,
    ): Boolean {
        val stack = measureStack()
        if (stack.floor == block[NativeAbi.STACK_FLOOR] && stack.end == block[NativeAbi.STACK_END]) return false
        useStack(stack, context, depth)
        return true
    }

    /** Reads the frames from the return address at [stackPointer] out to the entry stub, whose own is no site. */
    fun trace(
        activation: Activation,
        stackPointer: Long,
    ) {
        val sites = checkNotNull(compilation.code.traceSites)
        val trace = NativeTraceRecord()
        var address = stackPointer
        while (true) {
            val site = sites.find(readWord(address) - compilation.memory.address)
            if (site == TraceSites.NONE) break
            if (address == stackPointer) trace.access = failedAccess(sites.access(site))
            if (sites.position(site) >= 0) trace.add(instance.functionAddresses[sites.function(site)].address, sites.position(site))
            address += Long.SIZE_BYTES + sites.frameBytes(site)
        }
        activation.trace = trace
    }

    private fun failedAccess(access: FailedAccess): FailedMemoryAccess? {
        val kind = when (access) {
            FailedAccess.NONE -> return null
            FailedAccess.READ -> FailedMemoryAccess.Kind.READ
            FailedAccess.WRITE -> FailedMemoryAccess.Kind.WRITE
            FailedAccess.COPY_SOURCE, FailedAccess.COPY_DESTINATION -> FailedMemoryAccess.Kind.COPY
            FailedAccess.FILL -> FailedMemoryAccess.Kind.FILL
        }
        val bytes = block[NativeAbi.FAILED_BYTES]
        return FailedMemoryAccess(kind, checkNotNull(memory), block[NativeAbi.FAILED_END] - bytes, bytes, access == FailedAccess.COPY_SOURCE)
    }

    /** Runs what generated code cannot do itself, on the stack of the code that asked. */
    fun serve(
        activation: Activation,
        operation: Int,
        values: Long,
    ) {
        activation.stackPointer = values
        activation.entryStackPointer = block[NativeAbi.ENTRY_STACK_POINTER]
        val context = activation.context
        if (operation >= 0) return call(activation, store.functions[instance.functionAddresses[operation].address], values)
        val index = NativeAbi.FIRST_REQUEST - operation
        val request = requests[index]
        when (request.operation) {
            HelperOperation.CALL_INDIRECT -> {
                val table = store.tables[instance.tableAddresses[request.first].address]
                val target = block[NativeAbi.CALL_TARGET].toInt()
                call(activation, resolveIndirectFunction(context, table, instance.types.rtt(request.second), target), values)
            }
            HelperOperation.CALL_REFERENCE -> call(activation, store.function(block[NativeAbi.CALL_TARGET].toFunctionAddress()), values)
            HelperOperation.MEMORY_GROW -> {
                requests.serve(context, index, values)
                publishMemorySize()
            }
            HelperOperation.TABLE_SET, HelperOperation.TABLE_GROW, HelperOperation.TABLE_FILL, HelperOperation.TABLE_COPY, HelperOperation.TABLE_INIT -> {
                requests.serve(context, index, values)
                publishTable()
            }
            HelperOperation.STRUCT_NEW, HelperOperation.ARRAY_NEW, HelperOperation.ARRAY_NEW_FIXED, HelperOperation.ARRAY_NEW_DATA,
            HelperOperation.ARRAY_NEW_ELEMENT,
            -> {
                requests.serve(context, index, values)
                publishHeap()
            }
            // Its exception can be what moves the heap, and a handler may go on from it.
            HelperOperation.THROW -> try {
                requests.serve(context, index, values)
            } finally {
                publishHeap()
            }
            else -> requests.serve(context, index, values)
        }
    }

    /** Marks what [activation]'s frames hold, and what the globals others can see are while they run. Neither says which words are references. */
    fun visitRoots(
        activation: Activation,
        marker: GcRootMarker,
    ) {
        for (address in activation.stackPointer until activation.entryStackPointer step Long.SIZE_BYTES.toLong()) marker.markRoot(readWord(address))
        for (index in sharedGlobals) marker.markRoot(block[NativeAbi.GLOBALS + index])
    }

    private fun call(
        activation: Activation,
        function: FunctionInstance,
        values: Long,
    ) {
        val used = (activation.entryStackPointer - values) / CompiledStack.UNIT_BYTES
        collect()
        try {
            call(activation.context, function, values, activation.depth + used.toInt())
        } finally {
            publish()
        }
    }

    private fun call(
        context: ExecutionContext,
        function: FunctionInstance,
        values: Long,
        depth: Int,
    ) {
        val type = store.types.table.functionType(function.rtt.value)
        val parameters = type.parameters
        val results = type.results
        val array = LongArray(maxOf(parameters.size, results.size))
        for (index in 0 until parameters.size) array[index] = canonical(readWord(values + index * Long.SIZE_BYTES), parameters[index])
        callFunction(context, instance, function, array, depth)
        if (context.compiledUnwinding) raiseUnwinding(context)
        for (index in 0 until results.size) writeWord(values + index * Long.SIZE_BYTES, array[index])
    }
}

private fun resolveIndirectFunction(
    context: ExecutionContext,
    table: TableInstance,
    type: RTT,
    element: Int,
): FunctionInstance {
    val function = context.store.function(table.element(element).toFunctionAddress())
    if (!context.store.types.isSubType(function.rtt, type)) {
        throw InvocationException(InvocationError.IndirectCallHasIncorrectFunctionType)
    }
    return function
}

/** One entry into generated code that has not returned. */
internal class Activation(
    val module: NativeModule,
    val context: ExecutionContext,
    val depth: Int,
    private val outerRoots: GcRootSource?,
) : GcRootSource {
    /** Where the frames began and end, when they last asked the helper for something. */
    var stackPointer = 0L
    var entryStackPointer = 0L
    var pending: Throwable? = null
    var trace: NativeTraceRecord? = null

    override fun visitRoots(marker: GcRootMarker) {
        module.visitRoots(this, marker)
        outerRoots?.visitRoots(marker)
    }

    fun failure(code: Int): Throwable {
        val failure = failureFor(code)
        if (failure is InvocationException) trace?.attachTo(failure)
        return failure
    }

    private fun failureFor(code: Int): Throwable = when (code) {
        NativeAbi.UNREACHABLE -> InvocationException(InvocationError.Unreachable)
        NativeAbi.MEMORY_OUT_OF_BOUNDS -> InvocationException(InvocationError.MemoryOperationOutOfBounds)
        NativeAbi.DIVIDE_BY_ZERO -> InvocationException(InvocationError.CannotDivideIntegerByZero)
        NativeAbi.INTEGER_OVERFLOW -> InvocationException(InvocationError.IntegerOverflow)
        NativeAbi.CONVERSION_FAILED -> InvocationException(InvocationError.ConvertOperationFailed)
        NativeAbi.CALL_STACK_EXHAUSTED, NativeAbi.WRONG_STACK -> InvocationException(InvocationError.CallStackExhausted)
        NativeAbi.FUEL_EXHAUSTED -> InvocationException(InvocationError.FuelExhausted)
        NativeAbi.INTERRUPTED -> InvocationException(InvocationError.Interrupted)
        NativeAbi.NULL_REFERENCE -> InvocationException(InvocationError.NonNullReferenceExpected)
        NativeAbi.STRUCT_EXPECTED -> InvocationException(InvocationError.StructReferenceExpected)
        NativeAbi.ARRAY_EXPECTED -> InvocationException(InvocationError.ArrayReferenceExpected)
        NativeAbi.PENDING_EXCEPTION, NativeAbi.THROWN -> checkNotNull(pending)
        else -> IllegalStateException("generated code returned $code")
    }
}

/**
 * Does what generated code asked for in [operation], and returns [NativeAbi.OK] or a trap code. Generated frames have no
 * unwind tables, so an exception must not cross them. It waits in the activation while the code returns
 * [NativeAbi.PENDING_EXCEPTION], and is thrown again on the other side. So does one that stands for a Wasm exception, unless
 * a handler takes that from the heap.
 */
@Suppress("TooGenericExceptionCaught")
internal fun help(
    operation: Int,
    values: Long,
): Int {
    val activation = checkNotNull(active)
    return try {
        if (operation == NativeAbi.TRACE) {
            activation.module.trace(activation, values)
        } else {
            activation.module.serve(activation, operation, values)
        }
        NativeAbi.OK
    } catch (_: GuestHeapOutOfMemoryException) {
        activation.pending = InvocationException(InvocationError.GuestHeapOutOfMemory)
        NativeAbi.PENDING_EXCEPTION
    } catch (failure: Throwable) {
        activation.pending = failure
        if (failure.isWasmException) NativeAbi.THROWN else NativeAbi.PENDING_EXCEPTION
    }
}

private val Throwable.isWasmException: Boolean
    get() = this is HostRaisedWasmException || this is InvocationException && error == InvocationError.ThrownException

/** The generated functions running when a trap left them, and the access that failed if it was one. */
internal class NativeTraceRecord {
    private var frames = IntArray(INITIAL_FRAMES * 2)
    private var size = 0
    var access: FailedMemoryAccess? = null

    fun add(
        address: Int,
        position: Int,
    ) {
        if (size == frames.size) frames = frames.copyOf(size * 2)
        frames[size++] = address
        frames[size++] = position
    }

    fun attachTo(failure: InvocationException) {
        for (index in 0 until size step 2) failure.ranCompiled(frames[index], frames[index + 1])
        access?.let(failure::failedAccess)
    }

    private companion object {
        const val INITIAL_FRAMES = 16
    }
}

// The most that Chasm lets any stack take.
private const val MAXIMUM_STACK_BYTES = 256L shl 20

private val TypeWord.isHalfWord: Boolean
    get() = storage == TypeWord.I32 || storage == TypeWord.F32

/** The runtime expects the bits of an i32 or f32 sign extended; generated code leaves the upper half undefined. */
private fun canonical(
    value: Long,
    type: TypeWord,
): Long = if (type.isHalfWord) value.toInt().toLong() else value

@OptIn(UnsafeHostApi::class)
private class NativeFunction(
    private val module: NativeModule,
    private val code: Long,
    private val type: CanonicalFunctionType,
) : CompiledFunction {

    override fun invoke(
        context: ExecutionContext,
        frame: LongArray,
        fp: Int,
    ) = try {
        module.run(context, code, type, context.compiledCallDepth, frame, fp) { index, value ->
            // A nested call can have replaced the stack's storage.
            context.vstack.setFrameSlot(fp, index, value)
        }
    } catch (failure: InvocationException) {
        // The interpreter's frames come next.
        if (context.config.stacktraces) failure.ranCompiled(InvocationException.ENTERED_COMPILED_CODE, -1)
        throw failure
    }

    override fun call(
        context: ExecutionContext,
        values: LongArray,
        depth: Int,
    ) = module.run(context, code, type, depth, values, 0) { index, value -> values[index] = value }
}
