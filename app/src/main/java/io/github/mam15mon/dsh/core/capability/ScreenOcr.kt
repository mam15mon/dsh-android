package io.github.mam15mon.dsh.core.capability

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognized line with its centre in screen pixels (tappable as `t<n>`). */
data class OcrLine(val text: String, val x: Int, val y: Int)

/**
 * On-device text recognition (ML Kit, bundled Chinese model, which also reads Latin script) for
 * screens whose accessibility tree has little text: custom-drawn UIs, Flutter, games, opaque WebViews.
 */
@Singleton
class ScreenOcr @Inject constructor() {
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    /** Lines top to bottom, then left to right. [bitmap] is in screen pixels. */
    suspend fun read(bitmap: Bitmap): List<OcrLine> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                .addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
        }
        return result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
            val box = l.boundingBox ?: return@mapNotNull null
            l.text.trim().takeIf { it.isNotEmpty() }?.let { OcrLine(it, box.centerX(), box.centerY()) }
        }.sortedWith(compareBy({ it.y / ROW_PX }, { it.x }))
    }

    internal suspend fun observe(args: JsonObject, frame: Frame, capture: suspend () -> Bitmap?): Recognition {
        if (!enabled(args, frame.readableCount)) return Recognition()
        if (!frame.safeForOcr) return Recognition(error = "Recognition skipped on a sensitive screen")
        return try {
            val bitmap = capture() ?: return Recognition(error = "No screenshot available")
            Recognition(recognize(bitmap, args, ::read))
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidArgsException) {
            throw e
        } catch (_: Exception) {
            Recognition(error = "Text recognition unavailable")
        }
    }

    companion object {
        internal fun forTarget(args: JsonObject): JsonObject =
            if (args.bool("ocr") == false) args else JsonObject(args + ("ocr" to JsonPrimitive(true)))

        internal fun enabled(args: JsonObject, readable: Int) = args.bool("ocr") ?: (readable < SPARSE)

        internal fun region(args: JsonObject): List<Int>? {
            if (args.bool("ocr") == false) return null
            val raw = args["ocr_region"] ?: return null
            val r = raw as? JsonObject ?: throw InvalidArgsException("ocr_region must be a rectangle")
            val box = listOf("left", "top", "right", "bottom").map { r.int(it) ?: throw InvalidArgsException("Invalid ocr_region") }
            if (box[0] < 0 || box[1] < 0 || box[2] <= box[0] || box[3] <= box[1])
                throw InvalidArgsException("Invalid ocr_region")
            return box
        }

        internal suspend fun recognize(bitmap: Bitmap, args: JsonObject, read: suspend (Bitmap) -> List<OcrLine>): List<OcrLine> {
            try {
                val (l, t, r, b) = region(args) ?: return read(bitmap)
                if (r > bitmap.width || b > bitmap.height) throw InvalidArgsException("ocr_region outside screen")
                val crop = Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
                return try { read(crop).map { it.copy(x = it.x + l, y = it.y + t) } }
                finally { if (crop !== bitmap) crop.recycle() }
            } finally { bitmap.recycle() }
        }

        /** Lines whose centres are this close vertically count as one row when sorting. */
        private const val ROW_PX = 24

        /** Fewer readable elements than this: the tree is not enough, recognize the screenshot too. */
        const val SPARSE = 4

        fun render(lines: List<OcrLine>): String = lines.withIndex().joinToString("") { (i, l) -> "[t${i + 1}] \"${l.text}\" @${l.x},${l.y}\n" }
    }
}

internal data class Recognition(val lines: List<OcrLine> = emptyList(), val error: String? = null)
