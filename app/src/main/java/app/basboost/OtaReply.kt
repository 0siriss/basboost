package app.basboost

internal enum class OtaOp { MTU, WRITE, READ }
internal data class OtaReply(val kind: OtaOp, val status: Int, val value: Int? = null) {
    fun checked(): Int {
        check(status == 0) { "GATT $kind: $status" }
        return if (kind == OtaOp.READ) checkNotNull(value) { "Некорректный ответ ESP32" } else 0
    }
}

internal fun checkOtaStatus(code: Int, expected: Int) {
    check(code == expected) { when (code) {
        3 -> "ESP32 отклонила данные (код 3)"
        4 -> "ESP32 не видит нажатие BOOT на GPIO9 (код 4)"
        5 -> "На плате уже эта или более новая версия (код 5)"
        else -> "Ответ ESP32: $code, ожидался $expected"
    } }
}
