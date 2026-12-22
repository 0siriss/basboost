package app.basboost

import org.junit.Assert.*
import org.junit.Test

class MapTest {
    @Test fun dialStaysAtStopsWithoutChangingMeasurements() {
        val low = sample(.05f).copy(bar = -.9f, absoluteKpa = 10f)
        val high = sample(2.5f).copy(bar = 1.8f, raw = 4095)
        assertEquals(-1f, gaugePressure(low, true), 0f)
        assertEquals(2f, gaugePressure(high, true), 0f)
        assertEquals(2f, gaugePressure(high.copy(validMap = true, bar = 2.6f), true), 0f)
        assertEquals(-.9f, gaugePressure(low, false), 0f)
        assertEquals(-.9f, low.bar, 0f)
        assertFalse(high.validMap)
    }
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
