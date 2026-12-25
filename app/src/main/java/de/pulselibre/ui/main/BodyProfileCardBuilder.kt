package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.AgeCalculator
import de.pulselibre.AppPalette
import de.pulselibre.Bmi
import de.pulselibre.BodyProfileBatteryView
import de.pulselibre.DesignTokens
import de.pulselibre.DomainText
import de.pulselibre.EnergyLevelBarView
import de.pulselibre.PlIcon
import de.pulselibre.R
import de.pulselibre.StressLevelBarView
import de.pulselibre.SpO2DisplaySettings
import java.text.NumberFormat
import java.time.LocalDate

/** Builds the body-profile card and keeps its display refresh separate from screen coordination. */
internal class BodyProfileCardBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val onShowDataInfo: () -> Unit,
    private val onOpenSettings: (refresh: () -> Unit) -> Unit,
    private val showQuickWeight: (onSaved: () -> Unit) -> Unit,
    private val showBmiInfo: (Bmi.Assessment) -> Unit,
    private val showEnergyInfo: (String) -> Unit,
    /** Optional compact streak summary inserted directly below stress and energy level. */
    private val streakSummaryView: View? = null,
) {
    data class Result(
        val view: LinearLayout,
        val avatar: BodyProfileBatteryView,
        val stress: StressLevelBarView,
        val energy: EnergyLevelBarView,
        val refresh: () -> Unit,
    )

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        this.text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
    }

    fun build(): Result {
        val heroText = DesignTokens.heroText(palette.dark)
        val heroSecondary = DesignTokens.heroSecondary(palette.dark)
        val heroAccent = DesignTokens.heroAccent(palette.dark)
        val compactProfile = context.resources.configuration.screenWidthDp < 340 || context.resources.configuration.fontScale >= 1.3f
        val bodyCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                DesignTokens.heroColors(palette.dark),
            ).apply {
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), DesignTokens.heroStroke(palette.dark))
            }
            elevation = dp(2).toFloat()
        }
        val bodyHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (!compactProfile) bodyHeader.addView(ImageView(context).apply {
            setImageDrawable(PlIcon.drawable(context, PlIcon.PROFILE, 22, Color.WHITE))
            scaleType = ImageView.ScaleType.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                setColor(DesignTokens.BRAND_PURPLE)
                cornerRadius = dp(11).toFloat()
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })
        val titleColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(text(context.getString(R.string.main_profile_title), DesignTokens.GROUP_TITLE_SP, heroText, true).apply {
            DesignTokens.heading(this, DesignTokens.GROUP_TITLE_SP, heroText)
        })
        titleColumn.addView(text(context.getString(R.string.main_profile_tap_edit), 13f, heroSecondary).apply {
            setPadding(0, dp(2), 0, 0)
            maxLines = 2
        })
        bodyHeader.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
        val healthInfo = FrameLayout(context).apply {
            addView(PlIcon.view(context, PlIcon.INFO, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            contentDescription = context.getString(R.string.main_data_info_cd)
            isClickable = true
            isFocusable = true
            setOnClickListener { onShowDataInfo() }
        }
        bodyHeader.addView(healthInfo, LinearLayout.LayoutParams(dp(48), dp(48)))
        bodyCard.addView(bodyHeader)

        val bodyRow = LinearLayout(context).apply {
            tag = "body_profile_values_row"
            orientation = if (compactProfile) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (compactProfile) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
        }
        val avatarSize = if (compactProfile) 72 else 68
        val bodyFigure = BodyProfileBatteryView(context, avatarSize, heroText, heroAccent)
        bodyRow.addView(bodyFigure, LinearLayout.LayoutParams(if (compactProfile) -2 else dp(avatarSize), -2).apply {
            if (compactProfile) bottomMargin = dp(6) else marginEnd = dp(14)
        })
        val bodyValues = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        bodyRow.addView(bodyValues, if (compactProfile) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
        bodyCard.addView(bodyRow)
        val bodyStress = StressLevelBarView(context, heroText, heroSecondary, heroAccent)
        bodyCard.addView(bodyStress, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val bodyEnergy = EnergyLevelBarView(context, heroText, heroSecondary, heroAccent)
        bodyEnergy.onInfoClick { showEnergyInfo(bodyEnergy.explanation()) }
        bodyCard.addView(bodyEnergy, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        streakSummaryView?.let { bodyCard.addView(it, LinearLayout.LayoutParams(-1, -2)) }

        fun refreshBodyCard() {
            val preferences = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
            bodyValues.removeAllViews()
            var pairRow: LinearLayout? = null
            bodyFigure.avatar.contentDescription = context.getString(R.string.main_body_figure_cd)
            val heightText = preferences.getString("height_cm", "").orEmpty()
            val weightText = preferences.getString("weight_kg", "").orEmpty()
            val age = AgeCalculator.currentAge(
                preferences.getString("birth_date", ""),
                preferences.getString("age_years", ""),
                LocalDate.now(),
            )
            val bmi = Bmi.assess(weightText.replace(',', '.').toDoubleOrNull(), heightText.replace(',', '.').toDoubleOrNull(), age)
            val bmiFormat = NumberFormat.getNumberInstance(context.resources.configuration.locales[0]).apply {
                maximumFractionDigits = 1
                minimumFractionDigits = 1
            }
            val bmiTone = when (bmi.category?.tone) {
                Bmi.Tone.GREEN -> DesignTokens.MINT
                Bmi.Tone.YELLOW -> Color.rgb(240, 196, 40)
                Bmi.Tone.RED -> Color.rgb(255, 107, 120)
                null -> heroSecondary
            }
            fun add(
                icon: PlIcon,
                title: String,
                value: String,
                valueColor: Int = heroText,
                extra: String? = null,
                tagName: String? = null,
                description: String? = null,
                onClick: (() -> Unit)? = null,
            ) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(ImageView(context).apply {
                    setImageDrawable(PlIcon.drawable(context, icon, 20, heroAccent))
                    scaleType = ImageView.ScaleType.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(22), dp(22)))
                if (!compactProfile) {
                    val stack = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
                    stack.addView(text(title, 11f, heroSecondary))
                    stack.addView(text(value, 15f, valueColor, true).apply { maxLines = 1 })
                    if (extra != null) {
                        val span = SpannableString(extra)
                        if (extra.startsWith("●")) span.setSpan(ForegroundColorSpan(bmiTone), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        stack.addView(text("", 11f, heroSecondary).apply {
                            this.text = span
                            contentDescription = extra.removePrefix("● ")
                            maxLines = 1
                        })
                    }
                    row.addView(stack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
                    if (onClick != null) {
                        row.isClickable = true
                        row.isFocusable = true
                        row.setOnClickListener { onClick() }
                        row.minimumHeight = dp(48)
                        if (tagName != null) row.tag = tagName
                        if (description != null) row.contentDescription = description
                    }
                    val line = pairRow ?: LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }.also {
                        bodyValues.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
                        pairRow = it
                    }
                    line.addView(row, LinearLayout.LayoutParams(0, -2, 1f))
                    if (line.childCount == 2) pairRow = null
                    return
                }
                val stack = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
                stack.addView(text(title, 12f, heroSecondary))
                stack.addView(text(value, 15f, valueColor, true))
                row.addView(stack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
                bodyValues.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = if (extra != null) dp(0) else dp(3)
                })
                if (extra != null) {
                    val span = SpannableString(extra)
                    if (extra.startsWith("●")) span.setSpan(ForegroundColorSpan(bmiTone), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    bodyValues.addView(text("", 11f, heroSecondary).apply {
                        this.text = span
                        contentDescription = extra.removePrefix("● ")
                    }, LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(2)
                        bottomMargin = dp(0)
                        marginStart = dp(28)
                    })
                }
                if (onClick != null) {
                    row.isClickable = true
                    row.isFocusable = true
                    row.setOnClickListener { onClick() }
                    row.minimumHeight = dp(48)
                    if (tagName != null) row.tag = tagName
                    if (description != null) row.contentDescription = description
                }
            }
            add(PlIcon.HEIGHT, context.getString(R.string.main_body_height), if (heightText.isBlank()) "–" else "$heightText cm")
            add(
                PlIcon.WEIGHT,
                context.getString(R.string.main_body_weight),
                if (weightText.isBlank()) "–" else "$weightText kg",
                tagName = "body_weight_row",
                description = context.getString(
                    R.string.main_body_weight_cd,
                    if (weightText.isBlank()) context.getString(R.string.main_body_weight_unset)
                    else context.getString(R.string.main_body_weight_kg_words, weightText),
                ),
            ) { showQuickWeight { refreshBodyCard() } }
            add(PlIcon.AGE, context.getString(R.string.main_body_age), age?.let { context.getString(R.string.main_body_age_years, it) } ?: "–")
            add(
                PlIcon.BMI,
                context.getString(R.string.main_body_bmi),
                bmi.value?.let { bmiFormat.format(it) + " kg/m²" } ?: "–",
                extra = bmi.category?.let { "● " + DomainText.tr(context, it.label) } ?: bmi.note?.let { DomainText.tr(context, it) },
            ) { showBmiInfo(bmi) }
            bodyCard.contentDescription = context.getString(R.string.main_body_card_cd) +
                (0 until bodyValues.childCount).joinToString(", ") { i ->
                    fun collect(view: View): String = when (view) {
                        is TextView -> view.text.toString()
                        is ViewGroup -> (0 until view.childCount).joinToString(" ") { collect(view.getChildAt(it)) }
                        else -> ""
                    }
                    collect(bodyValues.getChildAt(i))
                }
        }

        refreshBodyCard()
        bodyCard.isClickable = true
        bodyCard.isFocusable = true
        bodyCard.setOnClickListener { onOpenSettings(::refreshBodyCard) }
        return Result(bodyCard, bodyFigure, bodyStress, bodyEnergy, ::refreshBodyCard)
    }
}
