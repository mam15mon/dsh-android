package io.github.mam15mon.dsh.core.trigger

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mam15mon.dsh.core.capability.CapabilityHub
import io.github.mam15mon.dsh.core.capability.ShellGate
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.model.Step
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Built-in local routine control & feedback steps executed by [TriggerHub] with zero model tokens
 * and without adding extra descriptors to the LLM tool budget.
 */
val BUILTIN_STEP_TOOLS: Set<String> = setOf(
    "wait",
    "notify",
    "speak",
    "vibrate",
    "state_save",
    "state_restore",
    "cancel_rule",
    "rule_toggle",
    "stop_if",
    "system_toggle",
)

val SYSTEM_TOGGLE_FEATURES: Set<String> = setOf(
    "auto_rotate",
    "screen_timeout",
    "dark_mode",
    "power_save",
    "nfc",
)

@Serializable
data class StateSnapshot(
    val kind: String,
    val stream: String? = null,
    val level: Int? = null,
    val strValue: String? = null,
    val boolValue: Boolean? = null,
)

/** Substitutes `{{var}}` placeholders inside fixed-step JSON arguments without touching non-strings. */
object StepTemplates {
    private val tokenRegex = Regex("""\{\{([a-zA-Z0-9_.]+)\}\}""")

    fun renderArgs(args: JsonObject, vars: Map<String, String>): JsonObject =
        renderElement(args, vars) as JsonObject

    fun renderText(raw: String, vars: Map<String, String>): String {
        if (!raw.contains("{{")) return raw
        return tokenRegex.replace(raw) { m -> vars[m.groupValues[1]] ?: "" }
    }

    private fun renderElement(el: JsonElement, vars: Map<String, String>): JsonElement = when (el) {
        is JsonObject -> JsonObject(el.mapValues { (_, v) -> renderElement(v, vars) })
        is JsonArray -> JsonArray(el.map { renderElement(it, vars) })
        is JsonPrimitive -> if (el.isString && el.content.contains("{{")) {
            JsonPrimitive(renderText(el.content, vars))
        } else el
    }
}

/**
 * Persists per-rule active routine status, original pre-routine snapshots (first-write wins so
 * multi-step ramps remember the value before the first change), and user-named snapshots.
 */
class RoutineStateStore(private val prefs: SharedPreferences?) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    private val lock = Any()
    private val memActive = ConcurrentHashMap<Long, Boolean>()
    private val memRuleSnaps = ConcurrentHashMap<Long, LinkedHashMap<String, StateSnapshot>>()
    private val memNamed = ConcurrentHashMap<String, StateSnapshot>()
    private val mapSer = MapSerializer(String.serializer(), StateSnapshot.serializer())

    fun isRuleActive(ruleId: Long): Boolean {
        memActive[ruleId]?.let { return it }
        val p = prefs ?: return false
        return p.getBoolean("$KEY_ACTIVE_PREFIX$ruleId", false).also { memActive[ruleId] = it }
    }

    fun markRuleActive(ruleId: Long, active: Boolean) {
        memActive[ruleId] = active
        prefs?.edit()?.apply {
            if (active) putBoolean("$KEY_ACTIVE_PREFIX$ruleId", true)
            else remove("$KEY_ACTIVE_PREFIX$ruleId")
            apply()
        }
    }

    /** Stores [snapshot] for [ruleId]/[slotKey] only if [slotKey] has not been captured yet. */
    fun recordOriginalIfAbsent(ruleId: Long, slotKey: String, snapshot: StateSnapshot) = synchronized(lock) {
        val current = loadRuleMapLocked(ruleId)
        if (slotKey in current) return@synchronized
        val next = LinkedHashMap(current)
        next[slotKey] = snapshot
        saveRuleMapLocked(ruleId, next)
    }

    /** Returns and clears all recorded auto-revert snapshots for [ruleId]. */
    fun consumeRuleSnapshots(ruleId: Long): Map<String, StateSnapshot> = synchronized(lock) {
        val current = loadRuleMapLocked(ruleId)
        memRuleSnaps.remove(ruleId)
        prefs?.edit()?.remove("$KEY_SNAP_PREFIX$ruleId")?.apply()
        current
    }

    fun clearRule(ruleId: Long) = synchronized(lock) {
        memActive.remove(ruleId)
        memRuleSnaps.remove(ruleId)
        prefs?.edit()?.remove("$KEY_ACTIVE_PREFIX$ruleId")?.remove("$KEY_SNAP_PREFIX$ruleId")?.apply()
    }

    fun saveNamed(key: String, snapshot: StateSnapshot) = synchronized(lock) {
        memNamed[key] = snapshot
        prefs?.edit()?.putString("$KEY_NAMED_PREFIX$key", RpcJson.encodeToString(StateSnapshot.serializer(), snapshot))?.apply()
    }

    fun loadNamed(key: String): StateSnapshot? = synchronized(lock) {
        memNamed[key]?.let { return@synchronized it }
        val raw = prefs?.getString("$KEY_NAMED_PREFIX$key", null) ?: return@synchronized null
        return@synchronized runCatching { RpcJson.decodeFromString(StateSnapshot.serializer(), raw) }
            .getOrNull()?.also { memNamed[key] = it }
    }

    private fun loadRuleMapLocked(ruleId: Long): LinkedHashMap<String, StateSnapshot> {
        memRuleSnaps[ruleId]?.let { return it }
        val raw = prefs?.getString("$KEY_SNAP_PREFIX$ruleId", null)
        val decoded = if (raw != null) {
            runCatching { LinkedHashMap(RpcJson.decodeFromString(mapSer, raw)) }.getOrElse { LinkedHashMap() }
        } else LinkedHashMap()
        memRuleSnaps[ruleId] = decoded
        return decoded
    }

    private fun saveRuleMapLocked(ruleId: Long, map: LinkedHashMap<String, StateSnapshot>) {
        memRuleSnaps[ruleId] = map
        prefs?.edit()?.putString("$KEY_SNAP_PREFIX$ruleId", RpcJson.encodeToString(mapSer, map))?.apply()
    }

    companion object {
        private const val PREFS_NAME = "dsh_routine_state"
        private const val KEY_ACTIVE_PREFIX = "active_"
        private const val KEY_SNAP_PREFIX = "snap_"
        private const val KEY_NAMED_PREFIX = "named_"
    }
}

object RoutineActions {
    fun slotAndSnapshot(context: Context, step: Step): Pair<String, StateSnapshot>? {
        val args = step.args
        return when (step.tool) {
            "volume_set" -> {
                val stream = args["stream"]?.jsonPrimitive?.contentOrNull ?: "music"
                captureCurrent(context, "volume", stream)?.let { "volume:$stream" to it }
            }
            "sound_mode" -> captureCurrent(context, "sound_mode")?.let { "sound_mode" to it }
            "dnd_set" -> captureCurrent(context, "dnd")?.let { "dnd" to it }
            "brightness_set" -> captureCurrent(context, "brightness")?.let { "brightness" to it }
            "flashlight" -> "flashlight" to StateSnapshot("flashlight", boolValue = false)
            "wifi_toggle" -> {
                val on = runCatching { context.getSystemService(WifiManager::class.java).isWifiEnabled }.getOrNull() ?: return null
                "wifi" to StateSnapshot("wifi", boolValue = on)
            }
            "bluetooth_toggle" -> {
                if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    return null
                }
                @SuppressLint("MissingPermission")
                val on = runCatching { context.getSystemService(BluetoothManager::class.java).adapter?.isEnabled }.getOrNull() ?: return null
                "bluetooth" to StateSnapshot("bluetooth", boolValue = on)
            }
            "mobile_data_toggle" -> {
                val on = runCatching { Settings.Global.getInt(context.contentResolver, "mobile_data", 1) == 1 }.getOrNull() ?: return null
                "mobile_data" to StateSnapshot("mobile_data", boolValue = on)
            }
            "system_toggle" -> {
                val feat = args["feature"]?.jsonPrimitive?.contentOrNull ?: return null
                captureCurrent(context, feat)?.let { "system:$feat" to it }
            }
            else -> null
        }
    }

    fun captureCurrent(context: Context, kind: String, stream: String? = null): StateSnapshot? = when (kind) {
        "volume" -> runCatching {
            val st = stream ?: "music"
            val audio = context.getSystemService(AudioManager::class.java)
            val s = streamOf(st)
            StateSnapshot("volume", stream = st, level = audio.getStreamVolume(s))
        }.getOrNull()
        "sound_mode" -> runCatching {
            val audio = context.getSystemService(AudioManager::class.java)
            val m = when (audio.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            }
            StateSnapshot("sound_mode", strValue = m)
        }.getOrNull()
        "dnd" -> runCatching {
            val filter = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
            StateSnapshot("dnd", level = filter)
        }.getOrNull()
        "brightness" -> runCatching {
            val cr = context.contentResolver
            val mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val raw = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            StateSnapshot("brightness", level = raw, boolValue = mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        }.getOrNull()
        "auto_rotate" -> runCatching {
            val on = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
            StateSnapshot("auto_rotate", boolValue = on)
        }.getOrNull()
        "screen_timeout" -> runCatching {
            val ms = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60_000)
            StateSnapshot("screen_timeout", level = ms)
        }.getOrNull()
        "dark_mode" -> runCatching {
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            StateSnapshot("dark_mode", boolValue = night)
        }.getOrNull()
        "power_save" -> runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            StateSnapshot("power_save", boolValue = pm.isPowerSaveMode)
        }.getOrNull()
        "nfc" -> runCatching {
            val adapter = NfcAdapter.getDefaultAdapter(context) ?: return@runCatching null
            StateSnapshot("nfc", boolValue = adapter.isEnabled)
        }.getOrNull()
        else -> null
    }

    /** Applies snapshots in safe order: normal sound_mode/dnd first so volume isn't unmuted/overwritten wrongly. */
    suspend fun restoreAll(
        context: Context,
        capabilities: CapabilityHub,
        shellGate: ShellGate,
        sessionId: String,
        snapshots: Collection<StateSnapshot>,
    ) {
        val sorted = snapshots.sortedBy { snap ->
            when (snap.kind) {
                "dnd" -> if (snap.level == NotificationManager.INTERRUPTION_FILTER_ALL) 0 else 2
                "sound_mode" -> if (snap.strValue == "normal") 0 else 2
                else -> 1
            }
        }
        for (snap in sorted) {
            runCatching { restoreOne(context, capabilities, shellGate, sessionId, snap) }
        }
    }

    suspend fun restoreOne(
        context: Context,
        capabilities: CapabilityHub,
        shellGate: ShellGate,
        sessionId: String,
        snap: StateSnapshot,
    ): Result<String> = when (snap.kind) {
        "volume" -> runCatching {
            val audio = context.getSystemService(AudioManager::class.java)
            val s = streamOf(snap.stream)
            val max = audio.getStreamMaxVolume(s)
            val lvl = (snap.level ?: 0).coerceIn(0, max)
            audio.setStreamVolume(s, lvl, 0)
            "Volume ${snap.stream} restored to $lvl/$max"
        }
        "sound_mode" -> {
            val mode = snap.strValue ?: "normal"
            val r = capabilities.invoke(buildJsonObject {
                put("tool", "sound_mode"); put("sessionId", sessionId); put("callId", UUID.randomUUID().toString())
                put("args", buildJsonObject { put("mode", mode) })
            })
            if (r.ok) Result.success("sound_mode restored to $mode") else Result.failure(IllegalStateException(r.errorMessage))
        }
        "dnd" -> runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            check(nm.isNotificationPolicyAccessGranted) { "Do Not Disturb access missing" }
            val filter = snap.level ?: NotificationManager.INTERRUPTION_FILTER_ALL
            nm.setInterruptionFilter(filter)
            "DND restored"
        }
        "brightness" -> runCatching {
            check(Settings.System.canWrite(context)) { "Modify system settings permission missing" }
            val cr = context.contentResolver
            val auto = snap.boolValue == true
            Settings.System.putInt(
                cr,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (auto) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            if (!auto && snap.level != null) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, snap.level.coerceIn(1, 255))
            }
            "Brightness restored"
        }
        "flashlight", "wifi", "bluetooth", "mobile_data" -> {
            val tool = when (snap.kind) {
                "flashlight" -> "flashlight"
                "wifi" -> "wifi_toggle"
                "bluetooth" -> "bluetooth_toggle"
                else -> "mobile_data_toggle"
            }
            val r = capabilities.invoke(buildJsonObject {
                put("tool", tool); put("sessionId", sessionId); put("callId", UUID.randomUUID().toString())
                put("args", buildJsonObject { put("on", snap.boolValue == true) })
            })
            if (r.ok) Result.success("$tool restored") else Result.failure(IllegalStateException(r.errorMessage))
        }
        "auto_rotate", "dark_mode", "power_save", "nfc" ->
            execSystemToggle(context, shellGate, snap.kind, on = snap.boolValue == true, seconds = null)
        "screen_timeout" ->
            execSystemToggle(context, shellGate, "screen_timeout", on = null, seconds = ((snap.level ?: 60_000) / 1000).coerceIn(15, 1800))
        else -> Result.failure(IllegalArgumentException("Unsupported snapshot kind: ${snap.kind}"))
    }

    suspend fun execSystemToggle(
        context: Context,
        shellGate: ShellGate,
        feature: String,
        on: Boolean?,
        seconds: Int?,
    ): Result<String> = when (feature) {
        "auto_rotate" -> runCatching {
            check(Settings.System.canWrite(context)) { "Modify system settings permission required for auto_rotate" }
            val flag = if (on == true) 1 else 0
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, flag)
            "auto_rotate=${flag == 1}"
        }
        "screen_timeout" -> runCatching {
            check(Settings.System.canWrite(context)) { "Modify system settings permission required for screen_timeout" }
            val sec = (seconds ?: 60).coerceIn(15, 1800)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, sec * 1000)
            "screen_timeout=${sec}s"
        }
        "dark_mode", "power_save", "nfc" -> runCatching {
            val shell = shellGate.shell
            check(shell.available) { "Root or Shizuku required for $feature (${shellGate.access.state.value.reason})" }
            val cmd = when (feature) {
                "dark_mode" -> "cmd uimode night ${if (on == true) "yes" else "no"}"
                "power_save" -> "cmd power set-mode ${if (on == true) 1 else 0}"
                else -> "svc nfc ${if (on == true) "enable" else "disable"}"
            }
            val res = shell.exec(cmd)
            check(res.code == 0) { res.output.ifBlank { "$cmd exited with ${res.code}" } }
            "$feature=${on == true}"
        }
        else -> Result.failure(IllegalArgumentException("Unknown system feature: $feature"))
    }

    @SuppressLint("MissingPermission")
    fun vibrateDevice(context: Context, ms: Long, repeat: Int) {
        val dur = ms.coerceIn(20L, 5_000L)
        val count = repeat.coerceIn(1, 10)
        val vib: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        if (vib == null || !vib.hasVibrator()) return
        if (count == 1) {
            vib.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            val timings = LongArray(count * 2) { idx -> if (idx % 2 == 0) dur else 180L }
            val amps = IntArray(count * 2) { idx -> if (idx % 2 == 0) VibrationEffect.DEFAULT_AMPLITUDE else 0 }
            vib.vibrate(VibrationEffect.createWaveform(timings, amps, -1))
        }
    }

    suspend fun speakText(context: Context, text: String): Result<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("empty speak text"))
        return withTimeoutOrNull(20_000L) {
            suspendCancellableCoroutine<Result<String>> { cont ->
                var tts: TextToSpeech? = null
                val uttId = "dsh_${UUID.randomUUID()}"
                val listener = object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == uttId) {
                            runCatching { tts?.shutdown() }
                            if (cont.isActive) cont.resume(Result.success("spoken"))
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == uttId) {
                            runCatching { tts?.shutdown() }
                            if (cont.isActive) cont.resume(Result.failure(IllegalStateException("TTS failed")))
                        }
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == uttId) {
                            runCatching { tts?.shutdown() }
                            if (cont.isActive) cont.resume(Result.failure(IllegalStateException("TTS error $errorCode")))
                        }
                    }
                }
                tts = TextToSpeech(context.applicationContext) { status ->
                    val engine = tts
                    if (status != TextToSpeech.SUCCESS || engine == null) {
                        runCatching { engine?.shutdown() }
                        if (cont.isActive) cont.resume(Result.failure(IllegalStateException("TTS init status=$status")))
                        return@TextToSpeech
                    }
                    val loc = Locale.getDefault()
                    val langRes = engine.isLanguageAvailable(loc)
                    if (langRes >= TextToSpeech.LANG_AVAILABLE) {
                        engine.language = loc
                    }
                    engine.setOnUtteranceProgressListener(listener)
                    val code = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, uttId)
                    if (code != TextToSpeech.SUCCESS) {
                        runCatching { engine.shutdown() }
                        if (cont.isActive) cont.resume(Result.failure(IllegalStateException("TTS speak failed ($code)")))
                    }
                }
                cont.invokeOnCancellation {
                    runCatching {
                        tts.stop()
                        tts.shutdown()
                    }
                }
            }
        } ?: Result.failure(IllegalStateException("TTS timed out"))
    }

    private fun streamOf(name: String?) = when (name) {
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "call" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }
}
