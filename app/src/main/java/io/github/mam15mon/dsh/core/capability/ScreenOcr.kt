package io.github.mam15mon.dsh.core.capability

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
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
class ScreenOcr @Inject constructor() {
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    /** Lines top to bottom, then left to right. [bitmap] is in screen pixels. */
    suspend fun read(bitmap: Bitmap, region: OcrRegion? = null): List<OcrLine> = read(bitmap, region) { input ->
        recognizer.process(InputImage.fromBitmap(input, 0)).continueWith(directExecutor) { task ->
            task.result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                val box = l.boundingBox ?: return@mapNotNull null
                l.text.trim().takeIf { it.isNotEmpty() }?.let { OcrLine(it, box.centerX(), box.centerY()) }
            }
        }
    }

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

    companion object {
        private val directExecutor = Executor { it.run() }

        /** Lines whose centres are this close vertically count as one row when sorting. */
        private const val ROW_PX = 24

        /** Fewer readable elements than this: the tree is not enough, recognize the screenshot too. */
        const val SPARSE = 4

        fun render(lines: List<OcrLine>): String = lines.withIndex().joinToString("") { (i, l) -> "[t${i + 1}] \"${l.text}\" @${l.x},${l.y}\n" }
    }
}
