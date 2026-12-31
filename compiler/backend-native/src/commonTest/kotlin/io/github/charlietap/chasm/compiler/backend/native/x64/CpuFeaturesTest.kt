package io.github.charlietap.chasm.compiler.backend.native.x64

import kotlin.test.Test
import kotlin.test.assertEquals

class CpuFeaturesTest {

    @Test
    fun `each absent feature is named`() {
        assertEquals(listOf("SSE4.1", "POPCNT"), CpuFeatures.missing(0))
        assertEquals(listOf("POPCNT"), CpuFeatures.missing(1 shl 19))
        assertEquals(emptyList(), CpuFeatures.missing(-1))
    }
}
