package io.github.mam15mon.dsh.nativeextra

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Base64
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.github.mam15mon.dsh.core.capability.*
import io.github.mam15mon.dsh.core.capability.tools.Images
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import io.github.mam15mon.dsh.core.diagnostics.screenTraceLabel
import io.github.mam15mon.dsh.service.FloatingBallService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.measureTimedValue

internal data class PrivilegedResult(val toolResult: ToolResult, val packageName: String?)

@Singleton
class PrivilegedScreen @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: PhoneShell,
    private val ocr: ScreenOcr,
    private val screenTrace: ScreenTraceLog,
) {
    private val lastPackageByDisplay = ConcurrentHashMap<Int, String>()

    suspend fun capture(display: Int) = capture(display, maxWidth = 1280)

    private suspend fun capture(display: Int, maxWidth: Int): Bitmap {
        val started = SystemClock.elapsedRealtime()
        var detail = "incomplete"
        try {
            val bitmap = if (display == 0) FloatingBallService.withoutOverlays { captureDisplay(display, maxWidth) }
            else captureDisplay(display, maxWidth)
            detail = "${bitmap.width}x${bitmap.height}"
            return bitmap
        } finally {
            screenTrace.recordStep("screenshot", SystemClock.elapsedRealtime() - started, "${shell.label} display=$display · $detail")
        }
    }

    private suspend fun captureDisplay(display: Int, maxWidth: Int): Bitmap {
        val bytes = withContext(Dispatchers.IO) {
            val svc = shell.service()
            if (display == 0) ParcelFileDescriptor.AutoCloseInputStream(svc.captureMain()).use { it.readBytes() }
            else svc.captureDisplay(display, maxWidth)
        } ?: error("No screenshot of display $display")
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("Invalid screenshot")
    }

    suspend fun invoke(name: String, args: JsonObject, call: CallContext, display: Int): ToolResult =
        invokeDetailed(name, args, call, display).toolResult

    internal suspend fun invokeDetailed(name: String, args: JsonObject, call: CallContext, display: Int): PrivilegedResult {
        if (name == "screen_capture") {
            val bitmap = capture(display)
            val toolResult = try { val image = Images.encode(bitmap)
                val metrics = DisplayMetrics()
                val dm = context.getSystemService(DisplayManager::class.java)
                val d = dm.getDisplay(display) ?: dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                @Suppress("DEPRECATION") d?.getRealMetrics(metrics)
                ToolResult.image(Images.MIME, Base64.encodeToString(image.bytes, Base64.NO_WRAP),
                    "${shell.label} · image ${image.width}x${image.height}; screen ${metrics.widthPixels}x${metrics.heightPixels}. Multiply image coordinates by ${metrics.widthPixels.toFloat() / image.width} for screen pixels.")
            } finally { bitmap.recycle() }
            return PrivilegedResult(toolResult, null)
        }
        val region = if (name == "screen_read") args.ocrRegion() else null
        val (response, duration) = measureTimedValue {
            withContext(Dispatchers.IO) { shell.service().screen(name, args.toString(), call.sessionId, display) }
        }
        val readMs = duration.inWholeMilliseconds
        if (name == "screen_wait") screenTrace.recordStep("page_load", readMs, "screen_wait ${shell.label} display=$display")
        val result = JSONObject(response)
        val packageName = result.optString("packageName").takeIf { it.isNotBlank() }
        if (!result.getBoolean("ok")) return PrivilegedResult(ToolResult.error(result.optString("code").ifBlank { "device_screen_failed" }, result.getString("text")), packageName)
        if (packageName != null) {
            lastPackageByDisplay.compute(display) { _, previous ->
                if (previous != packageName) {
                    val pm = context.packageManager
                    screenTrace.recordAppSwitch(previous, packageName, previous?.let(pm::screenTraceLabel),
                        pm.screenTraceLabel(packageName), source = "screen_read")
                }
                packageName
            }
        }
        val tree = "${shell.label} · ${result.getString("text")}"
        val readSummary = if (name == "screen_read") "\n(read ${readMs}ms)" else ""
        val text = tree + ocrSection(name, args, result, screenTrace, capture = { maxWidth -> capture(display, maxWidth) },
            recognize = ocr::read, region = region) + readSummary
        return PrivilegedResult(ToolResult.text(text).withOutcome(
            if (name == "screen_read") ActionOutcome.ReadChanged else if (name == "screen_wait") null
            else if (result.optBoolean("unchanged")) ActionOutcome.NoEffect else ActionOutcome.Effective,
            result.optInt("fingerprint")), packageName)
    }

    companion object {
        internal suspend fun ocrSection(
            name: String,
            args: JsonObject,
            result: JSONObject,
            screenTrace: ScreenTraceLog,
            capture: suspend (maxWidth: Int) -> Bitmap,
            recognize: suspend (Bitmap, OcrRegion?) -> List<OcrLine>,
            region: OcrRegion? = if (name == "screen_read") args.ocrRegion() else null,
        ): String {
            if (name != "screen_read") return ""
            val forceOcr = args.bool("ocr") == true || region != null
            if (!forceOcr && result.optInt("readable", Int.MAX_VALUE) >= ScreenOcr.SPARSE) return ""
            val (lines, timing) = try {
                val (bitmap, captureTime) = measureTimedValue { capture(0) } // Use screen pixels on virtual displays, too.
                try {
                    val (recognition, ocrTime) = measureTimedValue { runCatching { recognize(bitmap, region) } }
                    val ocrMs = ocrTime.inWholeMilliseconds
                    val detail = recognition.getOrNull()?.let { "${it.size} lines" } ?: "failed"
                    screenTrace.recordStep("ocr", ocrMs, region?.let { "${it.label} · $detail" } ?: detail)
                    recognition.getOrThrow() to "screenshot ${captureTime.inWholeMilliseconds}ms, ocr ${ocrMs}ms"
                } finally { bitmap.recycle() }
            } catch (e: Exception) {
                if (forceOcr || e is CancellationException) throw e
                return ""
            }
            val regionLabel = region?.let { ", ${it.label}" } ?: ""
            return "\nRecognized text (use screen-pixel coordinates to tap$regionLabel · $timing):\n" +
                lines.joinToString("\n") { "${it.text} @${it.x},${it.y}" }
        }
    }
}
