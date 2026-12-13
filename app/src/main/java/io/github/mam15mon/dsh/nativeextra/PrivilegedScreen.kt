package io.github.mam15mon.dsh.nativeextra

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Base64
import android.os.ParcelFileDescriptor
import io.github.mam15mon.dsh.core.capability.*
import io.github.mam15mon.dsh.core.capability.tools.Images
import io.github.mam15mon.dsh.service.FloatingBallService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

internal data class PrivilegedResult(val toolResult: ToolResult, val packageName: String?)

@Singleton
class PrivilegedScreen @Inject constructor(@ApplicationContext private val context: Context, private val shell: PhoneShell, private val ocr: ScreenOcr) {
    private val states = ConcurrentHashMap<String, ScreenState>()

    suspend fun capture(display: Int) = capture(display, maxWidth = 1280)

    private suspend fun capture(display: Int, maxWidth: Int): Bitmap =
        if (display == 0) FloatingBallService.withoutOverlays { captureDisplay(display, maxWidth) }
        else captureDisplay(display, maxWidth)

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
        val request = ScreenRequest(name, args)
        val session = call.sessionId.substringBefore('/')
        val state = states.getOrPut("$session|$display") { ScreenState() }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(DisplayManager::class.java).getDisplay(display)?.getRealMetrics(metrics)
        val info = ScreenInfo(display, metrics.widthPixels.takeIf { it > 0 }, metrics.heightPixels.takeIf { it > 0 })

        suspend fun rpc(method: String, params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
            JSONObject(shell.service().screen(method, params.put("_frame", true).toString(), session, display))
        }
        suspend fun read(): Frame {
            val data = rpc("screen_read", JSONObject())
            check(data.getBoolean("ok")) { data.optString("text") }
            val compressed = Base64.decode(data.getString("frame"), Base64.NO_WRAP)
            return GZIPInputStream(compressed.inputStream()).bufferedReader().use { Json.decodeFromString<Frame>(it.readText()) }
        }
        suspend fun recognize(f: Frame) = ocr.observe(args, f) { capture(display, 0) }
        if (request.read || request.wait) {
            var pkg: String? = null
            val result = state.observe(request, info, { read().also { pkg = it.packageName } }, ::recognize)
            return PrivilegedResult(result, pkg)
        }

        val before = read()
        val params = JSONObject(args.toString()).put("_seq", before.seq).put("_page", before.pageVersion)
            .put("_fingerprint", before.fingerprint).put("_layout", before.elements.hashCode())
        if (name == "screen_tap") {
            val id = args.optStr("node")?.let(StableIds::normalize)
            val text = args.optStr("text")
            if (id?.startsWith("t") == true || id == null && text != null && before.textIndex(text) == null) {
                val line = state.freshLine(before, id, text, recognize(before).lines)
                params.remove("node")
                params.remove("text")
                params.put("x", line.x).put("y", line.y)
            }
        }
        val sent = rpc(name, params)
        if (!sent.getBoolean("ok")) {
            val acknowledged = if (sent.isNull("action_sent")) null else sent.getBoolean("action_sent")
            val meta = info.action(before, acknowledged, null, null)
            return PrivilegedResult(ToolResult.error("device_screen_failed", "$meta\n${sent.getString("text")}"), before.packageName)
        }
        return try {
            val (after, stable) = settledFrame(name, ::read)
            val result = state.result(request, info, after, recognize(after), before, sent.getString("text"), stable)
            PrivilegedResult(result, after.packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val meta = info.action(null, true, null, null)
            PrivilegedResult(ToolResult.error("verification_failed", "$meta\nAction sent; read screen before continuing"), null)
        }
    }

    companion object {
        internal suspend fun ocrSection(
            name: String,
            args: JsonObject,
            result: JSONObject,
            capture: suspend (maxWidth: Int) -> Bitmap,
            recognize: suspend (Bitmap) -> List<OcrLine>,
        ): String {
            if (name != "screen_read") return ""
            val forceOcr = args.bool("ocr") == true
            if (!ScreenOcr.enabled(args, result.optInt("readable", Int.MAX_VALUE))) return ""
            val lines = try {
                ScreenOcr.recognize(capture(0), args, recognize)
            } catch (e: Exception) {
                if (forceOcr || e is CancellationException) throw e
                return ""
            }
            return "\nRecognized text (use screen-pixel coordinates to tap):\n" +
                lines.joinToString("\n") { "${it.text} @${it.x},${it.y}" }
        }
    }
}
