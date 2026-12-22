package app.basboost

import org.junit.Assert.*
import org.junit.Test

class ServiceTest {
    @Test fun liveMapFaultIsSeparateFromStopReason() {
        val frame = ByteArray(12) + byteArrayOf(0,0,4,0,3,1)
        assertEquals(true, ServiceState.decode(frame)?.mapFault)
        frame[17] = 0
        assertEquals(false, ServiceState.decode(frame)?.mapFault)
        frame[16] = 2
        assertNull(ServiceState.decode(frame)?.mapFault)
    }
    @Test fun boardSettingsAndOfflineMode() {
        val settings = BoardSettings(150,25,30,listOf(75,95,145),2,250,4)
        assertArrayEquals(byteArrayOf(1,-106,25,30,75,95,-111,2,5,4),settings.encode())
        assertEquals(settings,BoardSettings.decode(settings.encode()))
        assertNull(BoardSettings.decode(ByteArray(10)))
        assertFalse(settings.copy(interval=151).valid())
        assertEquals(4,ServiceState.decode(ByteArray(12)+byteArrayOf(4,5,0,0,2,0))?.mode)
    }
    @Test fun benchRequiresNewProtocolAndBoundedTarget() {
        val frame = ByteArray(12) + byteArrayOf(3,10,0,9,2,0)
        assertEquals(ServiceState(3,10,0,9,true), ServiceState.decode(frame))
        assertNull(ServiceState.decode(frame.copyOf(16)))
        assertArrayEquals(byteArrayOf(3,25,10,9,100), servicePacket(3,25,10,9,100))
        for (t in listOf(0,50,51,155)) assertThrows(IllegalArgumentException::class.java) { servicePacket(3,25,10,9,t) }
    }
    @Test fun packetLimits() {
        assertArrayEquals(byteArrayOf(1,25,10,-1), servicePacket(1,25,10,255))
        assertArrayEquals(byteArrayOf(2,-106,0,0), servicePacket(2,150,0,0))
        for ((a,b) in listOf(9 to 5,41 to 5,10 to 4,25 to 41)) {
            assertThrows(IllegalArgumentException::class.java) { servicePacket(1,a,b,1) }
        }
        assertThrows(IllegalArgumentException::class.java) { servicePacket(2,151,0,1) }
    }
    @Test fun realInputEvenWhenInvalid() {
        val filter = MapFilter()
        val s = filter.apply(Sample(.5f,0,0f,.5f), MapConfig(real=true))
        assertFalse(s.validMap)
        assertEquals(-.978f, s.bar, .002f)
        assertNull(ServiceState.decode(ByteArray(12)))
        val frame = ByteArray(10) + byteArrayOf(-77,1,2,17,0,-1)
        assertEquals(43.5f, decodeDieC(frame))
        assertEquals(ServiceState(2,17,0,255), ServiceState.decode(frame))
    }
}
