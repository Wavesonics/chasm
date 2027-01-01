package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.native.fuzz.generateModule
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SavedCompilationTest {

    @Test
    fun `loaded code is the code that was saved`() {
        for (seed in 0L until 50L) {
            val traceable = seed % 2 == 0L
            val compiled = compiled(seed, traceable)

            val loaded = assertNotNull(loadCompilation(compiled.save(KEY), KEY, meterFuel = true, traceable = traceable), "seed $seed")

            // What is saved of it covers everything there is.
            assertContentEquals(compiled.save(KEY), loaded.save(KEY), "seed $seed")
            assertContentEquals(compiled.code.bytes, loaded.code.bytes, "seed $seed")
            assertEquals(compiled.code.requests, loaded.code.requests, "seed $seed")
            assertEquals(traceable, loaded.traceable, "seed $seed")
        }
    }

    @Test
    fun `code for anything else is refused`() {
        val saved = compiled(seed = 0).save(KEY)

        assertNotNull(loadCompilation(saved, KEY, meterFuel = true))
        assertNull(loadCompilation(saved, byteArrayOf(1, 2, 4), meterFuel = true), "another module")
        assertNull(loadCompilation(saved, byteArrayOf(1, 2), meterFuel = true), "a shorter key")
        assertNull(loadCompilation(saved, KEY, meterFuel = false), "a store without fuel")
        assertNull(loadCompilation(saved, KEY, meterFuel = true, interruptible = true), "an interruptible store")
        assertNull(loadCompilation(saved, KEY, meterFuel = true, traceable = true), "traces")
        assertNull(loadCompilation(saved, KEY, allocateRegisters = false, meterFuel = true), "no registers")
    }

    @Test
    fun `damaged code is refused`() {
        val saved = compiled(seed = 0).save(KEY)
        val random = Random(0)

        for (size in listOf(0, 1, 20, saved.size / 2, saved.size - 1)) {
            assertNull(loadCompilation(saved.copyOf(size), KEY, meterFuel = true), "$size bytes of ${saved.size}")
        }
        assertNull(loadCompilation(saved + 0, KEY, meterFuel = true), "a byte too many")
        repeat(2000) {
            val position = random.nextInt(saved.size)
            val damaged = saved.copyOf()
            damaged[position] = (damaged[position].toInt() xor (1 shl random.nextInt(8))).toByte()
            assertNull(loadCompilation(damaged, KEY, meterFuel = true), "a bit of byte $position")
        }
    }

    private fun compiled(
        seed: Long,
        traceable: Boolean = false,
    ): NativeCompilation.Compiled {
        useRequestedConvention()
        val module: Module = module(generateModule(seed).bytes).expect("the module did not decode")
        return assertIs<NativeCompilation.Compiled>(compile(module, meterFuel = true, traceable = traceable))
    }

    private companion object {
        val KEY = byteArrayOf(1, 2, 3)
    }
}
