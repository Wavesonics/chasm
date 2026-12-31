package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.x64.NativeAbi
import io.github.charlietap.chasm.executor.invoker.compiled.callFunction
import io.github.charlietap.chasm.executor.invoker.compiled.raiseUnwinding
import io.github.charlietap.chasm.executor.invoker.compiled.resolveIndirectFunction
import io.github.charlietap.chasm.host.UnsafeHostApi
import io.github.charlietap.chasm.memory.nativeMemoryAddress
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
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toLong
import platform.posix.dlsym
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.ref.createCleaner

private typealias Enter = CFunction<(CPointer<LongVar>, CPointer<ByteVar>, CPointer<LongVar>, Long, Long) -> Int>
private typealias Helper = CFunction<(COpaquePointer?, Int, CPointer<LongVar>?) -> Int>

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
    private val block = nativeHeap.allocArray<LongVar>(NativeAbi.GLOBALS + globals.size)
    private val enter: CPointer<Enter> = checkNotNull(compilation.memory.address + compilation.code.entry).reinterpret()

    private val tableMirror = if (compilation.code.indirectCalls.isEmpty()) null else TableMirror(compilation, store, instance)

    @Suppress("unused")
    private val cleaner = createCleaner(block) { allocated -> nativeHeap.free(allocated) }

    init {
        block[NativeAbi.MEMORY_BASE] = memory?.let { memory -> nativeMemoryAddress(memory.data) } ?: 0L
        block[NativeAbi.HELPER] = helper.toLong()
        block[NativeAbi.MEMMOVE] = librarySymbol("memmove")
        block[NativeAbi.MEMSET] = librarySymbol("memset")
        block[NativeAbi.INTERRUPT] = if (compilation.interruptible) store.interrupt.nativeSignal().address else 0L
        block[NativeAbi.TABLE] = 0L
        block[NativeAbi.TABLE_SIZE] = 0L
        block[NativeAbi.STACK_LIMIT] = 0L
        block[NativeAbi.ENTRY_STACK_POINTER] = 0L
    }

    fun function(
        index: Int,
        type: FunctionType,
    ): CompiledFunction = NativeFunction(this, checkNotNull(compilation.memory.address + compilation.code.functions[index]), type)

    /** Generated code sees the memory's size and the globals through copies, which are current whenever it is running. */
    private fun publish() {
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
        code: CPointer<ByteVar>,
        type: FunctionType,
        depth: Int,
        arguments: LongArray,
        argumentsStart: Int,
        results: (Int, Long) -> Unit,
    ) {
        val budget = context.compiledStackLimit - depth
        if (budget <= 0) throw InvocationException(InvocationError.CallStackExhausted)
        val parameterCount = type.params.types.size
        val resultTypes = type.results.types
        val outer = active
        val activation = Activation(this, context, depth)
        memScoped {
            val values = allocArray<LongVar>(maxOf(parameterCount, resultTypes.size, 1))
            for (index in 0 until parameterCount) values[index] = arguments[argumentsStart + index]
            block[NativeAbi.STACK_BUDGET] = budget * CompiledStack.UNIT_BYTES
            publish()
            active = activation
            val outcome = try {
                enter(block, code, values, parameterCount.toLong(), resultTypes.size.toLong())
            } finally {
                active = outer
                collect()
            }
            if (outcome != NativeAbi.OK) throw activation.failure(outcome)
            for (index in resultTypes.indices) results(index, canonical(values[index], resultTypes[index]))
        }
    }

    /** Runs what generated code cannot do itself, on the stack of the code that asked. */
    private fun serve(
        activation: Activation,
        operation: Int,
        values: CPointer<LongVar>,
    ) {
        collect()
        val context = activation.context
        if (operation == NativeAbi.MEMORY_GROW) {
            val previous = checkNotNull(memory).grow(values[0].toInt())
            if (previous < 0 && store.config.limits.trapOnGrowFailure) throw InvocationException(InvocationError.MemoryGrowFailed)
            values[0] = previous.toLong()
        } else {
            val function = if (operation >= 0) {
                store.functions[instance.functionAddresses[operation].address]
            } else {
                val call = (NativeAbi.CALL_INDIRECT - operation) * 2
                val table = store.tables[instance.tableAddresses[compilation.code.indirectCalls[call]].address]
                val type = instance.runtimeTypes[compilation.code.indirectCalls[call + 1]]
                resolveIndirectFunction(context, table, type, block[NativeAbi.INDIRECT_ELEMENT].toInt())
            }
            val used = (block[NativeAbi.ENTRY_STACK_POINTER] - values.toLong()) / CompiledStack.UNIT_BYTES
            call(context, function, values, activation.depth + used.toInt())
        }
        publish()
    }

    private fun call(
        context: ExecutionContext,
        function: FunctionInstance,
        values: CPointer<LongVar>,
        depth: Int,
    ) {
        val parameters = function.functionType.params.types
        val results = function.functionType.results.types
        val array = LongArray(maxOf(parameters.size, results.size))
        for (index in parameters.indices) array[index] = canonical(values[index], parameters[index])
        callFunction(context, instance, function, array, depth)
        if (context.compiledUnwinding) raiseUnwinding(context)
        for (index in results.indices) values[index] = array[index]
    }

    private class Activation(
        val module: NativeModule,
        val context: ExecutionContext,
        val depth: Int,
    ) {
        var pending: Throwable? = null

        fun failure(code: Int): Throwable = when (code) {
            NativeAbi.UNREACHABLE -> InvocationException(InvocationError.Unreachable)
            NativeAbi.MEMORY_OUT_OF_BOUNDS -> InvocationException(InvocationError.MemoryOperationOutOfBounds)
            NativeAbi.DIVIDE_BY_ZERO -> InvocationException(InvocationError.CannotDivideIntegerByZero)
            NativeAbi.INTEGER_OVERFLOW -> InvocationException(InvocationError.IntegerOverflow)
            NativeAbi.CONVERSION_FAILED -> InvocationException(InvocationError.ConvertOperationFailed)
            NativeAbi.CALL_STACK_EXHAUSTED -> InvocationException(InvocationError.CallStackExhausted)
            NativeAbi.FUEL_EXHAUSTED -> InvocationException(InvocationError.FuelExhausted)
            NativeAbi.INTERRUPTED -> InvocationException(InvocationError.Interrupted)
            NativeAbi.PENDING_EXCEPTION -> checkNotNull(pending)
            else -> IllegalStateException("generated code returned $code")
        }
    }

    @ThreadLocal
    private companion object {

        /** The innermost entry into generated code on this thread. */
        var active: Activation? = null

        // Generated frames have no unwind tables, so an exception must not cross them. It waits in the activation while
        // the code returns PENDING_EXCEPTION, and is thrown again on the other side.
        @Suppress("TooGenericExceptionCaught")
        val helper: CPointer<Helper> = staticCFunction { _, operation, values ->
            val activation = checkNotNull(active)
            try {
                activation.module.serve(activation, operation, checkNotNull(values))
                NativeAbi.OK
            } catch (failure: Throwable) {
                activation.pending = failure
                activation.module.publish()
                NativeAbi.PENDING_EXCEPTION
            }
        }
    }
}

private fun librarySymbol(name: String): Long = checkNotNull(dlsym(null, name)) { "$name not found" }.toLong()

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
    private val code: CPointer<ByteVar>,
    private val type: FunctionType,
) : CompiledFunction {

    override fun invoke(
        context: ExecutionContext,
        frame: LongArray,
        fp: Int,
    ) = module.run(context, code, type, context.compiledCallDepth, frame, fp) { index, value ->
        // A nested call can have replaced the stack's storage.
        context.vstack.setFrameSlot(fp, index, value)
    }

    override fun call(
        context: ExecutionContext,
        values: LongArray,
        depth: Int,
    ) = module.run(context, code, type, depth, values, 0) { index, value -> values[index] = value }
}
