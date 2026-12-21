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
import kotlinx.coroutines.withTimeout

/** Read-only bench telemetry. Caller supplies runtime permissions; start/stop run on main. */
@SuppressLint("MissingPermission")
class BenchBle(
    context: Context,
    private val onSample: (Sample) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onConfig: (MapConfig?) -> Unit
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
    private var replies: Channel<Int>? = null
    private var mtu = 23
    private val mapId = UUID.fromString("7431aa00-4d21-4db4-b100-000000000004")
    private var mapPending = false
    private var requested: MapConfig? = null
    private val mapTimeout = Runnable { if (mapPending) fail("Нет ответа настроек MAP. Подключитесь снова.") }

    @Suppress("DEPRECATION")
    fun saveMap(config: MapConfig): Boolean {
        val connection = gatt ?: return false
        if (!subscribed || replies != null || mapPending || !config.valid()) return false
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
    suspend fun flash(bytes: ByteArray, progress: (Int) -> Unit) {
        check(subscribed && replies == null && !mapPending) { "Нет соединения или идёт чтение настроек" }
        val connection = checkNotNull(gatt)
        val c = connection.getService(serviceId)?.getCharacteristic(otaId)
            ?: error("Сначала установите прошивку с OTA по USB")
        val queue = Channel<Int>(1)
        replies = queue
        suspend fun reply() = withTimeout(12_000) { queue.receive() }.also {
            check(it >= 0) { "Ошибка передачи BLE" }
        }
        suspend fun send(data: ByteArray) {
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                connection.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = data
                connection.writeCharacteristic(c)
            }
            check(ok) { "Плата не принимает данные" }
            check(reply() == 0) { "Ошибка записи BLE" }
        }
        suspend fun status(expected: Int) {
            check(connection.readCharacteristic(c)) { "Не удалось запросить статус ESP32" }
            val result = reply()
            check(result == expected) { when (result) {
                4 -> "Удерживайте BOOT при запуске передачи и повторите"
                5 -> "На плате уже эта или более новая версия"
                else -> "Плата отклонила обновление (код $result)"
            } }
        }
        try {
            if (mtu == 23 && connection.requestMtu(247)) reply()
            val chunk = minOf(mtu, 247) - 4
            send(byteArrayOf(1))
            status(1)
            var offset = 0
            var checkpoint = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunk, bytes.size)
                send(byteArrayOf(2) + bytes.copyOfRange(offset, end))
                offset = end
                if (offset >= checkpoint || offset == bytes.size) {
                    status(1)
                    progress(offset * 100 / bytes.size)
                    checkpoint = offset + 8192
                }
            }
            send(byteArrayOf(3))
            status(2)
        } catch (e: Exception) {
            if (gatt === connection) fail("Передача остановлена. Подключитесь снова.")
            throw e
        } finally {
            if (replies === queue) replies = null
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
        override fun onMtuChanged(connection: BluetoothGatt, value: Int, status: Int) = dispatch(connection) {
            mtu = if (status == 0) value.coerceAtLeast(23) else 23
            replies?.trySend(0)
        }

        override fun onCharacteristicWrite(connection: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = dispatch(connection) {
            if (c.uuid == mapId && mapPending && (status != 0 || !connection.readCharacteristic(c)))
                fail("Не удалось подтвердить запись MAP. Подключитесь снова.")
            if (c.uuid == otaId) replies?.trySend(if (status == 0) 0 else -1)
        }

        @Deprecated("Legacy callback")
        override fun onCharacteristicRead(connection: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) onCharacteristicRead(connection, c, c.value ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(connection: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) = dispatch(connection) {
            if (c.uuid == mapId && mapPending) {
                main.removeCallbacks(mapTimeout)
                mapPending = false
                val config = if (status == 0) MapConfig.decode(value) else null
                if (requested != null && requested != config) fail("Настройки MAP не сохранены. Подключитесь снова.")
                else onConfig(config)
                requested = null
            }
            if (c.uuid == otaId) replies?.trySend(if (status == 0) value.singleOrNull()?.toInt() ?: -1 else -1)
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
                if (value.size != 10) {
                    onStatus("Неверный размер кадра BLE: ${value.size}, ожидается 10")
                    return@dispatch
                }
                fun u16(offset: Int) = (value[offset].toInt() and 255) or ((value[offset + 1].toInt() and 255) shl 8)
                val raw = u16(8)
                if (raw > 4095) {
                    onStatus("Неверное значение ADC: $raw")
                    return@dispatch
                }
                val sample = Sample(u16(0).toShort().toFloat() / 100f, u16(2), u16(4) / 1000f, u16(6) / 100f, raw)
                armTimeout(10_000, "Телеметрия устарела. Запустите снова.")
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
        cleanup()
        onStatus(message)
    }

    private fun cleanup() {
        main.removeCallbacks(mapTimeout)
        mapPending = false
        requested = null
        replies?.close(IllegalStateException("Соединение с ESP32 прервано"))
        replies = null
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
