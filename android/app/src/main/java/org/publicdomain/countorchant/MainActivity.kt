package org.publicdomain.countorchant // ОСТАВЬТЕ ВАШУ СТРОЧКУ PACKAGE

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private var onVolumeKeyPressed: ((isPlus: Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BeadCounterApp(
                        registerVolumeListener = { listener ->
                            onVolumeKeyPressed = listener
                        }
                    )
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                onVolumeKeyPressed?.invoke(true)
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                onVolumeKeyPressed?.invoke(false)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }
}

// ============================================================
//  МОДЕЛИ ДАННЫХ
// ============================================================

data class NotationPreset(
    val id: String,
    val title: String,
    val formula: String
)

data class BeadSettings(
    val symbol: String,
    val pattern: String = defaultPatternForSymbol(symbol),
    val customSoundUri: String? = null,
    val customSoundName: String? = null
)

data class GlobalSettings(
    val vibration: Boolean = true,
    val sound: Boolean = true,
    val flash: Boolean = true,
    val nightMode: Boolean = false,
    val decrementPattern: String = "b.b"
)

/**
 * Компилятор паттерна бусины.
 * Символы 'b' (120 мс), 'B' (350 мс), '.' (пауза 100 мс).
 * Соседние буквы без точек склеиваются в один импульс; '.' разбивает на паузу.
 */
object BeadPatternCompiler {
    const val SHORT_MS = 120L
    const val LONG_MS = 350L
    const val PAUSE_MS = 100L

    data class Phase(val isPulse: Boolean, val durationMs: Long)

    fun compile(pattern: String): List<Phase> {
        val phases = mutableListOf<Phase>()
        var currentPulseMs = 0L
        var inPulse = false

        fun flushPulse() {
            if (inPulse && currentPulseMs > 0L) {
                phases.add(Phase(true, currentPulseMs))
                currentPulseMs = 0L
                inPulse = false
            }
        }

        for (ch in pattern) {
            when (ch) {
                'b' -> {
                    currentPulseMs += SHORT_MS
                    inPulse = true
                }
                'B' -> {
                    currentPulseMs += LONG_MS
                    inPulse = true
                }
                '.' -> {
                    flushPulse()
                    phases.add(Phase(false, PAUSE_MS))
                }
                ' ', '\t', '\n' -> { /* пропускаем */ }
                else -> { /* игнорируем неизвестные */ }
            }
        }
        flushPulse()
        return phases
    }

    fun totalDurationMs(pattern: String): Long = compile(pattern).sumOf { it.durationMs }

    /**
     * Автопаттерн:
     *   • Берём не более двух первых букв символа.
     *   • Верхний регистр → 'B', нижний → 'b'.
     *   • Пауза '.' вставляется только между РАЗНЫМИ буквами (без учёта регистра).
     *     Если буквы совпадают — импульсы склеиваются.
     */
    fun autoPatternFor(symbol: String): String {
        val letters = symbol.filter { it.isLetter() }.take(2)
        if (letters.isEmpty()) return "b"

        fun pulseOf(c: Char) = if (c.isUpperCase()) 'B' else 'b'

        val firstPulse = pulseOf(letters[0])
        if (letters.length == 1) return firstPulse.toString()

        val secondPulse = pulseOf(letters[1])
        val sameLetter = letters[0].equals(letters[1], ignoreCase = true)

        return if (sameLetter) "$firstPulse$secondPulse"
        else "$firstPulse.$secondPulse"
    }
}

fun defaultPatternForSymbol(symbol: String): String = BeadPatternCompiler.autoPatternFor(symbol)

// ============================================================
//  ХРАНИЛИЩЕ
// ============================================================

class StorageManager(context: Context) {
    private val prefs = context.getSharedPreferences("bead_counter_prefs", Context.MODE_PRIVATE)

    private val defaultPresets: List<NotationPreset> = listOf(
        NotationPreset(
            "1",
            "Тасбих",
            "\"аль-Курси\":AK > Тасбихат:((\"Тасбих\":3*(11*s/G)/Gg + \"Тахмид\":3*(11*s/G)/Gg + \"Такбир\":3*(11*s/G)/Gg)/GG + \"Тахлиль\":TH)"
        ),
        NotationPreset(
            "2",
            "Розарий",
            "вступление:(\"Крест\":K + \"Отче наш\":O + 3*\"Богородице\":m + \"Слава\":Sl) > круги:(5*декада:(\"Отче наш\":O + 10*\"Богородице\":m/M + \"Слава\":Sl + \"Фатимская\":FF))"
        ),
        NotationPreset(
            "3",
            "Богородичное правило",
            "15*десяток:(\"Отче наш\":O + 10*\"Богородице Дево, радуйся\":m/M + \"Милосердия двери\":MM)"
        )
    )

    fun loadPresets(): List<NotationPreset> {
        val jsonStr = prefs.getString("presets", null) ?: return defaultPresets
        return try {
            val arr = JSONArray(jsonStr)
            val list = mutableListOf<NotationPreset>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    NotationPreset(
                        id = obj.getString("id"),
                        title = obj.getString("title"),
                        formula = obj.getString("formula")
                    )
                )
            }
            list.ifEmpty { defaultPresets }
        } catch (e: Exception) {
            defaultPresets
        }
    }

    fun savePresets(presets: List<NotationPreset>) {
        val arr = JSONArray()
        presets.forEach { preset ->
            val obj = JSONObject().apply {
                put("id", preset.id)
                put("title", preset.title)
                put("formula", preset.formula)
            }
            arr.put(obj)
        }
        prefs.edit().putString("presets", arr.toString()).commit()
    }

    fun loadActivePresetId(): String = prefs.getString("active_preset_id", "1") ?: "1"
    fun saveActivePresetId(id: String) {
        prefs.edit().putString("active_preset_id", id).commit()
    }

    fun loadCount(): Long = prefs.getLong("current_count", 0L)
    fun saveCount(count: Long) {
        prefs.edit().putLong("current_count", count).apply()
    }

    fun loadBeadSettings(): Map<String, BeadSettings> {
        val raw = prefs.getString("bead_settings", null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val map = mutableMapOf<String, BeadSettings>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.getJSONObject(k)
                map[k] = BeadSettings(
                    symbol = k,
                    pattern = v.optString("pattern", defaultPatternForSymbol(k)),
                    customSoundUri = v.optString("uri", "").ifEmpty { null },
                    customSoundName = v.optString("name", "").ifEmpty { null }
                )
            }
            map
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun saveBeadSettings(settings: Map<String, BeadSettings>) {
        val obj = JSONObject()
        settings.forEach { (k, v) ->
            obj.put(k, JSONObject().apply {
                put("pattern", v.pattern)
                put("uri", v.customSoundUri ?: "")
                put("name", v.customSoundName ?: "")
            })
        }
        prefs.edit().putString("bead_settings", obj.toString()).commit()
    }

    fun loadGlobalSettings(): GlobalSettings {
        return GlobalSettings(
            vibration = prefs.getBoolean("gs_vibration", true),
            sound = prefs.getBoolean("gs_sound", true),
            flash = prefs.getBoolean("gs_flash", true),
            nightMode = prefs.getBoolean("gs_night", false),
            decrementPattern = prefs.getString("gs_decrement_pattern", "b.b") ?: "b.b"
        )
    }

    fun saveGlobalSettings(gs: GlobalSettings) {
        prefs.edit()
            .putBoolean("gs_vibration", gs.vibration)
            .putBoolean("gs_sound", gs.sound)
            .putBoolean("gs_flash", gs.flash)
            .putBoolean("gs_night", gs.nightMode)
            .putString("gs_decrement_pattern", gs.decrementPattern)
            .commit()
    }
}

// ============================================================
//  ЗВУКОВАЯ ПОДСИСТЕМА
// ============================================================

class SoundEngine(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val toneGen: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 80)
    } catch (e: Exception) {
        null
    }
    private var mediaPlayer: MediaPlayer? = null

    fun playSystemClick(pattern: String) {
        val phases = BeadPatternCompiler.compile(pattern)
        if (phases.none { it.isPulse }) return
        scope.launch(Dispatchers.Main) {
            for (phase in phases) {
                if (phase.isPulse) {
                    val toneType = when {
                        phase.durationMs >= 300L -> ToneGenerator.TONE_PROP_BEEP2
                        phase.durationMs >= 150L -> ToneGenerator.TONE_PROP_BEEP
                        else -> ToneGenerator.TONE_PROP_ACK
                    }
                    try {
                        toneGen?.startTone(toneType, phase.durationMs.toInt())
                    } catch (_: Exception) {}
                }
                delay(phase.durationMs)
            }
        }
    }

    fun playCustomSound(uri: Uri, pattern: String) {
        stopCurrent()
        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .build()
                )
                setDataSource(context, uri)
                prepare()
                start()
            }
        } catch (e: Exception) {
            playSystemClick(pattern)
        }
    }

    fun stopCurrent() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    fun release() {
        stopCurrent()
        try {
            toneGen?.release()
        } catch (_: Exception) {}
    }
}

// ============================================================
//  ОСНОВНОЙ ЭКРАН
// ============================================================

@Composable
fun BeadCounterApp(registerVolumeListener: ((Boolean) -> Unit) -> Unit) {
    val context = LocalContext.current
    val storage = remember { StorageManager(context) }
    val scope = rememberCoroutineScope()
    var presets by remember { mutableStateOf(storage.loadPresets()) }
    var activePresetId by remember { mutableStateOf(storage.loadActivePresetId()) }
    var count by remember { mutableLongStateOf(storage.loadCount()) }
    var beadSettings by remember { mutableStateOf(storage.loadBeadSettings()) }
    var globalSettings by remember { mutableStateOf(storage.loadGlobalSettings()) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var flashVisible by remember { mutableStateOf(false) }

    val activePreset = remember(presets, activePresetId) {
        presets.find { it.id == activePresetId } ?: presets.first()
    }
    val engine = remember(activePreset) {
        try {
            NotationEngine(activePreset.formula)
        } catch (e: Exception) {
            NotationEngine("circle : 9b + B")
        }
    }
    val evalResult = remember(engine, count) { engine.evaluate(count) }
    val soundEngine = remember { SoundEngine(context.applicationContext, scope) }
    val vibrator = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager =
                context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    // --- Кэш разобранных бусин: presetId → (сохранённая формула, набор бусин) ---
    // Парсим только пресеты с новой или изменённой формулой,
    // не при каждом открытии вкладки «Бусины».
    val presetBeadCache = remember {
        mutableStateMapOf<String, Pair<String, Set<String>>>()
    }

    LaunchedEffect(presets) {
        val currentIds = presets.map { it.id }.toSet()
        // Убираем записи удалённых пресетов
        presetBeadCache.keys.filter { it !in currentIds }
            .forEach { presetBeadCache.remove(it) }
        // Парсим только новые или с изменившейся формулой
        for (preset in presets) {
            val cached = presetBeadCache[preset.id]
            if (cached == null || cached.first != preset.formula) {
                val beads = try {
                    NotationEngine(preset.formula).getAllBeadNames()
                } catch (_: Exception) {
                    emptySet()
                }
                presetBeadCache[preset.id] = preset.formula to beads
            }
        }
    }

    // --- Авторегистрация бусин из активной нотации ---
    LaunchedEffect(activePreset) {
        val names = try {
            engine.getAllBeadNames()
        } catch (e: Exception) {
            emptySet()
        }
        val missing = names.filter { !beadSettings.containsKey(it) }
        if (missing.isNotEmpty()) {
            val updated = beadSettings.toMutableMap()
            missing.forEach { sym ->
                updated[sym] = BeadSettings(symbol = sym)
            }
            beadSettings = updated
            storage.saveBeadSettings(updated)
        }
    }

    // --- Ночной режим: яркость окна ---
    LaunchedEffect(globalSettings.nightMode) {
        try {
            val activity = context as? ComponentActivity
            if (activity != null) {
                val attrs = activity.window.attributes
                attrs.screenBrightness =
                    if (globalSettings.nightMode) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                activity.window.attributes = attrs
            }
        } catch (_: Exception) {}
    }

    // --- Планировщик отклика по паттерну ---
    suspend fun playPatternResponse(pattern: String, customUri: String?) {
        val phases = BeadPatternCompiler.compile(pattern)
        if (phases.isEmpty()) return
        if (globalSettings.sound) {
            if (customUri != null) {
                soundEngine.playCustomSound(Uri.parse(customUri), pattern)
            } else {
                soundEngine.playSystemClick(pattern)
            }
        }
        for (phase in phases) {
            if (phase.isPulse) {
                if (globalSettings.vibration) {
                    vibrateSingle(phase.durationMs, vibrator)
                }
                if (globalSettings.flash) {
                    flashVisible = true
                }
            } else {
                if (globalSettings.flash) {
                    flashVisible = false
                }
            }
            delay(phase.durationMs)
        }
        if (globalSettings.flash) {
            flashVisible = false
        }
    }

    fun stopCustomSound() {
        soundEngine.stopCurrent()
    }

    fun updateCount(newCount: Long) {
        val safeCount = newCount.coerceAtLeast(0L)
        count = safeCount
        storage.saveCount(safeCount)
    }

    fun increment(withResponse: Boolean = true) {
        val nextCount = count + 1
        updateCount(nextCount)
        if (withResponse) {
            val landed = engine.evaluate(nextCount).primaryBead
            val pattern = landed?.let { beadSettings[it]?.pattern }
                ?: landed?.let { defaultPatternForSymbol(it) }
                ?: "b"
            val customUri = landed?.let { beadSettings[it]?.customSoundUri }
            scope.launch { playPatternResponse(pattern, customUri) }
        }
    }

    fun decrement(withSignal: Boolean = true) {
        val basePattern = globalSettings.decrementPattern.ifBlank { "b.b" }
        if (count > 0) {
            stopCustomSound()
            updateCount(count - 1)
            if (withSignal) {
                scope.launch { playPatternResponse(basePattern, null) }
            }
        } else {
            stopCustomSound()
            val doubleReversePattern = "$basePattern..$basePattern"
            scope.launch { playPatternResponse(doubleReversePattern, null) }
        }
    }

    // --- Кнопка громкости ---
    LaunchedEffect(engine, globalSettings) {
        registerVolumeListener { isPlus ->
            if (isPlus) increment() else decrement()
        }
    }

    // --- Освобождение ресурсов ---
    DisposableEffect(Unit) {
        onDispose {
            soundEngine.release()
        }
    }

    val bgMinus = if (globalSettings.nightMode) Color(0xFF1A0A0C) else Color(0xFFFFEBEE)
    val bgPlus = if (globalSettings.nightMode) Color(0xFF0A1A0E) else Color(0xFFE8F5E9)
    val textMain = if (globalSettings.nightMode) Color(0xFFBBBBBB) else Color.Black

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(engine, globalSettings) {
                var netDragY = 0f
                var detectedVerticalDirection = 0
                val earlyThreshold = 25f
                val commitThreshold = 130f
                var horizPhase = 0
                var firstHorizDir = 0
                var legDist = 0f
                val horizLegThreshold = 75f
                detectDragGestures(
                    onDragStart = {
                        netDragY = 0f
                        detectedVerticalDirection = 0
                        horizPhase = 0
                        firstHorizDir = 0
                        legDist = 0f
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        if (abs(dragAmount.x) > abs(dragAmount.y) && detectedVerticalDirection == 0) {
                            val dir = if (dragAmount.x > 0) 1 else -1
                            when (horizPhase) {
                                0 -> {
                                    firstHorizDir = dir
                                    legDist = abs(dragAmount.x)
                                    horizPhase = 1
                                }
                                1 -> {
                                    if (dir == firstHorizDir) {
                                        legDist += abs(dragAmount.x)
                                    } else if (legDist >= horizLegThreshold) {
                                        horizPhase = 2
                                        legDist = abs(dragAmount.x)
                                    } else {
                                        firstHorizDir = dir
                                        legDist = abs(dragAmount.x)
                                    }
                                }
                                2 -> {
                                    if (dir != firstHorizDir) {
                                        legDist += abs(dragAmount.x)
                                    }
                                }
                            }
                        }
                        if (horizPhase == 0 || legDist < horizLegThreshold) {
                            netDragY += dragAmount.y
                            if (detectedVerticalDirection == 0 && abs(netDragY) > earlyThreshold) {
                                if (netDragY > 0) {
                                    detectedVerticalDirection = 1
                                    if (globalSettings.vibration) startSwipeVibro(vibrator, forward = true)
                                } else {
                                    detectedVerticalDirection = -1
                                    if (globalSettings.vibration) startSwipeVibro(vibrator, forward = false)
                                }
                            }
                        }
                    },
                    onDragEnd = {
                        vibrator.cancel()
                        if (horizPhase == 2 && legDist >= horizLegThreshold) {
                            showSettingsDialog = true
                        } else if (detectedVerticalDirection != 0) {
                            if (netDragY > commitThreshold) {
                                increment(withResponse = false)
                                scope.launch {
                                    delay(180L)
                                    val landed = engine.evaluate(count).primaryBead
                                    val pattern = landed?.let { beadSettings[it]?.pattern }
                                        ?: landed?.let { defaultPatternForSymbol(it) }
                                        ?: "b"
                                    val customUri = landed?.let { beadSettings[it]?.customSoundUri }
                                    playPatternResponse(pattern, customUri)
                                }
                            } else if (netDragY < -commitThreshold) {
                                decrement(withSignal = count == 0L)
                            }
                        }
                    },
                    onDragCancel = {
                        vibrator.cancel()
                    }
                )
            }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ВЕРХНЯЯ ТРЕТЬ — МИНУС
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(bgMinus)
                    .pointerInput(engine, globalSettings) {
                        detectTapGestures(onTap = { decrement() })
                    }
            )
            HorizontalDivider(thickness = 2.dp, color = Color.Gray.copy(alpha = 0.4f))
            // НИЖНИЕ ДВЕ ТРЕТИ — ПЛЮС
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(2f)
                    .background(bgPlus)
                    .pointerInput(engine, globalSettings) {
                        detectTapGestures(onTap = { increment() })
                    }
            )
        }

        // Верхняя плашка с заголовком и счётчиками
        // До активной бусины — обычный цвет, она сама — жирная, после — бледный.
        val fullColor = if (globalSettings.nightMode) Color(0xFFCCCCCC) else Color.Black
        val dimColor = if (globalSettings.nightMode) Color(0xFF666666) else Color(0xFF999999)

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .pointerInput(engine, globalSettings) {
                    detectTapGestures(onTap = { decrement() })
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = activePreset.title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (globalSettings.nightMode) Color(0xFF888888) else Color.DarkGray
            )
            Spacer(modifier = Modifier.height(6.dp))
            evalResult.tracks.forEach { trackEval ->
                val spans = formatCounterSpans(trackEval.state)
                val firstHighlight = spans.indexOfFirst { it.highlight }
                val lastHighlight = spans.indexOfLast { it.highlight }

                val annotated = buildAnnotatedString {
                    spans.forEachIndexed { idx, span ->
                        val style = when {
                            firstHighlight == -1 -> SpanStyle(
                                fontWeight = FontWeight.Normal,
                                color = fullColor
                            )
                            idx < firstHighlight -> SpanStyle(
                                fontWeight = FontWeight.Normal,
                                color = fullColor
                            )
                            span.highlight -> SpanStyle(
                                fontWeight = FontWeight.Bold,
                                color = fullColor
                            )
                            idx > lastHighlight -> SpanStyle(
                                fontWeight = FontWeight.Normal,
                                color = dimColor
                            )
                            else -> SpanStyle(
                                fontWeight = FontWeight.Normal,
                                color = dimColor
                            )
                        }
                        withStyle(style) { append(span.text) }
                    }
                }
                Text(
                    text = annotated,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
        }

        // Центральный блок
        Row(
            modifier = Modifier
                .align(BiasAlignment(0f, -0.33f))
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                color = Color.White.copy(alpha = if (globalSettings.nightMode) 0.2f else 0.8f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = evalResult.primaryBead ?: "-",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = when (evalResult.primaryBead) {
                            "GG" -> Color(0xFF880E4F)
                            "G" -> Color(0xFFD32F2F)
                            "B" -> Color(0xFF1976D2)
                            else -> if (globalSettings.nightMode) Color(0xFFAAAAAA) else Color.DarkGray
                        }
                    )
                }
            }
            Text(
                text = count.toString(),
                fontSize = 72.sp,
                fontWeight = FontWeight.Bold,
                color = textMain
            )
            Text(
                text = "Свайп ←→\nнастройки",
                fontSize = 11.sp,
                lineHeight = 13.sp,
                textAlign = TextAlign.Center,
                color = if (globalSettings.nightMode) Color(0xFF777777) else Color.DarkGray,
                modifier = Modifier.width(68.dp)
            )
        }

        // Световая вспышка поверх всего
        if (globalSettings.flash && flashVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White.copy(alpha = if (globalSettings.nightMode) 0.35f else 0.55f))
            )
        }
    }

    if (showSettingsDialog) {
        SettingsDialog(
            presets = presets,
            activePresetId = activePreset.id,
            beadSettings = beadSettings,
            globalSettings = globalSettings,
            engine = engine,
            presetBeadCache = presetBeadCache,
            onSelectPreset = { selected ->
                activePresetId = selected.id
                storage.saveActivePresetId(selected.id)
                updateCount(0L)
                showSettingsDialog = false
            },
            onAddPreset = { title, formula ->
                val newPreset = NotationPreset(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    formula = formula
                )
                val updated = presets + newPreset
                presets = updated
                storage.savePresets(updated)
                activePresetId = newPreset.id
                storage.saveActivePresetId(newPreset.id)
                updateCount(0L)
                showSettingsDialog = false
            },
            onUpdatePreset = { updatedPreset ->
                val updated = presets.map { if (it.id == updatedPreset.id) updatedPreset else it }
                presets = updated
                storage.savePresets(updated)
                if (activePresetId == updatedPreset.id) updateCount(0L)
                showSettingsDialog = false
            },
            onDeletePreset = { toDelete ->
                if (presets.size > 1) {
                    val updated = presets.filter { it.id != toDelete.id }
                    presets = updated
                    storage.savePresets(updated)
                    if (activePresetId == toDelete.id) {
                        activePresetId = updated.first().id
                        storage.saveActivePresetId(activePresetId)
                        updateCount(0L)
                    }
                }
            },
            onResetCounter = {
                updateCount(0L)
                showSettingsDialog = false
            },
            onUpdateBeadSetting = { setting ->
                val updated = beadSettings.toMutableMap()
                updated[setting.symbol] = setting
                beadSettings = updated
                storage.saveBeadSettings(updated)
            },
            onDeleteBeadSetting = { symbol ->
                val updated = beadSettings.toMutableMap()
                updated.remove(symbol)
                beadSettings = updated
                storage.saveBeadSettings(updated)
            },
            onUpdateGlobalSettings = { gs ->
                globalSettings = gs
                storage.saveGlobalSettings(gs)
            },
            onTestBead = { setting ->
                val uri = setting.customSoundUri
                scope.launch {
                    playPatternResponse(setting.pattern, uri)
                }
            },
            onTestPattern = { pattern ->
                scope.launch {
                    playPatternResponse(pattern, null)
                }
            },
            onDismiss = { showSettingsDialog = false }
        )
    }
}

// ============================================================
//  ВСПОМОГАТЕЛЬНЫЕ ФУНКЦИИ ВИБРАЦИИ
// ============================================================

fun vibrateSingle(durationMs: Long, vibrator: Vibrator) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(
                VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    } catch (_: Exception) {}
}

fun startSwipeVibro(vibrator: Vibrator, forward: Boolean) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (forward) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(60_000L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                val reverseWave = longArrayOf(0, 90, 60)
                vibrator.vibrate(VibrationEffect.createWaveform(reverseWave, 0))
            }
        } else {
            @Suppress("DEPRECATION")
            if (forward) {
                vibrator.vibrate(60_000L)
            } else {
                vibrator.vibrate(longArrayOf(0, 90, 60), 0)
            }
        }
    } catch (_: Exception) {}
}

// ============================================================
//  ДИАЛОГ НАСТРОЕК С ДВУМЯ ВКЛАДКАМИ
// ============================================================

@Composable
fun SettingsDialog(
    presets: List<NotationPreset>,
    activePresetId: String,
    beadSettings: Map<String, BeadSettings>,
    globalSettings: GlobalSettings,
    engine: NotationEngine,
    presetBeadCache: Map<String, Pair<String, Set<String>>>,
    onSelectPreset: (NotationPreset) -> Unit,
    onAddPreset: (String, String) -> Unit,
    onUpdatePreset: (NotationPreset) -> Unit,
    onDeletePreset: (NotationPreset) -> Unit,
    onResetCounter: () -> Unit,
    onUpdateBeadSetting: (BeadSettings) -> Unit,
    onDeleteBeadSetting: (String) -> Unit,
    onUpdateGlobalSettings: (GlobalSettings) -> Unit,
    onTestBead: (BeadSettings) -> Unit,
    onTestPattern: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableStateOf(0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Настройки", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = onResetCounter) {
                    Text("↺ Сброс на 0", fontSize = 13.sp)
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                PrimaryTabRow(selectedTabIndex = activeTab) {
                    Tab(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        text = { Text("Нотации", fontSize = 13.sp) }
                    )
                    Tab(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        text = { Text("Бусины", fontSize = 13.sp) }
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (activeTab == 0) {
                    NotationsTab(
                        presets = presets,
                        activePresetId = activePresetId,
                        onSelectPreset = onSelectPreset,
                        onAddPreset = onAddPreset,
                        onUpdatePreset = onUpdatePreset,
                        onDeletePreset = onDeletePreset
                    )
                } else {
                    BeadsTab(
                        presetBeadCache = presetBeadCache,
                        beadSettings = beadSettings,
                        globalSettings = globalSettings,
                        engine = engine,
                        onUpdateBeadSetting = onUpdateBeadSetting,
                        onDeleteBeadSetting = onDeleteBeadSetting,
                        onUpdateGlobalSettings = onUpdateGlobalSettings,
                        onTestBead = onTestBead,
                        onTestPattern = onTestPattern
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

@Composable
fun NotationsTab(
    presets: List<NotationPreset>,
    activePresetId: String,
    onSelectPreset: (NotationPreset) -> Unit,
    onAddPreset: (String, String) -> Unit,
    onUpdatePreset: (NotationPreset) -> Unit,
    onDeletePreset: (NotationPreset) -> Unit
) {
    var editingPresetId by remember { mutableStateOf<String?>(null) }
    var newTitle by remember { mutableStateOf("") }
    var newFormula by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text("Выберите схему:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 160.dp)
        ) {
            items(presets) { preset ->
                val isSelected = preset.id == activePresetId
                val isEditing = preset.id == editingPresetId
                Surface(
                    color = when {
                        isEditing -> Color(0xFFFFF9C4)
                        isSelected -> Color(0xFFE3F2FD)
                        else -> Color(0xFFF5F5F5)
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clickable { onSelectPreset(preset) }
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = preset.title,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = Color.Black
                            )
                            Text(
                                text = preset.formula,
                                fontSize = 11.sp,
                                color = Color.DarkGray,
                                maxLines = 2
                            )
                        }
                        Row {
                            IconButton(
                                onClick = {
                                    editingPresetId = preset.id
                                    newTitle = preset.title
                                    newFormula = preset.formula
                                    errorMessage = null
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Text("✎", color = Color.DarkGray, fontSize = 16.sp)
                            }
                            if (presets.size > 1) {
                                IconButton(
                                    onClick = {
                                        if (editingPresetId == preset.id) {
                                            editingPresetId = null
                                            newTitle = ""
                                            newFormula = ""
                                        }
                                        onDeletePreset(preset)
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Text("✕", color = Color.Gray, fontSize = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (editingPresetId == null) "Добавить новую:" else "Редактирование:",
                fontSize = 13.sp,
                color = if (editingPresetId == null) Color.Gray else Color(0xFF1976D2),
                fontWeight = if (editingPresetId == null) FontWeight.Normal else FontWeight.SemiBold
            )
            if (editingPresetId != null) {
                Text(
                    text = "Отмена",
                    fontSize = 12.sp,
                    color = Color.Red,
                    modifier = Modifier.clickable {
                        editingPresetId = null
                        newTitle = ""
                        newFormula = ""
                        errorMessage = null
                    }
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        OutlinedTextField(
            value = newTitle,
            onValueChange = { newTitle = it },
            label = { Text("Название", fontSize = 12.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(4.dp))
        OutlinedTextField(
            value = newFormula,
            onValueChange = {
                newFormula = it
                errorMessage = null
            },
            label = { Text("Формула", fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth()
        )
        if (errorMessage != null) {
            Text(
                text = errorMessage!!,
                color = Color.Red,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Button(
            onClick = {
                val title = newTitle.trim().ifEmpty { "Новая схема" }
                val formula = newFormula.trim()
                try {
                    val testEngine = NotationEngine(formula)
                    testEngine.evaluate(0L)
                    testEngine.evaluate(1L)
                    testEngine.evaluate(99L)
                    if (editingPresetId != null) {
                        onUpdatePreset(NotationPreset(editingPresetId!!, title, formula))
                    } else {
                        onAddPreset(title, formula)
                    }
                    editingPresetId = null
                    newTitle = ""
                    newFormula = ""
                    errorMessage = null
                } catch (e: Exception) {
                    errorMessage = "Ошибка в формуле: ${e.message}"
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (editingPresetId == null) "+ Сохранить и выбрать" else "✓ Сохранить изменения",
                fontSize = 13.sp
            )
        }
    }
}

@Composable
fun BeadsTab(
    presetBeadCache: Map<String, Pair<String, Set<String>>>,
    beadSettings: Map<String, BeadSettings>,
    globalSettings: GlobalSettings,
    engine: NotationEngine,
    onUpdateBeadSetting: (BeadSettings) -> Unit,
    onDeleteBeadSetting: (String) -> Unit,
    onUpdateGlobalSettings: (GlobalSettings) -> Unit,
    onTestBead: (BeadSettings) -> Unit,
    onTestPattern: (String) -> Unit
) {
    // Все бусины, на которые есть ссылки в любой нотации.
    // Берём из кэша (парсинг уже выполнен при add/update пресета) + страховка на
    // случай, если активный движок работает на fallback-формуле (битый пресет).
    val allReferencedSymbols: Set<String> = presetBeadCache.values
        .flatMap { it.second }
        .toSet()
        .let { cached ->
            try { cached + engine.getAllBeadNames() }
            catch (_: Exception) { cached }
        }

    val allSymbols = remember(beadSettings, allReferencedSymbols) {
        (beadSettings.keys + allReferencedSymbols).toSortedSet()
    }

    var decPatternText by remember { mutableStateOf(globalSettings.decrementPattern) }
    var pendingDeleteSymbol by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 400.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("Глобальные отклики:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        ToggleRow("Вибрация", globalSettings.vibration) {
            onUpdateGlobalSettings(globalSettings.copy(vibration = it))
        }
        ToggleRow("Звук", globalSettings.sound) {
            onUpdateGlobalSettings(globalSettings.copy(sound = it))
        }
        ToggleRow("Свет (вспышка)", globalSettings.flash) {
            onUpdateGlobalSettings(globalSettings.copy(flash = it))
        }
        ToggleRow("Ночной режим", globalSettings.nightMode) {
            onUpdateGlobalSettings(globalSettings.copy(nightMode = it))
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        Text("Сигнал уменьшения счётчика:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        Surface(
            color = Color(0xFFF5F5F5),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Шаг назад (при 0 — удвоенный)",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = Color.Black
                    )
                    TextButton(
                        onClick = { onTestPattern(decPatternText) },
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("▶ Тест", fontSize = 12.sp)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = decPatternText,
                        onValueChange = {
                            decPatternText = it
                            onUpdateGlobalSettings(globalSettings.copy(decrementPattern = it))
                        },
                        label = { Text("Паттерн (b/B/.)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${BeadPatternCompiler.totalDurationMs(decPatternText)}мс",
                        fontSize = 11.sp,
                        color = Color.Gray
                    )
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        Text("Бусины и паттерны:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))

        allSymbols.forEach { symbol ->
            val setting = beadSettings[symbol] ?: BeadSettings(symbol = symbol)
            val isReferenced = symbol in allReferencedSymbols

            if (pendingDeleteSymbol == symbol) {
                // Инлайн-подтверждение удаления
                Surface(
                    color = Color(0xFFFFEBEE),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = "Удалить «$symbol»?",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = Color(0xFFB71C1C)
                        )
                        Text(
                            text = "Бусина не используется ни в одной нотации. " +
                                    "Её паттерн и звук будут удалены.",
                            fontSize = 11.sp,
                            color = Color(0xFF7F0000)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { pendingDeleteSymbol = null }) {
                                Text("Отмена", fontSize = 12.sp)
                            }
                            TextButton(onClick = {
                                onDeleteBeadSetting(symbol)
                                pendingDeleteSymbol = null
                            }) {
                                Text(
                                    "Удалить",
                                    fontSize = 12.sp,
                                    color = Color(0xFFB71C1C),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            } else {
                BeadSettingRow(
                    setting = setting,
                    isReferenced = isReferenced,
                    onUpdate = { onUpdateBeadSetting(it) },
                    onTest = { onTestBead(it) },
                    onResetToAuto = {
                        onUpdateBeadSetting(
                            setting.copy(pattern = defaultPatternForSymbol(symbol))
                        )
                    },
                    onRequestDelete = { pendingDeleteSymbol = symbol }
                )
            }
        }
    }
}

@Composable
fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun BeadSettingRow(
    setting: BeadSettings,
    isReferenced: Boolean,
    onUpdate: (BeadSettings) -> Unit,
    onTest: (BeadSettings) -> Unit,
    onResetToAuto: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val context = LocalContext.current
    var patternText by remember(setting.symbol) { mutableStateOf(setting.pattern) }
    val autoPattern = remember(setting.symbol) { defaultPatternForSymbol(setting.symbol) }
    val isCustomized = patternText.trim() != autoPattern.trim()

    Surface(
        color = when {
            isCustomized -> Color(0xFFFFF3E0)   // тёплый — паттерн изменён вручную
            !isReferenced -> Color(0xFFFAFAFA)  // чуть светлее — «не используется»
            else -> Color(0xFFF5F5F5)
        },
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Column(modifier = Modifier.padding(8.dp)) {

            // Заголовок: имя + бейдж "не используется" + кнопки
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = setting.symbol,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = Color.Black
                    )
                    if (!isReferenced) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            color = Color(0xFFB71C1C).copy(alpha = 0.12f),
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                text = "не используется",
                                fontSize = 10.sp,
                                color = Color(0xFFB71C1C),
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!isReferenced) {
                        TextButton(
                            onClick = onRequestDelete,
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text("🗑 Удалить", fontSize = 11.sp, color = Color(0xFFB71C1C))
                        }
                    }
                    TextButton(
                        onClick = { onTest(setting.copy(pattern = patternText)) },
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("▶ Тест", fontSize = 12.sp)
                    }
                }
            }

            // Паттерн
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = patternText,
                    onValueChange = {
                        patternText = it
                        onUpdate(setting.copy(pattern = it))
                    },
                    label = { Text("Паттерн (b/B/.)", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "${BeadPatternCompiler.totalDurationMs(patternText)}мс",
                    fontSize = 11.sp,
                    color = Color.Gray
                )
            }

            // Пометка кастома + кнопка отката
            if (isCustomized) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "≠ авто: $autoPattern",
                        fontSize = 11.sp,
                        color = Color(0xFFE65100),
                        fontWeight = FontWeight.Medium
                    )
                    TextButton(
                        onClick = {
                            patternText = autoPattern
                            onResetToAuto()
                        },
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text(
                            "↺ Сброс на авто",
                            fontSize = 11.sp,
                            color = Color(0xFF1976D2)
                        )
                    }
                }
            }

            // Звук
            Spacer(modifier = Modifier.height(4.dp))
            val launcher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    try {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Exception) {}
                    val name = resolveFileName(context, uri)
                    onUpdate(
                        setting.copy(
                            pattern = patternText,
                            customSoundUri = uri.toString(),
                            customSoundName = name
                        )
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = setting.customSoundName ?: "Системный клик",
                    fontSize = 12.sp,
                    color = if (setting.customSoundUri != null) Color(0xFF1976D2) else Color.Gray,
                    modifier = Modifier.weight(1f),
                    maxLines = 1
                )
                TextButton(
                    onClick = {
                        launcher.launch(arrayOf("audio/*"))
                    },
                    modifier = Modifier.height(28.dp)
                ) {
                    Text("Файл", fontSize = 11.sp)
                }
                if (setting.customSoundUri != null) {
                    TextButton(
                        onClick = {
                            onUpdate(
                                setting.copy(
                                    pattern = patternText,
                                    customSoundUri = null,
                                    customSoundName = null
                                )
                            )
                        },
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Сброс", fontSize = 11.sp, color = Color.Red)
                    }
                }
            }
        }
    }
}

fun resolveFileName(context: Context, uri: Uri): String {
    return try {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = it.getString(idx)
                    if (!name.isNullOrEmpty()) return name
                }
            }
        }
        uri.lastPathSegment ?: "аудио"
    } catch (e: Exception) {
        "аудио"
    }
}
