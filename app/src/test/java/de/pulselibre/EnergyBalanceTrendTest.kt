package de.pulselibre

import de.pulselibre.EnergyBalanceTrend.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1022: synthetic forecasts only. */
class EnergyBalanceTrendTest {
    private fun result(projected: Int, baseline: Int = 500, uncertainty: Int = 50, intakeTarget: Int? = null,
                       quality: EnergyLevelForecast.Quality = EnergyLevelForecast.Quality.GOOD) = EnergyLevelForecast.Result(
        status = EnergyLevelForecast.Status.LIKELY, score = 60, quality = quality, bmrKcal = 1_600,
        baselineActiveKcal = baseline, targetActiveKcal = intakeTarget ?: baseline, projectedActiveKcal = projected,
        uncertaintyKcal = uncertainty, targetDeficitKcal = 200, targetSource = if (intakeTarget != null) "intake" else "activity_level")

    @Test fun moreMovementThanUsualIsADeficitTendencyLeft() {
        val t = EnergyBalanceTrend.of(result(projected = 900))!!
        assertEquals(-400, t.balanceKcal); assertEquals(Zone.DEFICIT, t.zone)
        assertTrue(t.position < 0f); assertFalse(t.uncertain); assertTrue(t.assumedNormalDiet)
    }

    @Test fun usualMovementIsBalance() {
        val t = EnergyBalanceTrend.of(result(projected = 560))!!
        assertEquals(Zone.BALANCE, t.zone); assertEquals(-60, t.balanceKcal)
    }

    @Test fun lessMovementThanUsualIsASurplusTendencyRight() {
        val t = EnergyBalanceTrend.of(result(projected = 100))!!
        assertEquals(Zone.SURPLUS, t.zone); assertTrue(t.position > 0f)
    }

    @Test fun enteredIntakeReplacesTheNormalDietAssumption() {
        // intake = target 700 + bmr 1600 - margin 200 = 2100; use = 1600 + 600 = 2200
        val t = EnergyBalanceTrend.of(result(projected = 600, intakeTarget = 700))!!
        assertEquals(-100, t.balanceKcal); assertFalse(t.assumedNormalDiet)
    }

    @Test fun positionIsClampedAndUncertaintyIsFlagged() {
        assertEquals(-1f, EnergyBalanceTrend.of(result(projected = 3_000))!!.position)
        assertTrue(EnergyBalanceTrend.of(result(projected = 900, uncertainty = 500))!!.uncertain)
        assertTrue(EnergyBalanceTrend.of(result(projected = 900, quality = EnergyLevelForecast.Quality.LIMITED))!!.uncertain)
    }

    @Test fun unavailableOrIncompleteForecastGivesNoTrend() {
        assertNull(EnergyBalanceTrend.of(null))
        assertNull(EnergyBalanceTrend.of(EnergyLevelForecast.Result(EnergyLevelForecast.Status.UNAVAILABLE, null,
            EnergyLevelForecast.Quality.NONE, reason = "active_energy_missing")))
        assertNull(EnergyBalanceTrend.of(result(projected = 500).copy(projectedActiveKcal = null)))
    }
}
