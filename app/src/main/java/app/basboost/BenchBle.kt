package app.basboost

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay

/** Read-only bench telemetry. Caller supplies runtime permissions; start/stop run on main. */
@SuppressLint("MissingPermission")
class BenchBle(
    context: Context,
    private val onSample: (Sample) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onConfig: (MapConfig?) -> Unit,
    private val onStorage: (BoardSettings?) -> Unit,
    private val onTemperature: (Float?) -> Unit,
    private val onService: (ServiceState?) -> Unit,
    private val onRssi: (Int?) -> Unit,
    private val onReset: () -> Unit
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val serviceId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000001")
    private val characteristicId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000002")
    private val cccdId = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private var running = false
    private var generation = 0
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var telemetry: BluetoothGattCharacteristic? = null
    private var subscribed = false
    private var deadline: Runnable? = null
    private val otaId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000003")
    private var replies: Channel<OtaReply>? = null
    private var mtu = 23
    private var mtuPending = false
    private val fastId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000005")
    private var fastReplies: Channel<FastOtaReply>? = null
    private val mapId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000004")
    private val controlId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000006")
    private val storageId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000007")
    private var storagePending = false
    private var expectedSettings: BoardSettings? = null
    private val storageTimeout = Runnable { if (storagePending) fail("Нет ответа настроек ESP32. Переподключитесь.") }

    private fun readStorage(connection: BluetoothGatt) {
        val c = connection.getService(serviceId)?.getCharacteristic(storageId)
        storagePending = c != null && connection.readCharacteristic(c)
        if (storagePending) main.postDelayed(storageTimeout, 5000) else onStorage(null)
    }

    @Suppress("DEPRECATION")
    fun saveStorage(settings: BoardSettings): Boolean {
        val connection = gatt ?: return false
        if (!subscribed || storagePending || writingControl || replies != null || mapPending || otaStarting || rssiPending) return false
        val c = connection.getService(serviceId)?.getCharacteristic(storageId) ?: return false
        val bytes = settings.encode()
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            connection.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.value = bytes
            connection.writeCharacteristic(c)
        }
        if (ok) {
            storagePending = true
            expectedSettings = settings
            main.postDelayed(storageTimeout, 5000)
        }
        return ok
    }
    private var writingControl = false
    private val controlTimeout = Runnable { if (writingControl) fail("Нет ответа на команду. Отпустите BOOT.") }

    @Suppress("DEPRECATION")
    fun command(data: ByteArray): Boolean {
        val connection = gatt ?: return false
        if (!subscribed || storagePending || writingControl || replies != null || mapPending || otaStarting || rssiPending) return false
        val c = connection.getService(serviceId)?.getCharacteristic(controlId) ?: return false
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            connection.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = data
            connection.writeCharacteristic(c)
        }
        if (ok) {
            writingControl = true
            main.postDelayed(controlTimeout, 1500)
        }
        return ok
    }
    private var mapPending = false
    private var rssiPending = false
    private var otaStarting = false
    private val pollRssi = object : Runnable {
        override fun run() {
            if (!subscribed) return
            if (!storagePending && !writingControl && !mapPending && !otaStarting && replies == null) {
                if (rssiPending) onRssi(null)
                else {
                    rssiPending = runCatching { gatt?.readRemoteRssi() == true }.getOrDefault(false)
                    if (!rssiPending) onRssi(null)
                }
            }
            main.postDelayed(this, 2000)
        }
    }
    private var requested: MapConfig? = null
    private val mapTimeout = Runnable { if (mapPending) fail("Нет ответа настроек MAP. Подключитесь снова.") }

    @Suppress("DEPRECATION")
    fun saveMap(config: MapConfig): Boolean {
        val connection = gatt ?: return false
        if (!subscribed || storagePending || writingControl || replies != null || mapPending || otaStarting || rssiPending || !config.valid()) return false
        val c = connection.getService(serviceId)?.getCharacteristic(mapId) ?: return false
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            connection.writeCharacteristic(c, config.encode(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.value = config.encode()
            connection.writeCharacteristic(c)
        }
        if (ok) {
            requested = config
            mapPending = true
            main.postDelayed(mapTimeout, 5000)
        }
        return ok
    }

    @Suppress("DEPRECATION")
    suspend fun flash(bytes: ByteArray, compat: Boolean, progress: (String) -> Unit) {
        otaStarting = true
        try {
            withTimeoutOrNull(2000) { while (rssiPending) delay(25) }
            check(!rssiPending) { "Android не завершил чтение RSSI. Переподключите BLE." }
        } finally { otaStarting = false }
        check(subscribed && replies == null && !mapPending && !storagePending) { "Нет соединения или идёт чтение настроек" }
        val connection = checkNotNull(gatt)
        val c = connection.getService(serviceId)?.getCharacteristic(otaId)
            ?: error("Сначала установите прошивку с OTA по USB")
        require(bytes.size > FastOta.HEADER) { "Прошивка должна содержать заголовок 108 байт и образ" }
        val fast = if (compat) null else connection.getService(serviceId)?.getCharacteristic(fastId)
        if (fast != null) check(fast.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 &&
            fast.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) { "Быстрая OTA не поддерживает запись/чтение" }
        val queue = Channel<OtaReply>(8)
        val fastQueue = Channel<FastOtaReply>(1)
        replies = queue
        fastReplies = if (fast != null) fastQueue else null
        var stage = "настройка BLE"
        var offset = 0
        suspend fun reply(kind: OtaOp, wait: Long = 12000): OtaReply? = withTimeoutOrNull(wait) {
            var event = queue.receive()
            while (event.kind != kind) event = queue.receive()
            event
        }
        suspend fun send(data: ByteArray) {
            val code = if (Build.VERSION.SDK_INT >= 33) {
                connection.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = data
                if (connection.writeCharacteristic(c)) 0 else -1
            }
            check(code == 0) { "Android отклонил запись: $code" }
            val event = reply(OtaOp.WRITE) ?: error("нет ответа на запись за 12 с; переподключите BLE")
            event.checked()
        }
        suspend fun status(): Int {
            check(connection.readCharacteristic(c)) { "Не удалось запросить статус ESP32" }
            val event = reply(OtaOp.READ) ?: error("нет ответа на чтение за 12 с; переподключите BLE")
            return event.checked()
        }
        try {
            deadline?.let { main.removeCallbacks(it) }
            connection.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            if (!compat && mtu == 23) {
                progress("согласование размера пакета BLE…")
                mtuPending = true
                try { if (connection.requestMtu(247)) reply(OtaOp.MTU, 3000) }
                finally { mtuPending = false }
            }
            val chunk = if (compat) 19 else mtu.coerceIn(23, 247) - 4
            stage = "проверка BOOT"
            progress("нажмите и удерживайте BOOT на работающей плате")
            var attempts = 0
            while (true) {
                send(byteArrayOf(1))
                val code = status()
                if (code != 4 || ++attempts >= 20) {
                    checkOtaStatus(code, 1)
                    break
                }
                delay(500)
            }
            progress("отпустите BOOT. Проверка подписи на ESP32…")
            stage = "проверка заголовка"
            var checkpoint = 108
            while (offset < bytes.size) {
                val end = minOf(offset + chunk, bytes.size, checkpoint)
                send(byteArrayOf(2) + bytes.copyOfRange(offset, end))
                offset = end
                if (fast != null && offset == FastOta.HEADER) {
                    checkOtaStatus(status(), 1)
                    stage = "быстрая передача образа"
                    val image = bytes.copyOfRange(FastOta.HEADER, bytes.size)
                    var confirmed = 0
                    var retries = 0
                    val started = android.os.SystemClock.elapsedRealtime()
                    while (confirmed < image.size) {
                        val endWindow = FastOta.windowEnd(confirmed, image.size, mtu)
                        var sent = confirmed
                        while (sent < endWindow) {
                            val frame = FastOta.frame(image, sent, mtu)
                            var queued = false
                            for (attempt in 0 until 100) {
                                val code = if (Build.VERSION.SDK_INT >= 33) {
                                    connection.writeCharacteristic(fast, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                                } else {
                                    fast.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                                    fast.value = frame
                                    if (connection.writeCharacteristic(fast)) 0 else -1
                                }
                                if (code == 0) { queued = true; break }
                                delay(20)
                            }
                            check(queued) { "Android занят: не удалось отправить пакет. Переподключите BLE" }
                            sent += frame.size - 4
                            delay(10) // No-response callbacks are deliberately ignored; busy retries serialize Android operations.
                        }
                        var reading = false
                        for (attempt in 0 until 100) {
                            if (connection.readCharacteristic(fast)) { reading = true; break }
                            delay(20)
                        }
                        check(reading) { "Android занят: не удалось запросить подтверждение OTA" }
                        val ack = withTimeoutOrNull(12000) { fastQueue.receive() }
                            ?: error("Нет подтверждения быстрой OTA за 12 с. Переподключите BLE")
                        check(ack.status == 0) { "Ошибка чтения быстрой OTA: ${ack.status}" }
                        val accepted = FastOta.accepted(ack.value, confirmed, sent)
                        if (accepted < sent) {
                            check(++retries <= FastOta.RETRIES) { "Потеря пакетов OTA после 5 повторов. Подойдите ближе к плате" }
                        } else retries = 0
                        confirmed = accepted
                        offset = FastOta.HEADER + confirmed
                        progress(FastOta.progressText(confirmed, image.size, android.os.SystemClock.elapsedRealtime() - started, mtu))
                    }
                    break
                }
                if (offset >= checkpoint || offset == bytes.size) {
                    checkOtaStatus(status(), 1)
                    stage = "передача образа"
                    progress("${offset * 100 / bytes.size}% · $offset / ${bytes.size} байт · пакет ${chunk+1} Б")
                    checkpoint = offset + 8192
                }
            }
            stage = "проверка образа на ESP32"
            progress(stage)
            send(byteArrayOf(3))
            checkOtaStatus(status(), 2)
        } catch (e: Exception) {
            throw IllegalStateException("$stage ($offset Б): ${e.message}", e)
        } finally {
            mtuPending = false
            if (fastReplies === fastQueue) fastReplies = null
            fastQueue.close()
            if (replies === queue) replies = null
            if (gatt === connection) {
                try { connection.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
                catch (_: RuntimeException) { /* Best effort; preserve original OTA error. */ }
            }
            if (gatt === connection) armTimeout(10_000, "Телеметрия устарела. Запустите снова.")
        }
    }

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (running) return
        running = true
        val epoch = ++generation
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                fail("Bluetooth недоступен или выключен. Включите и запустите снова.")
                return
            }
            val activeScanner = adapter.bluetoothLeScanner
                ?: run { fail("BLE-сканер недоступен. Запустите снова."); return }
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    main.post {
                        if (!running || generation != epoch || scan !== this) return@post
                        guarded {
                            stopScan()
                            armTimeout(15_000, "Нет соединения с BLE-стендом. Запустите снова.")
                            gatt = result.device.connectGatt(context, false, callbacks(epoch), BluetoothDevice.TRANSPORT_LE)
                            if (gatt == null) fail("Не удалось подключиться. Запустите снова.")
                            else onStatus("Подключение к BLE-стенду…")
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    main.post {
                        if (running && generation == epoch && scan === this)
                            fail("Ошибка BLE-поиска ($errorCode). Запустите снова.")
                    }
                }
            }
            scanner = activeScanner
            scan = callback
            armTimeout(15_000, "BLE-стенд не найден. Запустите снова.")
            activeScanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceId)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback
            )
            onStatus("Поиск BLE-стенда…")
        } catch (_: SecurityException) {
            fail("Нет разрешений Bluetooth/геолокации. Разрешите и запустите снова.")
        } catch (_: RuntimeException) {
            fail("Ошибка Bluetooth. Запустите снова.")
        }
    }

    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        cleanup()
        onStatus("BLE остановлен")
    }

    private fun callbacks(epoch: Int) = object : BluetoothGattCallback() {
        override fun onReadRemoteRssi(connection: BluetoothGatt, rssi: Int, status: Int) = dispatch(connection) {
            rssiPending = false
            if (replies == null) onRssi(rssi.takeIf { status == BluetoothGatt.GATT_SUCCESS && it in -127..-1 })
        }
        override fun onMtuChanged(connection: BluetoothGatt, value: Int, status: Int) = dispatch(connection) {
            if (!mtuPending) return@dispatch
            mtu = if (status == 0) value.coerceIn(23, 247) else 23
            replies?.trySend(OtaReply(OtaOp.MTU, status))
        }

        override fun onCharacteristicWrite(connection: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = dispatch(connection) {
            if (c.uuid == storageId && storagePending && (status != 0 || !connection.readCharacteristic(c)))
                fail("Не удалось подтвердить запись настроек контроллера")
            if (c.uuid == controlId) {
                writingControl = false
                main.removeCallbacks(controlTimeout)
                if (status != 0) fail("Ошибка команды GATT $status. Отпустите BOOT.")
            }
            if (c.uuid == mapId && mapPending && (status != 0 || !connection.readCharacteristic(c)))
                fail("Не удалось подтвердить запись MAP. Подключитесь снова.")
            if (c.uuid == otaId) replies?.trySend(OtaReply(OtaOp.WRITE, status))
        }

        @Deprecated("Legacy callback")
        override fun onCharacteristicRead(connection: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) onCharacteristicRead(connection, c, c.value ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(connection: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) = dispatch(connection) {
            if (c.uuid == storageId && storagePending) {
                main.removeCallbacks(storageTimeout)
                storagePending = false
                val read = if (status == 0) BoardSettings.decode(value) else null
                if (expectedSettings != null && expectedSettings != read) fail("Запись на ESP32 не подтверждена")
                else onStorage(read)
                expectedSettings = null
            }
            if (c.uuid == mapId && mapPending) {
                main.removeCallbacks(mapTimeout)
                mapPending = false
                val config = if (status == 0) MapConfig.decode(value) else null
                if (requested != null && requested != config) fail("Настройки MAP не сохранены. Подключитесь снова.")
                else {
                    onConfig(config)
                    if (requested == null) readStorage(connection)
                }
                requested = null
            }
            if (c.uuid == otaId) replies?.trySend(OtaReply(OtaOp.READ, status, value.singleOrNull()?.toInt()))
            if (c.uuid == fastId) fastReplies?.trySend(FastOtaReply(status, value.copyOf()))
        }
        private fun dispatch(connection: BluetoothGatt, action: () -> Unit) {
            main.post {
                if (running && generation == epoch && gatt === connection) guarded(action)
            }
        }

        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) =
            dispatch(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("BLE-соединение потеряно ($status). Запустите снова.")
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    onStatus("Поиск службы телеметрии…")
                    if (!connection.discoverServices()) fail("Не удалось найти службы. Запустите снова.")
                }
            }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) = dispatch(connection) {
            val characteristic = connection.getService(serviceId)?.getCharacteristic(characteristicId)
            val descriptor = characteristic?.getDescriptor(cccdId)
            if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null || descriptor == null ||
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) {
                fail("Служба уведомлений стенда недоступна. Запустите снова.")
                return@dispatch
            }
            telemetry = characteristic
            if (!connection.setCharacteristicNotification(characteristic, true)) {
                fail("Не удалось включить уведомления. Запустите снова.")
                return@dispatch
            }
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                connection.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                connection.writeDescriptor(descriptor)
            }
            if (!accepted) fail("Не удалось подписаться на телеметрию. Запустите снова.")
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            dispatch(connection) {
                if (descriptor.uuid != cccdId || descriptor.characteristic !== telemetry) return@dispatch
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("Ошибка подписки BLE ($status). Запустите снова.")
                } else {
                    subscribed = true
                    main.postDelayed(pollRssi, 500)
                    val config = connection.getService(serviceId)?.getCharacteristic(mapId)
                    mapPending = config != null && connection.readCharacteristic(config)
                    if (mapPending) main.postDelayed(mapTimeout, 5000) else onConfig(null)
                    armTimeout(10_000, "Телеметрия устарела. Запустите снова.")
                    onStatus("BLE подключён, ожидание телеметрии…")
                }
            }

        @Deprecated("Legacy Android callback")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val value = characteristic.value?.copyOf() ?: return
                receive(connection, characteristic, value)
            }
        }

        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            receive(connection, characteristic, value.copyOf())
        }

        private fun receive(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            dispatch(connection) {
                if (!subscribed || characteristic !== telemetry) return@dispatch
                if (value.size != 10 && value.size != 12 && value.size != 16 && value.size != 18) {
                    onStatus("Неверный размер кадра BLE: ${value.size}")
                    return@dispatch
                }
                fun u16(offset: Int) = (value[offset].toInt() and 255) or ((value[offset + 1].toInt() and 255) shl 8)
                val raw = u16(8)
                if (raw > 4095) {
                    onStatus("Неверное значение ADC: $raw")
                    return@dispatch
                }
                val sample = Sample(u16(0).toShort().toFloat() / 100f, u16(2), u16(4) / 1000f, u16(6) / 100f, raw)
                onTemperature(decodeDieC(value))
                onService(if (connection.getService(serviceId)?.getCharacteristic(controlId) != null) ServiceState.decode(value) else null)
                if (replies == null) armTimeout(10_000, "Телеметрия устарела. Запустите снова.")
                onStatus("BLE: телеметрия получена")
                onSample(sample)
            }
    }

    private fun armTimeout(delay: Long, message: String) {
        deadline?.let { main.removeCallbacks(it) }
        deadline = Runnable { fail(message) }.also { main.postDelayed(it, delay) }
    }

    private fun guarded(action: () -> Unit) {
        try { action() }
        catch (_: SecurityException) { fail("Нет разрешений Bluetooth. Разрешите и запустите снова.") }
        catch (_: RuntimeException) { fail("Ошибка Bluetooth. Запустите снова.") }
    }

    private fun stopScan() {
        val callback = scan
        scan = null
        try { if (callback != null) scanner?.stopScan(callback) }
        finally { scanner = null }
    }

    private fun fail(message: String) {
        replies?.close(IllegalStateException(message))
        cleanup()
        onStatus(message)
    }

    private fun cleanup() {
        main.removeCallbacks(storageTimeout)
        expectedSettings = null
        storagePending = false
        main.removeCallbacks(controlTimeout)
        writingControl = false
        main.removeCallbacks(pollRssi)
        rssiPending = false
        onReset()
        main.removeCallbacks(mapTimeout)
        mapPending = false
        requested = null
        replies?.close(IllegalStateException("Соединение с ESP32 прервано"))
        replies = null
        fastReplies?.close(IllegalStateException("Соединение с ESP32 прервано"))
        fastReplies = null
        mtuPending = false
        mtu = 23
        running = false
        generation++
        deadline?.let { main.removeCallbacks(it) }
        deadline = null
        try { stopScan() } catch (_: RuntimeException) { /* Permission revoked or Bluetooth off. */ }
        val connection = gatt
        gatt = null
        telemetry = null
        subscribed = false
        try { connection?.disconnect() } catch (_: RuntimeException) { /* Still close below. */ }
        try { connection?.close() } catch (_: RuntimeException) { /* Best effort platform cleanup. */ }
    }
}
