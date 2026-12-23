package de.pulselibre

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class EnergyLevelForecastTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val validProfile = EnergyLevelForecast.Profile(30, 180.0, 80.0, "MALE")
    private val now = ZonedDateTime.of(2026, 12, 3, 12, 0, 0, 0, zone)
    private val settings = EnergyLevelForecast.Settings(autoCalibration = true, targetDeficitKcal = 300)

    @Test fun mifflinStJeorUsesTheMaleVariantAsMarkedDefaultButNeverReplacesMissingBodyData() {
        assertEquals(1780.0, EnergyLevelForecast.bmrKcal(validProfile)!!, 0.001)
        assertEquals(1614.0, EnergyLevelForecast.bmrKcal(validProfile.copy(formulaParameter = "FEMALE"))!!, 0.001)
        assertEquals(1780.0, EnergyLevelForecast.bmrKcal(validProfile.copy(formulaParameter = "UNSET"))!!, 0.001)
        assertEquals(1780.0, EnergyLevelForecast.bmrKcal(validProfile.copy(formulaParameter = null))!!, 0.001)
        assertTrue(EnergyLevelForecast.usesDefaultFormula(validProfile.copy(formulaParameter = "UNSET")))
        assertFalse(EnergyLevelForecast.usesDefaultFormula(validProfile))
        assertFalse(EnergyLevelForecast.usesDefaultFormula(validProfile.copy(formulaParameter = "FEMALE")))
        assertNull(EnergyLevelForecast.bmrKcal(validProfile.copy(formulaParameter = "UNSET", ageYears = null)))
        assertNull(EnergyLevelForecast.bmrKcal(validProfile.copy(ageYears = null)))
        assertNull(EnergyLevelForecast.bmrKcal(validProfile.copy(heightCm = null)))
        assertNull(EnergyLevelForecast.bmrKcal(validProfile.copy(weightKg = null)))
    }

    @Test fun requiresFreshDirectBandActiveEnergyAndNeverTurnsMissingIntoZero() {
        val result = EnergyLevelForecast.calculate(validProfile, settings, now, null, emptyMap())
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE, result.status)
        assertEquals("active_energy_missing", result.reason)
        val stale = EnergyLevelForecast.ActiveEnergy(400.0, now.minusHours(9), "live")
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE,
            EnergyLevelForecast.calculate(validProfile, settings, now, stale, emptyMap()).status)
        val future = EnergyLevelForecast.ActiveEnergy(400.0, now.plusMinutes(1), "live")
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE,
            EnergyLevelForecast.calculate(validProfile, settings, now, future, emptyMap()).status)
    }

    @Test fun zeroMeasuredMovementIsValidButDoesNotGuaranteeTheTarget() {
        val active = EnergyLevelForecast.ActiveEnergy(0.0, now, "live")
        val result = EnergyLevelForecast.calculate(validProfile, settings.copy(autoCalibration = false), now, active, emptyMap())
        assertEquals(0, result.measuredActiveKcal)
        assertEquals(EnergyLevelForecast.Quality.LIMITED, result.quality)
        assertNotEquals(EnergyLevelForecast.Status.RELAX, result.status)
    }

    @Test fun earlyMorningDoesNotGetAnEndOfDayNegativeStatus() {
        val morning = now.withHour(7)
        val result = EnergyLevelForecast.calculate(validProfile, settings.copy(autoCalibration = false), morning,
            EnergyLevelForecast.ActiveEnergy(0.0, morning, "live"), emptyMap())
        assertEquals(EnergyLevelForecast.Status.LIKELY, result.status)
        assertTrue(requireNotNull(result.score) >= EnergyLevelForecast.LIKELY_SCORE_THRESHOLD)
    }

    @Test fun sevenCompletePriorDaysCalibrateBaselineAndTargetReachedMovesMarkerLeft() {
        val history = (1L..7L).associate { now.toLocalDate().minusDays(it) to 500.0 }
        val reached = EnergyLevelForecast.ActiveEnergy(800.0, now, "Band-Historie")
        val result = EnergyLevelForecast.calculate(validProfile, settings, now, reached, history)
        assertEquals(7, result.calibrationDays)
        assertEquals(EnergyLevelForecast.Quality.GOOD, result.quality)
        assertEquals(500, result.baselineActiveKcal)
        assertEquals(800, result.targetActiveKcal)
        assertEquals(EnergyLevelForecast.Status.RELAX, result.status)
        assertEquals(100, result.score)
    }

    @Test fun explicitIntakeSetsActiveMovementTargetWithoutClaimingDietOutcome() {
        val active = EnergyLevelForecast.ActiveEnergy(0.0, now, "live")
        val result = EnergyLevelForecast.calculate(validProfile, settings.copy(intakeKcal = 2_000, autoCalibration = false), now, active, emptyMap())
        assertEquals(520, result.targetActiveKcal) // 2,000 + 300 planned margin − 1,780 BMR
        assertEquals(EnergyLevelForecast.Status.LIKELY, result.status)
        val implausibleTarget = EnergyLevelForecast.calculate(validProfile, settings.copy(intakeKcal = 1_000), now, active, emptyMap())
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE, implausibleTarget.status)
        assertEquals("intake_target_invalid", implausibleTarget.reason)
    }

    @Test fun localDayProjectionUsesTheActualDayLengthAcrossDstChange() {
        val dstNow = ZonedDateTime.of(2026, 3, 29, 12, 0, 0, 0, zone)
        val active = EnergyLevelForecast.ActiveEnergy(0.0, dstNow, "live")
        val result = EnergyLevelForecast.calculate(validProfile, settings.copy(autoCalibration = false), dstNow, active, emptyMap())
        // The Berlin spring-forward day is 23 hours. At noon, 12/23 of the normal active-energy baseline remains.
        val expectedBaseline = 1780.0 * (EnergyLevelForecast.ActivityLevel.MODERATE.pal - 1.0)
        assertEquals((expectedBaseline * 12.0 / 23.0).roundToInt(), result.projectedActiveKcal)
    }

    @Test fun targetDisabledAndDisplayDisabledProduceNeutralStates() {
        val active = EnergyLevelForecast.ActiveEnergy(500.0, now, "live")
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE,
            EnergyLevelForecast.calculate(validProfile, settings.copy(enabled = false), now, active, emptyMap()).status)
        assertEquals(EnergyLevelForecast.Status.UNAVAILABLE,
            EnergyLevelForecast.calculate(validProfile, settings.copy(goalEnabled = false), now, active, emptyMap()).status)
    }

    @Test fun resultMarksWhenTheDefaultFormulaWasUsed() {
        val active = EnergyLevelForecast.ActiveEnergy(200.0, now, "live")
        val fixed = settings.copy(autoCalibration = false)
        val defaulted = EnergyLevelForecast.calculate(validProfile.copy(formulaParameter = "UNSET"), fixed, now, active, emptyMap())
        assertNotEquals(EnergyLevelForecast.Status.UNAVAILABLE, defaulted.status)
        assertTrue(defaulted.formulaDefaulted)
        assertEquals(1780, defaulted.bmrKcal)
        assertFalse(EnergyLevelForecast.calculate(validProfile, fixed, now, active, emptyMap()).formulaDefaulted)
    }
}
