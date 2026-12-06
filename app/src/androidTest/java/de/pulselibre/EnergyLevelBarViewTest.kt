package de.pulselibre

import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
class EnergyLevelBarViewTest {
    @Test fun neutralAndForecastStatesAreTextAccessibleAndInfoExplainsLimitations() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val view = EnergyLevelBarView(context, 0xFFFFFFFF.toInt(), 0xFFBBBBBB.toInt(), 0xFF55D8A5.toInt())
        view.measure(android.view.View.MeasureSpec.makeMeasureSpec(320, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(120, android.view.View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val status = view.findViewWithTag<TextView>("energy_level_status")
        assertEquals(context.getString(R.string.energy_missing_profile), status.text.toString())
        assertNotNull(view.findViewWithTag<android.view.View>("energy_level_bar"))
        assertNotNull(view.findViewWithTag<android.view.View>("energy_level_info"))

        view.setForecast(EnergyLevelForecast.Result(
            status = EnergyLevelForecast.Status.RELAX,
            score = 100,
            quality = EnergyLevelForecast.Quality.GOOD,
            bmrKcal = 1_700,
            baselineActiveKcal = 450,
            targetActiveKcal = 750,
            measuredActiveKcal = 800,
            projectedActiveKcal = 900,
            uncertaintyKcal = 25,
            calibrationDays = 9,
            targetDeficitKcal = 300,
            targetSource = "intake",
            measuredAt = ZonedDateTime.now(),
            source = "live",
        ))
        // #1022: supply = 750 + 1700 - 300 = 2150 kcal, use = 1700 + 900 = 2600 kcal -> deficit tendency
        assertTrue(status.text.contains(context.getString(R.string.energy_trend_deficit)))
        assertFalse(status.text.contains(context.getString(R.string.energy_trend_assumed_diet)))
        // #1032: the trend stands alone on the first line; qualifiers follow on their own line
        assertEquals(context.getString(R.string.energy_trend_deficit), status.text.toString().lineSequence().first())
        assertTrue(view.contentDescription.contains(context.getString(R.string.energy_status_relax)))
        var explanation: String? = null
        view.onInfoClick { explanation = view.explanation() }
        view.findViewWithTag<android.view.View>("energy_level_info").performClick()
        assertNotNull(explanation)
        assertTrue(requireNotNull(explanation).contains(context.getString(R.string.energy_info_limit)))
        assertTrue(requireNotNull(explanation).contains(context.getString(R.string.energy_info_target_intake, 300)))
    }

    @Test fun missingOrUnavailableForecastShowsNoTrend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val view = EnergyLevelBarView(context, 0xFFFFFFFF.toInt(), 0xFFBBBBBB.toInt(), 0xFF55D8A5.toInt())
        view.setForecast(EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null, EnergyLevelForecast.Quality.NONE,
            reason = "active_energy_missing"))
        val status = view.findViewWithTag<TextView>("energy_level_status").text.toString()
        assertEquals(context.getString(R.string.energy_missing_measurement), status)
    }
}
