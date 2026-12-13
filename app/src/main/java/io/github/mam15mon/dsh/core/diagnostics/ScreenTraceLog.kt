package io.github.mam15mon.dsh.core.diagnostics

import android.content.pm.PackageManager
import android.util.Log
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ScreenTraceLog @Inject constructor() {
    private val timestamp = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
    private val lines = ArrayDeque<String>(CAPACITY)

    fun recordStep(stage: String, durationMs: Long, detail: String? = null) {
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        record("$stage ${durationMs}ms$suffix")
    }

    fun recordAppSwitch(fromPackage: String?, toPackage: String, fromLabel: String? = null, toLabel: String? = null, source: String) {
        record("app_switch ${app(fromPackage, fromLabel)} → ${app(toPackage, toLabel)} · source=$source")
    }

    /** The latest entries in chronological order. */
    @Synchronized
    fun recentLines(limit: Int = 40): List<String> = lines.takeLast(limit.coerceIn(0, CAPACITY))

    @Synchronized
    private fun record(message: String) {
        val line = "${LocalTime.now().format(timestamp)} $message".replace('\n', ' ').replace('\r', ' ')
        if (lines.size == CAPACITY) lines.removeFirst()
        lines.addLast(line)
        Log.i("ScreenTrace", line)
    }

    private fun app(pkg: String?, label: String?): String = when {
        pkg == null -> "unknown"
        label.isNullOrBlank() || label == pkg -> pkg
        else -> "$label ($pkg)"
    }

    private companion object {
        const val CAPACITY = 120
    }
}

internal fun PackageManager.screenTraceLabel(pkg: String): String? = try {
    getApplicationLabel(getApplicationInfo(pkg, 0)).toString()
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: SecurityException) {
    null
}
