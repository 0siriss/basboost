package app.basboost

data class BoardSettings(val goal: Int, val hz: Int, val limit: Int, val presets: List<Int>,
    val step: Int = 1, val interval: Int = 150, val band: Int = 3) {
    fun valid() = hz in 10..40 && limit in 5..40 && presets.size == 3 &&
        (presets + goal).all { it > 50 && validTarget(it) } && step in 1..3 && interval in 100..500 && interval % 50 == 0 && band in 1..5
    fun encode(): ByteArray {
        require(valid())
        return (listOf(1, goal, hz, limit) + presets + listOf(step, interval / 50, band)).map { it.toByte() }.toByteArray()
    }
    companion object {
        fun decode(bytes: ByteArray): BoardSettings? {
            if (bytes.size != 10 || bytes[0].toInt() != 1) return null
            val v = bytes.map { it.toInt() and 255 }
            return BoardSettings(v[1], v[2], v[3], v.subList(4,7), v[7], v[8]*50, v[9]).takeIf { it.valid() }
        }
    }
}

data class ServiceState(val mode: Int, val calculated: Int, val reason: Int, val sequence: Int,
    val supportsBench: Boolean = false, val mapFault: Boolean? = null) {
    companion object {
        fun decode(frame: ByteArray): ServiceState? {
            val modern = frame.size == 18 && frame[16].toInt() in 2..3
            if (!modern && frame.size != 16) return null
            fun u(i: Int) = frame[i].toInt() and 255
            if (u(12) > (if (modern) 4 else 2) || u(13) > 40 || u(14) > 7) return null
            return ServiceState(u(12), u(13), u(14), u(15), modern,
                if (modern && u(16) == 3) u(17) and 1 != 0 else null)
        }
    }
}

fun servicePacket(mode: Int, a: Int, b: Int, sequence: Int, target: Int = 0): ByteArray {
    require(sequence in 0..255)
    require(when (mode) {
        0 -> a == 0 && b == 0
        1 -> a in 10..40 && b in 5..40
        2 -> validTarget(a) && b == 0
        3 -> a in 10..40 && b in 5..40 && validTarget(target) && target > 50
        else -> false
    })
    val data = byteArrayOf(mode.toByte(), a.toByte(), b.toByte(), sequence.toByte())
    return if (mode == 3) data + target.toByte() else data
}
