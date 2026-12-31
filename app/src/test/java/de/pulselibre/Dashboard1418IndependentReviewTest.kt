package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Independent W16K/#1418 review probes. Synthetic data only; no production changes. */
class Dashboard1418IndependentReviewTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    @Test fun legacyConfigMigrationKeepsMultipleTilesAndOptionsAndIgnoresOnlyBrokenRecord() {
        val raw = listOf(
            "Herzfrequenz\u001eweek_avg,today_min",
            "Schritte (Tageszähler)\u001egoal,week_avg",
            "Sauerstoffsättigung · SpO₂\u001espo2_bands",
            "kaputt\u001e", // malformed record (no field separator)
            "Unbekannte Kachel\u001etrend",
            "Herzfrequenz\u001etrend", // duplicate legacy resolved ID must not replace first
        ).joinToString("\u001f")
        val decoded = DashboardTileCatalog.decodeConfigs(raw)
        val migrated = DashboardTilePreferences.migrateConfigKeys(decoded)

        assertEquals(
            setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.TODAY_MIN),
            migrated[DashboardTileCatalog.HEART],
        )
        assertEquals(
            setOf(DashboardTileFeature.GOAL, DashboardTileFeature.WEEK_AVG),
            migrated[DashboardTileCatalog.STEPS],
        )
        assertEquals(
            setOf(DashboardTileFeature.SPO2_BANDS),
            migrated[DashboardTileCatalog.SPO2],
        )
        assertNull(migrated["Unbekannte Kachel"])
        assertEquals(3, migrated.size)
        assertEquals(migrated, DashboardTileCatalog.decodeConfigs(DashboardTileCatalog.encodeConfigs(migrated)))
    }

    @Test fun tileIdsStayLanguageIndependentUnderTurkishDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ROOT)
            val rootIds = DashboardMeasurement.entries
                .filter { it != DashboardMeasurement.GOAL }
                .associateWith { DashboardTileCatalog.idFor(it) }
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            for (metric in rootIds.keys) {
                assertEquals(
                    "tile id for $metric must not depend on the default locale",
                    rootIds.getValue(metric),
                    DashboardTileCatalog.idFor(metric),
                )
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun missingAndSingleGaugePointsNeverBecomeZero() {
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.STRESS))!!
        val today = LocalDate.of(2026, 12, 28)
        val zone = ZoneId.of("Europe/Berlin")
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val day = DashboardDay(today, zone)

        val empty = DashboardStatisticsCalculator.summarize(
            descriptor,
            TileInsightCalc.summarize(DashboardMeasurement.STRESS, emptyList(), day, now, emptyList()),
            emptyMap(), today,
        )
        assertFalse(empty.todayMin.available)
        assertFalse(empty.todayAverage.available)
        assertFalse(empty.todayMax.available)
        assertNull(empty.current)

        val single = DashboardStatisticsCalculator.summarize(
            descriptor,
            TileInsightCalc.summarize(
                DashboardMeasurement.STRESS,
                listOf(DayObservation(today.atTime(9, 0).atZone(zone).toInstant(), 42)),
                day, now, emptyList(),
            ),
            emptyMap(), today,
        )
        assertEquals(42.0, single.todayMin.value!!, 0.0)
        assertEquals(42.0, single.todayAverage.value!!, 0.0)
        assertEquals(42.0, single.todayMax.value!!, 0.0)
    }

    @Test fun periodWindowHandlesLeapDayAndDSTLocalBoundaries() {
        // Leap day 2028-02-29 is a normal local day; DST start 2026-03-29 is 23h.
        val today = LocalDate.of(2028, 3, 1)
        val daily = mapOf(
            LocalDate.of(2028, 2, 29) to 7.0,
            LocalDate.of(2028, 2, 28) to 5.0,
            LocalDate.of(2028, 2, 27) to 6.0,
        )
        val stats = DashboardStatisticsCalculator.period(daily, today, 7)
        assertEquals(3, stats.validDays)
        assertEquals(5.0, stats.min.value!!, 0.0)
        assertEquals(6.0, stats.average.value!!, 0.0)
        assertEquals(7.0, stats.max.value!!, 0.0)

        val spring = LocalDate.of(2026, 3, 29)
        val points = listOf(
            spring.atTime(0, 30).atZone(berlin).toInstant() to 10.0,
            spring.atTime(23, 30).atZone(berlin).toInstant() to 20.0,
            spring.plusDays(1).atStartOfDay(berlin).toInstant() to 30.0,
        )
        val summarized = DashboardDailyValues.summarize(
            points, DashboardMeasurement.PULSE, berlin, spring, spring.plusDays(2),
        )
        assertEquals(15.0, summarized[spring]!!, 0.0)
        assertEquals(30.0, summarized[spring.plusDays(1)]!!, 0.0)
    }

    @Test
    fun periodIncludesDayWithLowerPartialSampleCountAsFullValidDay() {
        val today = LocalDate.of(2026, 12, 28)
        val daily = mapOf(
            LocalDate.of(2026, 12, 27) to 60.0, // one reading only (e.g. device off most of the day)
            LocalDate.of(2026, 12, 26) to 60.0,
        )
        val stats = DashboardStatisticsCalculator.period(daily, today, 7)
        assertEquals(2, stats.validDays)
        assertEquals(2.0 / 7.0, stats.coverageFraction!!, 1e-9)
    }

    @Test fun conflictingSameTimeGaugeValuesAreRejectedInsteadOfInventingAverage() {
        val day = LocalDate.of(2026, 12, 27)
        val t = day.atTime(9, 0).atZone(berlin).toInstant()
        val out = DashboardDailyValues.summarize(
            listOf(t to 50.0, t to 60.0, t.plusSeconds(600) to 70.0),
            DashboardMeasurement.PULSE, berlin, day, day.plusDays(1),
        )
        assertTrue("conflicting same-timestamp values must not be averaged", day !in out)
    }
}
