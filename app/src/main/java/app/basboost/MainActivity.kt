package app.basboost

import android.app.Application
import android.Manifest.permission
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<BoostModel>()
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) model.connect()
        else model.permissionDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Panel(model, connect = {
                permissions.launch(if (Build.VERSION.SDK_INT >= 31)
                    arrayOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT)
                else arrayOf(permission.ACCESS_FINE_LOCATION))
            }, disconnect = model::disconnect)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    model.tick()
                    delay(50)
                }
            }
        }
    }
}

class BoostModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("demo", 0)
    private var hzSetting by mutableIntStateOf(prefs.getInt("serviceHz", 25).coerceIn(10,40))
    private var dutySetting by mutableIntStateOf(prefs.getInt("serviceDuty", 10).coerceIn(5,40))
    private var targetSetting by mutableIntStateOf(prefs.getInt("serviceTarget", 100).takeIf(::validTarget) ?: 100)
    var savedHz: Int
        get() = hzSetting
        set(value) { require(value in 10..40); hzSetting = value; prefs.edit().putInt("serviceHz", value).apply() }
    var savedDuty: Int
        get() = dutySetting
        set(value) { require(value in 5..40); dutySetting = value; prefs.edit().putInt("serviceDuty", value).apply() }
    var savedTarget: Int
        get() = targetSetting
        set(value) { require(validTarget(value)); targetSetting = value; prefs.edit().putInt("serviceTarget", value).apply() }
    private val demo = Demo()
    private var storedSettings by mutableStateOf<BoardSettings?>(null)
    var savingService by mutableStateOf(false)
        private set
    var serviceStorageStatus by mutableStateOf("")
        private set
    var boardPresets by mutableStateOf(listOf(70, 90, 110))
        private set
    val storageAvailable get() = storedSettings != null
    var stepPct by mutableIntStateOf(1)
    var intervalMs by mutableIntStateOf(150)
    var deadbandKpa by mutableIntStateOf(3)
    var standalone by mutableStateOf(false)
        private set
    private fun draftSettings() = BoardSettings(savedTarget, savedHz, savedDuty, boardPresets, stepPct, intervalMs, deadbandKpa)
    val serviceDirty get() = storageAvailable && draftSettings() != storedSettings
    fun setBoardPreset(index: Int, value: Int) {
        if (index in boardPresets.indices && value > 50 && validTarget(value) && !savingService)
            boardPresets = boardPresets.toMutableList().apply { set(index, value) }
    }
    fun persistService() {
        if (!storageAvailable || !hasSample || busy || savingMap || savingService || testActive || autoActive || pendingSequence != null) return
        savingService = runCatching { bench.saveStorage(draftSettings()) }.getOrDefault(false)
        serviceStorageStatus = if (savingService) "Запись и проверка…" else "Запись не началась. Повторите ещё раз."
    }
    private val releases = ReleaseClient(app)
    var busy by mutableStateOf(false)
        private set
    var releaseTag by mutableStateOf<String?>(null)
        private set
    var updateStatus by mutableStateOf("")
        private set

    private fun update(message: String, block: suspend () -> Unit) {
        if (busy) return
        if (testActive || autoActive || pendingSequence != null || savingMap || savingService) {
            updateStatus = "Сначала остановите сервисный режим"
            return
        }
        busy = true
        updateStatus = message
        viewModelScope.launch {
            try { block() }
            catch (e: Exception) { updateStatus = e.message ?: "Ошибка обновления" }
            finally { busy = false }
        }
    }

    fun checkRelease() = update("Проверка GitHub…") {
        releaseTag = null
        releaseTag = releases.latest()
        updateStatus = "Последний выпуск: $releaseTag"
    }

    fun downloadApk() = update("Загрузка и проверка APK…") {
        releases.install(releases.apk(checkNotNull(releaseTag)))
        updateStatus = "Подтвердите установку в Android"
    }

    private var compatibility by mutableStateOf(prefs.getBoolean("compat", false))
    var compatOta: Boolean
        get() = compatibility
        set(value) { compatibility = value; prefs.edit().putBoolean("compat", value).apply() }
    fun flashFirmware() = update("OTA: загрузка и проверка файла с GitHub…") {
        try {
            val bytes = releases.firmware(checkNotNull(releaseTag))
            bench.flash(bytes, compatOta) { updateStatus = "OTA: $it" }
        } catch (e: Exception) {
            updateStatus = "OTA: ${e.message ?: "Ошибка обновления"}"
            return@update
        }
        updateStatus = "Образ принят. После перезапуска подключитесь заново и проверьте плату."
    }
    var target by mutableIntStateOf(prefs.getInt("demoTarget", 100).takeIf(::validTarget) ?: 100)
        private set
    var enabled by mutableStateOf(false)
        private set
    var presets by mutableStateOf(listOf(70, 90, 110).mapIndexed { i, default ->
        prefs.getInt("preset$i", default).takeIf(::validTarget) ?: default
    })
        private set
    var current by mutableStateOf(demo.next(target, enabled))
        private set
    private val samples = mutableStateListOf(current)
    val history: List<Sample> get() = samples.toList()
    var peak by mutableFloatStateOf(0f)
        private set
    var ble by mutableStateOf(false)
        private set
    var hasSample by mutableStateOf(true)
        private set
    var bleStatus by mutableStateOf("")
        private set
    var mapConfig by mutableStateOf<MapConfig?>(null)
        private set
    var mapStatus by mutableStateOf("")
        private set
    private var filter = MapFilter()
    var dieC by mutableStateOf<Float?>(null)
        private set
    var peakDieC by mutableStateOf<Float?>(null)
        private set
    var rssiDbm by mutableStateOf<Int?>(null)
        private set
    var controlAvailable by mutableStateOf(false)
        private set
    var controlStatus by mutableStateOf("")
        private set
    var testActive by mutableStateOf(false)
        private set
    var autoActive by mutableStateOf(false)
        private set
    var benchAvailable by mutableStateOf(false)
        private set
    var benchActive by mutableStateOf(false)
        private set
    var savingMap by mutableStateOf(false)
        private set
    var startPending by mutableStateOf(false)
        private set
    var calculatedDuty by mutableIntStateOf(0)
        private set
    var controlTarget by mutableIntStateOf(50)
        private set
    private var sequence = 0
    private var pendingSequence: Int? = null
    private var lastFrame = 0L
    private var reportedMapFault by mutableStateOf<Boolean?>(null)
    val mapAlarm get() = ble && hasSample && (reportedMapFault ?: !current.validMap)
    private fun serviceFrame(state: ServiceState?) {
        reportedMapFault = state?.mapFault
        lastFrame = android.os.SystemClock.elapsedRealtime()
        controlAvailable = state != null
        testActive = state?.mode == 1
        benchAvailable = state?.supportsBench == true
        val wasStandalone = standalone
        standalone = state?.mode == 4
        benchActive = state?.mode == 3 || standalone
        autoActive = state?.mode == 2 || benchActive
        calculatedDuty = state?.calculated ?: 0
        if (state == null) {
            controlStatus = "Нужна прошивка 0.7.0 и новое подключение BLE"
            return
        }
        sequence = state.sequence
        if (pendingSequence == state.sequence || (state.reason != 0 || wasStandalone != standalone) && pendingSequence == null) {
            pendingSequence = null
            startPending = false
            controlStatus = when (state.reason) {
                1 -> "Отпустите BOOT и зажмите снова перед тестом"
                2 -> "Тест завершён. Выход выключен"
                3 -> "Команда отклонена платой"
                4 -> "Сигнал MAP вне диапазона. Выход выключен"
                5 -> "Достигнут аварийный предел. Выход выключен"
                6 -> "Нет свежего замера MAP. Выход выключен"
                7 -> "Резкий сброс давления. Выход выключен"
                else -> when (state.mode) {
                    1 -> "Идёт тест. Отпустите BOOT для остановки"
                    2 -> "Расчёт на ESP32. Выход выключен"
                    3 -> "Стенд: автоматический ШИМ на GPIO4. Отпустите BOOT для остановки"
                    4 -> "Автономный стенд. Для остановки разомкните GPIO5 и GND."
                    else -> "Выход выключен"
                }
            }
        }
    }

    private val bench = BenchBle(app, onSample = { sample ->
        if (ble) {
            val measured = filter.apply(sample, mapConfig ?: MapConfig(real = true))
            if (autoActive) controlTarget = Math.round(sample.target * 100)
            record(if (autoActive) measured else measured.copy(target = 0f))
        }
    }, onService = ::serviceFrame, onStatus = {
        bleStatus = it
        if (ble) hasSample = false
    }, onRssi = { rssiDbm = it }, onTemperature = { value ->
        dieC = value
        if (value != null) peakDieC = maxOf(peakDieC ?: value, value)
    }, onReset = {
        reportedMapFault = null
        storedSettings = null
        serviceStorageStatus = if (savingService) "Запись не подтверждена" else ""
        savingService = false
        if (savingMap) mapStatus = "Запись не подтверждена. Переподключитесь и проверьте параметры."
        savingMap = false
        startPending = false
        benchActive = false
        standalone = false
        benchAvailable = false
        pendingSequence = null
        controlAvailable = false
        controlStatus = ""
        testActive = false
        autoActive = false
        calculatedDuty = 0
        dieC = null
        peakDieC = null
        rssiDbm = null
    }, onStorage = { stored ->
        storedSettings = stored
        if (stored != null) {
            hzSetting = stored.hz
            dutySetting = stored.limit
            targetSetting = stored.goal
            boardPresets = stored.presets
            stepPct = stored.step
            intervalMs = stored.interval
            deadbandKpa = stored.band
        }
        serviceStorageStatus = when {
            stored == null -> "Память настроек недоступна. Нужна прошивка 0.9.0."
            savingService -> "Записано на ESP32 и проверено"
            else -> "Настройки загружены с ESP32"
        }
        savingService = false
    }, onConfig = { config ->
        mapConfig = config?.copy(real = true)
        mapStatus = if (config == null) "Настройки недоступны. Нужна прошивка 0.4.0 или новее."
            else if (savingMap) "Сохранено на ESP32. Параметры прочитаны обратно и совпадают."
            else "Настройки считаны с ESP32"
        savingMap = false
        filter = MapFilter()
        samples.clear()
        peak = 0f
        hasSample = false
    })

    fun saveMap(config: MapConfig) {
        if (busy || savingMap || savingService || !ble || !hasSample || testActive || autoActive || pendingSequence != null) return
        savingMap = runCatching { bench.saveMap(config) }.getOrDefault(false)
        mapStatus = if (savingMap)
            "Сохранение и проверка…" else "Запись недоступна. Проверьте соединение и настройки."
    }

    fun startTest(hz: Int, duty: Int) = sendControl(1, hz, duty)
    fun startAuto(target: Int) = sendControl(2, target, 0)
    fun startBench(target: Int, hz: Int, duty: Int) {
        if (benchAvailable && current.validMap && mapConfig != null && !savingMap)
            sendControl(3, hz, duty, target)
    }
    fun stopControl() = sendControl(0, 0, 0)

    private fun sendControl(mode: Int, a: Int, b: Int, goal: Int = 0) {
        if (mode != 0 && (busy || savingMap || savingService || serviceDirty || !controlAvailable || !hasSample || pendingSequence != null ||
                android.os.SystemClock.elapsedRealtime() - lastFrame > 500 || testActive || autoActive)) return
        val next = ((pendingSequence ?: sequence) + 1) and 255
        val sent = runCatching { bench.command(servicePacket(mode, a, b, next, goal)) }.getOrDefault(false)
        if (!sent) {
            controlStatus = if (standalone) "Не отправлено. Разомкните GPIO5 и GND." else "Не отправлено. Отпустите BOOT и повторите."
            if (mode == 0 && !standalone) bench.stop()
            return
        }
        pendingSequence = next
        startPending = mode != 0
        controlStatus = "Ожидаем подтверждение ESP32…"
        viewModelScope.launch {
            delay(1800)
            if (pendingSequence == next) {
                val local = standalone
                bench.stop()
                bleStatus = if (local) "Нет подтверждения. Разомкните GPIO5 и GND." else "Нет подтверждения. Отпустите BOOT и переподключитесь"
            }
        }
    }

    private fun switchSource(useBle: Boolean) {
        bench.stop()
        mapConfig = null
        mapStatus = ""
        ble = useBle
        hasSample = false
        samples.clear()
        peak = 0f
    }

    fun connect() {
        if (busy) return
        switchSource(true)
        bench.start()
    }

    fun permissionDenied() {
        switchSource(true)
        bleStatus = "Нет разрешения на поиск. Разрешите доступ в настройках Android."
    }

    fun disconnect() {
        if (busy) return
        switchSource(false)
        tick()
    }

    override fun onCleared() = bench.stop()

    fun tick() {
        if (!ble) record(demo.next(target, enabled))
    }

    private fun record(sample: Sample) {
        current = sample
        hasSample = true
        if (samples.size >= 400) samples.removeAt(0)
        samples.add(current)
        peak = maxOf(peak, current.bar)
    }

    fun resetPeak() { peak = maxOf(0f, current.bar) }

    fun applyTarget(value: Int, enabled: Boolean) {
        require(validTarget(value))
        target = value
        prefs.edit().putInt("demoTarget", value).apply()
        this.enabled = enabled
    }

    fun savePreset(index: Int, value: Int) {
        require(index in presets.indices && validTarget(value))
        presets = presets.toMutableList().apply { set(index, value) }
        prefs.edit().putInt("preset$index", value).apply()
    }
}
