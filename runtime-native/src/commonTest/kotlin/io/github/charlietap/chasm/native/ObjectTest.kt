package io.github.charlietap.chasm.native

import com.goncalossilva.resources.Resource
import io.github.charlietap.chasm.config.GCStrategy
import io.github.charlietap.chasm.config.GCThreshold
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.gc
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.host.HostGlobal
import io.github.charlietap.chasm.host.HostResources
import io.github.charlietap.chasm.host.global
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue.I32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.github.charlietap.chasm.embedding.instance as interpretedInstance

/** Collection, exceptions and calls by reference where machine frames are involved, which the spec suite does not reach. */
class ObjectTest {

    init {
        useRequestedConvention()
    }

    private val module = module(Resource("native/objects.wasm").readBytes()).expect("fixture did not decode")

    private inner class Subject(
        val store: Store,
        allocateRegisters: Boolean?,
    ) {
        var host: (Int) -> Int = { it }
        var global: ((HostGlobal) -> Unit)? = null
        val instance: Instance

        init {
            val imports = imports(store) {
                function {
                    moduleName = "env"
                    entityName = "host"
                    type {
                        params { i32() }
                        results { i32() }
                    }
                    reference { parameters, results ->
                        global?.invoke(contextOf<HostResources>().global(COUNT))
                        results.writeI32(0, host(parameters.readI32(0)))
                    }
                }
            }
            instance = if (allocateRegisters == null) {
                interpretedInstance(store, module, imports).expect("instantiation failed")
            } else {
                val compilation = compile(module, allocateRegisters)
                assertTrue(compilation is NativeCompilation.Compiled, (compilation as? NativeCompilation.Unsupported)?.reasons.toString())
                instance(store, module, imports, compilation = compilation).expect("instantiation failed")
            }
        }

        fun call(
            function: String,
            vararg arguments: ExecutionValue,
        ): ChasmResult<List<ExecutionValue>, *> = invoke(store, instance, function, arguments.toList())

        fun outcome(
            function: String,
            vararg arguments: ExecutionValue,
        ): String = when (val result = call(function, *arguments)) {
            is ChasmResult.Success -> result.result.toString()
            is ChasmResult.Error -> result.error.toString()
        }
    }

    private fun compiled(config: StoreConfig = StoreConfig()) = listOf(false, true).map { registers -> Subject(store(config), registers) }

    private fun assertAgree(
        config: StoreConfig = StoreConfig(),
        outcome: (Subject) -> Any,
    ) {
        val expected = outcome(Subject(store(config), null))
        compiled(config).forEach { subject -> assertEquals(expected, outcome(subject)) }
    }

    @Test
    fun `objects that only frames hold survive every collection`() {
        val config = StoreConfig(gcStrategy = GCStrategy.TRADITIONAL, gcThreshold = GCThreshold.KB(0))
        assertAgree(config) { subject -> List(3) { subject.outcome("nest", I32(60)) } + subject.outcome("sum_kept") }
        compiled(config).forEach { subject ->
            subject.call("churn", I32(200_000))
            assertTrue(subject.store.store.heap.allocatedGuestBytes() < 1 shl 20, "nothing was collected")
        }
    }

    @Test
    fun `a call from the host does not free what its callers hold`() {
        for (strategy in listOf(GCStrategy.ARENA, GCStrategy.TRADITIONAL)) {
            compiled(StoreConfig(gcStrategy = strategy, gcThreshold = GCThreshold.KB(0))).forEach { subject ->
                var inside = false
                subject.host = { value ->
                    if (!inside) {
                        inside = true
                        subject.outcome(if (value % 3 == 0) "hold_around_host" else "churn", I32(20))
                        inside = false
                    }
                    2 * value
                }
                val values = (1..40).sum()
                assertEquals("[I32(value=${2 * values + 2 * values + 1000})]", subject.outcome("hold_around_host", I32(40)))
            }
        }
    }

    @Test
    fun `a global keeps its object from every collection`() {
        for (strategy in listOf(GCStrategy.ARENA, GCStrategy.TRADITIONAL, GCStrategy.MANUAL)) {
            assertAgree(StoreConfig(gcStrategy = strategy, gcThreshold = GCThreshold.KB(0))) { subject ->
                List(5) { depth ->
                    val nested = subject.outcome("nest", I32(depth))
                    gc(subject.store).expect("collection failed")
                    listOf(nested, subject.outcome("churn", I32(100)), subject.outcome("sum_kept"))
                }
            }
        }
    }

    @Test
    fun `a host reads and writes a global that is not exported`() {
        assertAgree { subject ->
            val seen = ArrayList<Long>()
            var held: HostGlobal? = null
            val before = subject.outcome("count_around_host", I32(4))
            subject.global = { global ->
                seen += global.rawValue
                global.rawValue += 100
                held = global
            }
            val during = listOf(subject.outcome("count_around_host", I32(5)), subject.outcome("count_around_host", I32(6)))
            subject.global = null
            listOf(before, during, seen, subject.outcome("count_around_host", I32(7)), held?.rawValue)
        }
    }

    @Test
    fun `arrays of every length are read and written`() {
        assertAgree { subject ->
            buildList {
                for (length in listOf(1, 97, 1023, 1024, 5000)) {
                    for (index in listOf(0, length - 1, length, length + 1, -1, Int.MIN_VALUE)) {
                        for (value in listOf(0x12345, -1, 0x80)) add(subject.outcome("arrays", I32(length), I32(index), I32(value)))
                    }
                }
            }
        }
    }

    @Test
    fun `a missing object is the same error as in the interpreter`() {
        assertAgree { subject -> List(6) { kind -> subject.outcome("missing", I32(kind), I32(3)) } }
    }

    @Test
    fun `a handler finds its frame as the throw left it`() {
        for (kind in 0..2) assertAgree { subject -> List(3) { depth -> subject.outcome("catch", I32(depth * 4), I32(kind)) } }
        for (kind in 0..1) assertAgree { subject -> subject.outcome("catch_around", I32(1000), I32(kind)) }
        for (kind in 0..2) assertAgree { subject -> subject.outcome("rethrow", I32(kind)) }
    }

    @Test
    fun `an exception passes through the host to a handler outside it`() {
        assertAgree { subject ->
            subject.host = { (invokeInside(subject) as I32).value }
            subject.outcome("catch", I32(3), I32(3)) + subject.outcome("catch", I32(3), I32(0))
        }
    }

    private fun invokeInside(subject: Subject): ExecutionValue = when (val result = subject.call("catch", I32(2), I32(1))) {
        is ChasmResult.Success -> result.result.single()
        is ChasmResult.Error -> error(result.error.toString())
    }

    @Test
    fun `calls by reference reach every kind of function`() {
        assertAgree { subject ->
            subject.host = { it + 100 }
            val other = Subject(subject.store, null)
            other.host = { it + 1000 }
            val foreign = (other.call("reference_to_host") as ChasmResult.Success).result.single()
            listOf(
                subject.outcome("call_reference", I32(0), I32(21)),
                subject.outcome("call_reference", I32(1), I32(21)),
                subject.outcome("call_reference", I32(2), I32(21)),
                subject.outcome("call_given", foreign, I32(21)),
            )
        }
    }

    @Test
    fun `tail calls use no stack however many parameters they take`() {
        assertAgree { subject ->
            subject.host = { it - 1 }
            listOf(10, 11, 1_000_000, 1_000_001).map { count -> subject.outcome("tail_calls", I32(count)) } + subject.outcome("tail_call_host", I32(5))
        }
    }

    private companion object {
        const val COUNT = 1
    }
}
