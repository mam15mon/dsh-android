package io.github.mam15mon.dsh.feature.conversation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Suppress("DEPRECATION") @SQLiteMode(SQLiteMode.Mode.LEGACY)
class ComposerPhotoOrientationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun normalAndUndefinedOrientationsReturnSameBitmap() {
        val landscape = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        assertSame(landscape, applyExifOrientation(landscape, ExifInterface.ORIENTATION_NORMAL))
        assertSame(landscape, applyExifOrientation(landscape, ExifInterface.ORIENTATION_UNDEFINED))
    }

    @Test fun quarterTurnsSwapDimensionsAnd180PreservesDimensions() {
        for (orientation in listOf(
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE,
        )) {
            val src = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
            val rotated = applyExifOrientation(src, orientation)
            assertNotSame(src, rotated)
            assertEquals(20 to 40, rotated.width to rotated.height)
            rotated.recycle()
        }

        val src180 = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply {
            setPixel(0, 0, Color.RED)
        }
        val rotated180 = applyExifOrientation(src180, ExifInterface.ORIENTATION_ROTATE_180)
        assertEquals(40 to 20, rotated180.width to rotated180.height)
        rotated180.recycle()
    }

    @Test fun addImagesReadsExifRotationFromJpegFile() = runBlocking {
        val file = File.createTempFile("exif_test_", ".jpg", app.cacheDir)
        try {
            val bmp = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
            file.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 90, out) }
            bmp.recycle()

            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }

            val state = ComposerState()
            addImages(app, state, listOf(Uri.fromFile(file)))
            assertEquals(1, state.images.size)
            assertEquals(0, state.pending)
            val thumb = state.images.single().thumb
            assertEquals(128, thumb.width)
            assertEquals(256, thumb.height)
        } finally {
            file.delete()
        }
    }
}
