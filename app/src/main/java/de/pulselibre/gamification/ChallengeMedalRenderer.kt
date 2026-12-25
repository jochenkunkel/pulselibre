package de.pulselibre.gamification

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.DashPathEffect
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.PathParser
import java.util.concurrent.ConcurrentHashMap

/**
 * Local, audited Android Canvas renderer for the original PR #1380 medal SVGs. The artwork is converted at build
 * time (tools/svg_challenge_medals_to_android.py) into path/gradient primitives; the SVG originals stay untouched in
 * assets/challenges. No runtime SVG engine, font, script or network access is used.
 */
internal object ChallengeMedalRenderer {
    private data class PreparedShape(val path: Path, val shape: MedalShape)

    private val cache = ConcurrentHashMap<String, List<PreparedShape>>()

    fun artwork(tier: MedalTier): MedalArtwork? = when (tier) {
        MedalTier.GOLD -> MedalArtworkData.GOLD
        MedalTier.SILVER -> MedalArtworkData.SILVER
        MedalTier.BRONZE -> MedalArtworkData.BRONZE
        MedalTier.NONE -> null
    }

    private fun prepared(tierId: String): List<PreparedShape> = cache.getOrPut(tierId) {
        val artwork = MedalArtworkData.artwork(tierId) ?: return@getOrPut emptyList()
        artwork.shapes.map { shape ->
            PreparedShape(PathParser.createPathFromPathData(shape.pathData), shape)
        }
    }

    /**
     * Draws [tier] into the square [left]/[top]/[size]; [tier] NONE draws nothing. [size] is the visible medal box,
     * the artwork keeps its original viewBox aspect ratio.
     */
    fun draw(canvas: Canvas, tier: MedalTier, left: Float, top: Float, size: Float) {
        val artwork = artwork(tier) ?: return
        canvas.save()
        canvas.translate(left, top)
        val scale = size / maxOf(artwork.viewBoxWidth, artwork.viewBoxHeight)
        canvas.scale(scale, scale)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (item in prepared(artwork.tierId)) {
            val shape = item.shape
            fill.shader = shader(shape.fillGradient)
            shape.fillColor?.let { fill.color = it }
            if (fill.shader != null || shape.fillColor != null) canvas.drawPath(item.path, fill)
            val strokeShader = shader(shape.strokeGradient)
            if (shape.strokeColor != null || strokeShader != null) {
                stroke.shader = strokeShader
                shape.strokeColor?.let { stroke.color = it }
                stroke.strokeWidth = shape.strokeWidth
                stroke.strokeCap = when (shape.strokeCap) {
                    "round" -> Paint.Cap.ROUND
                    "square" -> Paint.Cap.SQUARE
                    else -> Paint.Cap.BUTT
                }
                stroke.strokeJoin = when (shape.strokeJoin) {
                    "round" -> Paint.Join.ROUND
                    "bevel" -> Paint.Join.BEVEL
                    else -> Paint.Join.MITER
                }
                stroke.pathEffect = shape.dash?.takeIf { it.isNotEmpty() }
                    ?.let { DashPathEffect(it.toFloatArray(), 0f) }
                canvas.drawPath(item.path, stroke)
            }
        }
        canvas.restore()
    }

    private fun shader(gradient: MedalGradient?): Shader? {
        if (gradient == null || gradient.stops.isEmpty()) return null
        val colors = gradient.stops.map { it.color }.toIntArray()
        val positions = gradient.stops.map { it.offset }.toFloatArray()
        val monotonic = positions.indices.all { i -> i == 0 || positions[i] >= positions[i - 1] }
        val validPositions = if (monotonic) positions else null
        return if (gradient.type == "radial") {
            val radius = gradient.radius.takeIf { it > 0f } ?: return null
            RadialGradient(gradient.cx, gradient.cy, radius, colors, validPositions, Shader.TileMode.CLAMP)
        } else {
            LinearGradient(gradient.x1, gradient.y1, gradient.x2, gradient.y2, colors, validPositions, Shader.TileMode.CLAMP)
        }
    }
}

/** Reusable medal view for lists and detail screens (TalkBack description stays caller-owned). */
class ChallengeMedalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private var tier: MedalTier = MedalTier.NONE

    fun setMedal(value: MedalTier) {
        if (tier == value) return
        tier = value
        invalidate()
    }

    fun medal(): MedalTier = tier

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f || tier == MedalTier.NONE) return
        ChallengeMedalRenderer.draw(canvas, tier, (width - size) / 2f, (height - size) / 2f, size)
    }
}
