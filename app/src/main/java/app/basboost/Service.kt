package app.basboost

data class ServiceState(val mode: Int, val calculated: Int, val reason: Int, val sequence: Int, val supportsBench: Boolean = false) {
    companion object {
        fun decode(frame: ByteArray): ServiceState? {
            val modern = frame.size == 18 && frame[16].toInt() == 2
            if (!modern && frame.size != 16) return null
            fun u(i: Int) = frame[i].toInt() and 255
            if (u(12) > (if (modern) 3 else 2) || u(13) > 40 || u(14) > 7) return null
            return ServiceState(u(12), u(13), u(14), u(15), modern)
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
