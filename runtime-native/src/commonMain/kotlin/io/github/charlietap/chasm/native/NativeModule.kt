package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.FailedAccess
import io.github.charlietap.chasm.compiler.backend.native.NativeAbi
import io.github.charlietap.chasm.compiler.backend.native.TraceSites
import io.github.charlietap.chasm.executor.invoker.compiled.callFunction
import io.github.charlietap.chasm.executor.invoker.compiled.raiseUnwinding
import io.github.charlietap.chasm.executor.invoker.compiled.resolveIndirectFunction
import io.github.charlietap.chasm.host.UnsafeHostApi
import io.github.charlietap.chasm.runtime.diagnostic.FailedMemoryAccess
import io.github.charlietap.chasm.runtime.error.InvocationError
import io.github.charlietap.chasm.runtime.exception.InvocationException
import io.github.charlietap.chasm.runtime.execution.CompiledStack
import io.github.charlietap.chasm.runtime.execution.ExecutionContext
import io.github.charlietap.chasm.runtime.function.CompiledFunction
import io.github.charlietap.chasm.runtime.instance.FunctionInstance
import io.github.charlietap.chasm.runtime.instance.GlobalInstance
import io.github.charlietap.chasm.runtime.instance.MemoryInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.store.Store
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ValueType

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
    private val block = NativeWords(NativeAbi.GLOBALS + globals.size)
    private val bridge = conventionBridge
    private val entry = (compilation.memory.address + compilation.code.entry).let { address -> bridge?.entry(address) ?: address }

    // An entry copies its arguments out before it runs anything and its results in after, so nested entries can share this.
    private val values = NativeWords(
        instance.functionAddresses.maxOfOrNull { address ->
            val type = store.functions[address.address].functionType
            maxOf(type.params.types.size, type.results.types.size)
        }?.coerceAtLeast(1) ?: 1,
    )

    // On a thread whose stack is known only the store's own limit is needed besides.
    private val ownStackLimit = store.config.limits.stackBytes ?: MAXIMUM_STACK_BYTES

    private val tableMirror = if (compilation.code.indirectCalls.isEmpty()) null else TableMirror(compilation, store, instance)

    init {
        block[NativeAbi.MEMORY_BASE] = memory?.let { memory -> memoryAddress(memory.data) } ?: 0L
        block[NativeAbi.HELPER] = callable(helperAddress)
        block[NativeAbi.MEMMOVE] = callable(librarySymbol("memmove"))
        block[NativeAbi.MEMSET] = callable(librarySymbol("memset"))
        block[NativeAbi.INTERRUPT] = if (compilation.interruptible) store.interrupt.nativeSignal().address else 0L
    }

    fun function(
        index: Int,
        type: FunctionType,
    ): CompiledFunction = NativeFunction(this, compilation.memory.address + compilation.code.functions[index], type)

    private fun callable(function: Long): Long = bridge?.function(function) ?: function

    /** Generated code sees the memory's size and the globals through copies, which are current whenever it is running. */
    fun publish() {
        block[NativeAbi.MEMORY_BYTES] = memory?.size?.toLong() ?: 0L
        block[NativeAbi.FUEL] = store.fuel.remaining
        for (index in globals.indices) block[NativeAbi.GLOBALS + index] = globals[index].value
        tableMirror?.let { mirror ->
            mirror.update()
            block[NativeAbi.TABLE] = mirror.address
            block[NativeAbi.TABLE_SIZE] = mirror.size
        }
    }

    private fun collect() {
        store.fuel.remaining = maxOf(block[NativeAbi.FUEL], 0L)
        for (index in globals.indices) {
            val value = block[NativeAbi.GLOBALS + index]
            globals[index].value = if (globals[index].type.valueType.isHalfWord) value.toInt().toLong() else value
        }
    }

    fun run(
        context: ExecutionContext,
        code: Long,
        type: FunctionType,
        depth: Int,
        arguments: LongArray,
        argumentsStart: Int,
        results: (Int, Long) -> Unit,
    ) {
        useStack(lastKnownStack(), context, depth)
        val parameterCount = type.params.types.size
        val resultTypes = type.results.types
        val outer = active
        val activation = Activation(this, context, depth)
        for (index in 0 until parameterCount) values[index] = arguments[argumentsStart + index]
        publish()
        active = activation
        val outcome = try {
            var outcome: Int
            do {
                outcome = enter(entry, block.address, code, values.address, parameterCount.toLong(), resultTypes.size.toLong())
            } while (outcome == NativeAbi.WRONG_STACK && foundAnotherStack(context, depth))
            outcome
        } finally {
            active = outer
            collect()
        }
        if (outcome != NativeAbi.OK) throw activation.failure(outcome)
        for (index in resultTypes.indices) results(index, canonical(values[index], resultTypes[index]))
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
        collect()
        val context = activation.context
        if (operation == NativeAbi.MEMORY_GROW) {
            val previous = checkNotNull(memory).grow(readWord(values).toInt())
            if (previous < 0 && store.config.limits.trapOnGrowFailure) throw InvocationException(InvocationError.MemoryGrowFailed)
            writeWord(values, previous.toLong())
        } else {
            val function = if (operation >= 0) {
                store.functions[instance.functionAddresses[operation].address]
            } else {
                val call = (NativeAbi.CALL_INDIRECT - operation) * 2
                val table = store.tables[instance.tableAddresses[compilation.code.indirectCalls[call]].address]
                val type = instance.runtimeTypes[compilation.code.indirectCalls[call + 1]]
                resolveIndirectFunction(context, table, type, block[NativeAbi.INDIRECT_ELEMENT].toInt())
            }
            val used = (block[NativeAbi.ENTRY_STACK_POINTER] - values) / CompiledStack.UNIT_BYTES
            call(context, function, values, activation.depth + used.toInt())
        }
        publish()
    }

    private fun call(
        context: ExecutionContext,
        function: FunctionInstance,
        values: Long,
        depth: Int,
    ) {
        val parameters = function.functionType.params.types
        val results = function.functionType.results.types
        val array = LongArray(maxOf(parameters.size, results.size))
        for (index in parameters.indices) array[index] = canonical(readWord(values + index * Long.SIZE_BYTES), parameters[index])
        callFunction(context, instance, function, array, depth)
        if (context.compiledUnwinding) raiseUnwinding(context)
        for (index in results.indices) writeWord(values + index * Long.SIZE_BYTES, array[index])
    }
}

/** One entry into generated code that has not returned. */
internal class Activation(
    val module: NativeModule,
    val context: ExecutionContext,
    val depth: Int,
) {
    var pending: Throwable? = null
    var trace: NativeTraceRecord? = null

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
        NativeAbi.PENDING_EXCEPTION -> checkNotNull(pending)
        else -> IllegalStateException("generated code returned $code")
    }
}

/**
 * Does what generated code asked for in [operation], and returns [NativeAbi.OK] or a trap code. Generated frames have no
 * unwind tables, so an exception must not cross them. It waits in the activation while the code returns
 * [NativeAbi.PENDING_EXCEPTION], and is thrown again on the other side.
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
    } catch (failure: Throwable) {
        activation.pending = failure
        activation.module.publish()
        NativeAbi.PENDING_EXCEPTION
    }
}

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

private val ValueType.isHalfWord: Boolean
    get() = this is ValueType.Number && (numberType == NumberType.I32 || numberType == NumberType.F32)

/** The runtime expects the bits of an i32 or f32 sign extended; generated code leaves the upper half undefined. */
private fun canonical(
    value: Long,
    type: ValueType,
): Long = if (type.isHalfWord) value.toInt().toLong() else value

@OptIn(UnsafeHostApi::class)
private class NativeFunction(
    private val module: NativeModule,
    private val code: Long,
    private val type: FunctionType,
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
        if (context.config.debugInfo) failure.ranCompiled(InvocationException.ENTERED_COMPILED_CODE, -1)
        throw failure
    }

    override fun call(
        context: ExecutionContext,
        values: LongArray,
        depth: Int,
    ) = module.run(context, code, type, depth, values, 0) { index, value -> values[index] = value }
}
