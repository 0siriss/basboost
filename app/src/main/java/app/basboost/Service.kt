package app.basboost

data class ServiceState(val mode: Int, val calculated: Int, val reason: Int, val sequence: Int) {
    companion object {
        fun decode(frame: ByteArray): ServiceState? {
            if (frame.size != 16) return null
            fun u(i: Int) = frame[i].toInt() and 255
            if (u(12) !in 0..2 || u(13) > 40 || u(14) > 4) return null
            return ServiceState(u(12), u(13), u(14), u(15))
        }
    }
}

fun servicePacket(mode: Int, a: Int, b: Int, sequence: Int): ByteArray {
    require(sequence in 0..255)
    require(when (mode) {
        0 -> a == 0 && b == 0
        1 -> a in 10..40 && b in 5..40
        2 -> validTarget(a) && b == 0
        else -> false
    })
    return byteArrayOf(mode.toByte(), a.toByte(), b.toByte(), sequence.toByte())
}
