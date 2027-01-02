package org.publicdomain.countorchant // ОСТАВЬТЕ ВАШУ СТРОЧКУ PACKAGE

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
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
    private var onVolumeKeyPressed: ((isVolumeDown: Boolean) -> Unit)? = null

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
        val listener = onVolumeKeyPressed ?: return super.onKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                listener.invoke(true)
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                listener.invoke(false)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }
}


// ============================================================
//  МОДЕЛИ ДАННЫХ И РОУТИНГ ТРЕКОВ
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

data class TrackChannelRouting(
    val vibration: Boolean = true,
    val sound: Boolean = true,
    val flash: Boolean = true
)

data class GlobalSettings(
    val vibration: Boolean = true,
    val sound: Boolean = true,
    val flash: Boolean = true,
    val nightMode: Boolean = false,
    val decrementPattern: String = "b.b",
    val invertControls: Boolean = false,
    val minusZoneRatio: Float = 0.33f,
    val minusColorHex: Long = 0xFFF5D6D6,
    val plusColorHex: Long = 0xFFD6F5DB,
    val smoothGradient: Boolean = true,
    val autoWeightRouting: Boolean = false,
    val trackRouting: List<TrackChannelRouting> = listOf(
        TrackChannelRouting(vibration = true, sound = true, flash = true),
        TrackChannelRouting(vibration = false, sound = true, flash = false),
        TrackChannelRouting(vibration = false, sound = false, flash = true)
    )
)
fun normalizeFormula(raw: String): String {
    return raw
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()
}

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
                ' ', '\t', '\n' -> { }
                else -> { }
            }
        }
        flushPulse()
        return phases
    }

    fun totalDurationMs(pattern: String): Long = compile(pattern).sumOf { it.durationMs }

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

fun beadWeight(symbol: String, beadSettings: Map<String, BeadSettings>): Long {
    val pattern = beadSettings[symbol]?.pattern ?: defaultPatternForSymbol(symbol)
    return BeadPatternCompiler.totalDurationMs(pattern)
}

fun beadColorForSymbol(symbol: String?, nightMode: Boolean): Color {
    if (symbol.isNullOrBlank()) {
        return if (nightMode) Color(0xFF888888) else Color.DarkGray
    }
    val letters = symbol.filter { it.isLetter() }.take(2)
    if (letters.isEmpty()) {
        return if (nightMode) Color(0xFFAAAAAA) else Color(0xFF455A64)
    }

    val upperCount = letters.count { it.isUpperCase() }
    val isTwoLetters = letters.length == 2
    val sameLetter = isTwoLetters && letters[0].equals(letters[1], ignoreCase = true)

    return when {
        upperCount == 2 && sameLetter ->
            if (nightMode) Color(0xFFF48FB1) else Color(0xFF880E4F)
        upperCount == 2 ->
            if (nightMode) Color(0xFFEF9A9A) else Color(0xFFC62828)
        upperCount == 1 && !isTwoLetters ->
            if (nightMode) Color(0xFF90CAF9) else Color(0xFF1565C0)
        upperCount == 1 && isTwoLetters ->
            if (nightMode) Color(0xFFCE93D8) else Color(0xFF6A1B9A)
        else ->
            if (nightMode) Color(0xFFB0BEC5) else Color(0xFF37474F)
    }
}

data class TrackDisplayItem(
    val symbol: String?,
    val isTriggered: Boolean
)

data class RoutedTickOutput(
    val vibroBeads: List<String>,
    val soundBeads: List<String>,
    val flashBeads: List<String>,
    val displayTracks: List<TrackDisplayItem>
)

fun resolveMultiTrackOutput(
    activeBeads: List<String?>,
    globalSettings: GlobalSettings,
    beadSettings: Map<String, BeadSettings>
): RoutedTickOutput {
    data class TrackCandidate(val trackIndex: Int, val symbol: String)

    fun pickHeaviest(candidates: List<TrackCandidate>): List<TrackCandidate> =
        listOfNotNull(candidates.maxByOrNull { beadWeight(it.symbol, beadSettings) })

    val vibroCandidates = mutableListOf<TrackCandidate>()
    val soundCandidates = mutableListOf<TrackCandidate>()
    val flashCandidates = mutableListOf<TrackCandidate>()

    activeBeads.take(3).forEachIndexed { idx, sym ->
        if (!sym.isNullOrBlank()) {
            val route = globalSettings.trackRouting.getOrElse(idx) {
                TrackChannelRouting(vibration = false, sound = false, flash = false)
            }
            if (globalSettings.vibration && route.vibration) {
                vibroCandidates.add(TrackCandidate(idx, sym))
            }
            if (globalSettings.sound && route.sound) {
                soundCandidates.add(TrackCandidate(idx, sym))
            }
            if (globalSettings.flash && route.flash) {
                flashCandidates.add(TrackCandidate(idx, sym))
            }
        }
    }

    val finalVibro = if (globalSettings.autoWeightRouting) pickHeaviest(vibroCandidates) else vibroCandidates
    val finalSound = if (globalSettings.autoWeightRouting) pickHeaviest(soundCandidates) else soundCandidates
    val finalFlash = if (globalSettings.autoWeightRouting) pickHeaviest(flashCandidates) else flashCandidates

    val triggeredIndices = (finalVibro + finalSound + finalFlash)
        .map { it.trackIndex }
        .toSet()

    val displayTracks = activeBeads.mapIndexed { idx, sym ->
        val clean = sym?.takeIf { it.isNotBlank() }
        TrackDisplayItem(
            symbol = clean,
            isTriggered = clean != null && idx in triggeredIndices
        )
    }

    return RoutedTickOutput(
        vibroBeads = finalVibro.map { it.symbol },
        soundBeads = finalSound.map { it.symbol },
        flashBeads = finalFlash.map { it.symbol },
        displayTracks = displayTracks
    )
}

// ============================================================
//  ХРАНИЛИЩЕ
// ============================================================

class StorageManager(context: Context) {
    private val prefs = context.getSharedPreferences("bead_counter_prefs", Context.MODE_PRIVATE)

    private val defaultPresets: List<NotationPreset> = listOf(
        NotationPreset(
            "1",
            "Тасбих",
            listOf(
                "\"аль-Курси\":AK >",
                "Тасбихат:(",
                "  (",
                "    \"Тасбих\":3*(11s/G)/Gg +",
                "    \"Тахмид\":3(11s/G)/Gg +",
                "    \"Такбир\":3(11s/G)/Gg",
                "  )/GG +",
                "  \"Тахлиль\":TH",
                ")"
            ).joinToString("\n")
        ),
        NotationPreset(
            "2",
            "Розарий",
            listOf(
                "вступление:(",
                "  \"Крест\":K +",
                "  \"Отче наш\":O +",
                "  3\"Богородице\":m +",
                "  \"Слава\":Sl",
                ") >",
                "круги:(",
                "  5декада:(",
                "    \"Отче наш\":O +",
                "    10\"Богородице\":m/M +",
                "    \"Слава\":Sl +",
                "    \"Фатимская\":FF",
                "  )",
                ")"
            ).joinToString("\n")
        ),
        NotationPreset(
            "3",
            "Богородичное правило",
            listOf(
                "15десяток:(",
                "  \"Отче наш\":O +",
                "  10\"Богородице Дево, радуйся\":m/M +",
                "  \"Милосердия двери\":MM",
                ")"
            ).joinToString("\n")
        ),
        NotationPreset(
            "4",
            "Лестовка (молитвы и поклоны)",
            listOf(
                "молитвы:(",
                "  \"Аллилуия нач.\":3a +",
                "  \"Апостолы\":(12i + \"Помяни Господи\":P) +",
                "  \"Пост Христов\":(38i + \"Помяни Владыко\":P) +",
                "  \"Лет земных\":(33i + \"Помяни Святыи\":P) +",
                "  \"Пророчества\":17i +",
                "  \"Аллилуия кон.\":3a",
                ") ;",
                "поклоны:(",
                "  \"Начало (земн.)\":3Z +",
                "  \"Апостолы (земн.)\":13Z +",
                "  \"38 ступ. (поясн.)\":38p +",
                "  \"2-я великая (земн.)\":Z +",
                "  \"33 ступ. (поясн.)\":33p +",
                "  \"Конец (земн.)\":21Z",
                ")"
            ).joinToString("\n")
        )
    )

    fun loadPresets(): List<NotationPreset> {
        if (!prefs.getBoolean("presets_schema_v2", false)) {
            prefs.edit().remove("presets").putBoolean("presets_schema_v2", true).commit()
            return defaultPresets
        }
        val jsonStr = prefs.getString("presets", null) ?: return defaultPresets
        val deletedDefaults = prefs.getStringSet("deleted_default_ids", emptySet()) ?: emptySet()

        return try {
            val arr = JSONArray(jsonStr)
            val savedMap = mutableMapOf<String, NotationPreset>()
            val customList = mutableListOf<NotationPreset>()
            val defaultIds = defaultPresets.map { it.id }.toSet()

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val item = NotationPreset(
                    id = obj.getString("id"),
                    title = obj.getString("title"),
                    formula = obj.getString("formula")
                )
                if (item.id in defaultIds) {
                    savedMap[item.id] = item
                } else {
                    customList.add(item)
                }
            }

            val mergedDefaults = defaultPresets
                .filter { it.id !in deletedDefaults }
                .map { def -> savedMap[def.id] ?: def }

            (mergedDefaults + customList).ifEmpty { defaultPresets }
        } catch (e: Exception) {
            defaultPresets
        }
    }

    fun savePresets(presets: List<NotationPreset>) {
        val defaultMap = defaultPresets.associateBy { it.id }
        val currentIds = presets.map { it.id }.toSet()
        val deletedDefaults = defaultMap.keys.filter { it !in currentIds }.toSet()

        val arr = JSONArray()
        presets.forEach { preset ->
            val def = defaultMap[preset.id]
            if (def == null || def.title != preset.title || def.formula != preset.formula) {
                val obj = JSONObject().apply {
                    put("id", preset.id)
                    put("title", preset.title)
                    put("formula", preset.formula)
                }
                arr.put(obj)
            }
        }

        prefs.edit()
            .putString("presets", arr.toString())
            .putStringSet("deleted_default_ids", deletedDefaults)
            .apply()
    }

    fun isDefaultPresetModified(preset: NotationPreset): Boolean {
        val def = defaultPresets.find { it.id == preset.id } ?: return false
        return def.title != preset.title || def.formula != preset.formula
    }

    fun restoreSingleDefaultPreset(
        presetId: String,
        currentPresets: List<NotationPreset>
    ): List<NotationPreset> {
        val def = defaultPresets.find { it.id == presetId } ?: return currentPresets
        val updated = currentPresets.map { if (it.id == presetId) def else it }
        savePresets(updated)
        return updated
    }

    fun hasDeletedDefaults(currentPresets: List<NotationPreset>): Boolean {
        val currentIds = currentPresets.map { it.id }.toSet()
        return defaultPresets.any { it.id !in currentIds }
    }

    fun restoreDeletedDefaultPresets(currentPresets: List<NotationPreset>): List<NotationPreset> {
        val currentMap = currentPresets.associateBy { it.id }
        val defaultIds = defaultPresets.map { it.id }.toSet()
        val mergedDefaults = defaultPresets.map { def -> currentMap[def.id] ?: def }
        val customOnly = currentPresets.filter { it.id !in defaultIds }
        val restored = mergedDefaults + customOnly
        prefs.edit().remove("deleted_default_ids").apply()
        savePresets(restored)
        return restored
    }
    fun loadActivePresetId(): String = prefs.getString("active_preset_id", "1") ?: "1"
    fun saveActivePresetId(id: String) {
        prefs.edit().putString("active_preset_id", id).apply()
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
        prefs.edit().putString("bead_settings", obj.toString()).apply()
    }

    fun loadGlobalSettings(): GlobalSettings {
        val defaultRouting = listOf(
            TrackChannelRouting(vibration = true, sound = true, flash = true),
            TrackChannelRouting(vibration = false, sound = true, flash = false),
            TrackChannelRouting(vibration = false, sound = false, flash = true)
        )
        val routingRaw = prefs.getString("gs_track_routing", null)
        val loadedRouting = if (routingRaw != null) {
            try {
                val arr = JSONArray(routingRaw)
                (0 until 3).map { idx ->
                    if (idx < arr.length()) {
                        val o = arr.getJSONObject(idx)
                        TrackChannelRouting(
                            vibration = o.optBoolean("v", idx == 0),
                            sound = o.optBoolean("s", idx <= 1),
                            flash = o.optBoolean("f", idx == 0 || idx == 2)
                        )
                    } else defaultRouting[idx]
                }
            } catch (_: Exception) {
                defaultRouting
            }
        } else {
            defaultRouting
        }

        return GlobalSettings(
            vibration = prefs.getBoolean("gs_vibration", true),
            sound = prefs.getBoolean("gs_sound", true),
            flash = prefs.getBoolean("gs_flash", true),
            nightMode = prefs.getBoolean("gs_night", false),
            decrementPattern = prefs.getString("gs_decrement_pattern", "b.b") ?: "b.b",
            invertControls = prefs.getBoolean("gs_invert_controls", false),
            minusZoneRatio = prefs.getFloat("gs_minus_ratio", 0.33f).coerceIn(0.1f, 0.9f),
            minusColorHex = prefs.getLong("gs_minus_color", 0xFFF5D6D6),
            plusColorHex = prefs.getLong("gs_plus_color", 0xFFD6F5DB),
            smoothGradient = prefs.getBoolean("gs_smooth_gradient", true),
            autoWeightRouting = prefs.getBoolean("gs_auto_weight_routing", false),
            trackRouting = loadedRouting
        )
    }

    fun saveGlobalSettings(gs: GlobalSettings) {
        val arr = JSONArray()
        gs.trackRouting.take(3).forEach { r ->
            arr.put(JSONObject().apply {
                put("v", r.vibration)
                put("s", r.sound)
                put("f", r.flash)
            })
        }
        prefs.edit()
            .putBoolean("gs_vibration", gs.vibration)
            .putBoolean("gs_sound", gs.sound)
            .putBoolean("gs_flash", gs.flash)
            .putBoolean("gs_night", gs.nightMode)
            .putString("gs_decrement_pattern", gs.decrementPattern)
            .putBoolean("gs_invert_controls", gs.invertControls)
            .putFloat("gs_minus_ratio", gs.minusZoneRatio)
            .putLong("gs_minus_color", gs.minusColorHex)
            .putLong("gs_plus_color", gs.plusColorHex)
            .putBoolean("gs_smooth_gradient", gs.smoothGradient)
            .putBoolean("gs_auto_weight_routing", gs.autoWeightRouting)
            .putString("gs_track_routing", arr.toString())
            .apply()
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

@Composable
fun RotatedContainer(
    targetRotation: Float,
    content: @Composable () -> Unit
) {
    val animatedRotation by animateFloatAsState(targetValue = targetRotation, label = "screenRotation")
    val isLandscape = targetRotation == 90f || targetRotation == 270f
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val w = if (isLandscape) maxHeight else maxWidth
        val h = if (isLandscape) maxWidth else maxHeight
        Box(
            modifier = Modifier
                .requiredWidth(w)
                .requiredHeight(h)
                .graphicsLayer { rotationZ = animatedRotation }
        ) {
            content()
        }
    }
}
// ============================================================
//  ОСНОВНОЙ ЭКРАН
// ============================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BeadCounterApp(registerVolumeListener: (((Boolean) -> Unit)?) -> Unit) {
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

    fun isSystemAutoRotateEnabled(): Boolean {
        return try {
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                0
            ) == 1
        } catch (_: Exception) {
            false
        }
    }

    fun getLockedUserRotationAngle(): Float {
        return try {
            when (
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.USER_ROTATION,
                    Surface.ROTATION_0
                )
            ) {
                Surface.ROTATION_90 -> 90f
                Surface.ROTATION_180 -> 180f
                Surface.ROTATION_270 -> 270f
                else -> 0f
            }
        } catch (_: Exception) {
            0f
        }
    }

    var autoRotateEnabled by remember { mutableStateOf(isSystemAutoRotateEnabled()) }
    var targetRotation by remember {
        mutableFloatStateOf(if (isSystemAutoRotateEnabled()) 0f else getLockedUserRotationAngle())
    }
    val animatedRotation by animateFloatAsState(targetValue = targetRotation, label = "textRotation")

    DisposableEffect(context) {
        val autoRotateUri = Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION)
        val userRotationUri = Settings.System.getUriFor(Settings.System.USER_ROTATION)

        val rotationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val wasEnabled = autoRotateEnabled
                val enabled = isSystemAutoRotateEnabled()
                autoRotateEnabled = enabled

                if (!wasEnabled && !enabled && uri == userRotationUri) {
                    targetRotation = getLockedUserRotationAngle()
                }
            }
        }

        context.contentResolver.registerContentObserver(autoRotateUri, false, rotationObserver)
        context.contentResolver.registerContentObserver(userRotationUri, false, rotationObserver)

        val orientationListener = object : OrientationEventListener(context, SensorManager.SENSOR_DELAY_UI) {
            override fun onOrientationChanged(orientation: Int) {
                if (!autoRotateEnabled) return
                if (orientation == ORIENTATION_UNKNOWN) return

                val newAngle = when (orientation) {
                    in 45..134 -> 270f
                    in 135..224 -> 180f
                    in 225..314 -> 90f
                    else -> 0f
                }
                if (newAngle != targetRotation) {
                    targetRotation = newAngle
                }
            }
        }

        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }

        onDispose {
            context.contentResolver.unregisterContentObserver(rotationObserver)
            orientationListener.disable()
        }
    }

    val activePreset = remember(presets, activePresetId) {
        presets.find { it.id == activePresetId } ?: presets.first()
    }

    val engine = remember(activePreset) {
        try {
            NotationEngine(normalizeFormula(activePreset.formula))
        } catch (e: Exception) {
            NotationEngine("circle : 9b + B")
        }
    }

    val evalResult = remember(engine, count) { engine.evaluate(count) }
    val routedOutput = remember(evalResult, globalSettings, beadSettings) {
        resolveMultiTrackOutput(evalResult.activeBeads, globalSettings, beadSettings)
    }

    val soundEngine = remember { SoundEngine(context.applicationContext, scope) }
    val vibrator = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    val presetBeadCache = remember {
        mutableStateMapOf<String, Pair<String, Set<String>>>()
    }

    LaunchedEffect(presets) {
        val currentIds = presets.map { it.id }.toSet()
        presetBeadCache.keys.filter { it !in currentIds }
            .forEach { presetBeadCache.remove(it) }
        for (preset in presets) {
            val cached = presetBeadCache[preset.id]
            if (cached == null || cached.first != preset.formula) {
                val beads = try {
                    NotationEngine(normalizeFormula(preset.formula)).getAllBeadNames()
                } catch (_: Exception) {
                    emptySet()
                }
                presetBeadCache[preset.id] = preset.formula to beads
            }
        }
    }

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

    suspend fun playSingleChannelPattern(
        pattern: String,
        customUri: String?,
        doVibro: Boolean,
        doSound: Boolean,
        doFlash: Boolean
    ) {
        val phases = BeadPatternCompiler.compile(pattern)
        if (phases.isEmpty()) return

        if (doSound) {
            if (customUri != null) {
                soundEngine.playCustomSound(Uri.parse(customUri), pattern)
            } else {
                soundEngine.playSystemClick(pattern)
            }
        }

        if (!doVibro && !doFlash) return

        for (phase in phases) {
            if (phase.isPulse) {
                if (doVibro) vibrateSingle(phase.durationMs, vibrator)
                if (doFlash) flashVisible = true
            } else {
                if (doFlash) flashVisible = false
            }
            delay(phase.durationMs)
        }
        if (doFlash) flashVisible = false
    }
    fun triggerRoutedResponse(routed: RoutedTickOutput) {
        val interBeadPauseMs = 180L

        fun patternOf(sym: String): String =
            beadSettings[sym]?.pattern ?: defaultPatternForSymbol(sym)

        val vList = routed.vibroBeads
        val sList = routed.soundBeads
        val fList = routed.flashBeads

        if (vList.isNotEmpty() && vList == sList && vList == fList) {
            scope.launch {
                vList.forEachIndexed { index, sym ->
                    if (index > 0) delay(interBeadPauseMs)
                    playSingleChannelPattern(
                        pattern = patternOf(sym),
                        customUri = beadSettings[sym]?.customSoundUri,
                        doVibro = true,
                        doSound = true,
                        doFlash = true
                    )
                }
            }
            return
        }

        if (vList.isNotEmpty()) {
            scope.launch {
                vList.forEachIndexed { index, sym ->
                    if (index > 0) delay(interBeadPauseMs)
                    playSingleChannelPattern(patternOf(sym), null, doVibro = true, doSound = false, doFlash = false)
                }
            }
        }
        if (sList.isNotEmpty()) {
            scope.launch {
                sList.forEachIndexed { index, sym ->
                    if (index > 0) delay(interBeadPauseMs)
                    playSingleChannelPattern(patternOf(sym), beadSettings[sym]?.customSoundUri, doVibro = false, doSound = true, doFlash = false)
                }
            }
        }
        if (fList.isNotEmpty()) {
            scope.launch {
                fList.forEachIndexed { index, sym ->
                    if (index > 0) delay(interBeadPauseMs)
                    playSingleChannelPattern(patternOf(sym), null, doVibro = false, doSound = false, doFlash = true)
                }
            }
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
            val nextEval = engine.evaluate(nextCount)
            val routed = resolveMultiTrackOutput(nextEval.activeBeads, globalSettings, beadSettings)
            triggerRoutedResponse(routed)
        }
    }

    fun decrement(withSignal: Boolean = true) {
        val basePattern = globalSettings.decrementPattern.ifBlank { "b.b" }
        if (count > 0) {
            stopCustomSound()
            updateCount(count - 1)
            if (withSignal) {
                scope.launch {
                    playSingleChannelPattern(
                        pattern = basePattern,
                        customUri = null,
                        doVibro = globalSettings.vibration,
                        doSound = globalSettings.sound,
                        doFlash = globalSettings.flash
                    )
                }
            }
        } else {
            stopCustomSound()
            val doubleReversePattern = "$basePattern..$basePattern"
            scope.launch {
                playSingleChannelPattern(
                    pattern = doubleReversePattern,
                    customUri = null,
                    doVibro = globalSettings.vibration,
                    doSound = globalSettings.sound,
                    doFlash = globalSettings.flash
                )
            }
        }
    }

    DisposableEffect(showSettingsDialog, engine, globalSettings, beadSettings) {
        if (showSettingsDialog) {
            registerVolumeListener(null)
        } else {
            registerVolumeListener { isVolumeDown ->
                val shouldIncrement = if (globalSettings.invertControls) !isVolumeDown else isVolumeDown
                if (shouldIncrement) increment() else decrement()
            }
        }
        onDispose {
            registerVolumeListener(null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            soundEngine.release()
        }
    }

    if (showSettingsDialog) {
        SettingsScreen(
            targetRotation = targetRotation,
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
            onAddPreset = { title, rawFormula ->
                val newPreset = NotationPreset(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    formula = rawFormula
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
            hasDeletedDefaults = storage.hasDeletedDefaults(presets),
            isPresetModified = { preset -> storage.isDefaultPresetModified(preset) },
            onRestoreSinglePreset = { presetId ->
                presets = storage.restoreSingleDefaultPreset(presetId, presets)
                if (activePresetId == presetId) updateCount(0L)
            },
            onRestoreDeletedDefaults = {
                presets = storage.restoreDeletedDefaultPresets(presets)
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
                    playSingleChannelPattern(
                        pattern = setting.pattern,
                        customUri = uri,
                        doVibro = globalSettings.vibration,
                        doSound = globalSettings.sound,
                        doFlash = globalSettings.flash
                    )
                }
            },
            onTestPattern = { pattern ->
                scope.launch {
                    playSingleChannelPattern(
                        pattern = pattern,
                        customUri = null,
                        doVibro = globalSettings.vibration,
                        doSound = globalSettings.sound,
                        doFlash = globalSettings.flash
                    )
                }
            },
            onDismiss = { showSettingsDialog = false }
        )
        return
    }
    val baseMinusColor = Color(globalSettings.minusColorHex)
    val basePlusColor = Color(globalSettings.plusColorHex)
    val bgMinus = if (globalSettings.nightMode) lerp(Color.Black, baseMinusColor, 0.14f) else baseMinusColor
    val bgPlus = if (globalSettings.nightMode) lerp(Color.Black, basePlusColor, 0.14f) else basePlusColor
    val textMain = if (globalSettings.nightMode) Color(0xFFBBBBBB) else Color.Black

    val minusWeight = globalSettings.minusZoneRatio.coerceIn(0.1f, 0.9f)
    val plusWeight = (1f - minusWeight).coerceIn(0.1f, 0.9f)

    val topWeight = if (globalSettings.invertControls) plusWeight else minusWeight
    val bottomWeight = if (globalSettings.invertControls) minusWeight else plusWeight
    val topColor = if (globalSettings.invertControls) bgPlus else bgMinus
    val bottomColor = if (globalSettings.invertControls) bgMinus else bgPlus
    val onTopTap: () -> Unit = { if (globalSettings.invertControls) increment() else decrement() }
    val onBottomTap: () -> Unit = { if (globalSettings.invertControls) decrement() else increment() }

    val latestGlobalSettings by rememberUpdatedState(globalSettings)
    val latestBeadSettings by rememberUpdatedState(beadSettings)
    val latestEngine by rememberUpdatedState(engine)
    val latestCount by rememberUpdatedState(count)
    val latestIncrement by rememberUpdatedState(::increment)
    val latestDecrement by rememberUpdatedState(::decrement)
    val latestOnTopTap by rememberUpdatedState(onTopTap)
    val latestOnBottomTap by rememberUpdatedState(onBottomTap)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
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
                        val gs = latestGlobalSettings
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
                                val isMovingForward = if (gs.invertControls) netDragY < 0 else netDragY > 0
                                detectedVerticalDirection = if (isMovingForward) 1 else -1
                                if (gs.vibration) {
                                    startSwipeVibro(vibrator, forward = isMovingForward)
                                }
                            }
                        }
                    },
                    onDragEnd = {
                        vibrator.cancel()
                        val gs = latestGlobalSettings
                        if (horizPhase == 2 && legDist >= horizLegThreshold) {
                            showSettingsDialog = true
                        } else if (detectedVerticalDirection != 0 && abs(netDragY) > commitThreshold) {
                            val isCommitForward = if (gs.invertControls) netDragY < -commitThreshold else netDragY > commitThreshold
                            if (isCommitForward) {
                                latestIncrement(false)
                                scope.launch {
                                    delay(180L)
                                    val landedEval = latestEngine.evaluate(latestCount)
                                    val routed = resolveMultiTrackOutput(landedEval.activeBeads, latestGlobalSettings, latestBeadSettings)
                                    triggerRoutedResponse(routed)
                                }
                            } else {
                                latestDecrement(latestCount == 0L)
                            }
                        }
                    },
                    onDragCancel = {
                        vibrator.cancel()
                    }
                )
            }
    ) {
        if (globalSettings.smoothGradient) {
            val split = topWeight.coerceIn(0.15f, 0.85f)
            val transitionHalf = 0.12f
            val stop1 = (split - transitionHalf).coerceAtLeast(0f)
            val stop2 = (split + transitionHalf).coerceAtMost(1f)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to topColor,
                            stop1 to topColor,
                            stop2 to bottomColor,
                            1.0f to bottomColor
                        )
                    )
            )
        }

        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(topWeight)
                    .background(if (globalSettings.smoothGradient) Color.Transparent else topColor)
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { latestOnTopTap() })
                    }
            )
            if (!globalSettings.smoothGradient) {
                HorizontalDivider(thickness = 2.dp, color = Color.Gray.copy(alpha = 0.4f))
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(bottomWeight)
                    .background(if (globalSettings.smoothGradient) Color.Transparent else bottomColor)
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { latestOnBottomTap() })
                    }
            )
        }

        val fullColor = if (globalSettings.nightMode) Color(0xFFCCCCCC) else Color.Black
        val dimColor = if (globalSettings.nightMode) Color(0xFF666666) else Color(0xFF999999)
        val isLandscape = targetRotation == 90f || targetRotation == 270f

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val overlayWidth = if (isLandscape) maxHeight else maxWidth
            val overlayHeight = if (isLandscape) maxWidth else maxHeight

            Box(
                modifier = Modifier
                    .requiredWidth(overlayWidth)
                    .requiredHeight(overlayHeight)
                    .graphicsLayer { rotationZ = animatedRotation }
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .then(if (!isLandscape) Modifier.statusBarsPadding() else Modifier)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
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
                                    firstHighlight == -1 || idx < firstHighlight -> SpanStyle(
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
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = count.toString(),
                        fontSize = 72.sp,
                        fontWeight = FontWeight.Bold,
                        color = textMain,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (isLandscape) "Свайп ↑↓ настройки" else "Свайп ←→ настройки",
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                        color = if (globalSettings.nightMode) Color(0xFF888888) else Color.DarkGray
                    )
                }
                                val displayTracks = routedOutput.displayTracks
                val hasVisibleBeads = displayTracks.any { it.symbol != null }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .then(if (!isLandscape) Modifier.navigationBarsPadding() else Modifier)
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!hasVisibleBeads) {
                        Text(
                            text = "—",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = beadColorForSymbol(null, globalSettings.nightMode),
                            textAlign = TextAlign.Center
                        )
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            displayTracks.forEach { item ->
                                val sym = item.symbol
                                val baseColor = beadColorForSymbol(sym, globalSettings.nightMode)
                                val isActive = item.isTriggered
                                val badgeAlpha = when {
                                    sym == null -> 0.35f
                                    isActive -> 1f
                                    else -> 0.45f
                                }
                                val bgAlpha = if (isActive) 0.14f else 0.05f
                                val borderAlpha = if (isActive) 0.55f else 0.2f

                                Box(
                                    modifier = Modifier
                                        .alpha(badgeAlpha)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(baseColor.copy(alpha = bgAlpha))
                                        .border(
                                            width = if (isActive) 1.5.dp else 1.dp,
                                            color = baseColor.copy(alpha = borderAlpha),
                                            shape = RoundedCornerShape(10.dp)
                                        )
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = sym ?: "—",
                                        fontSize = 20.sp,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                        color = baseColor,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (globalSettings.flash && flashVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White.copy(alpha = if (globalSettings.nightMode) 0.35f else 0.55f))
            )
        }
    }
}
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
//  ПОЛНОЭКРАННЫЙ ЭКРАН НАСТРОЕК С ТРЕМЯ ВКЛАДКАМИ
// ============================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    targetRotation: Float,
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
    hasDeletedDefaults: Boolean,
    isPresetModified: (NotationPreset) -> Boolean,
    onRestoreSinglePreset: (String) -> Unit,
    onRestoreDeletedDefaults: () -> Unit,
    onResetCounter: () -> Unit,
    onUpdateBeadSetting: (BeadSettings) -> Unit,
    onDeleteBeadSetting: (String) -> Unit,
    onUpdateGlobalSettings: (GlobalSettings) -> Unit,
    onTestBead: (BeadSettings) -> Unit,
    onTestPattern: (String) -> Unit,
    onDismiss: () -> Unit
) {
    BackHandler(onBack = onDismiss)
    var activeTab by remember { mutableIntStateOf(0) }

    RotatedContainer(targetRotation = targetRotation) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Настройки", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Text("←", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        }
                    },
                    actions = {
                        TextButton(onClick = onResetCounter) {
                            Text("↺ Сброс на 0", fontSize = 13.sp)
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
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
                    Tab(
                        selected = activeTab == 2,
                        onClick = { activeTab = 2 },
                        text = { Text("Вид", fontSize = 13.sp) }
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    when (activeTab) {
                        0 -> NotationsTab(
                            presets = presets,
                            activePresetId = activePresetId,
                            onSelectPreset = onSelectPreset,
                            onAddPreset = onAddPreset,
                            onUpdatePreset = onUpdatePreset,
                            onDeletePreset = onDeletePreset,
                            hasDeletedDefaults = hasDeletedDefaults,
                            isPresetModified = isPresetModified,
                            onRestoreSinglePreset = onRestoreSinglePreset,
                            onRestoreDeletedDefaults = onRestoreDeletedDefaults
                        )
                        1 -> BeadsTab(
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
                        2 -> AppearanceTab(
                            globalSettings = globalSettings,
                            onUpdateGlobalSettings = onUpdateGlobalSettings
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AppearanceTab(
    globalSettings: GlobalSettings,
    onUpdateGlobalSettings: (GlobalSettings) -> Unit
) {
    val uriHandler = LocalUriHandler.current
    val minusPercent = Math.round(globalSettings.minusZoneRatio * 100f).coerceIn(10, 90)
    val plusPercent = 100 - minusPercent
    var percentInput by remember(minusPercent) { mutableStateOf(minusPercent.toString()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        Text("Расположение управления:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        ToggleRow(
            label = if (globalSettings.invertControls)
                "Сверху «+» / Снизу «−»\n(Громкость + вверх, − вниз)"
            else
                "Сверху «−» / Снизу «+»\n(Громкость − вверх, + вниз)",
            checked = globalSettings.invertControls
        ) {
            onUpdateGlobalSettings(globalSettings.copy(invertControls = it))
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Размер зон: «−» $minusPercent% / «+» $plusPercent%",
                fontSize = 13.sp,
                color = Color.Gray
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = percentInput,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(2)
                        percentInput = digits
                        val parsed = digits.toIntOrNull()
                        if (parsed != null && parsed in 10..90) {
                            onUpdateGlobalSettings(
                                globalSettings.copy(minusZoneRatio = parsed / 100f)
                            )
                        }
                    },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    ),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(64.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("%", fontSize = 13.sp, color = Color.Gray)
            }
        }
        Slider(
            value = globalSettings.minusZoneRatio,
            onValueChange = { raw ->
                val snappedPercent = Math.round(raw * 100f).coerceIn(10, 90)
                percentInput = snappedPercent.toString()
                onUpdateGlobalSettings(globalSettings.copy(minusZoneRatio = snappedPercent / 100f))
            },
            valueRange = 0.1f..0.9f
        )

        ToggleRow(
            label = "Плавный переход между зонами",
            checked = globalSettings.smoothGradient
        ) {
            onUpdateGlobalSettings(globalSettings.copy(smoothGradient = it))
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text("Цвет зоны уменьшения («−»):", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(6.dp))
        TwoStepColorPicker(
            selectedHex = globalSettings.minusColorHex,
            onSelect = { hex ->
                onUpdateGlobalSettings(globalSettings.copy(minusColorHex = hex))
            }
        )

        Spacer(modifier = Modifier.height(14.dp))

        Text("Цвет зоны увеличения («+»):", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(6.dp))
        TwoStepColorPicker(
            selectedHex = globalSettings.plusColorHex,
            onSelect = { hex ->
                onUpdateGlobalSettings(globalSettings.copy(plusColorHex = hex))
            }
        )

        Spacer(modifier = Modifier.height(16.dp))

        OutlinedButton(
            onClick = {
                percentInput = "33"
                onUpdateGlobalSettings(
                    globalSettings.copy(
                        invertControls = false,
                        minusZoneRatio = 0.33f,
                        minusColorHex = 0xFFF5D6D6,
                        plusColorHex = 0xFFD6F5DB,
                        smoothGradient = true
                    )
                )
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("↺ Сбросить вид по умолчанию", fontSize = 12.sp)
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))

        Surface(
            color = Color(0xFFF5F5F5),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "О приложении",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.Black
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Приложение и его исходный код переданы в общественное достояние (Public Domain) по лицензии CC0 1.0 Universal.",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "https://github.com/romangoose/ChapletNotation",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF1976D2),
                    modifier = Modifier.clickable {
                        try {
                            uriHandler.openUri("https://github.com/romangoose/ChapletNotation")
                        } catch (_: Exception) {}
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
    }
}

@Composable
fun TwoStepColorPicker(
    selectedHex: Long,
    onSelect: (Long) -> Unit
) {
    val baseHues = listOf(
        "Красный" to 0f,
        "Янтарный" to 35f,
        "Зелёный" to 130f,
        "Бирюзовый" to 175f,
        "Синий" to 210f,
        "Фиолетовый" to 275f,
        "Серый" to -1f
    )

    fun shadesForHue(hue: Float): List<Long> {
        val steps = listOf(
            0.06f to 0.98f,
            0.12f to 0.96f,
            0.20f to 0.94f,
            0.30f to 0.90f,
            0.40f to 0.85f,
            0.50f to 0.78f
        )
        return steps.map { (sat, value) ->
            val color = if (hue < 0f) {
                val gray = 1f - sat * 0.65f
                Color(gray, gray, gray)
            } else {
                Color.hsv(hue = hue, saturation = sat, value = value)
            }
            (color.value shr 32).toLong()
        }
    }

    val initialHue = remember(selectedHex) {
        val c = Color(selectedHex)
        val hsv = FloatArray(3)
        android.graphics.Color.RGBToHSV(
            (c.red * 255).toInt(),
            (c.green * 255).toInt(),
            (c.blue * 255).toInt(),
            hsv
        )
        if (hsv[1] < 0.04f) -1f
        else baseHues.filter { it.second >= 0f }
            .minByOrNull { (_, h) ->
                val diff = abs(h - hsv[0])
                minOf(diff, 360f - diff)
            }?.second ?: 0f
    }

    var activeHue by remember(selectedHex) { mutableFloatStateOf(initialHue) }
    val currentShades = remember(activeHue) { shadesForHue(activeHue) }
    val selectedShadeIndex = remember(selectedHex, currentShades) {
        val exact = currentShades.indexOf(selectedHex)
        if (exact >= 0) exact
        else {
            val targetColor = Color(selectedHex)
            currentShades.indices.minByOrNull { idx ->
                val sc = Color(currentShades[idx])
                abs(sc.red - targetColor.red) + abs(sc.green - targetColor.green) + abs(sc.blue - targetColor.blue)
            } ?: 1
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            baseHues.forEach { (_, hue) ->
                val isBaseSelected = hue == activeHue
                val previewColor = if (hue < 0f) Color(0xFF90A4AE)
                else Color.hsv(hue = hue, saturation = 0.55f, value = 0.90f)
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(previewColor)
                        .border(
                            width = if (isBaseSelected) 2.5.dp else 1.dp,
                            color = if (isBaseSelected) Color.Black else Color.Gray.copy(alpha = 0.4f),
                            shape = CircleShape
                        )
                        .clickable {
                            activeHue = hue
                            onSelect(shadesForHue(hue)[1])
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isBaseSelected) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, Color.Gray.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
        ) {
            currentShades.forEachIndexed { idx, shadeHex ->
                val isShadeSelected = idx == selectedShadeIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(shadeHex))
                        .clickable { onSelect(shadeHex) },
                    contentAlignment = Alignment.Center
                ) {
                    if (isShadeSelected) {
                        Text(
                            text = "✓",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun NotationsTab(
    presets: List<NotationPreset>,
    activePresetId: String,
    onSelectPreset: (NotationPreset) -> Unit,
    onAddPreset: (String, String) -> Unit,
    onUpdatePreset: (NotationPreset) -> Unit,
    onDeletePreset: (NotationPreset) -> Unit,
    hasDeletedDefaults: Boolean,
    isPresetModified: (NotationPreset) -> Boolean,
    onRestoreSinglePreset: (String) -> Unit,
    onRestoreDeletedDefaults: () -> Unit
) {
    var isEditorOpen by remember { mutableStateOf(false) }
    var editingPresetId by remember { mutableStateOf<String?>(null) }
    var newTitle by remember { mutableStateOf("") }
    var formulaField by remember { mutableStateOf(TextFieldValue("")) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pendingDeletePresetId by remember { mutableStateOf<String?>(null) }
    var pendingRestorePresetId by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = isEditorOpen) {
        isEditorOpen = false
        editingPresetId = null
        errorMessage = null
    }
    fun insertAtCursor(snippet: String) {
        val text = formulaField.text
        val sel = formulaField.selection
        val start = sel.min.coerceIn(0, text.length)
        val end = sel.max.coerceIn(0, text.length)
        val updatedText = text.substring(0, start) + snippet + text.substring(end)
        val newCursor = start + snippet.length
        formulaField = TextFieldValue(
            text = updatedText,
            selection = TextRange(newCursor)
        )
        errorMessage = null
    }
    if (!isEditorOpen) {
        Column(modifier = Modifier.fillMaxSize()) {
            Button(
                onClick = {
                    pendingDeletePresetId = null
                    pendingRestorePresetId = null
                    editingPresetId = null
                    newTitle = ""
                    formulaField = TextFieldValue("")
                    errorMessage = null
                    isEditorOpen = true
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text("+ Добавить новую схему", fontSize = 14.sp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text("Сохранённые схемы:", fontSize = 13.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(6.dp))
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(presets) { preset ->
                    val isSelected = preset.id == activePresetId
                    val isPendingDelete = pendingDeletePresetId == preset.id
                    val isPendingRestore = pendingRestorePresetId == preset.id
                    when {
                        isPendingDelete -> {
                            Surface(
                                color = Color(0xFFFFEBEE),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = "Удалить схему «${preset.title}»?",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        color = Color(0xFFB71C1C)
                                    )
                                    Text(
                                        text = "Это действие нельзя отменить.",
                                        fontSize = 12.sp,
                                        color = Color(0xFF7F0000)
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(onClick = { pendingDeletePresetId = null }) {
                                            Text("Отмена", fontSize = 13.sp)
                                        }
                                        TextButton(
                                            onClick = {
                                                onDeletePreset(preset)
                                                pendingDeletePresetId = null
                                            }
                                        ) {
                                            Text(
                                                text = "Удалить",
                                                fontSize = 13.sp,
                                                color = Color(0xFFB71C1C),
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        isPendingRestore -> {
                            Surface(
                                color = Color(0xFFE3F2FD),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = "Сбросить «${preset.title}» к исходному виду?",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        color = Color(0xFF0D47A1)
                                    )
                                    Text(
                                        text = "Ваши изменения в этой схеме будут заменены стандартной версией.",
                                        fontSize = 12.sp,
                                        color = Color(0xFF1565C0)
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(onClick = { pendingRestorePresetId = null }) {
                                            Text("Отмена", fontSize = 13.sp)
                                        }
                                        TextButton(
                                            onClick = {
                                                onRestoreSinglePreset(preset.id)
                                                pendingRestorePresetId = null
                                            }
                                        ) {
                                            Text(
                                                text = "Восстановить",
                                                fontSize = 13.sp,
                                                color = Color(0xFF0D47A1),
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            Surface(
                                color = if (isSelected) Color(0xFFE3F2FD) else Color(0xFFF5F5F5),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        pendingDeletePresetId = null
                                        pendingRestorePresetId = null
                                        onSelectPreset(preset)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = preset.title,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp,
                                            color = Color.Black
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = normalizeFormula(preset.formula),
                                            fontSize = 12.sp,
                                            color = Color.DarkGray,
                                            maxLines = 2
                                        )
                                    }
                                    Row {
                                        if (isPresetModified(preset)) {
                                            IconButton(
                                                onClick = {
                                                    pendingDeletePresetId = null
                                                    pendingRestorePresetId = preset.id
                                                }
                                            ) {
                                                Text("↺", color = Color(0xFF1976D2), fontSize = 18.sp)
                                            }
                                        }
                                        IconButton(
                                            onClick = {
                                                pendingDeletePresetId = null
                                                pendingRestorePresetId = null
                                                editingPresetId = preset.id
                                                newTitle = preset.title
                                                formulaField = TextFieldValue(
                                                    text = preset.formula,
                                                    selection = TextRange(preset.formula.length)
                                                )
                                                errorMessage = null
                                                isEditorOpen = true
                                            }
                                        ) {
                                            Text("✎", color = Color.DarkGray, fontSize = 18.sp)
                                        }
                                        if (presets.size > 1) {
                                            IconButton(
                                                onClick = {
                                                    pendingRestorePresetId = null
                                                    pendingDeletePresetId = preset.id
                                                }
                                            ) {
                                                Text("✕", color = Color.Gray, fontSize = 18.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (hasDeletedDefaults) {
                    item {
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = {
                                pendingDeletePresetId = null
                                pendingRestorePresetId = null
                                onRestoreDeletedDefaults()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("↺ Восстановить удалённые схемы", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (editingPresetId == null) "Новая схема" else "Редактирование",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1976D2)
                )
                TextButton(
                    onClick = {
                        isEditorOpen = false
                        editingPresetId = null
                        errorMessage = null
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("✕ К списку схем", fontSize = 13.sp, color = Color.Gray)
                }
            }
            OutlinedTextField(
                value = newTitle,
                onValueChange = { newTitle = it },
                label = { Text("Название схемы", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { insertAtCursor("  ") },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("⇥ +2 пробела", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        val text = formulaField.text
                        val cursor = formulaField.selection.min.coerceIn(0, text.length)
                        val lineStart = text.lastIndexOf('\n', cursor - 1).let { if (it == -1) 0 else it + 1 }
                        val currentIndent = text.substring(lineStart, cursor).takeWhile { it == ' ' }
                        insertAtCursor("\n$currentIndent")
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("↵ Перенос с отступом", fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = formulaField,
                onValueChange = {
                    formulaField = it
                    errorMessage = null
                },
                label = { Text("Формула нотации") },
                textStyle = LocalTextStyle.current.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
            if (errorMessage != null) {
                Text(
                    text = errorMessage!!,
                    color = Color.Red,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    val title = newTitle.trim().ifEmpty { "Новая схема" }
                    val rawFormula = formulaField.text
                    val cleanFormula = normalizeFormula(rawFormula)
                    try {
                        val testEngine = NotationEngine(cleanFormula)
                        testEngine.evaluate(0L)
                        testEngine.evaluate(1L)
                        testEngine.evaluate(99L)
                        if (editingPresetId != null) {
                            onUpdatePreset(NotationPreset(editingPresetId!!, title, rawFormula))
                        } else {
                            onAddPreset(title, rawFormula)
                        }
                        isEditorOpen = false
                        editingPresetId = null
                        errorMessage = null
                    } catch (e: Exception) {
                        errorMessage = "Ошибка в формуле: ${e.message}"
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text(
                    if (editingPresetId == null) "+ Сохранить и выбрать" else "✓ Сохранить изменения",
                    fontSize = 14.sp
                )
            }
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
    val cacheSnapshot = presetBeadCache.toMap()
    val allReferencedSymbols: Set<String> = remember(cacheSnapshot, engine) {
        val cached = cacheSnapshot.values.flatMap { it.second }.toSet()
        try { cached + engine.getAllBeadNames() }
        catch (_: Exception) { cached }
    }
    val allSymbols = remember(beadSettings.keys, allReferencedSymbols) {
        (beadSettings.keys + allReferencedSymbols).toSortedSet()
    }
    var decPatternText by remember { mutableStateOf(globalSettings.decrementPattern) }
    var pendingDeleteSymbol by remember { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier
            .fillMaxSize()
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
// БЛОК МАРШРУТИЗАЦИИ ТРЕКОВ (МАТРИЦА 3x3)
        Text("Маршрутизация треков (до 3 треков):", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        TrackRoutingMatrix(
            globalSettings = globalSettings,
            onUpdateRouting = { updatedList ->
                onUpdateGlobalSettings(globalSettings.copy(trackRouting = updatedList))
            }
        )
        ToggleRow("Автовес при совпадении в одном канале", globalSettings.autoWeightRouting) {
            onUpdateGlobalSettings(globalSettings.copy(autoWeightRouting = it))
        }
        Text(
            text = if (globalSettings.autoWeightRouting)
                "Если в одном канале срабатывают несколько треков, звучит бусина с самым длинным паттерном."
            else
                "Если в одном канале срабатывают несколько треков, они проигрываются по очереди.",
            fontSize = 11.sp,
            color = Color.Gray,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        val defaultDecPattern = "b.b"
        val isDecCustomized = decPatternText.trim() != defaultDecPattern

        Text("Сигнал уменьшения счётчика:", fontSize = 13.sp, color = Color.Gray)
        Spacer(modifier = Modifier.height(4.dp))
        Surface(
            color = if (isDecCustomized) Color(0xFFFFF3E0) else Color(0xFFF5F5F5),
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
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 32.dp)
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
                if (isDecCustomized) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "≠ по умолчанию: $defaultDecPattern",
                            fontSize = 11.sp,
                            color = Color(0xFFE65100),
                            fontWeight = FontWeight.Medium
                        )
                        TextButton(
                            onClick = {
                                decPatternText = defaultDecPattern
                                onUpdateGlobalSettings(globalSettings.copy(decrementPattern = defaultDecPattern))
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                        ) {
                            Text(
                                "↺ Сброс по умолчанию",
                                fontSize = 11.sp,
                                color = Color(0xFF1976D2)
                            )
                        }
                    }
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
        Spacer(modifier = Modifier.height(32.dp))
    }
}
@Composable
fun TrackRoutingMatrix(
    globalSettings: GlobalSettings,
    onUpdateRouting: (List<TrackChannelRouting>) -> Unit
) {
    val routing = remember(globalSettings.trackRouting) {
        (0 until 3).map { idx ->
            globalSettings.trackRouting.getOrElse(idx) {
                TrackChannelRouting(vibration = idx == 0, sound = idx <= 1, flash = idx == 0 || idx == 2)
            }
        }
    }
    Surface(
        color = Color(0xFFF5F5F5),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
// Заголовки столбцов
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.weight(1.2f))
                Text(
                    text = "Вибро",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    color = Color.DarkGray,
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (globalSettings.vibration) 1f else 0.4f)
                )
                Text(
                    text = "Звук",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    color = Color.DarkGray,
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (globalSettings.sound) 1f else 0.4f)
                )
                Text(
                    text = "Свет",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    color = Color.DarkGray,
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (globalSettings.flash) 1f else 0.4f)
                )
            }
// 3 строки для 3 треков
            routing.forEachIndexed { idx, row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Трек ${idx + 1}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.Black,
                        modifier = Modifier.weight(1.2f)
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .alpha(if (globalSettings.vibration) 1f else 0.4f),
                        contentAlignment = Alignment.Center
                    ) {
                        Checkbox(
                            checked = row.vibration,
                            onCheckedChange = { checked ->
                                val updated = routing.toMutableList()
                                updated[idx] = row.copy(vibration = checked)
                                onUpdateRouting(updated)
                            }
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .alpha(if (globalSettings.sound) 1f else 0.4f),
                        contentAlignment = Alignment.Center
                    ) {
                        Checkbox(
                            checked = row.sound,
                            onCheckedChange = { checked ->
                                val updated = routing.toMutableList()
                                updated[idx] = row.copy(sound = checked)
                                onUpdateRouting(updated)
                            }
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .alpha(if (globalSettings.flash) 1f else 0.4f),
                        contentAlignment = Alignment.Center
                    ) {
                        Checkbox(
                            checked = row.flash,
                            onCheckedChange = { checked ->
                                val updated = routing.toMutableList()
                                updated[idx] = row.copy(flash = checked)
                                onUpdateRouting(updated)
                            }
                        )
                    }
                }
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
        Text(
            text = label,
            fontSize = 14.sp,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        )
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
            isCustomized -> Color(0xFFFFF3E0)
            !isReferenced -> Color(0xFFFAFAFA)
            else -> Color(0xFFF5F5F5)
        },
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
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
                        color = beadColorForSymbol(setting.symbol, nightMode = false)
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
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                        ) {
                            Text("🗑 Удалить", fontSize = 11.sp, color = Color(0xFFB71C1C))
                        }
                    }
                    TextButton(
                        onClick = { onTest(setting.copy(pattern = patternText)) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                    ) {
                        Text("▶ Тест", fontSize = 12.sp)
                    }
                }
            }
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
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                    ) {
                        Text(
                            "↺ Сброс на авто",
                            fontSize = 11.sp,
                            color = Color(0xFF1976D2)
                        )
                    }
                }
            }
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
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                ) {
                    Text("Файл", fontSize = 12.sp)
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
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                    ) {
                        Text("Сброс", fontSize = 12.sp, color = Color.Red)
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
