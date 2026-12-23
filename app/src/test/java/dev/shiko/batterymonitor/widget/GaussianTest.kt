package dev.shiko.batterymonitor.widget

import org.junit.Assert.*
import org.junit.Test

class GaussianTest {
    @Test fun disabledAndSolid() {
        val solid = IntArray(15) { 0xff2a6589.toInt() }
        assertSame(solid, gaussian(solid, 5, 3, 0))
        assertArrayEquals(solid, gaussian(solid, 5, 3, 54))
    }

    @Test fun symmetricFalloffInBothDirections() {
        val input = IntArray(63) { 0xff000000.toInt() }
        input[31] = -1
        val result = gaussian(input, 9, 7, 3)
        val center = result[31] and 255
        assertTrue(center in 1..254)
        assertTrue(center > (result[32] and 255))
        assertEquals(result[30], result[32])
        assertEquals(result[22], result[40])
        assertEquals(result[22], result[30])
    }
}
