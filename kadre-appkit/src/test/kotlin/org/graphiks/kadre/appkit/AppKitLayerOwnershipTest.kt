package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class AppKitLayerOwnershipTest {
    @Test
    fun releaseBalancesTheAllocationAfterSuccess() {
        val layer = MemorySegment.ofAddress(0x1234)
        val expected = MemorySegment.ofAddress(0x5678)
        val releases = mutableListOf<MemorySegment>()

        val result = withLayerRelease(layer, { releases += it }, { expected })

        assertSame(expected, result)
        assertEquals(1, releases.size)
        assertSame(layer, releases.single())
    }

    @Test
    fun releaseBalancesTheAllocationWhenBlockThrows() {
        val layer = MemorySegment.ofAddress(0x1234)
        val failure = IllegalStateException("installation failed")
        val releases = mutableListOf<MemorySegment>()

        val thrown = assertFailsWith<IllegalStateException> {
            withLayerRelease(layer, { releases += it }, { throw failure })
        }

        assertSame(failure, thrown)
        assertEquals(1, releases.size)
        assertSame(layer, releases.single())
    }
}
