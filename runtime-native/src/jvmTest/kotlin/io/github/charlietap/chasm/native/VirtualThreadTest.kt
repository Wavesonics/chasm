package io.github.charlietap.chasm.native

import com.goncalossilva.resources.Resource
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.runtime.value.NumberValue.I32
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VirtualThreadTest {

    init {
        useRequestedConvention()
    }

    @Test
    fun `machine code uses the stack of whatever carries a virtual thread`() {
        val module = module(Resource("native/edges.wasm").readBytes()).expect("fixture did not decode")
        val compilation = compile(module)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            List(100) {
                executor.submit {
                    val store = store()
                    val imports = imports(store) {
                        function {
                            moduleName = "env"
                            entityName = "host"
                            type {
                                params { i32() }
                                results { i32() }
                            }
                            // Lets another carrier take over in the middle of a call from the host.
                            reference { _, _ -> Thread.sleep(1) }
                        }
                    }
                    val instance = instance(store, module, imports, compilation = compilation).expect("instantiation failed")
                    repeat(5) {
                        val failure = assertIs<ChasmResult.Error<*>>(invoke(store, instance, "recurse", listOf(I32(0))))
                        assertTrue("CallStackExhausted" in failure.error.toString())
                        Thread.sleep(1)
                        assertEquals(listOf(I32(10)), invoke(store, instance, "pick", listOf(I32(0))).expect("pick failed"))
                        invoke(store, instance, "call_host", listOf(I32(1))).expect("call_host failed")
                    }
                }
            }.forEach(Future<*>::get)
        }
    }
}
