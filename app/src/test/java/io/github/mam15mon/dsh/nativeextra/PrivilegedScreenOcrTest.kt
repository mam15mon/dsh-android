package io.github.mam15mon.dsh.nativeextra

import android.app.Application
import android.graphics.Bitmap
import io.github.mam15mon.dsh.core.capability.InvalidArgsException
import io.github.mam15mon.dsh.core.capability.OcrLine
import io.github.mam15mon.dsh.core.capability.OcrRegion
import io.github.mam15mon.dsh.core.capability.ScreenOcr
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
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
    private val screenTrace = ScreenTraceLog()

    @Test fun sparseTreeUsesFullResolutionAndReportsScreenCoordinates() = runBlocking {
        val bitmap = Bitmap.createBitmap(1600, 1, Bitmap.Config.ARGB_8888)
        val widths = mutableListOf<Int>()
        val text = PrivilegedScreen.ocrSection(
            "screen_read",
            buildJsonObject { put("ocr", false) },
            tree(ScreenOcr.SPARSE - 1),
            screenTrace,
            capture = { width ->
                widths += width
                bitmap
            },
            recognize = { input, _ ->
                assertSame(bitmap, input)
                listOf(OcrLine("Search", 1440, 0))
            },
        )

        assertEquals(listOf(0), widths)
        assertTrue(text.contains("Search @1440,0"))
        assertTrue(Regex("screenshot \\d+ms, ocr \\d+ms").containsMatchIn(text))
        assertTrue(screenTrace.recentLines().single().endsWith(" · 1 lines"))
        assertTrue(bitmap.isRecycled)
    }

    @Test fun explicitOcrAlsoRunsForReadableTrees() = runBlocking {
        val text = PrivilegedScreen.ocrSection(
            "screen_read",
            buildJsonObject { put("ocr", true) },
            tree(ScreenOcr.SPARSE),
            screenTrace,
            capture = { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) },
            recognize = { _, _ -> listOf(OcrLine("Visible", 0, 0)) },
        )

        assertTrue(text.contains("Visible @0,0"))
    }

    @Test fun regionRunsOcrOnReadableTreesWithOrWithoutTheOcrFlag() = runBlocking {
        for (force in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
            val text = PrivilegedScreen.ocrSection(
                "screen_read",
                buildJsonObject {
                    put("ocrX", 10)
                    put("ocrY", 20)
                    put("ocrWidth", 30)
                    put("ocrHeight", 40)
                    if (force) put("ocr", true)
                },
                tree(ScreenOcr.SPARSE),
                screenTrace,
                capture = { maxWidth ->
                    assertEquals(0, maxWidth)
                    bitmap
                },
                recognize = { input, region ->
                    assertSame(bitmap, input)
                    assertEquals(OcrRegion(10, 20, 30, 40), region)
                    listOf(OcrLine("Visible", 22, 31))
                },
            )

            assertTrue(text.contains("region 10,20 30x40"))
            assertTrue(text.contains("Visible @22,31"))
            assertTrue(screenTrace.recentLines().last().endsWith(" · region 10,20 30x40 · 1 lines"))
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test fun partialRegionIsRejectedBeforeCapture() {
        assertThrows(InvalidArgsException::class.java) {
            runBlocking {
                PrivilegedScreen.ocrSection(
                    "screen_read",
                    buildJsonObject { put("ocrX", 10) },
                    tree(ScreenOcr.SPARSE),
                    screenTrace,
                    capture = { throw AssertionError("Unexpected screenshot") },
                    recognize = { _, _ -> throw AssertionError("Unexpected OCR") },
                )
            }
        }
    }

    @Test fun skippedReadsDoNotCapture() = runBlocking {
        val capture: suspend (Int) -> Bitmap = { throw AssertionError("Unexpected screenshot") }
        val recognize: suspend (Bitmap, OcrRegion?) -> List<OcrLine> = { _, _ -> throw AssertionError("Unexpected OCR") }

        assertEquals("", PrivilegedScreen.ocrSection("screen_read", JsonObject(emptyMap()), tree(ScreenOcr.SPARSE), screenTrace, capture, recognize))
        assertEquals("", PrivilegedScreen.ocrSection("screen_read", JsonObject(emptyMap()), JSONObject(), screenTrace, capture, recognize))
        assertEquals("", PrivilegedScreen.ocrSection("screen_wait", buildJsonObject { put("ocr", true) }, tree(0), screenTrace, capture, recognize))
    }

    @Test fun automaticOcrScreenshotFailureLeavesTreeText() = runBlocking {
        val result = tree(0)
        val text = result.getString("text") + PrivilegedScreen.ocrSection(
            "screen_read",
            JsonObject(emptyMap()),
            result,
            screenTrace,
            capture = { error("Screenshot unavailable") },
            recognize = { _, _ -> throw AssertionError("Unexpected OCR") },
        )

        assertEquals("Original tree", text)
    }

    @Test fun automaticOcrRecognitionFailureLeavesTreeTextAndRecyclesBitmap() = runBlocking {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val result = tree(0)
        val text = result.getString("text") + PrivilegedScreen.ocrSection(
            "screen_read",
            JsonObject(emptyMap()),
            result,
            screenTrace,
            capture = { bitmap },
            recognize = { _, _ -> error("Recognition unavailable") },
        )

        assertEquals("Original tree", text)
        assertTrue(bitmap.isRecycled)
    }

    @Test fun explicitOcrStillReportsFailure() {
        val failure = IllegalStateException("Screenshot unavailable")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            runBlocking {
                PrivilegedScreen.ocrSection(
                    "screen_read",
                    buildJsonObject { put("ocr", true) },
                    tree(0),
                    screenTrace,
                    capture = { throw failure },
                    recognize = { _, _ -> throw AssertionError("Unexpected OCR") },
                )
            }
        })
    }

    @Test fun automaticOcrPropagatesCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                PrivilegedScreen.ocrSection(
                    "screen_read",
                    JsonObject(emptyMap()),
                    tree(0),
                    screenTrace,
                    capture = { throw CancellationException() },
                    recognize = { _, _ -> throw AssertionError("Unexpected OCR") },
                )
            }
        }
    }

    private fun tree(readable: Int) = JSONObject().put("readable", readable).put("text", "Original tree")
}
