package io.github.charlietap.chasm.native

import com.goncalossilva.resources.Resource
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.remainingFuel
import io.github.charlietap.chasm.embedding.resetFuel
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.host.HostFunctionException
import io.github.charlietap.chasm.host.HostResources
import io.github.charlietap.chasm.host.HostTable
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.table
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue.F32
import io.github.charlietap.chasm.runtime.value.NumberValue.F64
import io.github.charlietap.chasm.runtime.value.NumberValue.I32
import io.github.charlietap.chasm.runtime.value.NumberValue.I64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

/** What the spec suite does not reach. Each test makes the interpreter and both kinds of machine code do the same. */
class NativeInstanceTest {

    private val module = module(Resource("native/edges.wasm").readBytes()).expect("fixture did not decode")

    private class Subject(
        val store: Store,
        val host: Host,
    ) {
        lateinit var instance: Instance

        fun call(
            function: String,
            vararg arguments: ExecutionValue,
        ): ChasmResult<List<ExecutionValue>, *> = invoke(store, instance, function, arguments.toList())

        fun result(
            function: String,
            vararg arguments: ExecutionValue,
        ): ExecutionValue = when (val result = call(function, *arguments)) {
            is ChasmResult.Success -> result.result.single()
            is ChasmResult.Error -> error("$function failed: ${result.error}")
        }
    }

    private class Host {
        var body: (Int) -> Int = { it }
        var tableBody: ((HostTable) -> Unit)? = null
    }

    private fun subjects(
        config: StoreConfig = StoreConfig(),
        onFallback: (Map<String, Int>) -> Unit = { reasons -> error("fell back: $reasons") },
    ): List<Subject> = listOf(null, false, true).map { allocateRegisters ->
        val subject = Subject(store(config), Host())
        val imports = imports(subject.store) {
            function {
                moduleName = "env"
                entityName = "host"
                type {
                    params { i32() }
                    results { i32() }
                }
                reference { parameters, results ->
                    subject.host.tableBody?.invoke(contextOf<HostResources>().table(0))
                    results.writeI32(0, subject.host.body(parameters.readI32(0)))
                }
            }
        }
        subject.instance = if (allocateRegisters == null) {
            interpretedInstance(subject.store, module, imports)
        } else {
            instance(subject.store, module, imports, compilation = compile(module, allocateRegisters, config.meterFuel), onFallback = onFallback)
        }.expect("instantiation failed")
        subject
    }

    @Test
    fun `mixed arguments beyond the registers agree with the interpreter`() {
        val subjects = subjects()
        val random = Random(7)
        repeat(500) {
            val arguments = arrayOf<ExecutionValue>(
                I32(random.nextInt()),
                I64(random.nextLong()),
                F32(random.nextFloat()),
                F64(random.nextDouble(-1e9, 1e9)),
                I32(random.nextInt()),
                I64(random.nextLong()),
                F32(Float.fromBits(random.nextInt())),
                F64(random.nextDouble()),
                I32(random.nextInt()),
                I64(random.nextLong()),
            )
            val (expected, plain, allocated) = subjects.map { subject -> subject.result("mix", *arguments) }
            assertEquals(expected, plain)
            assertEquals(expected, allocated)
        }
    }

    @Test
    fun `an address past the memory traps whatever its high bit`() {
        subjects().forEach { subject ->
            assertEquals(I32(0), subject.result("load", I32(65536 - 8)))
            for (address in listOf(65536 - 7, 65536, Int.MAX_VALUE, Int.MIN_VALUE, -1, -4)) {
                val failure = assertIs<ChasmResult.Error<*>>(subject.call("load", I32(address)))
                assertTrue("MemoryOperationOutOfBounds" in failure.error.toString(), "$address: ${failure.error}")
            }
        }
    }

    @Test
    fun `exhausting the stack is a trap that leaves the instance usable`() {
        subjects().forEach { subject ->
            repeat(3) {
                val failure = assertIs<ChasmResult.Error<*>>(subject.call("recurse", I32(0)))
                assertTrue("CallStackExhausted" in failure.error.toString(), failure.error.toString())
            }
            assertEquals(I32(10), subject.result("pick", I32(0)))
        }
    }

    @Test
    fun `an exception from the host crosses generated frames`() {
        val messages = subjects().map { subject ->
            subject.host.body = { throw HostFunctionException("no") }
            val failure = assertIs<ChasmResult.Error<*>>(subject.call("call_host", I32(1)))
            subject.host.body = { it * 2 }
            assertEquals(I32(9), subject.result("call_host", I32(4)))
            failure.error.toString()
        }
        assertEquals(1, messages.distinct().size, messages.toString())
    }

    @Test
    fun `the host can enter the instance again while it is running`() {
        subjects().forEach { subject ->
            subject.host.body = {
                val failure = subject.call("load", I32(-1))
                assertIs<ChasmResult.Error<*>>(failure)
                (subject.result("count", I32(5)) as I32).value
            }
            assertEquals(I32(105), subject.result("count_around_host"))
            assertEquals(I32(106), subject.result("count", I32(1)))
        }
    }

    @Test
    fun `an indirect call sees what the host wrote to the table`() {
        subjects().forEach { subject ->
            assertEquals(I32(10), subject.result("pick", I32(0)))
            assertEquals(I32(20), subject.result("pick", I32(1)))
            subject.host.tableBody = { table ->
                val first = table.readRaw(0)
                table.writeRaw(0, table.readRaw(1))
                table.writeRaw(1, first)
            }
            assertEquals(I32(20), subject.result("pick_after_host", I32(0)))
            assertEquals(I32(10), subject.result("pick", I32(1)))
        }
    }

    @Test
    fun `an indirect call to a missing element traps as it does in the interpreter`() {
        for (element in listOf(2, 3, -1)) {
            val errors = subjects().map { subject -> assertIs<ChasmResult.Error<*>>(subject.call("pick", I32(element))).error.toString() }
            assertEquals(1, errors.distinct().size, errors.toString())
        }
    }

    @Test
    fun `memory is usable as soon as it has grown`() {
        subjects().forEach { subject -> assertEquals(I32(9), subject.result("grow_and_touch")) }
    }

    @Test
    fun `fuel runs out where it does in the interpreter`() {
        val arguments = arrayOf<ExecutionValue>(I32(40), I64(1), F32(1f), F64(1.0), I32(1), I64(1), F32(1f), F64(1.0), I32(1), I64(1))
        val (expected, plain, allocated) = subjects(StoreConfig(meterFuel = true)).map { subject ->
            (0L..50L).map { fuel ->
                resetFuel(subject.store).expect("no fuel to reset")
                addFuel(subject.store, fuel).expect("no fuel to add")
                val result = subject.call("mix", *arguments)
                val outcome = if (result is ChasmResult.Error) result.error.toString() else "finished"
                outcome to remainingFuel(subject.store).expect("no fuel to read")
            }
        }
        assertEquals(expected, plain)
        assertEquals(expected, allocated)
        assertEquals(41, expected.count { (outcome, _) -> outcome != "finished" })
    }

    @Test
    fun `a call into the host shares the fuel of its caller`() {
        val remaining = subjects(StoreConfig(meterFuel = true)).map { subject ->
            addFuel(subject.store, 100).expect("no fuel to add")
            subject.host.body = { (subject.result("count", I32(5)) as I32).value }
            subject.result("count_around_host")
            remainingFuel(subject.store).expect("no fuel to read")
        }
        assertEquals(listOf(98L, 98L, 98L), remaining)
    }

    @Test
    fun `a store that allows interrupts is interpreted`() {
        val reasons = ArrayList<Map<String, Int>>()
        subjects(StoreConfig(interruptible = true)) { reasons += it }
        assertEquals(2, reasons.size)
    }
}
