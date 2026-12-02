package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import de.pulselibre.AppPalette
import de.pulselibre.DesignTokens
import de.pulselibre.DialogProbe
import de.pulselibre.R
import de.pulselibre.WeightStepper

/** Builds the quick weight editor while leaving persistence and refresh ownership with the caller. */
internal class QuickWeightDialogBuilder(
    private val context: Context,
    private val initialValue: String,
    private val onSave: (Double) -> Unit,
) {
    fun show() {
        val density = context.resources.displayMetrics.density
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            gravity = Gravity.CENTER
            textSize = 26f
            setText(initialValue.replace('.', ','))
            setSelectAllOnFocus(true)
            hint = "kg"
            contentDescription = context.getString(R.string.main_weight_input_cd)
            tag = "weight_input"
        }
        fun stepButton(label: String, delta: Double, description: String) = TextView(context).apply {
            text = label
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(DesignTokens.BRAND_PURPLE)
                cornerRadius = 14 * density
            }
            contentDescription = description
            isClickable = true
            isFocusable = true
            setOnClickListener {
                input.setText(WeightStepper.format(WeightStepper.step(input.text.toString(), delta), context.resources.configuration.locales[0]))
                input.setSelection(input.text.length)
            }
            val repeat = object : Runnable {
                override fun run() {
                    performClick()
                    postDelayed(this, 120L)
                }
            }
            setOnLongClickListener { post(repeat); true }
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    view.removeCallbacks(repeat)
                }
                false
            }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(stepButton("−", -WeightStepper.STEP_KG, context.getString(R.string.main_weight_minus_cd)).apply { tag = "weight_minus" },
                LinearLayout.LayoutParams(dp(56, density), dp(56, density)))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(8, density)
                marginEnd = dp(8, density)
            })
            addView(stepButton("+", WeightStepper.STEP_KG, context.getString(R.string.main_weight_plus_cd)).apply { tag = "weight_plus" },
                LinearLayout.LayoutParams(dp(56, density), dp(56, density)))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20, density), dp(8, density), dp(20, density), 0)
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(context).apply {
                text = context.getString(R.string.main_weight_step)
                textSize = 12f
                setTextColor(AppPalette.of(context).muted)
                gravity = Gravity.CENTER
                setPadding(0, dp(8, density), 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.main_weight_title)
            .setView(content)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()
        DialogProbe.track(dialog).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = WeightStepper.parse(input.text.toString())
            if (value == null || value !in WeightStepper.MIN_KG..WeightStepper.MAX_KG) {
                Toast.makeText(context, R.string.main_weight_invalid, Toast.LENGTH_LONG).show()
            } else {
                onSave(value)
                dialog.dismiss()
            }
        }
        input.requestFocus()
    }

    private fun dp(value: Int, density: Float) = (value * density + 0.5f).toInt()
}
