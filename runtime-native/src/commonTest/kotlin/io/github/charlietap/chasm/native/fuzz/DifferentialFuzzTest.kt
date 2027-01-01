package io.github.charlietap.chasm.native.fuzz

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.config.GCStrategy
import io.github.charlietap.chasm.config.GCThreshold
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.error.ChasmError
import io.github.charlietap.chasm.embedding.exports
import io.github.charlietap.chasm.embedding.gc
import io.github.charlietap.chasm.embedding.global.readGlobal
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory.readBytes
import io.github.charlietap.chasm.embedding.memory.sizeMemory
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.remainingFuel
import io.github.charlietap.chasm.embedding.resetFuel
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Global
import io.github.charlietap.chasm.embedding.shapes.Memory
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.embedding.validate
import io.github.charlietap.chasm.host.HostFunctionException
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.native.WindowsConvention
import io.github.charlietap.chasm.native.compile
import io.github.charlietap.chasm.native.conventionBridge
import io.github.charlietap.chasm.native.environmentVariable
import io.github.charlietap.chasm.native.hostTarget
import io.github.charlietap.chasm.native.instance
import io.github.charlietap.chasm.native.useRequestedConvention
import io.github.charlietap.chasm.runtime.ext.toReferenceValue
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue.F32
import io.github.charlietap.chasm.runtime.value.NumberValue.F64
import io.github.charlietap.chasm.runtime.value.NumberValue.I32
import io.github.charlietap.chasm.runtime.value.NumberValue.I64
import io.github.charlietap.chasm.runtime.value.ReferenceValue
import io.github.charlietap.chasm.type.AbstractHeapType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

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
        val module = module(generated.bytes).expect("the generated module did not decode")
        validate(module).expect("the generated module is not valid")
        val random = Random(seed)
        val strategy = if (generated.usesObjects) GCStrategy.entries.random(random) else GCStrategy.ARENA
        // Collects whenever a page is full, where the strategy lets it.
        val config = StoreConfig(meterFuel = true, interruptible = random.nextBoolean(), gcStrategy = strategy, gcThreshold = GCThreshold.KB(0))
        val subjects = listOf(null, false, true).map { allocateRegisters -> Subject(module, generated, config, allocateRegisters) }
        repeat(CALLS) { call ->
            val function = random.nextInt(generated.functions.size)
            val arguments = generated.functions[function].parameters.map { kind -> argument(kind, random) }
            val reported = subjects.map { subject -> subject.call(function, arguments) }
            // The interpreter works the access out from its frame afterwards, and cannot once the operands are gone.
            val states = if (FAILED_ACCESS in reported[0]) reported else reported.map { state -> state.replace(FAILED_ACCESS, "") }
            // How deep calls can go is the one thing that differs, and it changes everything after.
            if (states.any { state -> CALL_STACK_EXHAUSTED in state }) {
                outcomes.count(CALL_STACK_EXHAUSTED)
                return null
            }
            outcomes.count(states[0].substringAfter("error=", "finished").substringBefore(")").substringBefore("("))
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
        config: StoreConfig,
        allocateRegisters: Boolean?,
    ) {
        private val store = store(config)
        private var nested = false
        private var reentries = 0
        private var exhausted = false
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
            interpretedInstance(store, module, imports, DIAGNOSTICS)
        } else {
            val compilation = compile(module, allocateRegisters, config.meterFuel, config.interruptible, traceable = true)
            instance(store, module, imports, DIAGNOSTICS, compilation) { reasons -> error("not compiled: $reasons") }
        }.expect("instantiation failed")

        private val exported = exports(instance).associate { export -> export.name to export.value }
        private val memory = exported.getValue("memory") as Memory
        private val globals = generated.globals.map { index -> exported.getValue("g$index") as Global }

        private var collections = 0

        /** Fails for some arguments, and for others first collects garbage or enters the module again. */
        private fun host(argument: Int): Int {
            if (argument % 13 == 5) throw HostFunctionException("refused")
            // Each collection reads the whole stack, which deep recursion makes long.
            if (generated.usesObjects && argument % 3 == 0 && collections++ < MAXIMUM_COLLECTIONS) gc(store).expect("the collection failed")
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
                val outcome = describe(invoke(store, instance, "f$function", arguments))
                if (CALL_STACK_EXHAUSTED in outcome) exhausted = true
                return outcome.replace(FAILED_ACCESS, "").hashCode()
            } finally {
                nested = false
            }
        }

        fun call(
            function: Int,
            arguments: List<ExecutionValue>,
        ): String {
            reentries = 0
            resetFuel(store).expect("no fuel to reset")
            addFuel(store, FUEL).expect("no fuel to add")
            val outcome = describe(invoke(store, instance, "f$function", arguments))
            val size = sizeMemory(store, memory).expect("no memory size")
            val contents = ByteArray(size)
            readBytes(store, memory, contents, 0, contents.size).expect("no memory")
            val values = globals.map { global -> bits(readGlobal(store, global).expect("no global")) }
            val tables = store.store.tables.map { table -> table.elements.map { element -> bits(element.toReferenceValue()) } }
            return "${if (exhausted) CALL_STACK_EXHAUSTED else ""}$outcome, fuel ${remainingFuel(store).expect("no fuel")}, $size bytes ${contents.contentHashCode()}, globals $values, tables $tables"
        }

        private fun describe(result: ChasmResult<List<ExecutionValue>, ChasmError.ExecutionError>): String = when (result) {
            is ChasmResult.Success -> result.result.map(::bits).toString()
            is ChasmResult.Error -> "${result.error} ${result.error.trap}"
        }

        private fun bits(value: ExecutionValue): String = when (value) {
            is F32 -> "f32:${value.value.toRawBits()}"
            is F64 -> "f64:${value.value.toRawBits()}"
            is ReferenceValue.Null -> "null"
            is ReferenceValue.Function -> "function ${value.address.address}"
            is ReferenceValue -> value::class.simpleName.orEmpty()
            else -> value.toString()
        }
    }

    private companion object {
        const val CALL_STACK_EXHAUSTED = "CallStackExhausted"
        const val DEFAULT_COUNT = 300
        const val MAXIMUM_COLLECTIONS = 50
        const val CALLS = 8
        const val MAXIMUM_REENTRIES = 5
        const val FUEL = 2000L
        const val MAXIMUM_DIFFERENCES = 5
        val FAILED_ACCESS = Regex("""\n *memory \d+, [^\n]*""")
        val NOTHING = ReferenceValue.Null(AbstractHeapType.None)
        val DIAGNOSTICS = RuntimeConfig(debugInfo = true)
    }
}
