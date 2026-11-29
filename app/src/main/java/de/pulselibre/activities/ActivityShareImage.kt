package de.pulselibre.activities

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import androidx.core.content.FileProvider
import de.pulselibre.DesignTokens
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import java.io.File

/**
 * #792: a post-ready 4:5 JPEG of one activity (1080 × 1350, the Instagram/WhatsApp portrait format): map section with
 * the speed-coloured track, value tiles, PulsLibre mark. The map picture comes from the same OpenFreeMap tiles as the map
 * view (only tiles are loaded; the track is drawn here on the phone); offline the track is drawn on a neutral ground.
 */
object ActivityShareImage {
    const val W = 1080
    const val H = 1350
    private const val MAP_L = 48f; private const val MAP_T = 300f; private const val MAP_R = 1032f; private const val MAP_B = 950f

    /** GitHub mark (octicon "mark-github", 16 × 16), drawn next to the repository address. */
    private const val GITHUB_MARK = "M 8 0 C 3.58 0 0 3.58 0 8 c 0 3.54 2.29 6.53 5.47 7.59 0.4 0.07 0.55 -0.17 0.55 -0.38 0 -0.19 -0.01 -0.82 -0.01 -1.49 -2.01 0.37 -2.53 -0.49 -2.69 -0.94 -0.09 -0.23 -0.48 -0.94 -0.82 -1.13 -0.28 -0.15 -0.68 -0.52 -0.01 -0.53 0.63 -0.01 1.08 0.58 1.23 0.82 0.72 1.21 1.87 0.87 2.33 0.66 0.07 -0.52 0.28 -0.87 0.51 -1.07 -1.78 -0.2 -3.64 -0.89 -3.64 -3.95 0 -0.87 0.31 -1.59 0.82 -2.15 -0.08 -0.2 -0.36 -1.02 0.08 -2.12 0 0 0.67 -0.21 2.2 0.82 0.64 -0.18 1.32 -0.27 2 -0.27 0.68 0 1.36 0.09 2 0.27 1.53 -1.04 2.2 -0.82 2.2 -0.82 0.44 1.1 0.16 1.92 0.08 2.12 0.51 0.56 0.82 1.27 0.82 2.15 0 3.07 -1.87 3.75 -3.65 3.95 0.29 0.25 0.54 0.73 0.54 1.48 0 1.07 -0.01 1.93 -0.01 2.2 0 0.21 0.15 0.46 0.55 0.38 A 8.013 8.013 0 0 0 16 8 c 0 -4.42 -3.58 -8 -8 -8 z"

    /** [elevation]: ascent/descent shown small, right-aligned in the same tile (#809 G). */
    data class Tile(val label: String, val value: String, val elevation: Pair<String, String>? = null)
    data class Content(val title: String, val date: String, val tiles: List<Tile>, val points: List<PositionPoint>)

    @androidx.annotation.UiThread
    fun render(context: Context, c: Content, map: Bitmap? = null, project: ((Double, Double) -> PointF)? = null): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawRect(0f, 0f, W.toFloat(), H.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, W.toFloat(), H.toFloat(), 0xFF2A1458.toInt(), 0xFF0B1020.toInt(), Shader.TileMode.CLAMP)
        })
        // header: mark + brand left, date right
        val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DesignTokens.BRAND_PURPLE }
        canvas.drawRoundRect(RectF(48f, 52f, 128f, 132f), 22f, 22f, brand)
        val ecg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2EE07A.toInt(); style = Paint.Style.STROKE; strokeWidth = 6f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        canvas.drawPath(Path().apply { moveTo(61f, 95f); lineTo(76f, 95f); lineTo(83f, 76f); lineTo(93f, 113f); lineTo(100f, 95f); lineTo(116f, 95f) }, ecg)
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F2FB.toInt(); typeface = Typeface.DEFAULT_BOLD; textSize = 42f }
        canvas.drawText("PulsLibre", 148f, 106f, t)
        t.typeface = Typeface.DEFAULT; t.textSize = 30f; t.color = 0xFFC9C3E0.toInt(); t.textAlign = Paint.Align.RIGHT
        canvas.drawText(c.date, W - 48f, 104f, t)
        t.textAlign = Paint.Align.LEFT
        t.typeface = Typeface.DEFAULT_BOLD; t.textSize = 76f; t.color = Color.WHITE
        while (t.textSize > 40f && t.measureText(c.title) > W - 96f) t.textSize -= 2f
        canvas.drawText(c.title, 48f, 250f, t)
        // map card
        val card = RectF(MAP_L, MAP_T, MAP_R, MAP_B)
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(card, 36f, 36f, Path.Direction.CW) })
        if (map != null && project != null) {
            canvas.drawBitmap(map, null, card, Paint(Paint.FILTER_BITMAP_FLAG))
            drawTrack(canvas, c.points) { lat, lon -> project(lat, lon).let { PointF(MAP_L + it.x * card.width() / map.width, MAP_T + it.y * card.height() / map.height) } }
        } else if (c.points.size >= 2) {
            val track = TrackView(context, c.points)
            track.measure(View.MeasureSpec.makeMeasureSpec(card.width().toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(card.height().toInt(), View.MeasureSpec.EXACTLY))
            track.layout(0, 0, card.width().toInt(), card.height().toInt())
            canvas.translate(MAP_L, MAP_T); track.draw(canvas)
        } else {
            canvas.drawColor(0xFF1B2236.toInt())
            t.typeface = Typeface.DEFAULT; t.textSize = 34f; t.color = 0xFFB9B4CB.toInt(); t.textAlign = Paint.Align.CENTER
            canvas.drawText(context.getString(R.string.act_no_gps), card.centerX(), card.centerY(), t); t.textAlign = Paint.Align.LEFT
        }
        if (map != null) {
            t.typeface = Typeface.DEFAULT; t.textSize = 18f; t.textAlign = Paint.Align.RIGHT
            val credit = context.getString(R.string.act_osm_credit); val cw = t.measureText(credit)
            canvas.drawRoundRect(RectF(MAP_R - cw - 28f, MAP_B - 34f, MAP_R, MAP_B), 0f, 0f, Paint().apply { color = 0xB3FFFFFF.toInt() })
            t.color = 0xFF333333.toInt(); canvas.drawText(credit, MAP_R - 14f, MAP_B - 11f, t); t.textAlign = Paint.Align.LEFT
        }
        canvas.restore()
        canvas.drawRoundRect(card, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0x55FFFFFF })
        // value tiles: up to 3 per row, two rows
        val tiles = c.tiles.take(6)
        val cols = 3; val gap = 18f; val tw = (W - 96f - gap * (cols - 1)) / cols; val th = 122f
        tiles.forEachIndexed { i, tile ->
            val x = 48f + (i % cols) * (tw + gap); val y = 978f + (i / cols) * (th + gap)
            canvas.drawRoundRect(RectF(x, y, x + tw, y + th), 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF })
            t.typeface = Typeface.DEFAULT; t.textSize = 27f; t.color = 0xFFC9C3E0.toInt()
            canvas.drawText(tile.label, x + 24f, y + 44f, t)
            t.typeface = Typeface.DEFAULT_BOLD; t.textSize = 44f; t.color = Color.WHITE
            canvas.drawText(tile.value, x + 24f, y + 98f, t)
            tile.elevation?.let { (up, down) ->
                t.textSize = 26f; t.textAlign = Paint.Align.RIGHT
                t.color = 0xFFFF7A7A.toInt(); canvas.drawText(up, x + tw - 20f, y + 44f, t)
                t.color = 0xFF5BE08A.toInt(); canvas.drawText(down, x + tw - 20f, y + 76f, t)
                t.textAlign = Paint.Align.LEFT
            }
        }
        // footer (owner 29.11.): where it comes from – GitHub mark + repository, then the privacy line
        val repo = "github.com/jochenkunkel/pulselibre"
        t.typeface = Typeface.DEFAULT_BOLD; t.textSize = 32f; t.color = 0xFFE6E1F5.toInt(); t.textAlign = Paint.Align.LEFT
        val repoW = t.measureText(repo); val markSize = 40f; val startX = (W - (markSize + 16f + repoW)) / 2f
        canvas.save(); canvas.translate(startX, 1262f); canvas.scale(markSize / 16f, markSize / 16f)
        canvas.drawPath(androidx.core.graphics.PathParser.createPathFromPathData(GITHUB_MARK), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE6E1F5.toInt() })
        canvas.restore()
        canvas.drawText(repo, startX + markSize + 16f, 1294f, t)
        t.typeface = Typeface.DEFAULT; t.textSize = 24f; t.color = 0xFF8A85A0.toInt(); t.textAlign = Paint.Align.CENTER
        canvas.drawText(context.getString(R.string.act_share_footer), W / 2f, H - 14f, t)
        return bmp
    }

    private fun drawTrack(canvas: Canvas, points: List<PositionPoint>, xy: (Double, Double) -> PointF) {
        val segs = TrackSpeeds.smoothed(points)
        val scale = TrackSpeeds.scale(segs)
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 16f; strokeCap = Paint.Cap.ROUND; color = 0x99000000.toInt() }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 10f; strokeCap = Paint.Cap.ROUND }
        segs.forEach { s -> val a = xy(s.from.latitude, s.from.longitude); val b = xy(s.to.latitude, s.to.longitude); canvas.drawLine(a.x, a.y, b.x, b.y, halo) }
        segs.forEach { s ->
            line.color = if (scale != null) TrackSpeeds.color(s.speedMps, scale) else 0xFFC0A0FF.toInt()
            val a = xy(s.from.latitude, s.from.longitude); val b = xy(s.to.latitude, s.to.longitude); canvas.drawLine(a.x, a.y, b.x, b.y, line)
        }
        val pts = TrackSpeeds.precise(points).ifEmpty { points }
        if (pts.isEmpty()) return
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        fun marker(p: PositionPoint, fill: Int) { val q = xy(p.latitude, p.longitude)
            dot.color = Color.WHITE; canvas.drawCircle(q.x, q.y, 17f, dot); dot.color = fill; canvas.drawCircle(q.x, q.y, 12f, dot) }
        marker(pts.last(), 0xFF111111.toInt()); marker(pts.first(), 0xFF2EBD59.toInt())
    }

    /** Map first (async), then render on the UI thread, write the JPEG on a worker, then the share sheet. */
    @androidx.annotation.UiThread
    fun share(context: Context, c: Content, dark: Boolean, onFailure: () -> Unit) {
        MapTrackView.snapshot(context, c.points, 984, 650, dark) { map, project ->
            val bmp = try { render(context, c, map, project) } catch (_: Exception) { onFailure(); return@snapshot }
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            Thread {
                val uri = try { write(context, bmp) } catch (_: Exception) { null }
                main.post {
                    if (uri == null) { onFailure(); return@post }
                    // WhatsApp & co. need the read grant on the ClipData, not only on the extra (owner test 29.11.)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri(null, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, context.getString(R.string.act_share))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            }.start()
        }
    }

    @androidx.annotation.WorkerThread
    private fun write(context: Context, bmp: Bitmap): android.net.Uri {
        val dir = File(context.cacheDir, "activity_share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "pulslibre_aktivitaet_${System.currentTimeMillis() / 1000}.jpg")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        return FileProvider.getUriForFile(context, context.packageName + ".share", file)
    }
}
