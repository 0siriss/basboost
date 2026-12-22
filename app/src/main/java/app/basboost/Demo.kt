package app.basboost

import kotlin.math.sin

internal fun decodeDieC(frame: ByteArray): Float? {
    if (frame.size != 12 && frame.size != 16 && frame.size != 18) return null
    val deci = (frame[11].toInt() shl 8) or (frame[10].toInt() and 255)
    return deci.takeIf { it in -100..1250 }?.div(10f)
}

data class Sample(val bar: Float, val duty: Int, val volts: Float, val target: Float, val raw: Int = 0,
    val sensorVolts: Float = 0f, val absoluteKpa: Float = 0f, val unfilteredBar: Float = 0f,
    val filteredBar: Float = 0f, val validMap: Boolean = false)

fun validTarget(value: Int) = value in 50..150 && value % 5 == 0

// Synthetic dashboard trace only. Not a valve control algorithm or calibration.
class Demo {
    private var frame = 0
    private var pressure = -0.56f

    fun next(target: Int, enabled: Boolean): Sample {
        require(validTarget(target))
        val limit = if (enabled) target / 100f else 0.5f
        val t = frame / 20f
        frame = (frame + 1) % 240
        val load = when {
            t < 2 -> 0f
            t < 5 -> (t - 2) / 3
            t < 8 -> 1f
            t < 9 -> 9 - t
            else -> 0f
        }
        val desired = -0.56f + (limit + 0.56f) * load + 0.012f * sin(t * 9)
        pressure += (desired - pressure) * 0.22f
        val volts = 5f * (0.002421f * (100f + pressure * 100f) - 0.00842f)
        return Sample(pressure, ((limit - 0.5f) * 65 * load).toInt(), volts, limit)
    }
}
