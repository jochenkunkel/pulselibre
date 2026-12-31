package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1418: stable tile IDs, support matrix, legacy migration and tolerant per-tile configuration encoding. */
class DashboardTileContractTest {
    @Test fun everyDashboardMeasurementHasAStableLanguageIndependentTileId() {
        val ids = DashboardMeasurement.entries.map(DashboardTileCatalog::idFor).filter { it != DashboardTileCatalog.idFor(DashboardMeasurement.GOAL) }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(ids.all { it.startsWith(DashboardTileCatalog.PREFIX_METRIC) })
        assertNotNull(DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE)))
        assertNotNull(DashboardTileCatalog.descriptor(DashboardTileCatalog.SLEEP))
        assertNotNull(DashboardTileCatalog.descriptor(DashboardTileCatalog.NIGHT))
        assertNotNull(DashboardTileCatalog.descriptor(DashboardTileCatalog.HRV))
    }

    @Test fun legacyTitlesAndShortStepsTitleMigrateToStableIds() {
        assertEquals(DashboardTileCatalog.HEART, DashboardTileCatalog.stableTileId("Herzfrequenz"))
        assertEquals(DashboardTileCatalog.SPO2, DashboardTileCatalog.stableTileId("Sauerstoffsättigung · SpO₂"))
        assertEquals(DashboardTileCatalog.STEPS, DashboardTileCatalog.stableTileId("Schritte (Tageszähler)"))
        assertEquals(DashboardTileCatalog.STEPS, DashboardTileCatalog.stableTileId("Schritte heute"))
        assertEquals(DashboardTileCatalog.SLEEP, DashboardTileCatalog.stableTileId("Schlaf"))
        assertEquals(DashboardTileCatalog.NIGHT, DashboardTileCatalog.stableTileId("Nacht-Insights"))
        assertEquals(DashboardTileCatalog.HRV, DashboardTileCatalog.stableTileId("HRV"))
        val entry = DashboardTileCatalog.stableEntry(DashboardLayout.Entry("Atemfrequenz", visible = false, favorite = true))
        assertEquals(DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION), entry.key)
        assertFalse(entry.visible); assertTrue(entry.favorite)
    }

    @Test fun gaugeDescriptorsOfferTodayStatisticsWhileCumulativeCountersNeverDo() {
        val gauges = listOf(
            DashboardMeasurement.PULSE, DashboardMeasurement.RESTING_PULSE, DashboardMeasurement.OXYGEN,
            DashboardMeasurement.RR, DashboardMeasurement.STRESS, DashboardMeasurement.BODY_BATTERY,
            DashboardMeasurement.RESPIRATION,
        )
        for (metric in gauges) {
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(metric))!!
            assertEquals(metric.name, DashboardTileKind.GAUGE, descriptor.kind)
            assertTrue(metric.name, DashboardTileFeature.TODAY_MIN in descriptor.supportedFeatures)
            assertTrue(metric.name, DashboardTileFeature.TODAY_AVG in descriptor.supportedFeatures)
            assertTrue(metric.name, DashboardTileFeature.TODAY_MAX in descriptor.supportedFeatures)
            assertTrue(metric.name, DashboardTileFeature.TODAY_MIN in descriptor.defaultFeatures)
            assertTrue(metric.name, DashboardTileFeature.WEEK_AVG in descriptor.supportedFeatures)
            assertTrue(metric.name, DashboardTileFeature.MONTH_MAX in descriptor.supportedFeatures)
            assertTrue(metric.name, DashboardTileFeature.PREVIOUS_PERIOD in descriptor.supportedFeatures)
        }
        val pulse = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
        assertTrue(DashboardTileFeature.SCALE in pulse.supportedFeatures)

        for (metric in listOf(DashboardMeasurement.STEPS, DashboardMeasurement.CALORIES_TOTAL,
            DashboardMeasurement.CALORIES_ACTIVE, DashboardMeasurement.MODERATE, DashboardMeasurement.VIGOROUS)) {
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(metric))!!
            assertFalse(metric.name, DashboardTileFeature.TODAY_MIN in descriptor.supportedFeatures)
            assertFalse(metric.name, DashboardTileFeature.TODAY_AVG in descriptor.supportedFeatures)
            assertFalse(metric.name, DashboardTileFeature.TODAY_MAX in descriptor.supportedFeatures)
            assertTrue(DashboardTileFeature.WEEK_AVG in descriptor.supportedFeatures)
            assertTrue(DashboardTileFeature.MONTH_AVG in descriptor.supportedFeatures)
            assertTrue(DashboardTileFeature.PREVIOUS_PERIOD in descriptor.supportedFeatures)
        }
        val steps = DashboardTileCatalog.descriptor(DashboardTileCatalog.stepsId())!!
        assertTrue(DashboardTileFeature.SCALE in steps.supportedFeatures)
        assertTrue(DashboardTileFeature.GOAL in steps.supportedFeatures)
        assertTrue(DashboardTileFeature.GOAL_PROGRESS in steps.supportedFeatures)
        val oxygen = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.OXYGEN))!!
        assertTrue(DashboardTileFeature.SPO2_BANDS in oxygen.supportedFeatures)
        val activeCalories = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.CALORIES_ACTIVE))!!
        assertTrue(DashboardTileFeature.BAND_DAY_TOTAL in activeCalories.supportedFeatures)
    }

    private fun DashboardTileCatalog.stepsId() = idFor(DashboardMeasurement.STEPS)

    @Test fun specialCardsHaveNoNumericTodayMinMaxOptionsButOfferExistingContentSwitches() {
        val genericOnly = setOf(
            DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TODAY_MAX,
            DashboardTileFeature.WEEK_AVG, DashboardTileFeature.MONTH_AVG, DashboardTileFeature.TREND,
        )
        for (id in listOf(DashboardTileCatalog.SLEEP, DashboardTileCatalog.NIGHT, DashboardTileCatalog.HRV)) {
            val descriptor = DashboardTileCatalog.descriptor(id)!!
            assertTrue(descriptor.supportedFeatures.isNotEmpty())
            assertEquals(descriptor.supportedFeatures, descriptor.defaultFeatures)
            assertTrue(descriptor.supportedFeatures.intersect(genericOnly).isEmpty())
        }
        assertTrue(DashboardTileFeature.SLEEP_STAGES in DashboardTileCatalog.descriptor(DashboardTileCatalog.SLEEP)!!.supportedFeatures)
        assertTrue(DashboardTileFeature.NIGHT_T90 in DashboardTileCatalog.descriptor(DashboardTileCatalog.NIGHT)!!.supportedFeatures)
        assertTrue(DashboardTileFeature.HRV_WEEKLY in DashboardTileCatalog.descriptor(DashboardTileCatalog.HRV)!!.supportedFeatures)
        // Ground Rules has no additional data rows to switch; only its static explanation.
        assertTrue(DashboardTileCatalog.descriptor(DashboardTileCatalog.GROUND_RULES)!!.supportedFeatures.isEmpty())
        // B8: existing SpO₂ bands stay visible by default.
        assertTrue(DashboardTileFeature.SPO2_BANDS in
            DashboardTileCatalog.descriptor(DashboardTileCatalog.SPO2)!!.defaultFeatures)
    }

    @Test fun sanitizeAndCompatibleCopyDropUnsupportedPerTileFeatures() {
        val source = setOf(DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG,
            DashboardTileFeature.WEEK_AVG, DashboardTileFeature.SPO2_BANDS, DashboardTileFeature.GOAL)
        val pulseId = DashboardTileCatalog.idFor(DashboardMeasurement.PULSE)
        val caloriesId = DashboardTileCatalog.idFor(DashboardMeasurement.CALORIES_ACTIVE)
        val stepsId = DashboardTileCatalog.idFor(DashboardMeasurement.STEPS)
        assertEquals(setOf(DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
            DashboardTileCatalog.sanitize(pulseId, source))
        val copied = DashboardTileCatalog.copyCompatible(pulseId, source, caloriesId)
        assertEquals(setOf(DashboardTileFeature.WEEK_AVG), copied)
        assertFalse(DashboardTileFeature.TODAY_MIN in copied)
        assertFalse(DashboardTileFeature.SPO2_BANDS in copied)
        // B10: copying pulse -> steps keeps existing steps-only options while sharing compatible ones.
        val applied = DashboardTileCatalog.applyCompatible(
            pulseId, setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG), stepsId,
            setOf(DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS, DashboardTileFeature.WEEK_MIN),
        )
        assertEquals(
            setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS),
            applied,
        )
    }

    @Test fun presetsAreBoundedBySupportedFeatures() {
        val pulse = DashboardTileCatalog.idFor(DashboardMeasurement.PULSE)
        val steps = DashboardTileCatalog.idFor(DashboardMeasurement.STEPS)
        assertEquals(setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TREND),
            DashboardTileCatalog.preset(DashboardTilePreset.COMPACT, pulse))
        assertEquals(setOf(DashboardTileFeature.TREND), DashboardTileCatalog.preset(DashboardTilePreset.COMPACT, steps))
        assertTrue(DashboardTileCatalog.preset(DashboardTilePreset.OPTIONAL_HIDDEN, pulse).isEmpty())
        assertEquals(DashboardTileCatalog.defaultFeatures(pulse), DashboardTileCatalog.preset(DashboardTilePreset.STANDARD, pulse))
        assertEquals(DashboardTileCatalog.supportedFeatures(pulse), DashboardTileCatalog.preset(DashboardTilePreset.DETAIL, pulse))
        assertTrue(DashboardTileFeature.TODAY_MIN !in DashboardTileCatalog.preset(DashboardTilePreset.ALL, steps))
    }

    @Test fun configEncodingIsStableTolerantAndPreservesExplicitEmptySelection() {
        val pulse = DashboardTileCatalog.idFor(DashboardMeasurement.PULSE)
        val steps = DashboardTileCatalog.idFor(DashboardMeasurement.STEPS)
        val configs = mapOf(
            pulse to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TREND),
            steps to emptySet<DashboardTileFeature>(),
        )
        val encoded = DashboardTileCatalog.encodeConfigs(configs)
        val decoded = DashboardTileCatalog.decodeConfigs(encoded)
        assertEquals(configs, decoded)
        assertEquals(emptySet<DashboardTileFeature>(), decoded[steps])
        // Unknown features and unsupported feature choices are dropped; malformed records are ignored.
        assertEquals(emptyMap<String, Set<DashboardTileFeature>>(), DashboardTileCatalog.decodeConfigs("kaputt\u001f\u001e\u001f\u001e"))
        assertEquals(setOf(DashboardTileFeature.TREND),
            DashboardTileCatalog.decodeConfigs("$steps\u001etrend,not_a_feature,today_min")[steps])
        assertEquals(emptyMap<String, Set<DashboardTileFeature>>(), DashboardTileCatalog.decodeConfigs(null))
    }

    @Test fun configMigrationMapsLegacyTitleKeysAndFillsNewTilesWithDefaults() {
        val migrated = DashboardTilePreferences.migrateConfigKeys(mapOf(
            "Herzfrequenz" to setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.GOAL),
            "Unbekannte alte Kachel" to setOf(DashboardTileFeature.TREND),
            DashboardTileCatalog.STEPS to setOf(DashboardTileFeature.TODAY_MIN, DashboardTileFeature.GOAL),
        ))
        assertEquals(setOf(DashboardTileFeature.WEEK_AVG), migrated[DashboardTileCatalog.HEART])
        assertTrue("Unbekannte alte Kachel" !in migrated)
        assertEquals(setOf(DashboardTileFeature.GOAL), migrated[DashboardTileCatalog.STEPS])
        assertTrue(DashboardTileFeature.WEEK_AVG in DashboardTilePreferences.featuresFor(migrated, DashboardTileCatalog.HEART))
        assertEquals(DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.SPO2),
            DashboardTilePreferences.featuresFor(migrated, DashboardTileCatalog.SPO2))
    }

    @Test fun defaultKeysUseStableIdsAndKeepSpecialCardsInOriginalOrder() {
        val overview = dashboardOverview(listOf(DashboardMetric("Atemfrequenz", "15 /min", "")))
        val keys = DashboardTileCatalog.defaultKeys(overview)
        assertEquals(
            listOf(DashboardTileCatalog.HEART, DashboardTileCatalog.SPO2, DashboardTileCatalog.SLEEP,
                DashboardTileCatalog.NIGHT, DashboardTileCatalog.HRV, DashboardTileCatalog.STEPS,
                DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION)),
            keys,
        )
        assertTrue(keys.all { DashboardTileCatalog.descriptor(it) != null })
    }
}
