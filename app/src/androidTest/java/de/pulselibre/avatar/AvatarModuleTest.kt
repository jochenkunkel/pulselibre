package de.pulselibre.avatar

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Synthetic pictures only; does not touch any user's profile or external storage. */
@RunWith(AndroidJUnit4::class)
class AvatarModuleTest {
    private fun stripedSource(): Bitmap {
        val image = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLUE)
        canvas.drawRect(0f, 0f, 200f, 200f, Paint().apply { color = Color.RED })
        return image
    }

    @Test fun cropExportIsSquareAndMatchesCenter() {
        val source = stripedSource()
        val exported = AvatarImageProcessor.export(source, 240, 1f, 0f, 0f, 0)
        assertEquals(512, exported.width)
        assertEquals(512, exported.height)
        assertEquals(Color.RED, exported.getPixel(100, 256))
        assertEquals(Color.BLUE, exported.getPixel(410, 256))
        exported.recycle()
        source.recycle()
    }

    @Test fun cropCoordinatesNeverRevealOutsideEdges() {
        val source = stripedSource()
        AvatarImageProcessor.clampOffsets(source, 240, 1f, 0, 1000f, -300f).let { (x, y) ->
            assertEquals(120f, x, 0.001f); assertEquals(0f, y, 0.001f)
        }
        AvatarImageProcessor.clampOffsets(source, 240, 1f, 0, -1000f, 200f).let { (x, y) ->
            assertEquals(-120f, x, 0.001f); assertEquals(0f, y, 0.001f)
        }
        AvatarImageProcessor.clampOffsets(source, 240, 1f, 90, 1000f, -1000f).let { (x, y) ->
            assertEquals(0f, x, 0.001f); assertEquals(-120f, y, 0.001f)
        }
        source.recycle()
    }

    @Test fun rotationChangesCropOrientation() {
        val source = stripedSource()
        val exported = AvatarImageProcessor.export(source, 240, 1f, 0f, 0f, 90)
        assertNotEquals(exported.getPixel(256, 100), exported.getPixel(256, 410))
        exported.recycle()
        source.recycle()
    }

    @Test fun decodeSamplingIsBounded() {
        assertEquals(1, AvatarImageProcessor.sampleSize(512, 512, 2048))
        assertEquals(4, AvatarImageProcessor.sampleSize(8192, 4096, 2048))
    }

    @Test fun localAvatarCanBeSavedReplacedAndRemoved() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(base.cacheDir, "avatar-module-test")
        directory.deleteRecursively()
        directory.mkdirs()
        val isolated = object : ContextWrapper(base) {
            override fun getFilesDir(): File = directory
        }
        try {
            val source = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            source.eraseColor(Color.MAGENTA)
            assertTrue(AvatarStore.save(isolated, source))
            assertTrue(AvatarStore.exists(isolated))
            val restored = AvatarStore.read(isolated)
            assertNotNull(restored)
            assertEquals(512, restored!!.width)
            restored.recycle()
            assertTrue(AvatarStore.remove(isolated))
            assertFalse(AvatarStore.exists(isolated))
            assertNull(AvatarStore.read(isolated))
            source.recycle()
        } finally {
            directory.deleteRecursively()
        }
    }
}
