package app.basboost

import org.junit.Assert.*
import org.junit.Test

class MapTest {
    private fun sample(volts: Float) = Sample(-0.2f, 0, volts, 0.5f, 1800)

    @Test fun packet() {
        val c = MapConfig(real = true, offsetMv = -100)
        val bytes = byteArrayOf(1,1,-120,19,-48,7,-100,-1,-11,3,-106,0)
        assertArrayEquals(bytes, c.encode())
        assertEquals(c, MapConfig.decode(bytes))
        assertNull(MapConfig.decode(bytes.copyOf(11)))
        bytes[1] = 2
        assertNull(MapConfig.decode(bytes))
        assertFalse(c.copy(filterMs = 2001).valid())
    }

    @Test fun pressureAndFilter() {
        val filter = MapFilter()
        val c = MapConfig(real = true, atmosphereDeci = 1000)
        val zero = filter.apply(sample(.5842f), c)
        assertTrue(zero.validMap)
        assertEquals(100f, zero.absoluteKpa, .02f)
        val step = filter.apply(sample(1.18945f), c)
        assertEquals(1f, step.unfilteredBar, .001f)
        assertEquals(.25f, step.bar, .001f)
        assertFalse(filter.apply(sample(0f), c).validMap)
        assertEquals(1f, filter.apply(sample(1.18945f), c).bar, .001f)
        assertEquals(-.2f, filter.apply(sample(.5842f), MapConfig()).bar, 0f)
    }
}
