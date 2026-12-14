package io.github.mam15mon.dsh.core.capability

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognized line with its centre in screen pixels (tappable as `t<n>`). */
data class OcrLine(val text: String, val x: Int, val y: Int)

data class OcrRegion(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun toClampedRect(bitmapWidth: Int, bitmapHeight: Int): Rect? {
        if (width <= 0 || height <= 0) return null
        val left = x.coerceAtLeast(0)
        val top = y.coerceAtLeast(0)
        val right = minOf(x.toLong() + width, bitmapWidth.toLong()).toInt()
        val bottom = minOf(y.toLong() + height, bitmapHeight.toLong()).toInt()
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    internal val label get() = "region $x,$y ${width}x$height"
}

internal fun JsonObject.ocrRegion(): OcrRegion? {
    if (bool("ocr") == false) return null
    val keys = listOf("ocrX", "ocrY", "ocrWidth", "ocrHeight")
    if (keys.none { it in this }) return null
    if (!keys.all { it in this }) throw InvalidArgsException("Provide ocrX, ocrY, ocrWidth and ocrHeight together")
    val (x, y, width, height) = keys.map { key ->
        (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: throw InvalidArgsException("$key must be an integer in screen pixels")
    }
    if (width <= 0 || height <= 0) throw InvalidArgsException("ocrWidth and ocrHeight must be positive")
    return OcrRegion(x, y, width, height)
}

/**
 * On-device text recognition (ML Kit, bundled Chinese model, which also reads Latin script) for
 * screens whose accessibility tree has little text: custom-drawn UIs, Flutter, games, opaque WebViews.
 */
@Singleton
class ScreenOcr internal constructor(private val recognize: (Bitmap) -> Task<List<OcrLine>>) {
    @Inject constructor() : this(::recognizeText)

    /** Lines top to bottom, then left to right. [bitmap] is in screen pixels. */
    suspend fun read(bitmap: Bitmap, region: OcrRegion? = null): List<OcrLine> = read(bitmap, region, recognize)

    internal suspend fun read(
        bitmap: Bitmap,
        region: OcrRegion?,
        recognize: (Bitmap) -> Task<List<OcrLine>>,
    ): List<OcrLine> {
        val rect = region?.let {
            it.toClampedRect(bitmap.width, bitmap.height)
                ?: throw InvalidArgsException("OCR ${it.label} has no pixels inside the ${bitmap.width}x${bitmap.height} screenshot")
        }
        val input = if (rect == null || (rect.width() == bitmap.width && rect.height() == bitmap.height)) bitmap
            else Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height())
        val task = try {
            recognize(input)
        } catch (e: Throwable) {
            if (input !== bitmap) input.recycle()
            throw e
        }
        val lines = suspendCancellableCoroutine { cont ->
            task.addOnCompleteListener(directExecutor) { completed ->
                // ML Kit can still be using the cropped bitmap after the caller cancels.
                if (input !== bitmap) input.recycle()
                if (!cont.isActive) return@addOnCompleteListener
                val failure = completed.exception
                when {
                    failure != null -> cont.resumeWithException(failure)
                    completed.isCanceled -> cont.cancel()
                    else -> cont.resume(completed.result)
                }
            }
        }
        val screenLines = if (rect == null || (rect.left == 0 && rect.top == 0)) lines
            else lines.map { it.copy(x = it.x + rect.left, y = it.y + rect.top) }
        return screenLines.sortedWith(compareBy({ it.y / ROW_PX }, { it.x }))
    }

    internal suspend fun observe(
        args: JsonObject, frame: Frame, trace: ScreenTraceLog,
        recognizeLines: (Bitmap) -> Task<List<OcrLine>> = recognize, capture: suspend () -> Bitmap?,
    ): Recognition {
        val region = region(args)
        if (region == null && !enabled(args, frame.readableCount)) return Recognition()
        if (!frame.safeForOcr) return Recognition(error = "Recognition skipped on a sensitive or incomplete screen")
        return try {
            val (shot, captureTime) = measureTimedValue { capture() }
            val bitmap = shot ?: return Recognition(error = "No screenshot available")
            try {
                val (result, duration) = measureTimedValue { runCatching { read(bitmap, region, recognizeLines) } }
                val detail = result.getOrNull()?.let { "${it.size} lines" } ?: "failed"
                val label = region?.let { "${it.label} · " }.orEmpty()
                trace.recordStep("ocr", duration.inWholeMilliseconds, label + detail)
                Recognition(result.getOrThrow(), timing = "${label}screenshot ${captureTime.inWholeMilliseconds}ms, ocr ${duration.inWholeMilliseconds}ms")
            } finally { bitmap.recycle() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidArgsException) {
            throw e
        } catch (_: Exception) {
            Recognition(error = "Text recognition unavailable")
        }
    }

    companion object {
        private val directExecutor = Executor { it.run() }

        private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

        private fun recognizeText(input: Bitmap): Task<List<OcrLine>> =
            recognizer.process(InputImage.fromBitmap(input, 0)).continueWith(directExecutor) { task ->
                task.result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                    val box = l.boundingBox ?: return@mapNotNull null
                    l.text.trim().takeIf { it.isNotEmpty() }?.let { OcrLine(it, box.centerX(), box.centerY()) }
                }
            }

        internal fun forTarget(args: JsonObject): JsonObject =
            if (args.bool("ocr") == false) args else JsonObject(args + ("ocr" to JsonPrimitive(true)))

        internal fun enabled(args: JsonObject, readable: Int) = args.bool("ocr") ?: (readable < SPARSE)

        internal fun region(args: JsonObject): OcrRegion? {
            if (args.bool("ocr") == false) return null
            args.ocrRegion()?.let { return it }
            val raw = args["ocr_region"] ?: return null
            val r = raw as? JsonObject ?: throw InvalidArgsException("ocr_region must be a rectangle")
            val box = listOf("left", "top", "right", "bottom").map { r.int(it) ?: throw InvalidArgsException("Invalid ocr_region") }
            if (box[0] < 0 || box[1] < 0 || box[2] <= box[0] || box[3] <= box[1])
                throw InvalidArgsException("Invalid ocr_region")
            return OcrRegion(box[0], box[1], box[2] - box[0], box[3] - box[1])
        }

        /** Lines whose centres are this close vertically count as one row when sorting. */
        private const val ROW_PX = 24

        /** Fewer readable elements than this: the tree is not enough, recognize the screenshot too. */
        const val SPARSE = 4
    }
}

internal data class Recognition(
    val lines: List<OcrLine> = emptyList(), val error: String? = null, val timing: String? = null,
    /** Matching screenshots bracketed by fresh, stable post-write trees. */
    val verified: Boolean = false,
)
