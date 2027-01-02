package io.github.charlietap.chasm.native.fuzz

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.config.CpuLimits
import io.github.charlietap.chasm.config.KB
import io.github.charlietap.chasm.config.Limits
import io.github.charlietap.chasm.config.MB
import io.github.charlietap.chasm.config.MemoryLimits
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.config.fuel
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.collect
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.error.ExecutionError
import io.github.charlietap.chasm.embedding.error.TrapReason
import io.github.charlietap.chasm.embedding.error.WasmTrapException
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.global.readGlobal
import io.github.charlietap.chasm.embedding.global.readGlobalReference
import io.github.charlietap.chasm.embedding.memory.memoryByteSize
import io.github.charlietap.chasm.embedding.memory.readBytes
import io.github.charlietap.chasm.embedding.remainingFuel
import io.github.charlietap.chasm.embedding.resetFuel
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Global
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.embedding.value.ExecutionValue
import io.github.charlietap.chasm.embedding.value.NumberValue.F32
import io.github.charlietap.chasm.embedding.value.NumberValue.F64
import io.github.charlietap.chasm.embedding.value.NumberValue.I32
import io.github.charlietap.chasm.embedding.value.NumberValue.I64
import io.github.charlietap.chasm.embedding.value.ReferenceValue
import io.github.charlietap.chasm.host.HostFunctionException
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.native.WindowsConvention
import io.github.charlietap.chasm.native.compile
import io.github.charlietap.chasm.native.conventionBridge
import io.github.charlietap.chasm.native.decoded
import io.github.charlietap.chasm.native.environmentVariable
import io.github.charlietap.chasm.native.hostTarget
import io.github.charlietap.chasm.native.invoke
import io.github.charlietap.chasm.native.nativeInstance
import io.github.charlietap.chasm.native.runtime
import io.github.charlietap.chasm.native.storeInstance
import io.github.charlietap.chasm.native.useRequestedConvention
import io.github.charlietap.chasm.reference.ArrayReference
import io.github.charlietap.chasm.reference.ExceptionReference
import io.github.charlietap.chasm.reference.FunctionReference
import io.github.charlietap.chasm.reference.I31Reference
import io.github.charlietap.chasm.reference.StructReference
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_FUNCTION
import io.github.charlietap.chasm.runtime.encoder.RV_TYPE_MASK
import io.github.charlietap.chasm.runtime.ext.toReferenceValue
import io.github.charlietap.chasm.type.AbstractHeapType
import io.github.charlietap.chasm.type.ValueType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Runs generated modules interpreted and as machine code, with and without registers, and compares everything a host can
 * see after each call: results, errors, traps with their frames and failed accesses, fuel, memory and globals.
 *
 * `CHASM_FUZZ_COUNT` runs more modules than the suite does, starting from the seed in `CHASM_FUZZ_SEED`.
 */
class DifferentialFuzzTest {

    @Test
    fun `machine code does what the interpreter does`() {
        useRequestedConvention()
        fuzz(DEFAULT_COUNT)
    }

    @Test
    fun `code for the Windows convention does what the interpreter does`() {
        // The bridge is made for such hosts, and on Windows the test above already runs this code.
        if (hostTarget != NativeTarget.X64_SYSTEM_V) return
        val before = conventionBridge
        conventionBridge = WindowsConvention
        try {
            fuzz(DEFAULT_COUNT / 3)
        } finally {
            conventionBridge = before
        }
    }

    private fun fuzz(defaultCount: Int) {
        val first = environmentVariable("CHASM_FUZZ_SEED")?.toLong() ?: 0L
        val count = environmentVariable("CHASM_FUZZ_COUNT")?.toInt() ?: defaultCount
        val differences = ArrayList<String>()
        val outcomes = HashMap<String, Int>()
        for (seed in first until first + count) {
            try {
                compare(seed, outcomes)?.let { difference -> differences += "seed $seed: $difference" }
            } catch (failure: IllegalStateException) {
                differences += "seed $seed: ${failure.stackTraceToString()}"
            }
            if (differences.size == MAXIMUM_DIFFERENCES) break
        }
        println("[fuzz] $count modules from $first: ${outcomes.entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" }}")
        if (differences.isNotEmpty()) fail(differences.joinToString("\n"))
    }

    private fun compare(
        seed: Long,
        outcomes: MutableMap<String, Int>,
    ): String? {
        val generated = generateModule(seed)
        val module = decoded(generated.bytes)
        val random = Random(seed)
        // Collects each time this much was allocated.
        val heap = if (generated.usesObjects) listOf(null, 64.KB, 1.MB).random(random) else null
        val config = RuntimeConfig(
            interrupts = random.nextBoolean(),
            stacktraces = true,
            limits = Limits(cpu = CpuLimits.Metered(FUEL.fuel), memory = MemoryLimits(gcHeap = heap)),
        )
        val subjects = try {
            listOf(null, false, true).map { allocateRegisters -> Subject(module, generated, config, allocateRegisters) }
        } catch (failure: WasmTrapException) {
            if (failure.trap.reason != TrapReason.GUEST_HEAP_EXHAUSTED) throw failure
            outcomes.count("too large for the heap")
            return null
        }
        repeat(CALLS) { call ->
            val function = random.nextInt(generated.functions.size)
            val arguments = generated.functions[function].parameters.map { kind -> argument(kind, random) }
            val states = subjects.map { subject -> subject.call(function, arguments) }
            // How much fits in the stack and the heap is all that differs, and it changes everything after.
            EXHAUSTED.firstOrNull { limit -> states.any { state -> limit in state } }?.let { limit ->
                outcomes.count(limit)
                return null
            }
            outcomes.count(if (states[0].startsWith("[")) "finished" else states[0].lineSequence().first().substringBefore(",").substringBefore(":"))
            if (states.distinct().size > 1) {
                return "call $call, f$function$arguments\n  interpreted: ${states[0]}\n  stack only:  ${states[1]}\n  registers:   ${states[2]}"
            }
        }
        return null
    }

    private fun MutableMap<String, Int>.count(outcome: String) {
        this[outcome] = (this[outcome] ?: 0) + 1
    }

    private fun argument(
        kind: Kind,
        random: Random,
    ): ExecutionValue = when (kind) {
        Kind.I32 -> I32(if (random.nextBoolean()) random.nextInt(-3, 100) else random.nextInt())
        Kind.I64 -> I64(if (random.nextBoolean()) random.nextLong(-3, 100) else random.nextLong())
        Kind.F32 -> F32(random.nextInt(-100, 100) / 8f)
        Kind.F64 -> F64(random.nextDouble(-1e10, 1e10))
        else -> NOTHING
    }

    private class Subject(
        module: Module,
        private val generated: GeneratedModule,
        config: RuntimeConfig,
        allocateRegisters: Boolean?,
    ) {
        private val store = store(config)
        private val runtime = store.runtime()
        private var nested = false
        private var reentries = 0
        private var exhausted: String? = null
        private val imports = imports(store) {
            function {
                moduleName = "env"
                entityName = "host"
                type {
                    params { i32() }
                    results { i32() }
                }
                reference { parameters, results -> results.writeI32(0, host(parameters.readI32(0))) }
            }
        }
        private val instance = if (allocateRegisters == null) {
            storeInstance(store, module, imports)
        } else {
            val compilation = compile(module, allocateRegisters, meterFuel = true, interruptible = config.interrupts, traceable = true)
            nativeInstance(store, module, imports, compilation) { reasons -> error("not compiled: $reasons") }
        }.expect("instantiation failed")

        private val exported = exports(instance).all.associate { export -> export.name to export.value }
        private val memory = exported.getValue("memory") as Memory
        private val globals = generated.globals.map { index -> exported.getValue("g$index") as Global }

        private var collections = 0

        /** Fails for some arguments, and for others first collects garbage or enters the module again. */
        private fun host(argument: Int): Int {
            if (argument % 13 == 5) throw HostFunctionException("refused")
            // Each collection reads the whole stack, which deep recursion makes long.
            if (generated.usesObjects && argument % 3 == 0 && collections++ < MAXIMUM_COLLECTIONS) collect(store)
            if (argument % 5 != 2 || nested || reentries == MAXIMUM_REENTRIES) return argument * 31 + 7
            nested = true
            reentries++
            try {
                val function = (argument and 0xFF) % generated.functions.size
                val arguments = generated.functions[function].parameters.map { kind ->
                    when (kind) {
                        Kind.I32 -> I32(argument)
                        Kind.I64 -> I64(argument.toLong())
                        Kind.F32 -> F32(1.5f)
                        Kind.F64 -> F64(-2.5)
                        else -> NOTHING
                    }
                }
                val outcome = describe(invoke(instance, "f$function", arguments))
                EXHAUSTED.firstOrNull { limit -> limit in outcome }?.let { limit -> exhausted = limit }
                return outcome.hashCode()
            } finally {
                nested = false
            }
        }

        fun call(
            function: Int,
            arguments: List<ExecutionValue>,
        ): String {
            reentries = 0
            resetFuel(store)
            addFuel(store, FUEL)
            val outcome = describe(invoke(instance, "f$function", arguments))
            val size = memoryByteSize(memory)
            val contents = ByteArray(size)
            readBytes(memory, contents, 0, contents.size)
            val values = globals.map { global -> if (global.type.valueType is ValueType.Reference) kind(readGlobalReference(global)) else readGlobal(global).toString() }
            val tables = runtime.tables.map { table -> table.elements.map { element -> if (element and RV_TYPE_MASK == RV_TYPE_FUNCTION) element else element and RV_TYPE_MASK } }
            return "${exhausted.orEmpty()}$outcome, fuel ${remainingFuel(store)}, $size bytes ${contents.contentHashCode()}, globals $values, tables $tables"
        }

        private fun describe(result: ChasmResult<List<ExecutionValue>, ExecutionError>): String = when (result) {
            is ChasmResult.Success -> result.result.map(::bits).toString()
            is ChasmResult.Error -> when (val error = result.error) {
                is ExecutionError.Thrown -> "uncaught exception"
                else -> error.toString()
            }
        }

        private fun bits(value: ExecutionValue): String = when (value) {
            is F32 -> "f32:${value.value.toRawBits()}"
            is F64 -> "f64:${value.value.toRawBits()}"
            is ReferenceValue.Null -> "null"
            is ReferenceValue -> value::class.simpleName.orEmpty()
            else -> value.toString()
        }
    }

    private companion object {
        /** Two hosts cannot compare objects, but for an i31, which is a number. */
        fun kind(reference: Any?): String = when (reference) {
            is I31Reference -> reference.toString()
            is StructReference -> "struct"
            is ArrayReference -> "array"
            is FunctionReference -> "function"
            is ExceptionReference -> "exception"
            else -> reference.toString()
        }

        val EXHAUSTED = listOf("call stack exhausted", "guest heap exhausted")
        const val DEFAULT_COUNT = 300
        const val MAXIMUM_COLLECTIONS = 50
        const val CALLS = 8
        const val MAXIMUM_REENTRIES = 5
        const val FUEL = 2000L
        const val MAXIMUM_DIFFERENCES = 5
        val NOTHING = ReferenceValue.Null(AbstractHeapType.None)
    }
}
