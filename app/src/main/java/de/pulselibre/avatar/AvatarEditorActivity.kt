package de.pulselibre.avatar

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import de.pulselibre.AppPalette
import de.pulselibre.R
import java.util.concurrent.Executors

/**
 * Offline profile picture editor. Android's system document picker supplies a scoped URI;
 * no storage permissions, accounts, third-party SDKs or network calls are needed.
 */
class AvatarEditorActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var previewBitmap: Bitmap? = null
    private lateinit var crop: AvatarCropView
    private lateinit var preview: ImageView
    private lateinit var slider: SeekBar
    private lateinit var status: TextView
    private lateinit var saveButton: Button
    private lateinit var deleteButton: Button
    private lateinit var selectButton: Button

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load(uri) else if (crop.bitmap == null) {
            status.setText(R.string.avatar_no_image)
        }
    }

    private val refreshPreview = Runnable {
        val bitmap = crop.bitmap ?: return@Runnable
        if (crop.cropSize < 1) return@Runnable
        val rendered = AvatarImageProcessor.export(
            bitmap, crop.cropSize, crop.zoom, crop.offsetX, crop.offsetY, crop.rotation, 160)
        preview.setImageBitmap(rendered)
        previewBitmap?.recycle()
        previewBitmap = rendered
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun button(label: Int, primary: Boolean = false): Button {
        val palette = AppPalette.of(this)
        return Button(this).apply {
            setText(label)
            isAllCaps = false
            minimumHeight = dp(48)
            setTextColor(if (primary) Color.WHITE else palette.ink)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (primary) palette.primary else palette.tinted)
                if (!primary) setStroke(dp(1), palette.track)
            }
        }
    }

    private fun label(id: Int, size: Float, color: Int): TextView =
        TextView(this).apply { setText(id); textSize = size; setTextColor(color) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val palette = AppPalette.of(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(12))
        }
        content.addView(label(R.string.avatar_editor_title, 24f, palette.ink).apply {
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        content.addView(label(R.string.avatar_editor_description, 14f, palette.muted).apply {
            setPadding(0, dp(6), 0, dp(16))
        })

        crop = AvatarCropView(this).apply {
            tag = "avatar_crop_surface"
            background = GradientDrawable().apply {
                setColor(palette.card)
                cornerRadius = dp(18).toFloat()
            }
        }
        content.addView(crop, LinearLayout.LayoutParams(-1, dp(292)))
        val adjustments = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        val minus = button(R.string.avatar_zoom_out)
        val plus = button(R.string.avatar_zoom_in)
        slider = SeekBar(this).apply {
            max = 400
            progress = 0
            contentDescription = getString(R.string.avatar_zoom)
            tag = "avatar_zoom_slider"
        }
        adjustments.addView(minus, LinearLayout.LayoutParams(dp(54), dp(48)))
        adjustments.addView(slider, LinearLayout.LayoutParams(0, dp(48), 1f))
        adjustments.addView(plus, LinearLayout.LayoutParams(dp(54), dp(48)))
        content.addView(label(R.string.avatar_zoom, 14f, palette.ink))
        content.addView(adjustments)

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rotate = button(R.string.avatar_rotate)
        val reset = button(R.string.avatar_reset)
        tools.addView(rotate, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginEnd = dp(6)
        })
        tools.addView(reset, LinearLayout.LayoutParams(0, dp(48), 1f))
        content.addView(tools)

        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        preview = ImageView(this).apply {
            tag = "avatar_preview"
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.track)
            }
            clipToOutline = true
            contentDescription = getString(R.string.avatar_preview)
        }
        previewRow.addView(preview, LinearLayout.LayoutParams(dp(74), dp(74)))
        previewRow.addView(label(R.string.avatar_preview, 16f, palette.ink).apply {
            setPadding(dp(14), 0, 0, 0)
        })
        content.addView(previewRow)

        selectButton = button(R.string.avatar_choose)
        content.addView(selectButton, LinearLayout.LayoutParams(-1, dp(48)))
        status = label(R.string.avatar_file_hint, 12f, palette.muted).apply {
            setPadding(0, dp(8), 0, dp(6))
            tag = "avatar_upload_status"
        }
        content.addView(status)

        deleteButton = button(R.string.avatar_remove).apply {
            visibility = if (AvatarStore.exists(this@AvatarEditorActivity)) View.VISIBLE else View.GONE
        }
        content.addView(deleteButton, LinearLayout.LayoutParams(-1, dp(48)))
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(10), dp(18), dp(12))
            tag = "avatar_editor_actions"
        }
        val cancel = button(R.string.action_cancel)
        cancel.tag = "avatar_cancel"
        saveButton = button(R.string.avatar_save, primary = true).apply {
            isEnabled = false
            alpha = 0.5f
            tag = "avatar_save"
        }
        bottom.addView(cancel, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginEnd = dp(8)
        })
        bottom.addView(saveButton, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(bottom)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val navigationBarBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            bottom.setPadding(dp(18), dp(10), dp(18), dp(12) + navigationBarBottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        crop.onChanged = {
            slider.progress = ((crop.zoom - 1f) * 100).toInt().coerceIn(0, 400)
            main.removeCallbacks(refreshPreview)
            main.postDelayed(refreshPreview, 100)
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) crop.setZoom(1f + progress / 100f)
            }
            override fun onStartTrackingTouch(view: SeekBar) {}
            override fun onStopTrackingTouch(view: SeekBar) {}
        })
        minus.setOnClickListener { crop.setZoom(crop.zoom - 0.1f) }
        plus.setOnClickListener { crop.setZoom(crop.zoom + 0.1f) }
        rotate.setOnClickListener { crop.rotate90() }
        reset.setOnClickListener { crop.reset() }
        selectButton.setOnClickListener { choosePicture() }
        cancel.setOnClickListener { finish() }
        saveButton.setOnClickListener { savePicture() }
        deleteButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.avatar_remove)
                .setMessage(R.string.avatar_remove_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.avatar_remove) { _, _ ->
                    if (AvatarStore.remove(this)) {
                        setResult(Activity.RESULT_OK)
                        finish()
                    } else {
                        Toast.makeText(this, R.string.avatar_error_saving, Toast.LENGTH_LONG).show()
                    }
                }.show()
        }
        if (savedInstanceState == null) {
            val existing = AvatarStore.read(this)
            if (existing == null) {
                choosePicture()
            } else {
                // A saved avatar can be inspected, rotated or replaced without picking again.
                crop.bitmap = existing
                saveButton.isEnabled = true
                saveButton.alpha = 1f
            }
        }
    }

    private fun choosePicture() = picker.launch(arrayOf("image/jpeg", "image/png", "image/webp"))

    private fun load(uri: android.net.Uri) {
        val request = ++generation
        status.setText(R.string.avatar_processing)
        saveButton.isEnabled = false
        saveButton.alpha = 0.5f
        worker.execute {
            val result = runCatching { AvatarImageProcessor.decode(applicationContext, uri) }
            runOnUiThread {
                if (isDestroyed || isFinishing || request != generation) {
                    result.getOrNull()?.recycle()
                    return@runOnUiThread
                }
                result.onSuccess { bitmap ->
                    crop.bitmap?.recycle()
                    crop.bitmap = bitmap
                    status.setText(R.string.avatar_file_hint)
                    saveButton.isEnabled = true
                    saveButton.alpha = 1f
                }.onFailure { error ->
                    status.text = error.localizedMessage ?: getString(R.string.avatar_error_reading)
                    Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun savePicture() {
        val selected = crop.bitmap ?: return
        if (crop.cropSize < 1) return
        val result = AvatarImageProcessor.export(
            selected, crop.cropSize, crop.zoom, crop.offsetX, crop.offsetY, crop.rotation)
        saveButton.isEnabled = false
        status.setText(R.string.avatar_processing)
        worker.execute {
            val success = try { AvatarStore.save(applicationContext, result) } finally { result.recycle() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (success) {
                    setResult(Activity.RESULT_OK)
                    finish()
                } else {
                    saveButton.isEnabled = true
                    status.setText(R.string.avatar_error_saving)
                }
            }
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(refreshPreview)
        worker.shutdownNow()
        if (::crop.isInitialized) crop.bitmap?.recycle()
        previewBitmap?.recycle()
        super.onDestroy()
    }
}
