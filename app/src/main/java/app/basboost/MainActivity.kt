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
    private val demo = Demo()
    private val releases = ReleaseClient(app)
    var busy by mutableStateOf(false)
        private set
    var releaseTag by mutableStateOf<String?>(null)
        private set
    var updateStatus by mutableStateOf("")
        private set

    private fun update(message: String, block: suspend () -> Unit) {
        if (busy) return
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

    var compatOta by mutableStateOf(false)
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
    var target by mutableIntStateOf(100)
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
    private val bench = BenchBle(app, onSample = { sample ->
        if (ble) record(mapConfig?.let { filter.apply(sample, it) } ?: sample)
    }, onStatus = {
        bleStatus = it
        if (ble) hasSample = false
    }, onRssi = { rssiDbm = it }, onTemperature = { value ->
        dieC = value
        if (value != null) peakDieC = maxOf(peakDieC ?: value, value)
    }, onReset = {
        dieC = null
        peakDieC = null
        rssiDbm = null
    }, onConfig = { config ->
        mapConfig = config
        mapStatus = if (config == null) "Настройки недоступны. Нужна прошивка 0.4.0 или новее."
            else "Настройки считаны с ESP32"
        filter = MapFilter()
        samples.clear()
        peak = 0f
        hasSample = false
    })

    fun saveMap(config: MapConfig) {
        if (busy || !ble || !hasSample) return
        mapStatus = if (runCatching { bench.saveMap(config) }.getOrDefault(false))
            "Сохранение и проверка…" else "Запись недоступна. Проверьте соединение и настройки."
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
        this.enabled = enabled
    }

    fun savePreset(index: Int, value: Int) {
        require(index in presets.indices && validTarget(value))
        presets = presets.toMutableList().apply { set(index, value) }
        prefs.edit().putInt("preset$index", value).apply()
    }
}
