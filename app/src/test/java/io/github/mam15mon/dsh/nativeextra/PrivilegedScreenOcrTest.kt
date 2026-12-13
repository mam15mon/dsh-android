package io.github.mam15mon.dsh.nativeextra

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mam15mon.dsh.core.capability.withNodeContent
import io.github.mam15mon.dsh.core.capability.Frame
import io.github.mam15mon.dsh.core.capability.OcrLine
import io.github.mam15mon.dsh.core.capability.UiElement
import io.github.mam15mon.dsh.core.capability.InvalidArgsException
import com.google.android.gms.tasks.Tasks
import io.github.mam15mon.dsh.core.capability.ScreenOcr
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class PrivilegedScreenOcrTest {
    private val ocr = ScreenOcr()
    private val screenTrace = ScreenTraceLog()
    private fun tree(count: Int) = Frame(1, "app", List(count) { UiElement("Text", "$it", null, null, 0, 0) }, List(count) { "e$it" })
    private val auto = JsonObject(emptyMap())
    private val force = buildJsonObject { put("ocr", true) }

    @Test fun sparseTreeUsesFullResolutionAndReportsScreenCoordinates() = runBlocking {
        val bitmap = Bitmap.createBitmap(1600, 1, Bitmap.Config.ARGB_8888)
        val result = ocr.observe(auto, tree(ScreenOcr.SPARSE - 1), screenTrace, {
            assertSame(bitmap, it)
            Tasks.forResult(listOf(OcrLine("Search", 1440, 0)))
        }) { bitmap }
        assertEquals(1440, result.lines.single().x)
        assertTrue(bitmap.isRecycled)
    }

    @Test fun explicitRecognitionCropsAndTranslatesToDisplayPixels() = runBlocking {
        val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        val args = buildJsonObject {
            put("ocr", true)
            put("ocr_region", buildJsonObject { put("left", 20); put("top", 30); put("right", 80); put("bottom", 60) })
        }
        val result = ocr.observe(args, tree(ScreenOcr.SPARSE), screenTrace, {
            assertEquals(60, it.width)
            assertEquals(30, it.height)
            Tasks.forResult(listOf(OcrLine("Visible", 4, 6)))
        }) { bitmap }
        assertEquals(OcrLine("Visible", 24, 36), result.lines.single())
        assertTrue(bitmap.isRecycled)
    }

    @Test fun regionRunsOcrOnReadableTreesWithOrWithoutTheOcrFlag() = runBlocking {
        for (force in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
            val args = buildJsonObject {
                put("ocrX", 10)
                put("ocrY", 20)
                put("ocrWidth", 30)
                put("ocrHeight", 40)
                if (force) put("ocr", true)
            }
            val result = ocr.observe(args, tree(ScreenOcr.SPARSE), screenTrace, {
                assertEquals(30, it.width)
                assertEquals(40, it.height)
                Tasks.forResult(listOf(OcrLine("Visible", 12, 11)))
            }) { bitmap }
            assertEquals(OcrLine("Visible", 22, 31), result.lines.single())
            assertTrue(result.timing.orEmpty().contains("region 10,20 30x40"))
            assertTrue(screenTrace.recentLines().last().endsWith(" · region 10,20 30x40 · 1 lines"))
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test fun partialRegionIsRejectedBeforeCapture() {
        assertThrows(InvalidArgsException::class.java) {
            runBlocking {
                ocr.observe(buildJsonObject { put("ocrX", 10) }, tree(0), screenTrace) {
                    throw AssertionError("Unexpected screenshot")
                }
            }
        }
    }

    @Test fun skippedReadsDoNotCapture() = runBlocking {
        val disabled = buildJsonObject { put("ocr", false); put("ocr_region", "invalid"); put("ocrX", "invalid") }
        val capture: suspend () -> Bitmap = { throw AssertionError("Unexpected screenshot") }
        assertTrue(ocr.observe(disabled, tree(0), screenTrace, capture = capture).lines.isEmpty())
        assertTrue(ocr.observe(auto, tree(ScreenOcr.SPARSE), screenTrace, capture = capture).lines.isEmpty())
        val password = Frame(1, "app", listOf(tree(1).elements.single().copy(sensitive = true)), listOf("e1"))
        assertTrue(ocr.observe(force, password, screenTrace, capture = capture).error != null)
    }

    @Test fun unavailableScreenshotAndRecognitionAreReportedWithoutDiscardingTree() = runBlocking {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        assertTrue(ocr.observe(auto, tree(0), screenTrace) { error("No screenshot") }.error != null)
        assertTrue(ocr.observe(force, tree(0), screenTrace) { null }.error != null)
        val result = ocr.observe(auto, tree(1), screenTrace, { error("Cannot read") }) { bitmap }
        assertTrue(result.error != null)
        assertTrue(bitmap.isRecycled)
    }

    @Test fun automaticOcrPropagatesCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking { ocr.observe(auto, tree(0), screenTrace) { throw CancellationException() } }
        }
    }

    @Test fun hintIsNotContentAndLongEditableValuesCannotMasqueradeAsPrefixes() {
        val node = AccessibilityNodeInfo().apply { isEditable = true; text = "120"; isShowingHintText = true }
        val field = UiElement("EditText", "120", null, "quantity", 1, 1, editable = true)
        assertEquals("", field.withNodeContent(node, Rect()).text)
        node.isShowingHintText = false
        node.text = "1".repeat(256)
        assertEquals(256, field.withNodeContent(node, Rect()).text?.length)
        node.text = "1".repeat(513)
        assertTrue(field.withNodeContent(node, Rect()).truncated)
        node.isPassword = true
        node.contentDescription = "private"
        val secret = field.withNodeContent(node, Rect())
        assertTrue(secret.sensitive && secret.desc == null && secret.text == null)
    }
}
