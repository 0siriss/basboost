package app.basboost

/** Image offsets never include the signed 108-byte header. */
internal object FastOta {
    const val HEADER = 108
    const val WINDOW = 8
    const val RETRIES = 5

    fun payload(mtu: Int) = mtu.coerceIn(23, 247) - 7

    fun progressText(confirmed: Int, size: Int, elapsedMs: Long, mtu: Int): String {
        val rate = confirmed * 1000.0 / elapsedMs.coerceAtLeast(1)
        val speed = "%.1f".format(java.util.Locale.forLanguageTag("ru-RU"), rate / 1024)
        val eta = if (rate > 0) "${((size - confirmed) / rate).toLong()} с" else "—"
        val percent = confirmed.toLong() * 100 / size
        return "$percent% · $confirmed / $size Б · $speed КБ/с · осталось $eta · пакет ${payload(mtu) + 4} Б"
    }

    fun frame(image: ByteArray, offset: Int, mtu: Int): ByteArray {
        require(offset in 0 until image.size) { "Смещение вне образа" }
        val end = minOf(image.size.toLong(), offset.toLong() + payload(mtu)).toInt()
        return ByteArray(4) { (offset ushr (8 * it)).toByte() } + image.copyOfRange(offset, end)
    }

    fun windowEnd(offset: Int, size: Int, mtu: Int): Int {
        require(offset in 0..size)
        return minOf(size.toLong(), offset.toLong() + WINDOW * payload(mtu)).toInt()
    }

    fun accepted(value: ByteArray, confirmed: Int, sent: Int): Int {
        check(value.size == 5) { "Неверный ACK быстрой OTA: ожидается 5 байт" }
        checkOtaStatus(value[0].toInt() and 255, 1)
        val offset = (0..3).fold(0L) { n, i -> n or ((value[i + 1].toLong() and 255) shl (8 * i)) }
        check(offset in confirmed.toLong()..sent.toLong()) { "Неверное подтверждённое смещение OTA: $offset" }
        return offset.toInt()
    }
}

internal data class FastOtaReply(val status: Int, val value: ByteArray)
