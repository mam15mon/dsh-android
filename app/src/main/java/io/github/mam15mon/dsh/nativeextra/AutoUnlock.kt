package io.github.mam15mon.dsh.nativeextra

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.core.capability.LockState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

data class AutoUnlockConfig(
    val enabled: Boolean,
    val hasPin: Boolean,
    val autoRelock: Boolean,
)

/**
 * Unlocks a PIN-protected phone on demand via Root/Shizuku when a task needs the screen,
 * and locks it back once all runs finish (only when this class performed the unlock).
 * The PIN is encrypted with an Android Keystore AES-GCM key and never logged.
 */
@Singleton
class AutoUnlock @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: PhoneShell,
    private val lock: LockState,
) {
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _config = MutableStateFlow(readConfig())
    val config: StateFlow<AutoUnlockConfig> = _config.asStateFlow()

    @Volatile private var autoUnlockedByUs = false
    @Volatile private var relockJob: Job? = null

    val isReady: Boolean
        get() = _config.value.let { it.enabled && it.hasPin } && shell.available

    private fun readConfig(): AutoUnlockConfig = AutoUnlockConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        hasPin = !prefs.getString(KEY_PIN_CT, null).isNullOrEmpty() && !prefs.getString(KEY_PIN_IV, null).isNullOrEmpty(),
        autoRelock = prefs.getBoolean(KEY_AUTO_RELOCK, true),
    )

    private fun publish() {
        _config.value = readConfig()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        publish()
    }

    fun setAutoRelock(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_RELOCK, enabled).apply()
        if (!enabled) cancelRelock()
        publish()
    }

    fun savePin(pin: String): Boolean {
        if (!isValidPin(pin)) return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ct = cipher.doFinal(pin.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            prefs.edit()
                .putString(KEY_PIN_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_PIN_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .putBoolean(KEY_ENABLED, true)
                .apply()
            publish()
            true
        }.onFailure { Log.w(TAG, "Failed to encrypt PIN", it) }.getOrDefault(false)
    }

    fun clearPin() {
        prefs.edit()
            .remove(KEY_PIN_CT)
            .remove(KEY_PIN_IV)
            .putBoolean(KEY_ENABLED, false)
            .apply()
        autoUnlockedByUs = false
        cancelRelock()
        publish()
    }

    private fun loadPin(): String? = runCatching {
        val ctB64 = prefs.getString(KEY_PIN_CT, null) ?: return null
        val ivB64 = prefs.getString(KEY_PIN_IV, null) ?: return null
        val key = getExistingKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, Base64.decode(ivB64, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8).takeIf(::isValidPin)
    }.onFailure { Log.w(TAG, "Failed to decrypt PIN", it) }.getOrNull()

    /**
     * Attempts to wake and unlock the device using the stored PIN.
     * Returns true if the phone is unlocked afterwards, false otherwise.
     */
    suspend fun tryUnlock(): Boolean = mutex.withLock {
        cancelRelock()
        if (!lock.isLocked) return@withLock true
        if (!isReady) return@withLock false
        val pin = loadPin() ?: return@withLock false

        return@withLock runCatching {
            shell.exec("input keyevent 224", 5_000) // KEYCODE_WAKEUP
            delay(400)
            if (!lock.isLocked) {
                autoUnlockedByUs = true
                return@runCatching true
            }
            shell.exec("wm dismiss-keyguard", 5_000)
            delay(500)
            if (!lock.isLocked) {
                autoUnlockedByUs = true
                return@runCatching true
            }
            var xml = dumpKeyguardUi()
            findPinSwitchTarget(xml)?.let { (x, y) ->
                shell.exec("input tap $x $y", 5_000)
                delay(500)
                xml = dumpKeyguardUi()
            }
            val coords = findPinKeyCoords(xml)
            if (pin.all { it in coords }) {
                val taps = pin.map { digit ->
                    val (x, y) = coords.getValue(digit)
                    "input tap $x $y"
                }.joinToString("; sleep 0.08; ")
                shell.exec(taps, 5_000)
            } else {
                val keys = pinKeyEvents(pin).joinToString(" ")
                shell.exec("input keyevent $keys", 5_000)
            }
            delay(450)
            if (lock.isLocked) {
                shell.exec("input keyevent 66", 5_000) // KEYCODE_ENTER
            }
            val ok = waitUnlocked(2_500)
            if (ok) {
                autoUnlockedByUs = true
                Log.i(TAG, "Auto-unlock succeeded")
            } else {
                Log.w(TAG, "Auto-unlock did not dismiss keyguard")
            }
            ok
        }.onFailure { Log.w(TAG, "Auto-unlock failed") }.getOrDefault(false)
    }

    private suspend fun dumpKeyguardUi(): String = shell.exec(
        "uiautomator dump /data/local/tmp/dsh_unlock.xml >/dev/null 2>&1 && cat /data/local/tmp/dsh_unlock.xml; rm -f /data/local/tmp/dsh_unlock.xml",
        8_000,
    ).output

    /** Called whenever a session or tool run becomes active so a pending relock is cancelled. */
    fun onBusy() {
        cancelRelock()
    }

    /**
     * Schedules locking the screen after [delayMs] when this class unlocked the device,
     * auto-relock is enabled, and [stillIdle] still returns true at execution time.
     */
    fun scheduleRelock(delayMs: Long = 1_500L, stillIdle: () -> Boolean) {
        if (!autoUnlockedByUs || !_config.value.autoRelock) return
        cancelRelock()
        relockJob = scope.launch {
            delay(delayMs)
            mutex.withLock {
                if (!autoUnlockedByUs || !_config.value.autoRelock || !stillIdle()) return@withLock
                if (!lock.isLocked && shell.available) {
                    runCatching { shell.exec("input keyevent 223", 5_000) } // KEYCODE_SLEEP
                        .onSuccess { Log.i(TAG, "Auto-relocked screen after task completion") }
                        .onFailure { Log.w(TAG, "Auto-relock failed", it) }
                }
                autoUnlockedByUs = false
            }
        }
    }

    /** Self-test triggered from settings: locks screen briefly, then runs [tryUnlock]. */
    suspend fun testUnlockRoundTrip(): Result<Boolean> {
        if (!isReady) return Result.failure(IllegalStateException("请先保存数字 PIN 并开启自动解锁"))
        return runCatching {
            shell.exec("input keyevent 223", 5_000) // KEYCODE_SLEEP
            delay(1_200)
            val unlocked = tryUnlock()
            autoUnlockedByUs = false
            unlocked
        }
    }

    private fun cancelRelock() {
        relockJob?.cancel()
        relockJob = null
    }

    private suspend fun waitUnlocked(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!lock.isLocked) return true
            delay(150)
        }
        return !lock.isLocked
    }

    private fun getExistingKey(): SecretKey? {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        return (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val TAG = "AutoUnlock"
        private const val PREFS = "auto_unlock"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_AUTO_RELOCK = "auto_relock"
        private const val KEY_PIN_CT = "pin_ct"
        private const val KEY_PIN_IV = "pin_iv"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "dsh_auto_unlock_pin"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        private val nodePattern = Regex("<node\\b[^>]*>")
        private val boundsPattern = Regex("bounds=\"\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]\"")

        private fun nodeCenter(node: String): Pair<Int, Int>? {
            val match = boundsPattern.find(node) ?: return null
            val values = match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
            return ((values[0].toLong() + values[2]) / 2).toInt() to
                ((values[1].toLong() + values[3]) / 2).toInt()
        }

        fun findPinSwitchTarget(xml: String): Pair<Int, Int>? {
            val target = Regex("(?:resource-id=\"[^\"]*:id/pin_button\"|(?:text|content-desc)=\"(?:密码解锁|使用密码|Use PIN|Use password)\")")
            return nodePattern.findAll(xml).mapNotNull { node ->
                if (target.containsMatchIn(node.value)) nodeCenter(node.value) else null
            }.firstOrNull()
        }

        fun findPinKeyCoords(xml: String): Map<Char, Pair<Int, Int>> {
            val key = Regex("resource-id=\"[^\"]*:id/key([0-9])\"")
            return nodePattern.findAll(xml).mapNotNull { node ->
                val digit = key.find(node.value)?.groupValues?.get(1)?.first() ?: return@mapNotNull null
                val center = nodeCenter(node.value) ?: return@mapNotNull null
                digit to center
            }.toMap()
        }

        fun isValidPin(pin: String): Boolean = pin.length in 4..16 && pin.all { it in '0'..'9' }

        fun pinKeyEvents(pin: String): List<Int> {
            require(isValidPin(pin)) { "PIN must be 4-16 digits" }
            return pin.map { 7 + (it - '0') } // KeyEvent.KEYCODE_0 == 7 .. KEYCODE_9 == 16
        }
    }
}
