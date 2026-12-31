package io.github.charlietap.chasm.compiler.backend.native.x64

import kotlin.test.Test
import kotlin.test.assertEquals

class X64FeaturesTest {

    @Test
    fun `each absent feature is named`() {
        assertEquals(listOf("SSE4.1", "POPCNT"), X64Features.missing(0))
        assertEquals(listOf("POPCNT"), X64Features.missing(1 shl 19))
        assertEquals(emptyList(), X64Features.missing(-1))
    }
}
