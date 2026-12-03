package de.pulselibre.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.min

/** Native Android crop surface with pan, pinch zoom, mouse wheel and arrow-key support. */
internal class AvatarCropView(context: Context) : View(context) {
    var bitmap: Bitmap? = null
        set(value) { field = value; reset(); invalidate() }
    var zoom: Float = 1f
        private set
    var rotation: Int = 0
        private set
    var offsetX: Float = 0f
        private set
    var offsetY: Float = 0f
        private set
    var onChanged: (() -> Unit)? = null

    private val picturePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA0000000.toInt() }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = dp(2f); style = Paint.Style.STROKE
    }
    private val mask = Path()
    private var lastX = 0f
    private var lastY = 0f

    private val detector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setZoom(zoom * detector.scaleFactor)
                return true
            }
        })

    private fun dp(value: Float) = value * resources.displayMetrics.density
    val cropSize: Int get() = min(width, height)

    init {
        isFocusable = true
        contentDescription = "Bildausschnitt. Mit einem Finger verschieben, mit zwei Fingern zoomen oder Pfeiltasten verwenden."
    }

    fun setZoom(value: Float) {
        zoom = value.coerceIn(1f, 5f)
        constrain()
        invalidate()
        onChanged?.invoke()
    }

    fun rotate90() {
        rotation = (rotation + 90) % 360
        constrain()
        invalidate()
        onChanged?.invoke()
    }

    fun reset() {
        zoom = 1f
        rotation = 0
        offsetX = 0f
        offsetY = 0f
        invalidate()
        onChanged?.invoke()
    }

    private fun constrain() {
        val image = bitmap ?: return
        if (cropSize < 1) return
        val (x, y) = AvatarImageProcessor.clampOffsets(
            image, cropSize, zoom, rotation, offsetX, offsetY)
        offsetX = x
        offsetY = y
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        constrain()
        onChanged?.invoke()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        val side = cropSize.toFloat()
        if (side <= 0f) return
        val left = (width - side) / 2f
        val top = (height - side) / 2f
        canvas.save()
        canvas.clipRect(left, top, left + side, top + side)
        canvas.translate(width / 2f + offsetX, height / 2f + offsetY)
        canvas.rotate(rotation.toFloat())
        val w = if (rotation % 180 == 0) image.width else image.height
        val h = if (rotation % 180 == 0) image.height else image.width
        val scale = side * zoom / min(w, h)
        canvas.scale(scale, scale)
        canvas.drawBitmap(image, -image.width / 2f, -image.height / 2f, picturePaint)
        canvas.restore()

        mask.reset()
        mask.fillType = Path.FillType.EVEN_ODD
        mask.addRect(left, top, left + side, top + side, Path.Direction.CW)
        val radius = side / 2f - dp(2f)
        mask.addCircle(width / 2f, height / 2f, radius, Path.Direction.CW)
        canvas.drawPath(mask, shade)
        canvas.drawCircle(width / 2f, height / 2f, radius, outline)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        detector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                lastX = event.getX(0)
                lastY = event.getY(0)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!detector.isInProgress && event.pointerCount == 1) {
                    offsetX += event.x - lastX
                    offsetY += event.y - lastY
                    constrain()
                    invalidate()
                    onChanged?.invoke()
                }
                lastX = event.getX(0)
                lastY = event.getY(0)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining)
                lastY = event.getY(remaining)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && bitmap != null) {
            val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            setZoom(zoom + delta * 0.1f)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = dp(8f)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> offsetX -= step
            KeyEvent.KEYCODE_DPAD_RIGHT -> offsetX += step
            KeyEvent.KEYCODE_DPAD_UP -> offsetY -= step
            KeyEvent.KEYCODE_DPAD_DOWN -> offsetY += step
            else -> return super.onKeyDown(keyCode, event)
        }
        constrain()
        invalidate()
        onChanged?.invoke()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
