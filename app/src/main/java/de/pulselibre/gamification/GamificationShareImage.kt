package de.pulselibre.gamification

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import de.pulselibre.R
import java.io.File
import java.util.UUID

/**
 * Dynamic share posters for challenges and streaks in the existing ActivityShareImage design (1080 × 1350, palette
 * #170D2B / #40105E / #65F5AC / #F7F5FF / #C0B5D5 / #FF872D). Only validated, caller-supplied text is drawn:
 * no competitor placements, no invented values and no hidden private data. Files live in a dedicated cache folder
 * and are shared read-only through the existing FileProvider.
 */
internal object GamificationShareImage {
    const val W = 1080
    const val H = 1350
    private const val M = 64f

    private const val BG = 0xFF170D2B.toInt()
    private const val GLOW = 0xFF40105E.toInt()
    private const val INK = 0xFFF7F5FF.toInt()
    private const val SUB = 0xFFC0B5D5.toInt()
    private const val MINT = 0xFF65F5AC.toInt()
    private const val ORANGE = 0xFFFF872D.toInt()
    private const val CARD = 0x33181035
    private const val CARD_LINE = 0x55A898C8

    data class GoalLine(val text: String, val satisfied: Boolean?)

    data class ChallengeContent(
        val eyebrow: String,
        /** Challenge title as frozen at acceptance. */
        val title: String,
        /** Optional localized sport label, e.g. "Laufen". */
        val sportLabel: String?,
        /** Optional drawable resource of the sport icon from the existing sport catalogue. */
        val sportIconRes: Int? = null,
        /** Actual progress/result summary from the engine, never invented. */
        val resultText: String,
        val targetText: String,
        val periodText: String,
        val tier: MedalTier,
        val tierLabel: String?,
        val goalLines: List<GoalLine>,
        val dateText: String,
        val footerNote: String? = null,
    )

    data class StreakContent(
        val eyebrow: String,
        /** Large verified day count, already formatted and proven by the streak evaluation. */
        val heroNumber: String,
        val heroUnit: String,
        val headline: String,
        val metricText: String,
        val periodText: String,
        val recordText: String?,
        val badgeText: String?,
        /** Truthful qualifier for pauses, varying goals or retroactive evaluation; null for an unbroken fixed run. */
        val qualifierText: String?,
        val nextMilestoneText: String?,
        val dateText: String,
    )

    private fun paint(color: Int, size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun background(canvas: Canvas) {
        canvas.drawColor(BG)
        val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        fun spot(x: Float, y: Float, radius: Float) {
            glow.shader = RadialGradient(x, y, radius, (GLOW and 0x00FFFFFF) or (0xAA shl 24), GLOW and 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, radius, glow)
        }
        spot(W.toFloat(), 0f, 620f)
        spot(0f, H * 0.62f, 520f)
        spot(W * 0.9f, H.toFloat(), 480f)
        val contour = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = 0x1E9A6FD0
        }
        for (k in 0 until 7) {
            val path = Path()
            val cx = if (k % 2 == 0) 870f else 190f
            val cy = if (k < 4) 310f else 1080f
            val base = 95f + (k % 4) * 74f
            for (a in 0..72) {
                val t = a / 72.0 * 2.0 * Math.PI
                val r = base * (1.0 + 0.17 * kotlin.math.sin(3.0 * t + k) + 0.07 * kotlin.math.sin(7.0 * t + 2.0 * k))
                val x = cx + (r * kotlin.math.cos(t)).toFloat() * 1.4f
                val y = cy + (r * kotlin.math.sin(t)).toFloat()
                if (a == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            canvas.drawPath(path, contour)
        }
    }

    private fun drawHeader(canvas: Canvas, eyebrow: String, dateText: String) {
        val brand = paint(INK, 38f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText("PulseLibre", W / 2f, 82f, brand)
        val eyebrowPaint = paint(MINT, 26f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(eyebrow, eyebrowPaint, W - 2 * M), W / 2f, 140f, eyebrowPaint)
        val datePaint = paint(SUB, 24f).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(dateText, datePaint, W - 2 * M), W / 2f, 186f, datePaint)
    }

    /**
     * Keeps relevant text fully visible: shrink the paint within [minSize] first and reuse that same paint for the
     * draw call; only ellipsize as a last resort when even the minimum size cannot fit.
     */
    private fun fitText(text: String, paint: Paint, maxWidth: Float, minSize: Float = 14f): String {
        if (paint.measureText(text) <= maxWidth) return text
        var size = paint.textSize
        while (size > minSize) {
            size = (size - 1f).coerceAtLeast(minSize)
            paint.textSize = size
            if (paint.measureText(text) <= maxWidth) return text
        }
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    /** Centred wrapped title, at most [maxLines] lines, shrinking from [startSize] down to [minSize]. */
    private fun drawCenteredTitle(
        canvas: Canvas,
        text: String,
        top: Float,
        startSize: Float,
        minSize: Float,
        maxLines: Int,
        color: Int = INK,
    ): Float {
        var size = startSize
        while (size >= minSize) {
            val paint = paint(color, size, true).apply { textAlign = Paint.Align.CENTER }
            val lines = wrap(text, paint, W - 2 * M)
            if (lines.size <= maxLines) {
                val lineHeight = size * 1.18f
                lines.forEachIndexed { index, line ->
                    canvas.drawText(line, W / 2f, top + size + index * lineHeight, paint)
                }
                return top + lines.size * lineHeight
            }
            size -= 2f
        }
        val paint = paint(color, minSize, true).apply { textAlign = Paint.Align.CENTER }
        val lines = wrap(text, paint, W - 2 * M).take(maxLines).toMutableList()
        if (lines.size == maxLines && lines.isNotEmpty()) lines[lines.lastIndex] = fitText(lines.last(), paint, W - 2 * M, minSize)
        val lineHeight = minSize * 1.18f
        lines.forEachIndexed { index, line -> canvas.drawText(line, W / 2f, top + minSize + index * lineHeight, paint) }
        return top + lines.size * lineHeight
    }

    private fun wrap(text: String, paint: Paint, width: Float): List<String> {
        val lines = ArrayList<String>()
        var current = ""
        for (word in text.split(' ')) {
            val next = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(next) <= width) current = next
            else {
                if (current.isNotEmpty()) lines += current
                current = word
            }
        }
        if (current.isNotEmpty()) lines += current
        return lines.ifEmpty { listOf(text) }
    }

    private fun drawFooter(context: Context, canvas: Canvas, note: String?) {
        val top = H - 116f
        val sloganPaint = paint(INK, 30f, true).apply { typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD_ITALIC) }
        val slogan = context.getString(R.string.share_slogan)
        var size = 30f
        while (sloganPaint.measureText(slogan) > W * 0.42f && size > 20f) {
            size -= 1f
            sloganPaint.textSize = size
        }
        canvas.drawText(slogan, M, top + 54f, sloganPaint)
        val barX = M + sloganPaint.measureText(slogan) + 22f
        canvas.drawRoundRect(RectF(barX, top + 18f, barX + 5f, top + 70f), 2.5f, 2.5f, paint(MINT, 0f))
        val repo = "github.com/jochenkunkel/pulselibre"
        val repoPaint = paint(INK, 25f, true).apply { textAlign = Paint.Align.RIGHT }
        var repoSize = 25f
        while (repoPaint.measureText(repo) + 46f > W - M - barX - 20f && repoSize > 18f) {
            repoSize -= 1f
            repoPaint.textSize = repoSize
        }
        canvas.drawText(repo, W - M, top + 46f, repoPaint)
        val privacy = context.getString(R.string.share_privacy)
        canvas.drawText(privacy, W - M, top + 80f, paint(SUB, 21f).apply { textAlign = Paint.Align.RIGHT })
        if (note != null) {
            val notePaint = paint(SUB, 22f).apply { textAlign = Paint.Align.CENTER }
            canvas.drawText(fitText(note, notePaint, W - 2 * M), W / 2f, top - 38f, notePaint)
        }
    }

    private fun tierAccent(tier: MedalTier): Int = when (tier) {
        MedalTier.GOLD -> 0xFFE8A83B.toInt()
        MedalTier.SILVER -> 0xFFB8C6E0.toInt()
        MedalTier.BRONZE -> 0xFFC77B49.toInt()
        MedalTier.NONE -> SUB
    }

    @androidx.annotation.UiThread
    fun renderChallenge(context: Context, content: ChallengeContent): Bitmap {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        background(canvas)
        drawHeader(canvas, content.eyebrow, content.dateText)

        // Medal and tier label block.
        val medalSize = 196f
        val hasMedal = content.tier != MedalTier.NONE
        val blockTop = 222f
        if (hasMedal) {
            ChallengeMedalRenderer.draw(canvas, content.tier, (W - medalSize) / 2f, blockTop, medalSize)
        }
        val tierLabel = content.tierLabel?.takeIf { it.isNotBlank() }
        if (tierLabel != null) {
            val labelPaint = paint(if (hasMedal) tierAccent(content.tier) else SUB, 26f, true).apply { textAlign = Paint.Align.CENTER }
            val y = if (hasMedal) blockTop + medalSize + 34f else blockTop + 40f
            canvas.drawText(fitText(tierLabel, labelPaint, W - 2 * M), W / 2f, y, labelPaint)
        }
        var y = if (hasMedal) blockTop + medalSize + 62f else blockTop + 62f
        y = drawCenteredTitle(canvas, content.title, y, 50f, 30f, 3)
        val sportLabel = content.sportLabel?.takeIf { it.isNotBlank() }
        if (sportLabel != null) {
            val sportPaint = paint(MINT, 27f, true).apply { textAlign = Paint.Align.CENTER }
            val text = fitText(sportLabel, sportPaint, W - 2 * M - 54f)
            val icon = content.sportIconRes?.let { id ->
                androidx.core.content.ContextCompat.getDrawable(context, id)?.mutate()?.apply {
                    setTint(MINT)
                    setBounds(0, 0, 34, 34)
                }
            }
            val textWidth = sportPaint.measureText(text)
            val groupWidth = if (icon != null) 44f + textWidth else textWidth
            val left = (W - groupWidth) / 2f
            if (icon != null) {
                canvas.save()
                canvas.translate(left, y + 42f - 31f)
                icon.draw(canvas)
                canvas.restore()
            }
            canvas.drawText(text, left + (if (icon != null) 44f else 0f) + textWidth / 2f, y + 42f, sportPaint)
            y += 50f
        }
        val accentY = y + 22f
        canvas.drawRoundRect(RectF(W / 2f - 42f, accentY, W / 2f + 42f, accentY + 5f), 2.5f, 2.5f, paint(if (hasMedal) tierAccent(content.tier) else MINT, 0f))

        // Result hero and goal box.
        val heroPaint = paint(INK, 44f, true).apply { textAlign = Paint.Align.CENTER }
        val heroTop = accentY + 30f
        canvas.drawText(fitText(content.resultText, heroPaint, W - 2 * M), W / 2f, heroTop + 42f, heroPaint)
        val targetPaint = paint(SUB, 26f).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(content.targetText, targetPaint, W - 2 * M), W / 2f, heroTop + 86f, targetPaint)
        val periodPaint = paint(MINT, 25f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(content.periodText, periodPaint, W - 2 * M), W / 2f, heroTop + 128f, periodPaint)

        val boxTop = heroTop + 168f
        val boxBottom = (H - 176f).coerceAtLeast(boxTop + 80f)
        val box = RectF(M, boxTop, W - M, boxBottom)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(0f, box.top, 0f, box.bottom, CARD, 0x55170D2B, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(box, 28f, 28f, cardPaint)
        canvas.drawRoundRect(box, 28f, 28f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = CARD_LINE
        })
        val boxTitle = paint(INK, 26f, true)
        canvas.drawText(fitText(content.eyebrow, boxTitle, box.width() - 56f), box.left + 28f, box.top + 44f, boxTitle)
        var rowY = box.top + 78f
        val rowPaint = paint(INK, 26f)
        val rowHeight = 34f
        val maxRows = ((box.bottom - rowY - 12f) / rowHeight).toInt().coerceAtLeast(0)
        content.goalLines.take(maxRows).forEach { line ->
            val markerPaint = paint(MINT, 26f, true)
            canvas.drawText(if (line.satisfied == true) "●" else "○", box.left + 28f, rowY, markerPaint)
            rowPaint.textSize = 26f
            rowPaint.color = if (line.satisfied == false) SUB else INK
            val lineText = fitText(line.text, rowPaint, box.width() - 92f, minSize = 16f)
            val baseline = rowY + (26f - rowPaint.textSize) * 0.35f
            canvas.drawText(lineText, box.left + 62f, baseline, rowPaint)
            rowY += rowHeight
        }
        if (content.goalLines.size > maxRows && maxRows > 0) {
            val morePaint = paint(SUB, 22f)
            canvas.drawText("+" + (content.goalLines.size - maxRows), box.right - 32f, box.bottom - 14f,
                morePaint.apply { textAlign = Paint.Align.RIGHT })
        }
        drawFooter(context, canvas, content.footerNote)
        return bitmap
    }

    @androidx.annotation.UiThread
    fun renderStreak(context: Context, content: StreakContent): Bitmap {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        background(canvas)
        drawHeader(canvas, content.eyebrow, content.dateText)

        val y = drawCenteredTitle(canvas, content.headline, 232f, 46f, 30f, 2)
        val ringCx = W / 2f
        val ringCy = (y + 250f).coerceAtMost(680f)
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 12f
            color = MINT
        }
        canvas.drawCircle(ringCx, ringCy, 170f, ringPaint)
        canvas.drawCircle(ringCx, ringCy, 146f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = 0x66C0B5D5
        })
        val numberPaint = paint(INK, 124f, true).apply { textAlign = Paint.Align.CENTER }
        // Four-digit values (and locale grouping separators) shrink to stay completely inside the ring instead of
        // being ellipsized; the unit label also shrinks before any truncation.
        val numberText = fitText(content.heroNumber, numberPaint, 300f, minSize = 58f)
        canvas.drawText(numberText, ringCx, ringCy + 24f, numberPaint)
        val unitPaint = paint(MINT, 26f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(content.heroUnit, unitPaint, 280f, minSize = 16f), ringCx, ringCy + 68f, unitPaint)
        var lineY = ringCy + 236f
        val metricPaint = paint(INK, 34f, true).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(content.metricText, metricPaint, W - 2 * M), W / 2f, lineY, metricPaint)
        lineY += 48f
        val periodPaint = paint(SUB, 26f).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(fitText(content.periodText, periodPaint, W - 2 * M), W / 2f, lineY, periodPaint)
        lineY += 30f
        canvas.drawRoundRect(RectF(W / 2f - 42f, lineY, W / 2f + 42f, lineY + 5f), 2.5f, 2.5f, paint(MINT, 0f))
        lineY += 32f
        val detailsTop = lineY.coerceAtMost(H - 330f)
        val details = listOfNotNull(content.qualifierText, content.recordText, content.badgeText, content.nextMilestoneText)
        val boxBottom = (H - 166f).coerceAtLeast(detailsTop + 70f)
        val card = RectF(M, detailsTop, W - M, boxBottom)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, card.top, 0f, card.bottom, CARD, 0x55170D2B, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(card, 28f, 28f, cardPaint)
        canvas.drawRoundRect(card, 28f, 28f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = CARD_LINE
        })
        var rowY = detailsTop + 52f
        val rowPaint = paint(INK, 27f)
        details.take(6).forEachIndexed { index, text ->
            rowPaint.textSize = 27f
            if (index == 0 && content.qualifierText != null) rowPaint.color = ORANGE else rowPaint.color = INK
            val marker = paint(if (content.qualifierText != null && index == 0) ORANGE else MINT, 26f, true)
            canvas.drawText("●", card.left + 28f, rowY, marker)
            val lineText = fitText(text, rowPaint, card.width() - 92f, minSize = 16f)
            val baseline = rowY + (27f - rowPaint.textSize) * 0.35f
            canvas.drawText(lineText, card.left + 62f, baseline, rowPaint)
            rowY += 38f
        }
        drawFooter(context, canvas, null)
        return bitmap
    }

    @androidx.annotation.UiThread
    fun shareChallenge(context: Context, content: ChallengeContent, onFailure: () -> Unit) {
        share(context, { renderChallenge(context, content) }, "challenge", onFailure)
    }

    @androidx.annotation.UiThread
    fun shareStreak(context: Context, content: StreakContent, onFailure: () -> Unit) {
        share(context, { renderStreak(context, content) }, "streak", onFailure)
    }

    @androidx.annotation.UiThread
    private fun share(context: Context, render: () -> Bitmap, prefix: String, onFailure: () -> Unit) {
        val appContext = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            val uri = try {
                val bitmap = render()
                val file = createShareFile(appContext, bitmap, prefix)
                FileProvider.getUriForFile(appContext, appContext.packageName + ".share", file)
            } catch (_: Exception) {
                null
            }
            main.post {
                if (uri == null) {
                    onFailure()
                    return@post
                }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    context.startActivity(Intent.createChooser(send, context.getString(R.string.act_share))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: RuntimeException) {
                    onFailure()
                }
            }
        }.start()
    }

    /**
     * Thread-safe poster file creation: unique names prevent concurrent shares from overwriting each other and
     * cache cleanup only removes stale files (older than [SHARE_RETENTION_MS]), never another just-created or
     * in-flight share. Files remain readable long enough for receiving apps to open the granted URI.
     */
    @androidx.annotation.WorkerThread
    internal fun createShareFile(
        context: Context,
        bitmap: Bitmap,
        prefix: String,
        nowMs: Long = System.currentTimeMillis(),
    ): File {
        val appContext = context.applicationContext
        val dir = File(appContext.cacheDir, "gamification_share").apply { mkdirs() }
        val file = synchronized(SHARE_LOCK) {
            cleanupStaleShareFiles(dir, nowMs)
            File(dir, "pulselibre_erfolg_${prefix}_${nowMs}_${UUID.randomUUID()}.jpg")
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it) }
        return file
    }

    @androidx.annotation.WorkerThread
    internal fun cleanupStaleShareFiles(dir: File, nowMs: Long, retentionMs: Long = SHARE_RETENTION_MS) {
        val cutoff = nowMs - retentionMs
        dir.listFiles()?.forEach { candidate ->
            if (candidate.isFile && candidate.lastModified() < cutoff) candidate.delete()
        }
    }

    internal const val SHARE_RETENTION_MS = 24L * 60L * 60L * 1_000L
    private val SHARE_LOCK = Any()
}
