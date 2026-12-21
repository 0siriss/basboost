package app.basboost

import org.junit.Assert.*
import org.junit.Test

class DemoTest {
    @Test fun targetGrid() {
        assertEquals((50..150 step 5).toList(), (-10..200).filter(::validTarget))
    }

    @Test fun baseIgnoresSelectedLimit() {
        val demo = Demo()
        val trace = List(480) { demo.next(150, false) }
        assertTrue(trace.all { it.duty == 0 && it.target == 0.5f })
        assertEquals(0.5f, trace.maxOf { it.bar }, 0.02f)
    }

    @Test fun simulatedCycle() {
        val demo = Demo()
        for (limit in 50..150 step 5) {
            val trace = List(240) { demo.next(limit, true) }
            assertTrue(trace.all { it.volts in 0.2f..4.8f && it.duty in 0..100 })
            assertTrue(trace.last().bar < -0.5f)
            assertEquals(limit / 100f, trace.maxOf { it.bar }, 0.02f)
        }
    }
}
