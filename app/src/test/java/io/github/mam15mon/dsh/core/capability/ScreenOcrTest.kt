package io.github.mam15mon.dsh.core.capability

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class ScreenOcrTest {
    @Test fun clipsAtImageEdgesWithoutOverflow() {
        assertEquals(Rect(0, 0, 15, 16), OcrRegion(-5, -4, 20, 20).toClampedRect(100, 80))
        assertEquals(Rect(90, 70, 100, 80), OcrRegion(90, 70, Int.MAX_VALUE, Int.MAX_VALUE).toClampedRect(100, 80))
        assertNull(OcrRegion(100, 0, 1, 1).toClampedRect(100, 80))
        assertNull(OcrRegion(-5, 0, 5, 1).toClampedRect(100, 80))
        assertNull(OcrRegion(0, 0, 1, 0).toClampedRect(100, 80))
        assertNull(OcrRegion(0, 0, -1, 1).toClampedRect(100, 80))
    }

    @Test fun croppedLinesUseClampedScreenCoordinatesAndSortInScreenRows() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        lateinit var crop: Bitmap
        val lines = ScreenOcr().read(bitmap, OcrRegion(-5, 20, 30, 40)) {
            crop = it
            assertEquals(25, it.width)
            assertEquals(40, it.height)
            Tasks.forResult(listOf(OcrLine("Second", 1, 5), OcrLine("First", 10, 3)))
        }
        assertEquals(listOf(OcrLine("First", 10, 23), OcrLine("Second", 1, 25)), lines)
        assertTrue(crop.isRecycled)
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun fullImageRegionReusesTheBitmap() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val lines = ScreenOcr().read(bitmap, OcrRegion(-5, -5, 105, 85)) {
            assertSame(bitmap, it)
            Tasks.forResult(listOf(OcrLine("Text", 4, 5)))
        }
        assertEquals(listOf(OcrLine("Text", 4, 5)), lines)
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun emptyCropReportsInvalidArgumentsBeforeRecognition() {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val error = assertThrows(InvalidArgsException::class.java) {
            runBlocking {
                ScreenOcr().read(bitmap, OcrRegion(100, 0, 1, 1)) {
                    throw AssertionError("Unexpected OCR")
                }
            }
        }
        assertTrue(error.message.orEmpty().contains("has no pixels inside"))
        bitmap.recycle()
    }

    @Test fun cancelledCallerKeepsCropAliveUntilRecognitionCompletes() = runBlocking {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val task = TaskCompletionSource<List<OcrLine>>()
        lateinit var crop: Bitmap
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            ScreenOcr().read(bitmap, OcrRegion(10, 20, 30, 40)) {
                crop = it
                task.task
            }
        }
        job.cancelAndJoin()
        assertFalse(crop.isRecycled)
        task.setResult(emptyList())
        assertTrue(crop.isRecycled)
        bitmap.recycle()
    }
}
