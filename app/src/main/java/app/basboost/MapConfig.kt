package app.basboost

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class MapConfig(val real: Boolean = false, val supplyMv: Int = 5000,
    val ratioMilli: Int = 2000, val offsetMv: Int = 0, val atmosphereDeci: Int = 1013,
    val filterMs: Int = 150) {
    fun valid() = supplyMv in 4750..5250 && ratioMilli in 1000..4000 && offsetMv in -500..500 &&
        atmosphereDeci in 700..1100 && filterMs in 0..2000

    fun encode(): ByteArray {
        require(valid())
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(1); put(if (real) 1 else 0)
            for (v in listOf(supplyMv, ratioMilli, offsetMv, atmosphereDeci, filterMs)) putShort(v.toShort())
        }.array()
    }

    companion object {
        fun decode(bytes: ByteArray): MapConfig? {
            if (bytes.size != 12 || bytes[0].toInt() != 1 || bytes[1].toInt() !in 0..1) return null
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply { position(2) }
            return MapConfig(bytes[1].toInt() == 1, b.short.toInt(), b.short.toInt(), b.short.toInt(),
                b.short.toInt(), b.short.toInt()).takeIf { it.valid() }
        }
    }
}

// Display stops only: do not alter measured pressure or control validity.
internal fun gaugePressure(sample: Sample, ble: Boolean): Float = when {
    ble && !sample.validMap && (sample.raw == 4095 || sample.volts >= 2.5f) -> 2f
    ble && !sample.validMap && (sample.raw == 0 || sample.volts <= 0f || sample.absoluteKpa < 20f) -> -1f
    else -> sample.bar.coerceIn(-1f, 2f)
}

class MapFilter {
    private var previous: Float? = null
    fun apply(s: Sample, c: MapConfig): Sample {
        val sensor = (s.volts * c.ratioMilli + c.offsetMv) / 1000f
        val kpa = (sensor * 1000f / c.supplyMv + 0.00842f) / 0.002421f
        val rawBar = (kpa - c.atmosphereDeci / 10f) / 100f
        val valid = s.raw in 1..4094 && s.volts > 0f && s.volts < 2.5f && kpa in 20f..400f
        val last = previous ?: rawBar
        val filtered = last + (rawBar - last) * (50f / (50 + c.filterMs))
        previous = if (valid) filtered else null
        return s.copy(bar = if (!c.real) s.bar else if (valid) filtered else rawBar,
            sensorVolts = sensor, absoluteKpa = kpa, unfilteredBar = rawBar,
            filteredBar = filtered, validMap = valid)
    }
}
