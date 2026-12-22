package app.basboost

import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.*

private val Ink = Color(0xff0d0f12)
private val Plate = Color(0xff1a1e23)
private val Edge = Color(0xff32373d)
private val Muted = Color(0xffaeb7c1)
private val White = Color(0xfff6f7fa)
private val Fire = Color(0xffff802c)
private val Ice = Color(0xff82e2e0)
private val Shape = RoundedCornerShape(16.dp)
private val Scheme = darkColorScheme(primary = Fire, onPrimary = Ink, background = Ink,
    surface = Plate, onSurface = White, onSurfaceVariant = Muted, surfaceContainerHigh = Plate)
private fun decimal(value: Float) = String.format(Locale.US, "%.2f", if (abs(value) < .005f) 0f else value)
private fun bars(hundredths: Int) = "${decimal(hundredths / 100f)} бар"
private fun mode(boost: Boolean) = if (boost) "BOOST" else "BASE"
private val BoostModel.showUpdateInHeader: Boolean
    get() = updateStatus.isNotBlank() && (busy || (ble && updateStatus.startsWith("OTA:")))
private val BoostModel.idle: Boolean
    get() = !busy && !savingMap && !savingService && !startPending && !testActive && !autoActive && !benchActive
private val BoostModel.canStart: Boolean
    get() = ble && hasSample && controlAvailable && idle && (!storageAvailable || !serviceDirty)
private val BoostModel.canBench: Boolean
    get() = benchAvailable && canStart && mapConfig != null && current.validMap &&
        savedTarget in 55..150 && savedTarget % 5 == 0 && savedHz in 10..40 && savedDuty in 5..40
private const val InvalidMap = "MAP недостоверен · не для управления"
private fun pressureText(value: Float) = if (value.isFinite()) "${decimal(value)} бар" else "—"
private fun Modifier.plate() = clip(Shape).background(Plate).border(1.dp, Edge, Shape)

@Composable
fun Panel(vm: BoostModel, connect: () -> Unit, disconnect: () -> Unit) {
    val view = LocalView.current
    val driving = vm.testActive || vm.benchActive || vm.startPending
    // BLE loss clears live flags, but does not stop a switch-controlled run.
    var lastStandalone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(vm.ble, vm.hasSample, vm.controlAvailable, vm.standalone) {
        if (vm.ble && vm.hasSample && vm.controlAvailable) lastStandalone = vm.standalone
    }
    if (vm.busy || vm.savingService || driving) {
        DisposableEffect(view) {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
    }
    val updatingFirmware = vm.busy && vm.updateStatus.startsWith("OTA:")
    var page by rememberSaveable { mutableIntStateOf(0) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val choose = { if (vm.idle) choosing = true }
    // -1 edits the BOOST target; non-negative indices edit stored presets.
    var edit by rememberSaveable(vm.ble) { mutableIntStateOf(-2) }
    var draft by rememberSaveable { mutableIntStateOf(100) }
    var pending by rememberSaveable(vm.ble) { mutableStateOf<Boolean?>(null) }
    val change: (Int, Boolean) -> Unit = { value, boost -> draft = value; pending = boost }
    val editor: (Int) -> Unit = { index ->
        draft = if (index < 0) vm.target else vm.presets[index]
        edit = index
    }
    var diagnostics by rememberSaveable(vm.ble, page) { mutableStateOf(false) }
    var service by rememberSaveable(vm.ble, page) { mutableStateOf(false) }
    BackHandler(updatingFirmware || page != 0 || driving || vm.autoActive) {
        if (!updatingFirmware) {
            when {
                driving || vm.autoActive -> vm.stopControl()
                service -> service = false
                diagnostics -> diagnostics = false
                else -> page = 0
            }
        }
    }
    MaterialTheme(colorScheme = Scheme) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Ink).safeDrawingPadding()) {
            val wide = maxWidth > maxHeight && maxWidth >= 540.dp
            val stacked = maxWidth < 450.dp * LocalDensity.current.fontScale
            val nav: @Composable () -> Unit = { Navigation(page, wide) { service = false; diagnostics = false; page = it } }
            Column(Modifier.fillMaxSize().widthIn(max = 1100.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (driving || vm.autoActive) {
                    Button(onClick = { vm.stopControl() }, modifier = Modifier.fillMaxWidth().padding(8.dp).heightIn(min = 52.dp)) {
                        Text(when {
                            vm.standalone -> "СТОП · Автономный стенд · GPIO5"
                            vm.benchActive || vm.testActive -> "СТОП · Отпустите BOOT"
                            vm.startPending -> "СТОП · Ожидание ответа ESP32"
                            else -> "СТОП · Остановить расчёт"
                        }, fontWeight = FontWeight.Bold)
                    }
                }
                if (vm.standalone || (lastStandalone && vm.ble && (!vm.hasSample || !vm.controlAvailable))) {
                    Text(if (vm.standalone && vm.hasSample) "До 60 с. Для остановки разомкните GPIO5–GND. Потеря BLE не остановит стенд."
                        else "Состояние стенда неизвестно. Потеря BLE не останавливает стенд. Разомкните GPIO5–GND.",
                        color = Fire, fontSize = 14.sp, lineHeight = 18.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (!driving && !vm.autoActive) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 54.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Brand()
                    if (wide && !updatingFirmware) Box(Modifier.weight(1f).padding(start = 12.dp)) { nav() }
                    else Spacer(Modifier.weight(1f))
                    val tint = if (vm.ble) Ice else Fire
                    Box(Modifier.heightIn(min = 48.dp).clickable(enabled = vm.idle, role = Role.Button,
                        onClickLabel = "Выбрать источник данных", onClick = choose), contentAlignment = Alignment.Center) {
                        Text(if (updatingFirmware) "BLE" else if (vm.ble) "BLE ▾" else "ДЕМО ▾", color = tint, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp, modifier = Modifier.background(tint.copy(alpha = .11f), RoundedCornerShape(7.dp))
                                .padding(horizontal = 9.dp, vertical = 5.dp))
                    }
                }
                if (!updatingFirmware && (vm.ble || vm.showUpdateInHeader)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (vm.ble) Text(vm.bleStatus, color = Ice, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            if (vm.showUpdateInHeader) {
                                Text(vm.updateStatus, color = if (vm.busy) Ice else Fire, fontSize = 14.sp,
                                    lineHeight = 18.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            } else Text("MPXHZ6400A · АЦП GPIO0", color = Muted, fontSize = 13.sp)
                        }
                        if (vm.ble && vm.hasSample && !driving && !vm.autoActive) LiveIndicators(vm, stacked)
                    }
                }
                Box(Modifier.weight(1f).widthIn(max = 1100.dp).fillMaxWidth().padding(horizontal = 14.dp)) {
                    key(vm.ble) {
                        when {
                            updatingFirmware -> Column(Modifier.align(Alignment.Center).widthIn(max = 540.dp)
                                .fillMaxWidth().verticalScroll(rememberScrollState()).plate().padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Обновление ESP32", color = White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(vm.updateStatus, color = Ice, fontSize = 18.sp, lineHeight = 24.sp,
                                    fontWeight = FontWeight.Bold, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                Text("На время обновления показания скрыты. Не отключайте питание платы до перезапуска.",
                                    color = Muted, fontSize = 14.sp)
                            }
                            vm.ble && diagnostics -> Diagnostics(vm) { diagnostics = false }
                            vm.ble && service -> Service(vm) { service = false }
                            page == 2 -> Settings(vm, editor, change, choose, { service = true }) { diagnostics = true }
                            !vm.hasSample -> Text("Ожидание данных…", Modifier.align(Alignment.Center), color = Muted)
                            page == 0 -> Dashboard(vm, wide, change) { editor(-1) }
                            else -> History(vm) { diagnostics = true }
                        }
                    }
                }
                if ((!wide || vm.autoActive) && !updatingFirmware && !driving) nav()
            }
        }
        if (choosing && vm.idle) {
            AlertDialog(onDismissRequest = { choosing = false }, title = { Text("Источник данных") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SourceOption("Демо", "Данные моделируются в приложении", !vm.ble) {
                            choosing = false
                            if (vm.ble) disconnect()
                        }
                        val retry = vm.ble && !vm.hasSample && !vm.busy
                        SourceOption("ESP32 · BLE", if (retry) "Нажмите, чтобы повторить подключение."
                            else "Давление по сигналу датчика MPXHZ6400A на GPIO0.", vm.ble) {
                            choosing = false
                            if (!vm.ble || retry) connect()
                        }
                    }
                }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("Закрыть") } })
        }
        if (!vm.ble && edit >= -1) {
            val slot = edit
            AlertDialog(onDismissRequest = { edit = -2 }, title = {
                Text(if (slot < 0) "Цель BOOST" else "Пресет ${slot + 1}")
            }, text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Step("−", "Уменьшить", draft > 50) { draft = max(50, draft - 5) }
                        Text(bars(draft), color = White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                        Step("+", "Увеличить", draft < 150) { draft = min(150, draft + 5) }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("0.50–1.50 бар · шаг 0.05")
                    if (slot < 0 && !vm.enabled) Text("Режим BASE не изменится.")
                }
            }, dismissButton = { TextButton(onClick = { edit = -2 }) { Text("Отмена") } },
                confirmButton = { Button(onClick = {
                    if (slot < 0) vm.applyTarget(draft, vm.enabled) else vm.savePreset(slot, draft)
                    edit = -2
                }) { Text(if (slot < 0) "Подтвердить" else "Сохранить") } })
        }
        if (!vm.ble) pending?.let { boost ->
            AlertDialog(onDismissRequest = { pending = null }, title = { Text("Применить ${mode(boost)}?") },
                text = { Text("Цель в демо: ${bars(if (boost) draft else 50)}.") },
                confirmButton = { Button(onClick = {
                    vm.applyTarget(draft, boost); pending = null
                }) { Text("Подтвердить") } },
                dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } })
        }
    }
}

private fun temperature(value: Float?) = value?.takeIf { it.isFinite() }
    ?.let { String.format(Locale.forLanguageTag("ru"), "%.1f °C", it) } ?: "— °C"

@Composable
private fun LiveIndicators(vm: BoostModel, stacked: Boolean) {
    var details by rememberSaveable { mutableStateOf(false) }
    val die = vm.dieC?.takeIf { it.isFinite() }
    val tint = when {
        die == null -> Muted
        die >= 85f -> Color(0xffff7777)
        die >= 70f -> Fire
        else -> Ice
    }
    val rssi = vm.rssiDbm?.takeIf { it in -127..-1 }
    val signal = rssi?.let { "$it dBm" } ?: "— dBm"
    val level = when {
        rssi == null -> 0
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -80 -> 2
        else -> 1
    }
    val readings: @Composable () -> Unit = {
        Text(temperature(die), color = tint, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Canvas(Modifier.size(18.dp, 13.dp)) {
                val step = size.width / 4f
                repeat(4) { i ->
                    val height = size.height * (i + 1) / 4f
                    drawRect(if (i < level) Ice else Muted.copy(alpha = .32f),
                        Offset(step * i, size.height - height), Size(step * .68f, height))
                }
            }
            Text(signal, color = if (rssi == null) Muted else White, fontSize = 13.sp,
                lineHeight = 18.sp, fontWeight = FontWeight.Medium)
        }
    }
    Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
        .clickable(role = Role.Button, onClickLabel = "Температура ESP32 и сигнал на телефоне") { details = true }
        .padding(start = 8.dp), contentAlignment = Alignment.CenterEnd) {
        if (stacked) Column(horizontalAlignment = Alignment.End) { readings() }
        else Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically) { readings() }
    }
    if (details) AlertDialog(onDismissRequest = { details = false }, title = { Text("ESP32 · BLE") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Температура кристалла ESP32", color = White, fontWeight = FontWeight.Bold)
                Text("Сейчас: ${temperature(die)}", color = tint)
                Text("Пик за это подключение: ${temperature(vm.peakDieC)}")
                Spacer(Modifier.height(14.dp))
                Text("Сигнал на телефоне: $signal", color = White, fontWeight = FontWeight.Bold)
                Text("Телефон измеряет силу сигнала от ESP32 (RSSI). Чем ближе значение к нулю, тем сильнее сигнал.")
            }
        }, confirmButton = { TextButton(onClick = { details = false }) { Text("Закрыть") } })
}

@Composable
private fun SourceOption(title: String, detail: String, active: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().semantics { selected = active }.clickable(role = Role.RadioButton, onClick = click)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = active, onClick = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, color = White, fontWeight = FontWeight.Bold)
            Text(detail, color = Muted, fontSize = 14.sp)
        }
    }
}

@Composable
private fun Step(sign: String, description: String, active: Boolean, click: () -> Unit) {
    FilledTonalIconButton(onClick = click, enabled = active, modifier = Modifier.size(48.dp)
        .semantics { contentDescription = description }, colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = Edge, contentColor = Fire)) { Text(sign, fontSize = 24.sp) }
}

@Composable
private fun Brand() {
    Canvas(Modifier.size(24.dp, 18.dp)) {
        repeat(3) { i ->
            val x = size.width * (.08f + .29f * i)
            drawLine(Fire.copy(alpha = .35f + .32f * i), Offset(x, size.height),
                Offset(x + size.width * .26f, 0f), size.width * .17f)
        }
    }
    Spacer(Modifier.width(5.dp))
    Text("Bas", color = White, fontWeight = FontWeight.Black, fontStyle = FontStyle.Italic, fontSize = 22.sp)
    Text("Boost", color = Fire, fontWeight = FontWeight.Black, fontStyle = FontStyle.Italic, fontSize = 22.sp)
}

@Composable
private fun Navigation(page: Int, wide: Boolean, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().background(if (wide) Ink else Plate)) {
        listOf("Панель", "График", "Настройки").forEachIndexed { index, name ->
            val tint = if (page == index) Fire else Muted
            Column(Modifier.weight(1f).heightIn(min = if (wide) 54.dp else 64.dp)
                .semantics { selected = page == index }.clickable(role = Role.Tab) { select(index) },
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Canvas(Modifier.size(21.dp)) {
                    val s = size.width
                    val pen = 2.dp.toPx()
                    fun line(x: Float, y: Float, a: Float, b: Float) = drawLine(tint,
                        Offset(s*x, s*y), Offset(s*a, s*b), pen, StrokeCap.Round)
                    when (index) {
                        0 -> {
                            drawArc(tint, 145f, 250f, false, Offset(s*.06f,s*.1f), Size(s*.88f,s*.88f),
                                style = Stroke(pen, cap = StrokeCap.Round))
                            line(.47f,.6f,.68f,.36f)
                            drawCircle(tint,s*.09f,Offset(s*.47f,s*.6f))
                        }
                        1 -> { line(.05f,.75f,.36f,.42f); line(.36f,.42f,.6f,.59f); line(.6f,.59f,.95f,.18f) }
                        else -> repeat(3) { i ->
                            val y = .18f + i*.32f
                            line(.08f,y,.92f,y)
                            drawCircle(tint,s*.12f,Offset(s * (if (i == 1) .34f else .68f),s*y))
                        }
                    }
                }
                Text(name, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun Dashboard(vm: BoostModel, wide: Boolean, change: (Int, Boolean) -> Unit, editor: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        if (wide) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Gauge(vm, Modifier.weight(1.1f).fillMaxHeight())
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (vm.ble) LiveInput(vm)
                    Controls(vm, change, editor)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (vm.ble) LiveInput(vm)
                val controlsHeight = if (vm.ble) 180.dp else 224.dp
                Gauge(vm, Modifier.fillMaxWidth().height((height - controlsHeight).coerceAtLeast(235.dp)))
                Controls(vm, change, editor)
            }
        }
    }
}

@Composable
private fun LiveInput(vm: BoostModel) {
    val sample = vm.current
    Row(Modifier.widthIn(max = 540.dp).fillMaxWidth().plate().heightIn(min = 88.dp)
        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Вход GPIO0 · в реальном времени", color = Muted, fontSize = 13.sp)
            Text(String.format(Locale.US, "%.3f В", sample.volts), color = Ice,
                fontSize = 30.sp, fontWeight = FontWeight.Bold)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("АЦП", color = Muted, fontSize = 13.sp)
            Text("${sample.raw} / 4095", color = White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Controls(vm: BoostModel, change: (Int, Boolean) -> Unit, editor: () -> Unit) {
    Column(Modifier.widthIn(max = 540.dp).fillMaxWidth().padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Stats(vm)
        if (vm.ble) return@Column
        Row(Modifier.fillMaxWidth().plate().padding(4.dp)) {
            listOf(false, true).forEach { boost ->
                val active = vm.enabled == boost
                Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(if (active) Fire else Plate)
                    .semantics { selected = active }.clickable(role = Role.RadioButton) {
                        if (!active) change(vm.target, boost)
                    }.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    Text(mode(boost), color = if (active) Ink else Muted, fontWeight = FontWeight.Black,
                        fontStyle = FontStyle.Italic, letterSpacing = 1.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth().plate().clickable(role = Role.Button, onClick = editor)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Цель BOOST", Modifier.weight(1f), color = White, fontSize = 15.sp)
            Text(bars(vm.target), color = Fire, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text("  ›", color = Fire, fontSize = 24.sp)
        }
    }
}

@Composable
private fun Stats(vm: BoostModel) {
    Row(Modifier.fillMaxWidth().plate().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
        val sample = vm.current
        val stats = if (vm.ble) buildList {
            if (vm.autoActive) {
                add("Цель · бар" to decimal(vm.controlTarget / 100f))
                add("Расчёт · %" to if (sample.validMap) vm.calculatedDuty.toString() else "—")
            } else add("MAP · кПа" to decimal(sample.absoluteKpa))
            add("Выход · %" to if (vm.controlAvailable) sample.duty.toString() else "—")
        } else listOf("ПИК · бар" to decimal(vm.peak), "DUTY · %" to sample.duty.toString(),
            "ЦЕЛЬ · бар" to decimal(sample.target))
        stats.forEachIndexed { i, (title, value) ->
            if (i > 0) Spacer(Modifier.size(1.dp, 34.dp).background(Edge))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(value, color = if (i == 2) Ice else White, fontWeight = FontWeight.Bold, fontSize = 23.sp)
            }
        }
    }
}

private fun lettering() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

@Composable
private fun Gauge(vm: BoostModel, modifier: Modifier) {
    Box(modifier) {
        Dial(vm, Modifier.fillMaxSize())
        if (vm.ble && vm.hasSample && vm.mapAlarm) {
            Canvas(Modifier.align(Alignment.TopEnd).padding(8.dp).size(24.dp).semantics {
                contentDescription = "Внимание: сигнал датчика давления вне диапазона"
                liveRegion = LiveRegionMode.Polite
            }) {
                val s = size.minDimension
                drawPath(Path().apply {
                    moveTo(s * .5f, s * .05f)
                    lineTo(s, s * .92f)
                    lineTo(0f, s * .92f)
                    close()
                }, Color(0xffffd43b))
                drawLine(Ink, Offset(s * .5f, s * .38f), Offset(s * .5f, s * .59f),
                    s * .11f, StrokeCap.Round)
                drawCircle(Ink, s * .06f, Offset(s * .5f, s * .77f))
            }
        }
    }
}

@Composable
private fun Dial(vm: BoostModel, modifier: Modifier) {
    val paint = remember { lettering() }
    val digits = remember { lettering().apply { typeface = Typeface.create("sans-serif", Typeface.BOLD) } }
    val pressure = gaugePressure(vm.current, vm.ble)
    Canvas(modifier.semantics { contentDescription = "Давление ${decimal(pressure)} бар" }) {
        val sample = vm.current
        val r = min(size.width * .468f, size.height * .523f)
        val hub = Offset(center.x, center.y + r * .105f)
        // Keep the entire needle sweep clear of the lower digital readout.
        val start = 161f
        val sweep = 218f
        fun angle(v: Float) = start + sweep * ((v + 1f) / 3f).coerceIn(0f, 1f)
        fun at(deg: Float, radius: Float): Offset {
            val a = Math.toRadians(deg.toDouble())
            return hub + Offset(cos(a).toFloat(), sin(a).toFloat()) * (radius * r)
        }
        fun ring(radius: Float, start: Float, sweep: Float, width: Float, tint: Color) {
            val d = r * radius
            drawArc(tint, start, sweep, false, hub - Offset(d,d), Size(d*2,d*2), style = Stroke(width*r))
        }
        val needle = angle(pressure)
        drawCircle(Brush.radialGradient(listOf(Plate, Ink), hub, r), r, hub)
        ring(1.015f, start, sweep, .006f, Edge)
        repeat(90) { i ->
            val a = start + i * sweep / 90
            ring(.94f, a, 1.82f, .096f, when {
                a < needle -> Fire
                a >= angle(1.5f) -> Color(0xff65372a)
                else -> Edge
            })
        }
        for (i in 0..60) {
            val a = angle(i / 20f - 1f)
            val major = i % 10 == 0
            drawLine(if (major) White else Muted, at(a,.86f), at(a, when {
                major -> .79f; i % 2 == 0 -> .816f; else -> .837f
            }), if (major) .014f*r else .006f*r)
            if (major) {
                val p = at(a,.678f)
                paint.textSize = r * .093f
                paint.color = White.toArgb()
                val label = if (i % 20 == 0) (i / 20 - 1).toString() else (i / 20f - 1f).toString()
                drawContext.canvas.nativeCanvas.drawText(label,p.x,p.y + paint.textSize*.35f,paint)
            }
        }
        if (!vm.ble || vm.autoActive) {
            val goal = angle(if (vm.ble) vm.controlTarget / 100f else sample.target)
            drawPath(Path().apply {
                val tip = at(goal,.863f); val left = at(goal-3f,1.04f); val right = at(goal+3f,1.04f)
                moveTo(tip.x,tip.y); lineTo(left.x,left.y); lineTo(right.x,right.y); close()
            }, Ice)
        }
        drawLine(Ink, at(needle,-.09f), at(needle,.825f), r*.04f)
        drawPath(Path().apply {
            val tip = at(needle,.875f); val left = at(needle-90,.032f); val right = at(needle+90,.032f)
            moveTo(tip.x,tip.y); lineTo(left.x,left.y); lineTo(right.x,right.y); close()
        }, Fire)
        drawCircle(Edge, r*.096f, hub)
        drawCircle(Ink, r*.073f, hub)
        drawCircle(Fire, r*.036f, hub)
        digits.color = White.toArgb(); digits.textSize = r*.39f
        drawContext.canvas.nativeCanvas.drawText(decimal(pressure),hub.x,hub.y+r*.49f,digits)
        paint.color = Muted.toArgb(); paint.textSize = r*.097f
        drawContext.canvas.nativeCanvas.drawText("бар",hub.x,hub.y+r*.663f,paint)
    }
}

@Composable
private fun Settings(vm: BoostModel, editor: (Int) -> Unit, change: (Int, Boolean) -> Unit, choose: () -> Unit,
                     service: () -> Unit, diagnose: () -> Unit) {
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Настройки", color = White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth().plate().clickable(enabled = vm.idle, role = Role.Button, onClick = choose)
            .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Источник данных", color = Muted, fontSize = 13.sp)
                Text(if (vm.ble) "ESP32 · BLE" else "Демо", color = White, fontWeight = FontWeight.Bold)
            }
            Text("›", color = Fire, fontSize = 24.sp)
        }
        if (vm.ble) {
            OutlinedButton(onClick = service, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Сервис · Цель, пресеты и стенд  ›")
            }
            MapSettings(vm, diagnose)
        }
        Updates(vm)
        if (vm.ble) {
            if (!vm.hasSample && !vm.busy && !vm.showUpdateInHeader) {
                Text("Чтобы повторить подключение, снова выберите BLE в разделе «Источник данных».", color = Muted)
            }
            return@Column
        }
        Text("В BASE цель всегда 0.50 бар. Выбор пресета после подтверждения включает BOOST.", color = Muted)
        vm.presets.forEachIndexed { i, value ->
            Row(Modifier.fillMaxWidth().plate().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = "Применить пресет") {
                    change(value, true)
                }.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text("Пресет ${i + 1}", color = Muted, fontSize = 13.sp)
                    Text("${bars(value)}  ›", color = Fire, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { editor(i) }) { Text("Изменить") }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Пик: ${decimal(vm.peak)} бар", Modifier.weight(1f), color = White)
            TextButton(onClick = vm::resetPeak) { Text("Сбросить пик") }
        }
        Text("Данные моделируются в приложении. Пресеты сохраняются на устройстве.", color = Muted, fontSize = 14.sp)
    }
}

@Composable
private fun Service(vm: BoostModel, back: () -> Unit) {
    val hz = vm.savedHz
    val duty = vm.savedDuty
    val target = vm.savedTarget
    val editable = vm.idle
    val ready = vm.canStart
    val canCalculate = ready && vm.mapConfig != null && vm.current.validMap
    var confirm by remember(ready, hz, duty) { mutableStateOf(false) }
    var benchConfirm by remember(vm.canBench, vm.mapConfig, hz, duty, target) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(vm.autoActive, vm.testActive, vm.startPending) {
        if (vm.autoActive || vm.testActive || vm.startPending) scroll.scrollTo(0)
    }
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(scroll).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Сервис", Modifier.weight(1f), color = White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (!vm.benchActive && !vm.testActive && !vm.startPending) TextButton(onClick = back) { Text("Назад") }
        }
        val note = when {
            !vm.hasSample -> "Нет свежих данных от ESP32."
            !vm.controlAvailable -> "Сервис недоступен. Проверьте подключение и прошивку в настройках."
            vm.savingMap -> "Идёт проверка настроек MAP на ESP32."
            vm.busy -> "Дождитесь завершения операции."
            else -> null
        }
        if (note != null) Text(note, color = Fire)
        if (vm.controlStatus.isNotBlank()) Text(vm.controlStatus, color = Ice,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(when {
                vm.standalone -> "Автономный стенд · GPIO5"
                vm.benchActive -> "Стенд · удерживайте BOOT"
                vm.testActive -> "Тест клапана · 2 с"
                vm.autoActive -> "Расчёт ШИМ · без выхода"
                else -> "Давление и ШИМ"
            }, color = if (vm.benchActive || vm.testActive) Fire else Ice, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (vm.hasSample) {
                val reading = vm.current
                DiagnosticRow(if (reading.validMap) "Давление MAP" else "Экстраполяция",
                    pressureText(if (reading.validMap) reading.bar else reading.unfilteredBar), White)
                if (!reading.validMap) Text("MAP недостоверен · расчёт только для диагностики", color = Fire)
                if (vm.mapConfig == null) Text("Настройки по умолчанию · не для управления", color = Fire)
            }
            val live = vm.hasSample && vm.controlAvailable
            if (vm.autoActive) DiagnosticRow("Цель", bars(vm.controlTarget), White)
            DiagnosticRow("Расчёт ШИМ", if (live && (vm.storageAvailable || vm.autoActive)) "${vm.calculatedDuty} %" else "—",
                if (live && !vm.current.validMap) Fire else Ice)
            DiagnosticRow("Фактический выход ESP32", if (live) "${vm.current.duty} %" else "—", White)
            if (vm.standalone) {
                Text("Для повторного запуска разомкните переключатель и снова замкните его. BOOT не требуется.", color = Muted, fontSize = 14.sp)
            } else if (vm.benchActive) {
                Text("$hz Гц · не более $duty % · до 15 с. Ниже +0.10 бар выход выключен. Для остановки отпустите BOOT.", color = Fire)
            } else if (vm.storageAvailable && !vm.testActive) {
                Text("ESP32 непрерывно рассчитывает ШИМ по настройкам платы. Сам расчёт не включает клапан.", color = Muted, fontSize = 14.sp)
            }
        }
        if (vm.autoActive || vm.testActive || vm.startPending) return@Column
        Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Настройки сервиса", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            ServiceValue("Цель · 0.55–1.50 бар · шаг 0.05", target, 55..150, 5, bars(target), editable) { vm.savedTarget = it }
            if (vm.storageAvailable) BoardPresets(vm)
            ServiceValue("Частота · 10–40 Гц", hz, 10..40, 1, "$hz Гц", editable) { vm.savedHz = it }
            ServiceValue("Предел на стенде / заполнение в тесте · 5–40 %", duty, 5..40, 1, "$duty %", editable) { vm.savedDuty = it }
            if (vm.storageAvailable) {
                HorizontalDivider(color = Edge)
                Text("Регулирование по MAP", color = White, fontWeight = FontWeight.Bold)
                ServiceValue("Шаг заполнения ШИМ · 1–3 %", vm.stepPct, 1..3, 1, "${vm.stepPct} %", editable) { vm.stepPct = it }
                ServiceValue("Интервал коррекции · 100–500 мс · шаг 50", vm.intervalMs, 100..500, 50, "${vm.intervalMs} мс", editable) { vm.intervalMs = it }
                ServiceValue("Зона нечувствительности · 1–5 кПа", vm.deadbandKpa, 1..5, 1, "${vm.deadbandKpa} кПа", editable) { vm.deadbandKpa = it }
            }
            if (vm.serviceStorageStatus.isNotBlank()) Text(vm.serviceStorageStatus, color = Ice, fontSize = 14.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (vm.storageAvailable) {
                if (vm.savingService) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text(if (vm.serviceDirty) "Перед запуском сохраните изменения на ESP32."
                    else "Перед первым запуском стенда сохраните настройки, даже если ничего не меняли.",
                    color = if (vm.serviceDirty) Fire else Muted, fontSize = 14.sp)
                Button(onClick = {
                    if (vm.idle && vm.hasSample && vm.storageAvailable) vm.persistService()
                }, enabled = editable && vm.hasSample, modifier = Modifier.fillMaxWidth()) {
                    Text(if (vm.savingService) "Запись и проверка…" else "Сохранить и проверить на ESP32")
                }
                Text("Приложение сверит все настройки с платой. Запись не запускает стенд.", color = Muted, fontSize = 14.sp)
            } else if (vm.hasSample) {
                Text("Сохранение на плате недоступно. Проверьте обновления в настройках.", color = Muted, fontSize = 14.sp)
            }
            OutlinedButton(onClick = { if (vm.canStart && vm.mapConfig != null && vm.current.validMap && target == vm.savedTarget) vm.startAuto(target) },
                enabled = canCalculate, modifier = Modifier.fillMaxWidth()) { Text("Включить режим расчёта без выхода") }
        }
        if (vm.storageAvailable) {
            Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Автономный стенд · GPIO5", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("Только изолированный пневмостенд без автомобиля. Нужны достоверный MAP и сохранённые настройки.", color = Fire, fontSize = 14.sp)
                Text("Пуск · Включите питание в положении OFF. После загрузки замкните GPIO5 на GND переключателем с фиксацией. Без автозапуска, с телефоном или без него. BOOT не нужен.", color = White, fontSize = 14.sp)
                Text("Стоп · Разомкните цепь (OFF) или нажмите СТОП. Стенд также остановится при начале OTA или через 60 с. Повторный пуск: OFF → ON.", color = White, fontSize = 14.sp)
                Text("Отключение BLE не останавливает стенд.", color = Fire, fontSize = 14.sp)
            }
        }
        Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Стенд с телефона · BOOT", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("После запуска ESP32 регулирует ШИМ по давлению только при удержании BOOT. Ниже +0.10 бар выход выключен.", color = Muted, fontSize = 14.sp)
            Text("Реальный выход · до 15 с. Только на изолированном пневмостенде без двигателя. Удерживайте BOOT всё время.", color = Fire, fontSize = 14.sp)
            if (vm.hasSample && !vm.benchAvailable) Text("Для стенда нужна прошивка с поддержкой управления по MAP.", color = Muted)
            Button(onClick = { benchConfirm = true }, enabled = vm.canBench, modifier = Modifier.fillMaxWidth()) { Text("Подготовить стенд · BOOT") }
        }
        Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Тест клапана · 2 с", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("Реальный выход ШИМ при удержании BOOT. Только на изолированном стенде, без автомобиля.", color = Fire, fontSize = 14.sp)
            Text("$hz Гц · $duty %", color = White)
            Button(onClick = { confirm = true }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Подготовить тест") }
        }
    }
    if (benchConfirm && vm.canBench) {
        var checked by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { benchConfirm = false }, title = { Text("Запустить стенд?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Цель ${bars(target)} · $hz Гц · до $duty %", color = Fire, fontWeight = FontWeight.Bold)
                    Text("Ниже +0.10 бар выход выключен. При росте давления клапан может включиться.")
                    Text("На работающей ESP32 нажмите физическую кнопку BOOT до запуска и удерживайте весь тест (до 15 с). Для остановки отпустите BOOT или нажмите СТОП.")
                    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { checked = it }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, onCheckedChange = null)
                        Text("Подтверждаю: пневмостенд изолирован, двигатель не подключён. Проверены полярность и высокий активный уровень, защитный диод, общая земля и делитель MAP.", Modifier.padding(start = 10.dp), color = White)
                    }
                }
            }, dismissButton = { TextButton(onClick = { benchConfirm = false }) { Text("Отмена") } },
            confirmButton = { Button(enabled = checked, onClick = {
                benchConfirm = false
                if (checked && vm.canBench && target == vm.savedTarget && hz == vm.savedHz && duty == vm.savedDuty)
                    vm.startBench(target, hz, duty)
            }) { Text("Запустить · до 15 с") } })
    }
    if (confirm && ready) {
        var checked by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Тест клапана · 2 с") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("На выход будет подан ШИМ: $hz Гц, $duty %.", color = Fire)
                    Text("На уже включённой ESP32 нажмите BOOT до запуска и удерживайте все 2 секунды. Отпустите для досрочной остановки. Для повтора отпустите BOOT и нажмите снова.")
                    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { checked = it }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, onCheckedChange = null)
                        Text("Подтверждаю: стенд изолирован, автомобиль не подключён. Проверены высокий активный уровень модуля, защитный диод и общая земля.",
                            Modifier.padding(start = 10.dp), color = White)
                    }
                }
            }, dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
            confirmButton = { Button(enabled = checked, onClick = {
                confirm = false
                if (checked && vm.canStart && hz == vm.savedHz && duty == vm.savedDuty) vm.startTest(hz, duty)
            }) { Text("Запустить на 2 с") } })
    }
}

@Composable
private fun BoardPresets(vm: BoostModel) {
    Text("Пресеты ESP32", color = White, fontWeight = FontWeight.Bold)
    Text("Нажмите на пресет, чтобы выбрать цель. Чтобы изменить пресет, скопируйте в него текущую цель.", color = Muted, fontSize = 14.sp)
    vm.boardPresets.forEachIndexed { index, value ->
        val name = "P${index + 1}"
        val matches = vm.savedTarget == value
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = vm.idle, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 8.dp), onClick = {
                    if (vm.idle && vm.storageAvailable) vm.savedTarget = value
                }) { Text("$name · ${bars(value)}", color = if (!vm.idle) Muted else if (matches) Ice else Fire) }
            TextButton(enabled = vm.idle && !matches, modifier = Modifier.weight(1f), onClick = {
                if (vm.idle && vm.storageAvailable) vm.setBoardPreset(index, vm.savedTarget)
            }) { Text("Цель → $name") }
        }
    }
}

@Composable
private fun ServiceValue(label: String, value: Int, range: IntRange, step: Int, display: String,
                         enabled: Boolean, change: (Int) -> Unit) {
    Text(label, color = Muted, fontSize = 14.sp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Step("−", "Уменьшить: $label", enabled && value > range.first) { change((value - step).coerceIn(range)) }
        Text(display, color = White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Step("+", "Увеличить: $label", enabled && value < range.last) { change((value + step).coerceIn(range)) }
    }
}

@Composable
private fun MapSettings(vm: BoostModel, diagnose: () -> Unit) {
    val config = vm.mapConfig
    Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Датчик MPXHZ6400A", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = diagnose, modifier = Modifier.fillMaxWidth()) { Text("Диагностика и график") }
        Text("Параметры можно задать до подключения датчика. Без датчика напряжение GPIO0 случайно — не используйте его для калибровки.", color = Muted, fontSize = 14.sp)
        Text("Перед дросселем датчик измеряет давление в патрубке, а не во впускном коллекторе.", color = Muted, fontSize = 14.sp)
        val defaults = MapConfig(real = true)
        val base = config ?: defaults
        if (config == null) Text("Значения по умолчанию · параметры платы не считаны", color = Fire)
        else Text("На ESP32: ${config.supplyMv} мВ · ×${config.ratioMilli / 1000f} · ${config.offsetMv} мВ · ${config.atmosphereDeci / 10f} кПа · ${config.filterMs} мс", color = Ice, fontSize = 14.sp)
        var supply by rememberSaveable { mutableStateOf<String?>(null) }
        var ratio by rememberSaveable { mutableStateOf<String?>(null) }
        var offset by rememberSaveable { mutableStateOf<String?>(null) }
        var atmosphere by rememberSaveable { mutableStateOf<String?>(null) }
        var filter by rememberSaveable { mutableStateOf<String?>(null) }
        val editable = vm.idle
        val a = MapNumber("Питание, мВ", supply ?: base.supplyMv.toString(), 4750..5250, editable) { supply = it }
        val b = MapNumber("Делитель × 1000", ratio ?: base.ratioMilli.toString(), 1000..4000, editable) { ratio = it }
        val c = MapNumber("Смещение, мВ", offset ?: base.offsetMv.toString(), -500..500, editable) { offset = it }
        val d = MapNumber("Атмосфера, 0.1 кПа", atmosphere ?: base.atmosphereDeci.toString(), 700..1100, editable) { atmosphere = it }
        val e = MapNumber("Фильтр, мс", filter ?: base.filterMs.toString(), 0..2000, editable) { filter = it }
        val draft = if (a != null && b != null && c != null && d != null && e != null) MapConfig(true, a, b, c, d, e) else null
        val available = editable && vm.ble && vm.hasSample && draft != null
        var confirm by remember(available, config, draft) { mutableStateOf(false) }
        if (draft != config && config != null && !vm.savingMap) Text("Изменения не сохранены", color = Fire, fontSize = 14.sp)
        if (!vm.hasSample) Text("Для записи дождитесь связи с ESP32. Датчик не требуется.", color = Muted)
        Button(onClick = { confirm = true }, enabled = available, modifier = Modifier.fillMaxWidth()) {
            Text("Сохранить и проверить на ESP32")
        }
        if (confirm && available && draft != null) {
            AlertDialog(onDismissRequest = { confirm = false }, title = { Text(if (draft == defaults) "Записать значения по умолчанию?" else "Записать настройки MAP?") },
                text = { Text("Питание: ${draft.supplyMv} мВ\nДелитель: ×${draft.ratioMilli / 1000f}\nСмещение: ${draft.offsetMv} мВ\nАтмосфера: ${draft.atmosphereDeci / 10f} кПа\nФильтр: ${draft.filterMs} мс\n\nПосле записи приложение считает параметры с ESP32 и сверит их.", Modifier.verticalScroll(rememberScrollState())) },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
                confirmButton = { Button(onClick = {
                    confirm = false
                    if (vm.mapConfig == config && vm.ble && vm.hasSample && vm.idle) vm.saveMap(draft)
                }) { Text("Записать на ESP32") } })
        }
        if (vm.mapStatus.isNotBlank() && (vm.savingMap || draft == config || !vm.mapStatus.startsWith("Сохранено"))) Text(vm.mapStatus, color = Ice, fontSize = 14.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun MapNumber(label: String, value: String, range: IntRange, enabled: Boolean,
                      change: (String) -> Unit): Int? {
    val parsed = value.toIntOrNull()?.takeIf { it in range }
    OutlinedTextField(value = value, onValueChange = { input ->
        if (input.length <= 5 && (if (range.first < 0) input.removePrefix("-") else input).all { it in '0'..'9' }) change(input)
    }, modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        label = { Text(label) }, supportingText = { Text("${range.first}…${range.last}") },
        trailingIcon = if (range.first < 0) ({
            TextButton(enabled = enabled, onClick = { change(if (value.startsWith('-')) value.drop(1) else "-$value") }) {
                Text("±", modifier = Modifier.semantics { contentDescription = "Сменить знак смещения" })
            }
        }) else null, isError = enabled && parsed == null)
    return parsed
}

@Composable
private fun Updates(vm: BoostModel) {
    val tag = vm.releaseTag
    val available = vm.idle
    val canFlash = vm.ble && vm.hasSample && available
    var confirm by remember(tag, canFlash) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Обновления", color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("Приложение BasBoost 0.9.1", color = Muted, fontSize = 14.sp)
        OutlinedButton(onClick = { vm.checkRelease() }, enabled = available, modifier = Modifier.fillMaxWidth()) {
            Text("Проверить обновления на GitHub")
        }
        if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!vm.showUpdateInHeader && vm.updateStatus.isNotBlank()) Text(vm.updateStatus, color = Ice, fontSize = 14.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (tag != null) {
            Text("Релиз $tag", color = White, fontWeight = FontWeight.Bold)
            Button(onClick = { vm.downloadApk() }, enabled = available, modifier = Modifier.fillMaxWidth()) {
                Text("Установить APK")
            }
            Text("Первую прошивку с поддержкой OTA нужно установить через USB. Для обновления по BLE дождитесь данных от платы. По умолчанию используется быстрый режим, если плата его поддерживает.",
                color = Muted, fontSize = 14.sp)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                value = vm.compatOta, enabled = available, role = Role.Checkbox,
                onValueChange = { vm.compatOta = it }), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = vm.compatOta, onCheckedChange = null, enabled = available)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text("Режим совместимости BLE", color = White, fontSize = 15.sp)
                    Text("Медленная передача небольшими пакетами. Включите, если обновление прерывается.", color = Muted, fontSize = 13.sp)
                }
            }
            OutlinedButton(onClick = { confirm = true }, enabled = canFlash, modifier = Modifier.fillMaxWidth()) {
                Text("Обновить прошивку по BLE")
            }
        }
    }
    if (confirm && canFlash && tag != null) {
        AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Обновить прошивку ESP32 до $tag?") },
            text = { Text("Только на стенде, без клапана. Удерживайте BOOT на работающей плате до начала передачи, затем отпустите. Не отключайте питание до перезапуска.",
                modifier = Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
            confirmButton = { Button(onClick = {
                confirm = false
                if (vm.ble && vm.hasSample && vm.idle && vm.releaseTag == tag) vm.flashFirmware()
            }) { Text("Подтверждаю, обновить") } })
    }
}

@Composable
private fun Diagnostics(vm: BoostModel, back: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Диагностика", Modifier.weight(1f), color = White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = back) { Text("Назад") }
        }
        if (!vm.hasSample) {
            Text("Ожидание данных от ESP32…", color = Muted)
            return@Column
        }
        LiveInput(vm)
        val s = vm.current
        val config = vm.mapConfig
        fun reading(value: Float, unit: String) =
            if (value.isFinite()) String.format(Locale.US, "%.3f %s", value, unit) else "—"
        Column(Modifier.fillMaxWidth().plate().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MPXHZ6400A", color = White, fontWeight = FontWeight.Bold)
            if (!s.validMap) Text(InvalidMap, color = Fire, fontWeight = FontWeight.Bold)
            if (config == null) Text("Настройки по умолчанию · не для управления", color = Fire)
            DiagnosticRow("Расчётное напряжение датчика", reading(s.sensorVolts, "В"), White)
            DiagnosticRow("Абсолютное давление", reading(s.absoluteKpa, "кПа"), White)
            DiagnosticRow(if (s.validMap) "До фильтра · пунктир" else "Экстраполяция", reading(s.unfilteredBar, "бар"), Ice)
            DiagnosticRow("После фильтра · линия", if (s.validMap) reading(s.filteredBar, "бар") else "—", Fire)
        }
        when {
            config == null -> Text("Нет настроек датчика. Дождитесь ответа платы или обновите прошивку.", color = Muted)
            !s.validMap -> Text("Проверьте подключение и питание датчика.", color = Fire)
        }
        if (config != null) PressureChart(vm, null, true, Modifier.fillMaxWidth().height(260.dp))
        Text("Не калибруйте датчик при неподключённом входе GPIO0.", color = Muted, fontSize = 14.sp)
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String, tint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp), color = if (tint == White) Muted else tint, fontSize = 14.sp)
        Text(value, color = tint, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun History(vm: BoostModel, diagnose: () -> Unit) {
    val showGoal = !vm.ble || vm.autoActive
    var frozen by rememberSaveable(showGoal) { mutableStateOf<FloatArray?>(null) }
    val trace = frozen
    Column(Modifier.fillMaxSize().padding(bottom = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("История", Modifier.weight(1f), color = White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (vm.ble) TextButton(onClick = diagnose) { Text("АЦП") }
            TextButton(onClick = {
                frozen = if (trace == null) {
                    val points = vm.history
                    FloatArray(points.size * 2) { i -> historyValue(vm, points[i / 2], i % 2) }
                } else null
            }) { Text(if (trace == null) "Ⅱ  Пауза" else "▶  Продолжить") }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Давление, бар", color = Fire, fontSize = 14.sp)
            if (showGoal) Text(if (vm.ble) "Цель расчёта, бар" else "Цель, бар", color = Ice, fontSize = 14.sp)
        }
        PressureChart(vm, trace, false, Modifier.weight(1f).fillMaxWidth())
    }
}

private fun historyValue(vm: BoostModel, point: Sample, series: Int): Float = when {
    !vm.ble -> if (series == 0) point.bar else point.target
    series == 1 -> if (vm.autoActive && point.target in .5f..1.5f) point.target else Float.NaN
    else -> gaugePressure(point, true)
}

@Composable
private fun PressureChart(vm: BoostModel, trace: FloatArray?, diagnostic: Boolean, modifier: Modifier) {
    val paint = remember { lettering() }
    Canvas(modifier.plate().padding(12.dp).semantics {
        contentDescription = when {
            diagnostic -> "Давление до и после фильтра, бар, за 20 секунд"
            vm.ble && !vm.autoActive -> "Давление за 20 секунд"
            else -> "Давление и цель за 20 секунд"
        }
    }) {
            val points = if (trace == null) vm.history else emptyList()
            val n = trace?.size?.div(2) ?: points.size
            val l = 34.dp.toPx(); val right = size.width - 14.dp.toPx()
            val top = 10.dp.toPx(); val bottom = size.height - 25.dp.toPx()
            if (bottom <= top || n == 0) return@Canvas
            val high = if (diagnostic) 3.5f else 2f
            val low = -1f
            fun y(v: Float) = top + (bottom-top)*(high-v)/(high-low)
            paint.textSize = 12.dp.toPx(); paint.color = Muted.toArgb()
            paint.textAlign = Paint.Align.RIGHT
            for (i in (low*2).toInt()..(high*2).toInt()) {
                if (i % 2 != 0 && bottom-top < 150.dp.toPx()) continue
                val level = y(i / 2f)
                drawLine(if (i == 0) Muted else Edge, Offset(l,level),Offset(right,level),1.dp.toPx())
                drawContext.canvas.nativeCanvas.drawText((i/2f).toString(),l-7.dp.toPx(),level+paint.textSize*.34f,paint)
            }
            paint.textAlign = Paint.Align.CENTER
            for (i in 0..4) {
                val x = l + i*(right-l)/4f
                drawLine(Edge,Offset(x,top),Offset(x,bottom),1.dp.toPx())
                drawContext.canvas.nativeCanvas.drawText("${i*5-20} с",x,size.height-3.dp.toPx(),paint)
            }
            for (series in 1 downTo 0) {
                if (series == 1 && !diagnostic && vm.ble && !vm.autoActive) continue
                val path = Path()
                var start = true
                for (i in 0 until n) {
                    val v = trace?.get(i*2+series) ?: when {
                        !diagnostic -> historyValue(vm, points[i], series)
                        !points[i].validMap -> Float.NaN
                        series == 0 -> points[i].filteredBar
                        else -> points[i].unfilteredBar
                    }
                    if (!v.isFinite() || v !in low..high) { start = true; continue }
                    val x = right - (n-1-i)*(right-l)/400f
                    if (start) path.moveTo(x,y(v)) else path.lineTo(x,y(v))
                    start = false
                }
                if (series == 1) drawPath(path,Ice,style = Stroke(1.6.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(),5.dp.toPx()))))
                else drawPath(path,Fire,style = Stroke(2.5.dp.toPx(), join = StrokeJoin.Round))
            }
    }
}
