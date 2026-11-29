package de.pulselibre.activities

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import androidx.core.content.FileProvider
import de.pulselibre.DesignTokens
import de.pulselibre.positiontracking.PositionPoint
import java.io.File

/**
 * #792: a shareable JPEG of one activity – title, date, values and the speed-coloured track drawn offline (no map tiles,
 * so no street map and no network). Written to cache/activity_share and handed to Android's share sheet read-only.
 */
object ActivityShareImage {
    private const val W = 1080
    private const val H = 1350

    data class Content(val title: String, val date: String, val facts: List<String>, val points: List<PositionPoint>)

    fun render(context: Context, c: Content): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint().apply { shader = LinearGradient(0f, 0f, 0f, H.toFloat(), 0xFF1A1033.toInt(), 0xFF0D1220.toInt(), Shader.TileMode.CLAMP) }
        canvas.drawRect(0f, 0f, W.toFloat(), H.toFloat(), bg)
        val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DesignTokens.BRAND_PURPLE }
        canvas.drawRoundRect(RectF(60f, 60f, 156f, 156f), 26f, 26f, brand)
        val ecg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 7f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        canvas.drawPath(android.graphics.Path().apply {
            moveTo(75f, 112f); lineTo(93f, 112f); lineTo(101f, 89f); lineTo(113f, 133f); lineTo(121f, 112f); lineTo(141f, 112f)
        }, ecg)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F2FB.toInt(); typeface = Typeface.DEFAULT_BOLD; textSize = 54f }
        canvas.drawText("PulsLibre", 180f, 125f, text)
        text.textSize = 64f; canvas.drawText(c.title, 60f, 250f, text)
        text.typeface = Typeface.DEFAULT; text.textSize = 38f; text.color = 0xFFB9B4CB.toInt()
        canvas.drawText(c.date, 60f, 305f, text)
        // track area
        val top = 350; val trackH = 640
        if (c.points.size >= 2) {
            val track = TrackView(context, c.points)
            track.measure(View.MeasureSpec.makeMeasureSpec(W - 120, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(trackH, View.MeasureSpec.EXACTLY))
            track.layout(0, 0, W - 120, trackH)
            canvas.save(); canvas.translate(60f, top.toFloat())
            canvas.clipRect(RectF(0f, 0f, (W - 120).toFloat(), trackH.toFloat()))
            track.draw(canvas)
            canvas.restore()
        } else {
            text.textSize = 34f; canvas.drawText(context.getString(de.pulselibre.R.string.act_no_gps), 60f, top + 60f, text)
        }
        // values
        text.color = 0xFFF4F2FB.toInt(); text.typeface = Typeface.DEFAULT_BOLD; text.textSize = 46f
        var y = top + trackH + 90f
        c.facts.take(5).forEach { canvas.drawText(it, 60f, y, text); y += 64f }
        text.typeface = Typeface.DEFAULT; text.textSize = 28f; text.color = 0xFF8A85A0.toInt()
        canvas.drawText(context.getString(de.pulselibre.R.string.act_share_footer), 60f, H - 50f, text)
        return bmp
    }

    /** Draws on the UI thread (views), writes the JPEG on a worker, then opens the share sheet on the UI thread. */
    @androidx.annotation.UiThread
    fun share(context: Context, c: Content, onFailure: () -> Unit) {
        val bmp = render(context, c)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val uri = try { write(context, bmp) } catch (_: Exception) { null }
            main.post {
                if (uri == null) { onFailure(); return@post }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, context.getString(de.pulselibre.R.string.act_share))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }.start()
    }

    @androidx.annotation.WorkerThread
    private fun write(context: Context, bmp: Bitmap): android.net.Uri {
        val dir = File(context.cacheDir, "activity_share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // keep only the newest image
        val file = File(dir, "pulslibre_aktivitaet.jpg")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        return FileProvider.getUriForFile(context, context.packageName + ".share", file)
    }
}
