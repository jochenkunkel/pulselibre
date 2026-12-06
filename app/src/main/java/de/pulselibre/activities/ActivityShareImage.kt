package de.pulselibre.activities

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import androidx.core.content.FileProvider
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import java.io.File
import kotlin.math.max
import kotlin.math.sin

/**
 * #811: the "performance poster" share image (1080 × 1350, 4:5). Order: brand / owner / date → title → distance with
 * ascent/descent → GPS map with speed legend and one attribution → five values → speed profile → height profile → footer.
 * Every block is optional and the layout closes up when data is missing (no map without GPS, no profiles without a
 * validated profile, no value without data). Only real, validated values are drawn.
 */
object ActivityShareImage {
    const val W = 1080
    const val H = 1350
    private const val M = 48f // outer margin, ~4.5 % of the width

    private const val BG = 0xFF170D2B.toInt()
    private const val GLOW = 0xFF40105E.toInt()
    private const val INK = 0xFFF7F5FF.toInt()
    private const val SUB = 0xFFC0B5D5.toInt()
    private const val MINT = 0xFF65F5AC.toInt()
    private const val ORANGE = 0xFFFF872D.toInt()
    private const val RED = 0xFFFF6278.toInt()
    private const val LINE = 0x55A898C8

    /** GitHub mark (octicon "mark-github", 16 × 16), numbers spelled out for Android's PathParser. */
    private const val GITHUB_MARK = "M 8 0 C 3.58 0 0 3.58 0 8 c 0 3.54 2.29 6.53 5.47 7.59 0.4 0.07 0.55 -0.17 0.55 -0.38 0 -0.19 -0.01 -0.82 -0.01 -1.49 -2.01 0.37 -2.53 -0.49 -2.69 -0.94 -0.09 -0.23 -0.48 -0.94 -0.82 -1.13 -0.28 -0.15 -0.68 -0.52 -0.01 -0.53 0.63 -0.01 1.08 0.58 1.23 0.82 0.72 1.21 1.87 0.87 2.33 0.66 0.07 -0.52 0.28 -0.87 0.51 -1.07 -1.78 -0.2 -3.64 -0.89 -3.64 -3.95 0 -0.87 0.31 -1.59 0.82 -2.15 -0.08 -0.2 -0.36 -1.02 0.08 -2.12 0 0 0.67 -0.21 2.2 0.82 0.64 -0.18 1.32 -0.27 2 -0.27 0.68 0 1.36 0.09 2 0.27 1.53 -1.04 2.2 -0.82 2.2 -0.82 0.44 1.1 0.16 1.92 0.08 2.12 0.51 0.56 0.82 1.27 0.82 2.15 0 3.07 -1.87 3.75 -3.65 3.95 0.29 0.25 0.54 0.73 0.54 1.48 0 1.07 -0.01 1.93 -0.01 2.2 0 0.21 0.15 0.46 0.55 0.38 A 8.013 8.013 0 0 0 16 8 c 0 -4.42 -3.58 -8 -8 -8 z"

    data class Tile(val label: String, val value: String)

    /**
     * [owner]: display name from Config, null = none (no placeholder). [distance]: hero value, null without a reliable
     * track – then [heroFallback] (e.g. the duration) is the big number. [elevation]: "+14 m" / "−47 m" or null.
     */
    data class Content(
        val title: String, val owner: String?, val date: String,
        val distance: String?, val heroFallback: String?, val elevation: Pair<String, String>?,
        val tiles: List<Tile>, val points: List<PositionPoint>,
        val pace: ActivityProfiles.Pace? = null, val height: ActivityProfiles.Elevation? = null,
        /** #1025: the user's local profile picture, only after the per-share opt-in; null = initials or nothing. */
        val avatar: Bitmap? = null,
        /** #1025 (owner): our generated activity-type icon (drawable), shown in front of the title; null = none. */
        val sportIcon: Int? = null
    )

    private class Layout(val titleLines: List<String>, val titleSize: Float, val heroTop: Float, val map: RectF?,
                         val tilesTop: Float, val profiles: List<RectF>, val footerTop: Float)

    private fun paint(color: Int, size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; textSize = size; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    /** Title in up to two lines, never cut inside a word; shrinks only if one word alone is too wide. */
    private const val ICON = 56f
    private const val ICON_GAP = 16f

    private fun wrapTitle(title: String, withIcon: Boolean = false): Pair<List<String>, Float> {
        val width = W - 2 * M - 24f - (if (withIcon) ICON + ICON_GAP else 0f)
        var size = 52f
        while (size >= 36f) {
            val p = paint(INK, size, true)
            val words = title.split(' ')
            val lines = mutableListOf<String>(); var cur = ""
            for (w in words) {
                val next = if (cur.isEmpty()) w else "$cur $w"
                if (p.measureText(next) <= width) cur = next else { if (cur.isNotEmpty()) lines += cur; cur = w }
            }
            if (cur.isNotEmpty()) lines += cur
            if (lines.size <= 2 && lines.all { p.measureText(it) <= width }) return lines to size
            size -= 2f
        }
        return listOf(title) to 36f
    }

    /** #1025: brand row, avatar/name/date row, then the centred title. */
    private const val TITLE_TOP = 200f

    private fun layout(c: Content): Layout {
        val (lines, size) = wrapTitle(c.title, c.sportIcon != null)
        val titleTop = TITLE_TOP
        val heroTop = titleTop + lines.size * (size * 1.15f) + 12f
        val heroBottom = heroTop + 150f
        val footerTop = H - 112f
        val profileH = 104f; val gap = 16f
        val profileCount = listOfNotNull(c.pace, c.height).size
        val profilesH = if (profileCount == 0) 0f else profileCount * profileH + (profileCount - 1) * gap
        val tilesH = if (c.tiles.isEmpty()) 0f else 92f
        // the map takes what is left (about a third of the height), but only with a real track
        val below = tilesH + (if (tilesH > 0) 24f else 0f) + profilesH + (if (profilesH > 0) 22f else 0f)
        val mapTop = heroBottom + 18f
        val mapH = (footerTop - 24f - below - mapTop).coerceAtMost(520f)
        val map = if (c.points.size >= 2 && mapH >= 260f) RectF(M, mapTop, W - M, mapTop + mapH) else null
        val tilesTop = (map?.bottom ?: heroBottom) + 24f
        var y = tilesTop + tilesH + (if (tilesH > 0) 22f else 0f)
        val profiles = (0 until profileCount).map { val r = RectF(M, y, W - M, y + profileH); y += profileH + gap; r }
        return Layout(lines, size, heroTop, map, tilesTop, profiles, footerTop)
    }

    /** Size of the map picture to request, in pixels (null = no map in this image). */
    fun mapSize(c: Content): Pair<Int, Int>? = layout(c).map?.let { it.width().toInt() to it.height().toInt() }

    @androidx.annotation.UiThread
    fun render(context: Context, c: Content, map: Bitmap? = null, project: ((Double, Double) -> PointF)? = null): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val l = layout(c)
        background(canvas)
        header(context, canvas, c)
        // #1025: title centred, a short mint accent under it
        val tp = paint(INK, l.titleSize, true).apply { textAlign = Paint.Align.CENTER }
        val lineH = l.titleSize * 1.15f
        val icon = c.sportIcon?.let { id -> try { androidx.core.content.ContextCompat.getDrawable(context, id)?.mutate() } catch (_: Exception) { null } }
        // with the icon the first line and the icon are centred together; further lines stay centred
        l.titleLines.forEachIndexed { i, s ->
            val baseline = TITLE_TOP + (i + 1) * lineH - l.titleSize * 0.22f
            if (i == 0 && icon != null) {
                val groupW = ICON + ICON_GAP + tp.measureText(s)
                val left = (W - groupW) / 2f
                val top = TITLE_TOP + (lineH - ICON) / 2f
                icon.setTint(MINT); icon.setBounds(left.toInt(), top.toInt(), (left + ICON).toInt(), (top + ICON).toInt()); icon.draw(canvas)
                canvas.drawText(s, left + ICON + ICON_GAP + tp.measureText(s) / 2f, baseline, tp)
            } else canvas.drawText(s, W / 2f, baseline, tp)
        }
        val accentY = TITLE_TOP + l.titleLines.size * lineH + 2f
        canvas.drawRoundRect(RectF(W / 2f - 36f, accentY, W / 2f + 36f, accentY + 5f), 2.5f, 2.5f, paint(MINT, 0f))
        hero(canvas, c, l.heroTop)
        l.map?.let { drawMap(context, canvas, c, it, map, project) }
        if (c.tiles.isNotEmpty()) tiles(canvas, c.tiles, l.tilesTop)
        var i = 0
        c.pace?.let { speedProfile(context, canvas, it, l.profiles[i++]) }
        c.height?.let { heightProfile(context, canvas, it, l.profiles[i]) }
        footer(context, canvas, l.footerTop)
        return bmp
    }

    private fun background(canvas: Canvas) {
        canvas.drawColor(BG)
        val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        fun spot(x: Float, y: Float, r: Float) {
            glow.shader = RadialGradient(x, y, r, (GLOW and 0x00FFFFFF) or (0xAA shl 24), GLOW and 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, r, glow)
        }
        spot(W.toFloat(), 0f, 620f); spot(0f, H * 0.62f, 520f); spot(W * 0.9f, H.toFloat(), 480f)
        // decorative contour lines (fixed pattern, no height information)
        val contour = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = 0x1E9A6FD0 }
        for (k in 0 until 9) {
            val path = Path()
            val cx = if (k % 2 == 0) 860f else 220f; val cy = if (k < 5) 300f else 1080f
            val base = 90f + (k % 5) * 70f
            for (a in 0..72) {
                val t = a / 72.0 * 2 * Math.PI
                val r = base * (1 + 0.18 * sin(3 * t + k) + 0.08 * sin(7 * t + 2 * k))
                val x = cx + (r * kotlin.math.cos(t)).toFloat() * 1.4f; val y = cy + (r * sin(t)).toFloat()
                if (a == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close(); canvas.drawPath(path, contour)
        }
    }

    /**
     * #1025: airy, balanced header: "PulseLibre" centred on top, below it a centred group of the
     * optional profile picture (or initials) with name and date.
     */
    private fun header(context: Context, canvas: Canvas, c: Content) {
        canvas.drawText("PulseLibre", W / 2f, 76f, paint(INK, 36f, true).apply { textAlign = Paint.Align.CENTER; letterSpacing = 0.04f })
        val name = paint(INK, 30f, true); val sub = paint(SUB, 26f)
        val showBadge = c.avatar != null || c.owner != null
        val d = 64f; val gap = if (showBadge) 18f else 0f
        val textW = max(c.owner?.let { name.measureText(it) } ?: 0f, sub.measureText(c.date)).coerceAtMost(W - 2 * M - d - gap)
        val groupW = (if (showBadge) d + gap else 0f) + textW
        val left = (W - groupW) / 2f
        val cy = 136f
        if (showBadge) avatar(canvas, c, RectF(left, cy - d / 2, left + d, cy + d / 2))
        val tx = left + (if (showBadge) d + gap else 0f)
        if (c.owner != null) {
            canvas.drawText(ellipsize(c.owner, name, textW), tx, cy - 4f, name)
            canvas.drawText(c.date, tx, cy + 28f, sub)
        } else canvas.drawText(c.date, tx, cy + 10f, sub)
    }

    private fun ellipsize(text: String, p: Paint, width: Float): String {
        if (p.measureText(text) <= width) return text
        var t = text
        while (t.isNotEmpty() && p.measureText("$t…") > width) t = t.dropLast(1)
        return "$t…"
    }

    /** Real picture clipped to a circle, or neutral initials from the name; never an invented photo. */
    private fun avatar(canvas: Canvas, c: Content, r: RectF) {
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = MINT }
        val pic = c.avatar
        if (pic != null) {
            canvas.save(); canvas.clipPath(Path().apply { addOval(r, Path.Direction.CW) })
            val side = minOf(pic.width, pic.height)
            val src = android.graphics.Rect((pic.width - side) / 2, (pic.height - side) / 2, (pic.width + side) / 2, (pic.height + side) / 2)
            canvas.drawBitmap(pic, src, r, Paint(Paint.FILTER_BITMAP_FLAG)); canvas.restore()
        } else {
            canvas.drawOval(r, paint(0xFF2C1C4A.toInt(), 0f))
            val initials = initials(c.owner)
            val p = paint(INK, r.height() * 0.4f, true).apply { textAlign = Paint.Align.CENTER }
            canvas.drawText(initials, r.centerX(), r.centerY() - (p.ascent() + p.descent()) / 2f, p)
        }
        canvas.drawOval(r, ring)
    }

    /** Up to two initials of the display name; "" without a name. */
    fun initials(owner: String?): String = owner.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        .take(2).joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() }

    private fun hero(canvas: Canvas, c: Content, top: Float) {
        val main = c.distance ?: c.heroFallback ?: return
        val number = main.substringBeforeLast(' '); val unit = if (main.contains(' ')) main.substringAfterLast(' ') else ""
        val big = paint(INK, 136f, true)
        val base = top + 122f
        canvas.drawText(number, M, base, big)
        if (unit.isNotEmpty()) canvas.drawText(" $unit", M + big.measureText(number), base, paint(INK, 66f, true))
        c.elevation?.let { (up, down) ->
            val p = paint(RED, 44f, true).apply { textAlign = Paint.Align.RIGHT }
            canvas.drawText(up, W - M, base - 58f, p)
            p.color = MINT; canvas.drawText(down, W - M, base, p)
        }
    }

    private fun drawMap(context: Context, canvas: Canvas, c: Content, card: RectF, map: Bitmap?, project: ((Double, Double) -> PointF)?) {
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(card, 22f, 22f, Path.Direction.CW) })
        if (map != null && project != null) {
            canvas.drawBitmap(map, null, card, Paint(Paint.FILTER_BITMAP_FLAG))
            drawTrack(canvas, c.points) { lat, lon -> project(lat, lon).let { PointF(card.left + it.x * card.width() / map.width, card.top + it.y * card.height() / map.height) } }
        } else {
            // offline: the track on a neutral ground (existing fallback)
            val track = TrackView(context, c.points)
            track.measure(View.MeasureSpec.makeMeasureSpec(card.width().toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(card.height().toInt(), View.MeasureSpec.EXACTLY))
            track.layout(0, 0, card.width().toInt(), card.height().toInt())
            canvas.save(); canvas.translate(card.left, card.top); track.draw(canvas); canvas.restore()
        }
        // speed legend bottom left: the same colour scale as the route
        TrackSpeeds.scale(TrackSpeeds.smoothed(c.points))?.let { scale ->
            val box = RectF(card.left + 16f, card.bottom - 92f, card.left + 300f, card.bottom - 16f)
            canvas.drawRoundRect(box, 14f, 14f, paint(0xB3170D2B.toInt(), 0f))
            canvas.drawText(context.getString(R.string.share_speed_legend), box.left + 16f, box.top + 28f, paint(INK, 20f, true))
            val bar = RectF(box.left + 16f, box.top + 40f, box.right - 16f, box.top + 52f)
            canvas.drawRoundRect(bar, 6f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(bar.left, 0f, bar.right, 0f, TrackSpeeds.stopColors(), null, Shader.TileMode.CLAMP) })
            val lab = paint(SUB, 18f)
            canvas.drawText("%.1f".format(scale.first * 3.6), bar.left, box.bottom - 6f, lab)
            lab.textAlign = Paint.Align.RIGHT; canvas.drawText("%.1f".format(scale.second * 3.6), bar.right, box.bottom - 6f, lab)
        }
        // one complete attribution, bottom right (owner 29.11.: no overlapping second one)
        if (map != null) {
            val p = paint(0xFFDDD6EE.toInt(), 17f).apply { textAlign = Paint.Align.RIGHT }
            val credit = context.getString(R.string.act_osm_credit); val cw = p.measureText(credit)
            canvas.drawRoundRect(RectF(card.right - cw - 24f, card.bottom - 32f, card.right - 6f, card.bottom - 6f), 8f, 8f, paint(0xB3170D2B.toInt(), 0f))
            canvas.drawText(credit, card.right - 15f, card.bottom - 13f, p)
        }
        canvas.restore()
        canvas.drawRoundRect(card, 22f, 22f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = LINE })
    }

    private fun drawTrack(canvas: Canvas, points: List<PositionPoint>, xy: (Double, Double) -> PointF) {
        val segs = TrackSpeeds.smoothed(points)
        val scale = TrackSpeeds.scale(segs)
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 15f; strokeCap = Paint.Cap.ROUND; color = 0x66000000 }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 8f; strokeCap = Paint.Cap.ROUND }
        segs.forEach { s -> val a = xy(s.from.latitude, s.from.longitude); val b = xy(s.to.latitude, s.to.longitude); canvas.drawLine(a.x, a.y, b.x, b.y, halo) }
        segs.forEach { s ->
            line.color = if (scale != null) TrackSpeeds.color(s.speedMps, scale) else 0xFFC0A0FF.toInt()
            val a = xy(s.from.latitude, s.from.longitude); val b = xy(s.to.latitude, s.to.longitude); canvas.drawLine(a.x, a.y, b.x, b.y, line)
        }
        val pts = TrackSpeeds.precise(points).ifEmpty { points }
        if (pts.isEmpty()) return
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        fun marker(p: PositionPoint, fill: Int) { val q = xy(p.latitude, p.longitude)
            dot.color = 0xFFFFFFFF.toInt(); canvas.drawCircle(q.x, q.y, 15f, dot); dot.color = fill; canvas.drawCircle(q.x, q.y, 10f, dot) }
        marker(pts.last(), 0xFF111111.toInt()); marker(pts.first(), MINT)
    }

    /** Up to five value groups in one row, evenly spread, thin dividers; no tile backgrounds. */
    private fun tiles(canvas: Canvas, tiles: List<Tile>, top: Float) {
        val n = tiles.size; val w = (W - 2 * M) / n
        val value = paint(INK, 34f, true).apply { textAlign = Paint.Align.CENTER }
        val label = paint(SUB, 23f).apply { textAlign = Paint.Align.CENTER }
        val divider = paint(LINE, 0f).apply { strokeWidth = 1.5f }
        tiles.forEachIndexed { i, t ->
            val cx = M + w * i + w / 2
            var vs = 34f; value.textSize = vs
            while (value.measureText(t.value) > w - 12f && vs > 24f) { vs -= 1f; value.textSize = vs }
            canvas.drawText(t.value, cx, top + 40f, value)
            var ls = 23f; label.textSize = ls
            while (label.measureText(t.label) > w - 10f && ls > 17f) { ls -= 1f; label.textSize = ls }
            canvas.drawText(t.label, cx, top + 76f, label)
            if (i > 0) canvas.drawLine(M + w * i, top + 18f, M + w * i, top + 74f, divider)
        }
    }

    private fun frame(canvas: Canvas, r: RectF, title: String, unit: String): RectF {
        canvas.drawRoundRect(r, 16f, 16f, paint(0x2A40105E, 0f))
        canvas.drawRoundRect(r, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = LINE })
        val textW = r.width() * 0.22f
        val tp = paint(INK, 25f, true)
        var s = 25f; while (tp.measureText(title) > textW - 20f && s > 18f) { s -= 1f; tp.textSize = s }
        canvas.drawText(title, r.left + 18f, r.centerY() - 4f, tp)
        canvas.drawText(unit, r.left + 18f, r.centerY() + 26f, paint(SUB, 21f))
        return RectF(r.left + textW, r.top + 14f, r.right - 18f, r.bottom - 26f)
    }

    /** Curve per run (gaps stay open), vertical fill fading to 0 %, thin guide line and sparse end labels. */
    private fun curve(canvas: Canvas, plot: RectF, samples: List<ActivityProfiles.Sample>, y: (ActivityProfiles.Sample) -> Double,
                      color: Int, yLabel: (Double) -> String, xLabel: String) {
        if (samples.size < 2) return
        val xs = samples.map { it.x }; val ys = samples.map(y)
        val x0 = xs.min(); val x1 = max(xs.max(), x0 + 1e-6)
        val moving = samples.indices.filterNot { samples[it].stopped }.map { ys[it] }.sorted().ifEmpty { ys.sorted() }
        var lo = if (samples.any { it.stopped }) 0.0 else moving[(moving.size * 0.02).toInt()]
        var hi = moving[(moving.size * 0.98).toInt().coerceAtMost(moving.size - 1)]
        if (hi - lo < 1) { hi += 1; lo -= 1 }
        fun px(v: Double) = plot.left + ((v - x0) / (x1 - x0) * plot.width()).toFloat()
        fun py(v: Double) = plot.bottom - ((v.coerceIn(lo, hi) - lo) / (hi - lo) * plot.height()).toFloat()
        val guide = paint(0x33C0B5D5, 0f).apply { strokeWidth = 1f }
        canvas.drawLine(plot.left, plot.top, plot.right, plot.top, guide); canvas.drawLine(plot.left, plot.bottom, plot.right, plot.bottom, guide)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, plot.top, 0f, plot.bottom, (color and 0x00FFFFFF) or 0x70000000, color and 0x00FFFFFF, Shader.TileMode.CLAMP) }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f; this.color = color; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        samples.indices.groupBy { samples[it].run }.values.forEach { idx ->
            if (idx.size < 2) return@forEach
            val line = Path(); val area = Path()
            // #1025: standing still is a straight line on zero; within one run the change to and from zero is a
            // vertical step, so the line stays continuous. Real gaps are separate runs and stay open.
            val vertices = runVertices(idx.map { xs[it] }, idx.map { ys[it] }, idx.map { samples[it].stopped })
            vertices.forEachIndexed { k, (vx, vy) ->
                val px = px(vx); val py = py(vy)
                if (k == 0) { line.moveTo(px, py); area.moveTo(px, plot.bottom); area.lineTo(px, py) }
                else { line.lineTo(px, py); area.lineTo(px, py) }
            }
            area.lineTo(px(xs[idx.last()]), plot.bottom); area.close()
            canvas.drawPath(area, fill); canvas.drawPath(line, stroke)
        }
        val lab = paint(SUB, 18f)
        canvas.drawText(yLabel(hi), plot.left + 4f, plot.top + 16f, lab)
        canvas.drawText(yLabel(lo), plot.left + 4f, plot.bottom - 4f, lab)
        lab.textAlign = Paint.Align.RIGHT; canvas.drawText(xLabel, plot.right, plot.bottom + 20f, lab)
    }

    /**
     * #1025: vertices of one run's continuous line. Where the sample switches between moving and standing still, a
     * vertical step at the new sample's x is inserted (previous value, then new value). Runs are split by the caller,
     * so real gaps are never joined.
     */
    fun runVertices(xs: List<Double>, ys: List<Double>, stopped: List<Boolean>): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for (k in xs.indices) {
            if (k > 0 && stopped[k - 1] != stopped[k]) out += xs[k] to ys[k - 1]
            out += xs[k] to ys[k]
        }
        return out
    }

    /** Same validated speed in km/h as the activity view; standstill = 0. */
    private fun speedProfile(context: Context, canvas: Canvas, p: ActivityProfiles.Pace, r: RectF) {
        val plot = frame(canvas, r, context.getString(R.string.share_speed_profile), "km/h")
        curve(canvas, plot, p.samples, { ActivityProfiles.speedKmh(it.y) }, ORANGE, { "%.0f".format(it) },
            "${p.samples.maxOf { it.x }.toInt()} min")
    }

    private fun heightProfile(context: Context, canvas: Canvas, e: ActivityProfiles.Elevation, r: RectF) {
        val plot = frame(canvas, r, context.getString(R.string.prof_elev), "m")
        curve(canvas, plot, e.samples, { it.y }, MINT, { "${it.toInt()}" }, "%.1f km".format(e.samples.maxOf { it.x }))
    }

    private fun footer(context: Context, canvas: Canvas, top: Float) {
        val slogan = paint(INK, 30f, true).apply { typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD_ITALIC) }
        val sloganText = context.getString(R.string.share_slogan)
        var s = 30f; while (slogan.measureText(sloganText) > W * 0.42f && s > 20f) { s -= 1f; slogan.textSize = s }
        canvas.drawText(sloganText, M, top + 56f, slogan)
        val barX = M + slogan.measureText(sloganText) + 22f
        canvas.drawRoundRect(RectF(barX, top + 20f, barX + 5f, top + 72f), 2.5f, 2.5f, paint(MINT, 0f))
        val repo = "github.com/jochenkunkel/pulselibre"
        val rp = paint(INK, 25f, true).apply { textAlign = Paint.Align.RIGHT }
        var rs = 25f; while (rp.measureText(repo) + 46f > W - M - barX - 20f && rs > 18f) { rs -= 1f; rp.textSize = rs }
        val repoW = rp.measureText(repo)
        canvas.drawText(repo, W - M, top + 46f, rp)
        val mark = 32f
        canvas.save(); canvas.translate(W - M - repoW - mark - 12f, top + 46f - mark + 6f); canvas.scale(mark / 16f, mark / 16f)
        canvas.drawPath(androidx.core.graphics.PathParser.createPathFromPathData(GITHUB_MARK), paint(INK, 0f))
        canvas.restore()
        canvas.drawText(context.getString(R.string.share_privacy), W - M, top + 80f, paint(SUB, 21f).apply { textAlign = Paint.Align.RIGHT })
    }

    /** Map first (async), then render on the UI thread, write the JPEG on a worker, then the share sheet. */
    @androidx.annotation.UiThread
    fun share(context: Context, c: Content, onFailure: () -> Unit) {
        val size = mapSize(c)
        fun finish(map: Bitmap?, project: ((Double, Double) -> PointF)?) {
            val bmp = try { render(context, c, map, project) } catch (_: Exception) { onFailure(); return }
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
        if (size == null) finish(null, null)
        else MapTrackView.snapshot(context, c.points, size.first, size.second, true) { map, project -> finish(map, project) }
    }

    @androidx.annotation.WorkerThread
    private fun write(context: Context, bmp: Bitmap): android.net.Uri {
        val dir = File(context.cacheDir, "activity_share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "pulselibre_aktivitaet_${System.currentTimeMillis() / 1000}.jpg")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
        return FileProvider.getUriForFile(context, context.packageName + ".share", file)
    }
}
