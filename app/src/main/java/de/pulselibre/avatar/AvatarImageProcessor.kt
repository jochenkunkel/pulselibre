package de.pulselibre.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

/** Pure image manipulation; reads the document picker URI locally, without network or new permissions. */
internal object AvatarImageProcessor {
    const val OUTPUT_SIZE = 512
    const val MAX_SOURCE_BYTES = 10L * 1024 * 1024
    private const val MAX_SOURCE_PIXELS = 48_000_000L
    private const val DECODE_EDGE = 2048
    private val allowedTypes = setOf("image/jpeg", "image/png", "image/webp")

    /** Decode off the main thread. Both compressed size and decoded image size are bounded. */
    fun decode(context: Context, uri: Uri): Bitmap {
        val contentType = context.contentResolver.getType(uri)?.lowercase()
        if (contentType != null && contentType !in allowedTypes) {
            throw IOException("Nur JPG, PNG und WebP werden unterstützt.")
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val block = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                total += count
                if (total > MAX_SOURCE_BYTES) throw IOException("Das Bild darf höchstens 10 MB groß sein.")
                output.write(block, 0, count)
            }
            output.toByteArray()
        } ?: throw IOException("Das Bild konnte nicht geöffnet werden.")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType !in allowedTypes || bounds.outWidth < 1 || bounds.outHeight < 1 ||
            bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS) {
            throw IOException("Das Bildformat oder die Bildabmessungen sind nicht zulässig.")
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, DECODE_EDGE)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("Das Bild konnte nicht decodiert werden.")
        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val image = orient(decoded, orientation)
        if (image !== decoded) decoded.recycle()
        return image
    }

    internal fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        while (max(width / sample, height / sample) > maxEdge) sample *= 2
        return sample
    }

    private fun orient(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            6 -> matrix.setRotate(90f)
            7 -> { matrix.setRotate(270f); matrix.postScale(-1f, 1f) }
            8 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /** Offsets are preview pixels. The square result matches the editor's visible circle. */
    fun export(
        bitmap: Bitmap,
        previewSize: Int,
        zoom: Float,
        offsetX: Float,
        offsetY: Float,
        rotation: Int,
        size: Int = OUTPUT_SIZE,
    ): Bitmap {
        require(previewSize > 0 && zoom >= 1f && size > 0)
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val rotated = rotation % 180 != 0
        val w = if (rotated) bitmap.height else bitmap.width
        val h = if (rotated) bitmap.width else bitmap.height
        val cover = previewSize.toFloat() / min(w, h)
        val scale = zoom * cover * size / previewSize
        canvas.translate(size / 2f + offsetX * size / previewSize,
            size / 2f + offsetY * size / previewSize)
        canvas.rotate(rotation.toFloat())
        canvas.scale(scale, scale)
        canvas.drawBitmap(bitmap, -bitmap.width / 2f, -bitmap.height / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return result
    }

    /** Keep the image covering the entire circular window, without blank borders. */
    fun clampOffsets(
        bitmap: Bitmap, previewSize: Int, zoom: Float, rotation: Int, x: Float, y: Float,
    ): Pair<Float, Float> {
        val rotated = rotation % 180 != 0
        val w = (if (rotated) bitmap.height else bitmap.width).toFloat()
        val h = (if (rotated) bitmap.width else bitmap.height).toFloat()
        val scale = previewSize * zoom / min(w, h)
        val boundX = max(0f, (w * scale - previewSize) / 2f)
        val boundY = max(0f, (h * scale - previewSize) / 2f)
        return x.coerceIn(-boundX, boundX) to y.coerceIn(-boundY, boundY)
    }
}
