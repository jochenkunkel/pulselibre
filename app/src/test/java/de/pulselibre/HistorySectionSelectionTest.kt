package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only the History sections the user shows are queried; callers without a layout still get everything. */
class HistorySectionSelectionTest {
    @Test fun withoutLayoutEverySpecAndTheTableAreLoaded() {
        assertEquals(HistoryMetricCatalog.SPECS, HistoryMetricCatalog.specsFor(null))
        assertTrue(HistoryMetricCatalog.includesAllData(null))
    }

    @Test fun hiddenChartsAndAHiddenTableAreNotLoaded() {
        val sections = setOf("heart_rate", "stress")
        assertEquals(listOf("heart_rate", "stress"), HistoryMetricCatalog.specsFor(sections).map { it.key })
        assertFalse(HistoryMetricCatalog.includesAllData(sections))
        assertTrue(HistoryMetricCatalog.includesAllData(sections + HistoryMetricCatalog.ALL_DATA_SECTION))
    }

    @Test fun everythingHiddenLoadsNoChart() {
        assertTrue(HistoryMetricCatalog.specsFor(emptySet()).isEmpty())
        assertFalse(HistoryMetricCatalog.includesAllData(emptySet()))
    }
}

/** Owner 04.12.2026: History reloads with new data after 5 min and without new data after 15 min by default. */
class HistoryRefreshIntervalTest {
    private val newData = HistoryRefreshSettings.DEFAULT_NEW_DATA * 60_000L
    private val idle = HistoryRefreshSettings.DEFAULT_IDLE * 60_000L

    @Test fun newDataWaitsForTheConfiguredMinimum() {
        assertFalse(LiveRefreshPolicy.due(true, newData - 1, newData, idle))
        assertTrue(LiveRefreshPolicy.due(true, newData, newData, idle))
    }

    @Test fun withoutNewDataOnlyTheIdleIntervalReloads() {
        assertFalse(LiveRefreshPolicy.due(false, idle - 1, newData, idle))
        assertTrue(LiveRefreshPolicy.due(false, idle, newData, idle))
    }

    @Test fun defaultsAreOfferedChoices() {
        assertTrue(HistoryRefreshSettings.DEFAULT_NEW_DATA in HistoryRefreshSettings.NEW_DATA_CHOICES)
        assertTrue(HistoryRefreshSettings.DEFAULT_IDLE in HistoryRefreshSettings.IDLE_CHOICES)
    }
}
