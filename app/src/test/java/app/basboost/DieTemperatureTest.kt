package app.basboost

import org.junit.Assert.*
import org.junit.Test

class DieTemperatureTest {
    private fun read(deci: Int) = decodeDieC(ByteArray(10) + byteArrayOf(deci.toByte(), (deci shr 8).toByte()))

    @Test fun signedLittleEndian() {
        assertEquals(43.5f, read(435))
        assertEquals(-5.1f, read(-51))
        assertEquals(0f, read(0))
        assertEquals(125f, read(1250))
    }

    @Test fun oldFirmwareAndInvalidData() {
        assertNull(decodeDieC(ByteArray(10)))
        assertNull(read(-32768))
        assertNull(read(1251))
        assertNull(read(-101))
    }
}
