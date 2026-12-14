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
import io.github.mam15mon.dsh.core.platform.IShellService
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import io.github.mam15mon.dsh.core.diagnostics.screenTraceLabel
import io.github.mam15mon.dsh.service.FloatingBallService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import io.github.mam15mon.dsh.core.capability.tools.ScreenNodeId
import javax.inject.Inject
import javax.inject.Singleton

internal data class PrivilegedResult(val toolResult: ToolResult, val packageName: String?)

/** OCR and service binding can both suspend before a write reaches Binder. */
internal suspend fun dispatchPrivileged(call: CallContext, canWrite: () -> Boolean, send: () -> String): String? {
    call.checkRun()
    return if (canWrite()) send() else null
}

@Singleton
class PrivilegedScreen @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: PhoneShell,
    private val ocr: ScreenOcr,
    private val screenTrace: ScreenTraceLog,
) {
    private val lastPackageByDisplay = ConcurrentHashMap<Int, String>()
    private val states = ConcurrentHashMap<String, ScreenState>()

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

    internal suspend fun invokeDetailed(
        name: String, args: JsonObject, call: CallContext, display: Int, canWrite: () -> Boolean = { true },
    ): PrivilegedResult {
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
        val request = ScreenRequest(name, args, call.boundDisplayId != null)
        val session = call.sessionId.substringBefore('/')
        val state = states.getOrPut("$session|$display") { ScreenState() }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(DisplayManager::class.java).getDisplay(display)?.getRealMetrics(metrics)
        val info = ScreenInfo(display, metrics.widthPixels.takeIf { it > 0 }, metrics.heightPixels.takeIf { it > 0 })

        // Reuse the binder that produced this frame. Metadata must never start a second service.
        lateinit var source: IShellService
        suspend fun tasks() = withContext(Dispatchers.IO) {
            runCatching { TaskRow.parse(source.tasks()) }.getOrDefault(emptyList())
        }

        suspend fun read(): Frame {
            val data = withContext(Dispatchers.IO) {
                source = shell.service()
                JSONObject(source.screen("screen_read", JSONObject().put("_frame", true).toString(), session, display))
            }
            check(data.getBoolean("ok")) { data.optString("text") }
            val compressed = Base64.decode(data.getString("frame"), Base64.NO_WRAP)
            val frame = GZIPInputStream(compressed.inputStream()).bufferedReader().use { Json.decodeFromString<Frame>(it.readText()) }
            val packageName = frame.packageName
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
            return frame
        }
        suspend fun recognize(f: Frame) = ocr.observe(args, f, screenTrace) { capture(display, 0) }
        if (request.read || request.wait) {
            var pkg: String? = null
            val started = SystemClock.elapsedRealtime()
            val result = state.observe(request, info, {
                read().also {
                    pkg = it.packageName
                    if (call.boundDisplayId != null && request.read) call.batchFrame = it
                }
            }, ::recognize, ::tasks)
            screenTrace.recordStep(if (request.wait) "page_load" else "read", SystemClock.elapsedRealtime() - started,
                "$name ${shell.label} display=$display · ${result.errorCode ?: "ok"}")
            return PrivilegedResult(result, pkg)
        }

        val before = read()
        call.checkBatchFrame(before)
        val params = JSONObject(args.toString()).put("_seq", before.seq).put("_page", before.pageVersion)

        if (name == "screen_tap") {
            val id = args.optStr("node")?.let(StableIds::normalize)
            val text = args.optStr("text")
            if (id != null && ScreenNodeId.isText(id) || id == null && text != null && before.textIndex(text) == null) {
                val fresh = ocr.observe(ScreenOcr.forTarget(args), before, screenTrace) { capture(display, 0) }
                val line = state.freshLine(before, id, text, fresh.lines)
                params.remove("node")
                params.remove("text")
                params.put("x", line.x).put("y", line.y)
            }
        }
        val sent = withContext(Dispatchers.IO) {
            val service = shell.service()
            dispatchPrivileged(call, canWrite) {
                service.screen(name, params.put("_frame", true).put("_batch", call.boundDisplayId != null).toString(), session, display)
            }?.let(::JSONObject)
        } ?: return PrivilegedResult(ToolResult.error("screen_changed", "Display unavailable or taken over")
            .prependText(info.action(before, false, null, null).toString()), before.packageName)
        if (!sent.getBoolean("ok")) {
            val acknowledged = if (sent.isNull("action_sent")) null else sent.getBoolean("action_sent")
            val meta = info.action(before, acknowledged, null, null)
            return PrivilegedResult(ToolResult.error(sent.optString("code").ifBlank { "device_screen_failed" }, "$meta\n${sent.getString("text")}"), before.packageName)
        }
        return try {
            val started = SystemClock.elapsedRealtime()
            val (after, stable, recognized) = state.settledFrame(before, request, ::recognize, ::read)
            screenTrace.recordStep("page_load", SystemClock.elapsedRealtime() - started, "after $name ${shell.label} display=$display")
            val title = sent.getString("text") + if (after.packageName != null && after.packageName != before.packageName)
                "\nEffect: switched to ${after.packageName} (${after.packageName})." else ""
            val result = state.result(request, info.copy(tasks = tasks()), after, recognized, before, title, stable)
            PrivilegedResult(result, after.packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val meta = info.action(null, true, null, null)
            PrivilegedResult(ToolResult.error("verification_failed", "$meta\nAction sent; read screen before continuing"), null)
        }
    }
}
