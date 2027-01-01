package io.github.charlietap.chasm.native

import com.github.michaelbull.result.getOrElse
import com.goncalossilva.resources.Resource
import io.github.charlietap.chasm.ast.module.typeResolver
import io.github.charlietap.chasm.cir.CirModule
import io.github.charlietap.chasm.compiler.backend.native.LoweringOptions
import io.github.charlietap.chasm.compiler.backend.native.ModuleLowerer
import io.github.charlietap.chasm.compiler.backend.native.NativeCodeIdentity
import io.github.charlietap.chasm.compiler.backend.native.NativeLowering
import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.compiler.backend.native.ParallelModuleLowerer
import io.github.charlietap.chasm.compiler.backend.native.encodeNativeCode
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes._module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.native.fuzz.generateModule
import io.github.charlietap.chasm.parallel.ParallelTaskExecutor
import io.github.charlietap.chasm.parallel.ParallelTaskScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import io.github.charlietap.chasm.ast.module.Module as AstModule

class GeneratedCodeTest {

    @Test
    fun `code changes only with its version`() {
        val hashes = NativeTarget.entries.associateWith { FNV_OFFSET }.toMutableMap()
        for (seed in 0L until 200L) {
            val input = Input(generateModule(seed).bytes)
            for (target in NativeTarget.entries) {
                val code = input.lower(target, optionsFor(seed.toInt()))
                hashes[target] = code.fold(hashes.getValue(target)) { hash, byte -> (hash xor (byte.toLong() and 0xFF)) * FNV_PRIME }
            }
        }

        assertEquals(EXPECTED, hashes.mapValues { (_, hash) -> hash.toULong().toString(16) }, "Unless only the generator changed, bump NativeAbi.VERSION")
    }

    @Test
    fun `code is the same whichever threads lower the functions`() = runTest(timeout = 5.minutes) {
        val executor = CountingExecutor(compileExecutor)
        for (name in listOf("weh", "kotlin_nullable_length_comparison", "ref_cast_issue")) {
            val input = Input(Resource("integration/$name.wasm").readBytes())
            for (target in NativeTarget.entries) {
                for (choice in listOf(0, 3)) {
                    val options = optionsFor(choice)
                    val parallel = ParallelModuleLowerer(input.module, input.code, target, options, executor, availableProcessors = 4)
                    assertContentEquals(input.lower(target, options), encoded(parallel, target, options), "$name, $target, options $choice")
                }
            }
        }
        assertTrue(executor.calls > 0, "no module was large enough to be shared")
    }

    private class Input(bytes: ByteArray) {
        val module: AstModule = module(bytes).expect("the module did not decode")._module()
        val code: CirModule = ModuleCompiler(module, module.typeResolver()).getOrElse { failure -> error(failure) }

        fun lower(
            target: NativeTarget,
            options: LoweringOptions,
        ): ByteArray = encoded(ModuleLowerer(module, code, target, options), target, options)
    }

    private class CountingExecutor(private val executor: ParallelTaskExecutor) : ParallelTaskExecutor {
        var calls = 0

        override suspend fun <T> execute(tasks: List<ParallelTaskScope.() -> T>): List<T> {
            calls++
            return executor.execute(tasks)
        }
    }

    private companion object {
        const val FNV_OFFSET = -3750763034362895579L
        const val FNV_PRIME = 1099511628211L

        val EXPECTED = mapOf(
            NativeTarget.X64_SYSTEM_V to "ae06a80e0e23a86a",
            NativeTarget.X64_WINDOWS to "ea74e047e3e9fc5f",
            NativeTarget.ARM64 to "bea4e93cdeecb7e",
        )

        fun optionsFor(choice: Int) = LoweringOptions(
            allocateRegisters = choice % 4 != 3,
            meterFuel = choice % 2 == 0,
            interruptible = choice % 4 == 0,
            traceable = choice % 4 < 2,
        )

        fun encoded(
            lowering: NativeLowering,
            target: NativeTarget,
            options: LoweringOptions,
        ): ByteArray = encodeNativeCode(assertIs<NativeLowering.Lowered>(lowering).code, NativeCodeIdentity(target, options, byteArrayOf()))
    }
}
