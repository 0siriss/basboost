package app.basboost

import org.junit.Assert.*
import org.junit.Test

class FastOtaTest {
    @Test fun progressAfterFirstWindowAndAtCompletion() {
        val size = 1088556 - FastOta.HEADER
        val first = FastOta.windowEnd(0, size, 247)
        assertEquals(2028, first + FastOta.HEADER)
        val text = FastOta.progressText(first, size, 125, 247)
        assertTrue(text.startsWith("0% · 1920 / 1088448 Б"))
        assertTrue(text.contains("15,0 КБ/с"))
        assertTrue(text.endsWith("пакет 244 Б"))
        assertTrue(FastOta.progressText(size, size, 60000, 23).startsWith("100%"))
    }

    @Test fun packetLimitsAndAbsoluteOffsets() {
        assertEquals(16, FastOta.payload(0))
        assertEquals(240, FastOta.payload(517))
        val image = ByteArray(300) { it.toByte() }
        val frame = FastOta.frame(image, 258, 247)
        assertArrayEquals(byteArrayOf(2, 1, 0, 0), frame.copyOfRange(0, 4))
        assertArrayEquals(image.copyOfRange(258, 300), frame.copyOfRange(4, frame.size))
        assertEquals(128, FastOta.windowEnd(0, 300, 23))
        assertEquals(300, FastOta.windowEnd(290, 300, 247))
        assertThrows(IllegalArgumentException::class.java) { FastOta.frame(image, 300, 23) }
    }

    @Test fun acknowledgementsAreStrictAndAllowPartialRetry() {
        assertEquals(32, FastOta.accepted(byteArrayOf(1, 32, 0, 0, 0), 16, 128))
        assertEquals(16, FastOta.accepted(byteArrayOf(1, 16, 0, 0, 0), 16, 128))
        for (bad in listOf(byteArrayOf(1), byteArrayOf(2, 32, 0, 0, 0),
            byteArrayOf(1, 15, 0, 0, 0), byteArrayOf(1, -127, 0, 0, 0),
            byteArrayOf(1, -1, -1, -1, -1))) {
            assertThrows(IllegalStateException::class.java) { FastOta.accepted(bad, 16, 128) }
        }
    }
}
