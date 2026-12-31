package io.github.charlietap.chasm.native

import com.goncalossilva.resources.Resource
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.interrupt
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
import io.github.charlietap.chasm.runtime.memory.LinearMemory
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue.F32
import io.github.charlietap.chasm.runtime.value.NumberValue.F64
import io.github.charlietap.chasm.runtime.value.NumberValue.I32
import io.github.charlietap.chasm.runtime.value.NumberValue.I64
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

/** What the spec suite does not reach. Each test makes the interpreter and both kinds of machine code do the same. */
class NativeInstanceTest {

    init {
        useRequestedConvention()
    }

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
    ): List<Subject> = listOf(null, false, true).map { allocateRegisters ->
        Subject(store(config), Host()).apply {
            instance = if (allocateRegisters == null) {
                interpretedInstance(store, module, imports()).expect("instantiation failed")
            } else {
                compiled(allocateRegisters)
            }
        }
    }

    private fun Subject.compiled(allocateRegisters: Boolean = true): Instance {
        val config = store.store.config
        val compilation = compile(module, allocateRegisters, config.meterFuel, config.interruptible)
        return instance(store, module, imports(), compilation = compilation) { reasons -> error("fell back: $reasons") }.expect("instantiation failed")
    }

    private fun Subject.imports() = imports(store) {
        function {
            moduleName = "env"
            entityName = "host"
            type {
                params { i32() }
                results { i32() }
            }
            reference { parameters, results ->
                host.tableBody?.invoke(contextOf<HostResources>().table(0))
                results.writeI32(0, host.body(parameters.readI32(0)))
            }
        }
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
    fun `another thread can stop a loop`() {
        for (metered in listOf(false, true)) {
            subjects(StoreConfig(meterFuel = metered, interruptible = true)).forEach { subject ->
                if (metered) addFuel(subject.store, Long.MAX_VALUE).expect("no fuel to add")
                var interrupting: () -> Unit = { error("the host was not called") }
                subject.host.body = {
                    interrupting = afterDelay(INTERRUPT_DELAY_MILLISECONDS) { assertTrue(interrupt(subject.store).expect("no interrupt")) }
                    0
                }
                val failure = assertIs<ChasmResult.Error<*>>(subject.call("spin_after_host"))
                assertTrue("Interrupted" in failure.error.toString(), failure.error.toString())
                interrupting()
                assertEquals(I32(10), subject.result("pick", I32(0)))
            }
        }
    }

    @Test
    fun `modules in one store stop together`() {
        val store = store(StoreConfig(interruptible = true))
        val inner = Subject(store, Host())
        val outer = Subject(store, Host())
        for (subject in listOf(inner, outer)) subject.instance = subject.compiled()
        outer.host.body = {
            interrupt(store).expect("no interrupt")
            assertIs<ChasmResult.Error<*>>(inner.call("count", I32(1)))
            0
        }
        assertIs<ChasmResult.Error<*>>(outer.call("spin_after_host"))
        assertEquals(I32(1), inner.result("count", I32(1)))
    }

    @Test
    fun `a thread with a small stack runs out of it with a trap`() {
        subjects().drop(1).forEach { subject ->
            for (bytes in listOf(256 shl 10, 512 shl 10, 16 shl 20)) {
                onStackOf(bytes) {
                    val failure = assertIs<ChasmResult.Error<*>>(subject.call("recurse", I32(0)))
                    assertTrue("CallStackExhausted" in failure.error.toString(), failure.error.toString())
                    assertEquals(I32(10), subject.result("pick", I32(0)))
                }
            }
        }
    }

    @Test
    fun `calls that go back and forth through the host run out of stack with a trap`() {
        subjects().drop(1).forEach { subject ->
            var depth = 0
            subject.host.body = { argument ->
                depth++
                when (val result = subject.call("call_host", I32(argument))) {
                    is ChasmResult.Success -> 0
                    is ChasmResult.Error -> throw HostFunctionException(result.error.toString().substringAfterLast("error="))
                }
            }
            onStackOf(1 shl 20) {
                val failure = assertIs<ChasmResult.Error<*>>(subject.call("call_host", I32(1)))
                assertTrue("CallStackExhausted" in failure.error.toString(), failure.error.toString())
            }
            assertTrue(depth > 20, "only $depth calls deep")
        }
    }

    @Test
    fun `nothing past the memory can be accessed`() {
        val store = store()
        val subject = Subject(store, Host())
        subject.instance = subject.compiled()
        val memory = store.store.memories.single()
        assertGuarded(memory.data)
        assertEquals(I32(9), subject.result("grow_and_touch"))
        assertEquals(2 * 65536, memory.data.byteSize)
        assertGuarded(memory.data)
    }

    private fun assertGuarded(memory: LinearMemory) {
        val start = memoryAddress(memory)
        val mappings = SystemFileSystem.source(Path("/proc/self/maps")).buffered().use { source -> source.readString() }
            .lines()
            .filter(String::isNotEmpty)
            .map { line ->
                val (from, to) = line.substringBefore(' ').split('-').map { address -> address.toULong(16).toLong() }
                Triple(from, to, line.substringAfter(' ').take(4))
            }

        fun permissions(address: Long) = mappings.single { (from, to) -> address in from until to }
        assertEquals("rw-p", permissions(start).third)
        assertEquals("rw-p", permissions(start + memory.byteSize - 1).third)
        val guard = permissions(start + memory.byteSize)
        assertEquals("---p", guard.third)
        assertTrue(guard.second >= start + GUARDED_BYTES, "the guard ends at ${guard.second - start}")
    }

    @Test
    fun `machine code can be switched off`() {
        withSetting("chasm.native", "off") {
            var reasons = emptyMap<String, Int>()
            val store = store()
            val subject = Subject(store, Host())
            subject.instance = instance(store, module, subject.imports()) { found -> reasons = found }.expect("instantiation failed")
            assertEquals(setOf("machine code is switched off by chasm.native"), reasons.keys)
            assertEquals(I32(10), subject.result("pick", I32(0)))
        }
        assertIs<NativeCompilation.Compiled>(compile(module))
    }

    private companion object {
        const val INTERRUPT_DELAY_MILLISECONDS = 20
    }
}
