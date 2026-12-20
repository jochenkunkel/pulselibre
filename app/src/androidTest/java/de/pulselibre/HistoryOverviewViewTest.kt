package de.pulselibre

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryOverviewViewTest {
    @Test fun bandFitMetricsOfIssue696HaveNamesAndCodesHaveNoMean() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val preferences = FoldTiles.prefs(context)
        val previousAllDataOpen = preferences.getBoolean("history_all_data", false)
        preferences.edit().putBoolean("history_all_data", false).commit()
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val day = end.toEpochMilli() / 86_400_000L
        val rows = listOf(
            UnifiedDaySummary(day, MeasurementOrigin.BAND, "stress", "device_scale", 3, 12.0, 30.0, 61.0, 0),
            UnifiedDaySummary(day, MeasurementOrigin.BAND, "respiration", "breaths/min", 2, 12.5, 14.0, 15.5, 0),
            UnifiedDaySummary(day, MeasurementOrigin.BAND, "sleep_level", "profile_code", 4, 1.0, 2.5, 4.0, 0)
        )
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(), allData = rows)
            }
            view.refreshSynchronously()
            descendants(view).single { it.tag == "history_all_data" }.performClick()
            val texts = descendants(view).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(texts.toString(), texts.any { it.startsWith("Band · Stress") })
            assertTrue(texts.toString(), texts.any { it.startsWith("Band · Atemfrequenz") })
            val sleep = descendants(view).first { it.contentDescription?.contains("Schlafstufe (Code)") == true }
            assertTrue(sleep.contentDescription.toString(), sleep.contentDescription.endsWith("–"))
            assertFalse("no raw keys shown", texts.any { it.contains("sleep_level") || it.contains("respiration (") })
            preferences.edit().putBoolean("history_all_data", previousAllDataOpen).commit()
        }
    }

    @Test fun allDataRendersRowsOnlyAfterExpansionAndAppendsEveryPage() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val preferences = FoldTiles.prefs(context)
        val previousAllDataOpen = preferences.getBoolean("history_all_data", false)
        preferences.edit().putBoolean("history_all_data", false).commit()
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val day = end.toEpochMilli() / 86_400_000L
        val rows = (0 until 205).map { index ->
            UnifiedDaySummary(day - index, MeasurementOrigin.LIVE, "metric_$index", "bpm", 1,
                70.0, 70.0, 70.0, if (index == 0) 1 else 0)
        }
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = HistoryOverviewView(context) { range ->
                    HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(), allData = rows)
                }
                view.refreshSynchronously()
                assertEquals(0, descendants(view).count { it.tag == "history_all_data_row" })
                val summary = descendants(view).single { it.tag == "history_all_data_status" } as TextView
                assertTrue(summary.text.toString(), summary.text.toString().contains("205"))
                assertTrue(summary.text.toString(), summary.text.toString().contains("1"))

                descendants(view).single { it.tag == "history_all_data" }.performClick()
                assertEquals(100, descendants(view).count { it.tag == "history_all_data_row" })
                descendants(view).single { it.tag == "history_all_data_more" }.performClick()
                assertEquals(200, descendants(view).count { it.tag == "history_all_data_row" })
                descendants(view).single { it.tag == "history_all_data_more" }.performClick()
                assertEquals(205, descendants(view).count { it.tag == "history_all_data_row" })
                assertTrue(descendants(view).filterIsInstance<TextView>().any {
                    it.text.toString().contains("metric_204 (bpm)")
                })
                val invalidRow = descendants(view).first { it.tag == "history_all_data_row" }
                assertTrue(invalidRow.contentDescription.toString(),
                    invalidRow.contentDescription.toString().contains(context.getString(R.string.ht_invalid, 1)))
                assertTrue(descendants(view).none { it.tag == "history_all_data_more" })
                assertTrue((descendants(view).single { it.tag == "history_all_data_page_status" } as TextView)
                    .text.toString().contains("205"))
            }
        } finally {
            preferences.edit().putBoolean("history_all_data", previousAllDataOpen).commit()
        }
    }

    @Test fun allDataSuppressesCounterMeansButKeepsGaugeMeans() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val preferences = FoldTiles.prefs(context)
        val previousAllDataOpen = preferences.getBoolean("history_all_data", false)
        preferences.edit().putBoolean("history_all_data", false).commit()
        try {
            val end = Instant.parse("2026-11-17T12:00:00Z")
            val day = end.toEpochMilli() / 86_400_000L
            val rows = listOf(
                UnifiedDaySummary(day, MeasurementOrigin.LIVE, "steps", "count", 3, 10.0, 20.0, 30.0),
                UnifiedDaySummary(day, MeasurementOrigin.LIVE, "bpm", "bpm", 3, 60.0, 70.0, 80.0),
                UnifiedDaySummary(day, MeasurementOrigin.BAND, "distance", "m", 2, 100.0, 150.0, 200.0)
            )
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = HistoryOverviewView(context) { range ->
                    HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(), allData = rows)
                }
                view.refreshSynchronously()
                val counterNote = descendants(view).single { it.tag == "history_all_data_counter_note" } as TextView
                assertEquals(context.getString(R.string.ht_counter_mean_note), counterNote.text.toString())
                descendants(view).single { it.tag == "history_all_data" }.performClick()
                val means = descendants(view).filter { it.tag == "history_all_data_row" }.map {
                    ((it as ViewGroup).getChildAt(4) as TextView).text.toString()
                }
                assertEquals(listOf("–", "70", "–"), means)
            }
        } finally {
            preferences.edit().putBoolean("history_all_data", previousAllDataOpen).commit()
        }
    }

    @Test fun allDataLabelsUncertainBandTimestampProvenanceInTextAndAccessibility() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val preferences = FoldTiles.prefs(context)
        val previousAllDataOpen = preferences.getBoolean("history_all_data", false)
        preferences.edit().putBoolean("history_all_data", false).commit()
        try {
            val end = Instant.parse("2026-11-17T12:00:00Z")
            val day = end.toEpochMilli() / 86_400_000L
            val counts = FitTimestampOriginCounts(reconstructedTs16 = 2, reconstructedCompressed = 3, unknown = 4)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = HistoryOverviewView(context) { range ->
                    HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(), allData = listOf(
                        UnifiedDaySummary(day, MeasurementOrigin.BAND, "heart_rate", "bpm", 9,
                            50.0, 60.0, 70.0, timestampOrigins = counts)
                    ))
                }
                view.refreshSynchronously()
                descendants(view).single { it.tag == "history_all_data" }.performClick()
                val row = descendants(view).single { it.tag == "history_all_data_row" }
                val rowText = descendants(row).filterIsInstance<TextView>().joinToString(" ") { it.text }
                val compressed = context.getString(R.string.ht_timestamp_origin_compressed, 3)
                val unknown = context.getString(R.string.ht_timestamp_origin_unknown, 4)
                assertTrue(rowText, rowText.contains(compressed))
                assertTrue(rowText, rowText.contains(unknown))
                assertTrue(row.contentDescription.toString(), row.contentDescription.toString().contains(compressed))
                assertTrue(row.contentDescription.toString(), row.contentDescription.toString().contains(unknown))
            }
        } finally {
            preferences.edit().putBoolean("history_all_data", previousAllDataOpen).commit()
        }
    }

    @Test fun rangeControlsRefreshAndEmptyStateHasNoSyntheticSamples() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        var requested = HistoryRange.DAY
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                requested = range
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            assertTrue(containsText(view, "Keine Messdaten in diesem Zeitraum"))
            val controls = descendants(view).filter { candidate ->
                HistoryRange.entries.any { range ->
                    candidate.contentDescription?.toString()?.substringBefore(",") == range.label
                }
            }
            assertEquals(3, controls.size)
            assertEquals(HistoryRange.DAY.label, (controls.single { it.isSelected } as TextView).text)
            val week = descendants(view).single { it.contentDescription?.startsWith("7 Tage") == true }
            week.performClick()
        }
        // The range switch now loads off the UI thread; wait for the newest request to render.
        val deadline = System.currentTimeMillis() + 5000
        var selected = false
        while (System.currentTimeMillis() < deadline && !selected) {
            Thread.sleep(50)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                selected = descendants(view).singleOrNull { it.contentDescription?.startsWith("7 Tage") == true }?.isSelected == true
            }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals(HistoryRange.WEEK, requested)
            assertTrue(selected)
            assertTrue(containsText(view, "Keine Messdaten in diesem Zeitraum"))
        }
    }

    @Test fun cancelledOlderRangeResultCannotReplaceNewerRange() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val oldStarted = java.util.concurrent.CountDownLatch(1)
        val oldCancelled = java.util.concurrent.CountDownLatch(1)
        val newFinished = java.util.concurrent.CountDownLatch(1)
        var holdDayLoad = false
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range, _, _, signal ->
                if (range == HistoryRange.DAY && holdDayLoad) {
                    signal.setOnCancelListener { oldCancelled.countDown() }
                    oldStarted.countDown()
                    assertTrue("older range load cancellation timed out", oldCancelled.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    signal.throwIfCanceled()
                    HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(),
                        allData = listOf(UnifiedDaySummary(end.toEpochMilli() / 86_400_000L,
                            MeasurementOrigin.LIVE, "heart_rate", "bpm", 1, 60.0, 60.0, 60.0)))
                } else {
                    if (range == HistoryRange.WEEK) newFinished.countDown()
                    val rows = if (range == HistoryRange.WEEK) listOf(
                        UnifiedDaySummary(end.toEpochMilli() / 86_400_000L,
                            MeasurementOrigin.LIVE, "heart_rate", "bpm", 1, 71.0, 71.0, 71.0),
                        UnifiedDaySummary(end.toEpochMilli() / 86_400_000L - 1,
                            MeasurementOrigin.LIVE, "heart_rate", "bpm", 1, 72.0, 72.0, 72.0)
                    ) else listOf(UnifiedDaySummary(end.toEpochMilli() / 86_400_000L,
                        MeasurementOrigin.LIVE, "heart_rate", "bpm", 1, 70.0, 70.0, 70.0))
                    HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(),
                        allData = rows)
                }
            }
            view.refreshSynchronously()
            holdDayLoad = true
            view.refresh()
        }
        assertTrue("older range load entered", oldStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            descendants(view).single { it.contentDescription?.startsWith("7 Tage") == true }.performClick()
        }
        assertTrue("older range load observed cancellation", oldCancelled.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("new range load completed", newFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val expectedSummary = context.getString(R.string.ht_summary, 2, 0)
        val renderedNew = java.util.concurrent.CountDownLatch(1)
        val renderDeadline = android.os.SystemClock.elapsedRealtime() + 5_000
        while (renderedNew.count > 0 && android.os.SystemClock.elapsedRealtime() < renderDeadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val summary = descendants(view).singleOrNull { it.tag == "history_all_data_status" } as? TextView
                if (summary?.text == expectedSummary) renderedNew.countDown()
            }
            if (renderedNew.count > 0) android.os.SystemClock.sleep(10)
        }
        assertEquals("fresh WEEK snapshot was rendered", 0L, renderedNew.count)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            descendants(view).single { it.tag == "history_all_data" }.performClick()
            val rows = descendants(view).filter { it.tag == "history_all_data_row" }
            assertEquals("fresh WEEK snapshot rows rendered", 2, rows.size)
            val means = rows.map { row ->
                ((row as ViewGroup).getChildAt(4) as TextView).text.toString()
            }
            assertEquals(listOf("71", "72"), means.sorted())
        }
    }

    @Test fun chartCaptionsExplainTimeMedianRangeAndGaps() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            // Since #182 the explanation is a plain caption under each chart (no chips above the plots).
            val captions = descendants(view).filter { it.tag == "history_chart_legend" }.filterIsInstance<android.widget.TextView>()
            assertEquals("je Diagrammkarte eine Beschriftung (Herzfrequenz, SpO2)", 2, captions.size)
            captions.forEach {
                val t = it.text.toString()
                assertTrue(t.contains("Empfangszeit"))
                assertTrue(t.contains("Median"))
                assertTrue(t.contains("Min–Max"))
                assertTrue(t.contains("Lücken"))
            }
            assertTrue(descendants(view).none { it.contentDescription?.startsWith("Verlaufslegende.") == true })
            assertFalse(containsText(view, "Werte werden je Zeitfenster als Median"))
        }
    }

    @Test fun chartAccessibilityReportsOnlyStoredPointsAndNoInterpolation() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val start = HistoryRange.DAY.startAt(end)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, start, end,
                    listOf(HistoryPoint(end.minusSeconds(60), 72)), emptyList())
            }
            view.refreshSynchronously()
            val chart = descendants(view).single { it.contentDescription?.startsWith("1 gespeicherte Messwerte") == true }
            assertTrue(chart.contentDescription.contains("1 gespeicherte Messwerte in 1 belegten Zeitfenstern"))
            assertTrue(chart.contentDescription.contains("Gefüllter Punkt ist der Median"))
            assertTrue(chart.contentDescription.contains("keine Verbindung oder Interpolation"))
            assertTrue(containsText(view, "Keine Messdaten in diesem Zeitraum"))
        }
    }

    private fun containsText(view: View, expected: String): Boolean =
        (view is TextView && view.text.toString() == expected) ||
            (view is ViewGroup && (0 until view.childCount).any { containsText(view.getChildAt(it), expected) })

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun asyncRefreshRendersOffTheUiThreadAndOnlyNewestRequestWins() {
        val context = AppLanguageSettings.wrap(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>())
            .let { androidx.appcompat.view.ContextThemeWrapper(it, androidx.appcompat.R.style.Theme_AppCompat) }
        val loadThreads = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                loadThreads += (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                val now = java.time.Instant.parse("2026-11-18T12:00:00Z")
                HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList())
            }
            view.refresh(); view.refresh()
        }
        val deadline = System.currentTimeMillis() + 5000
        var rendered = false
        while (System.currentTimeMillis() < deadline && !rendered) {
            Thread.sleep(50)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                rendered = descendants(view).none { it.tag == "history_loading" } &&
                    descendants(view).any { it.tag == "history_range_row" }
            }
        }
        assertTrue("view must render after loading finishes", rendered)
        assertEquals("same-range refreshes share the active load", 1, loadThreads.size)
        assertTrue("loading must not run on the main thread", loadThreads.none { it })
    }

    @Test fun silentRefreshShowsLoadingUntilTheFirstSnapshotWasDrawn() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val first = HistoryOverviewView(context) { range -> HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList()) }
            first.refresh(silent = true)
            assertNotNull("opening the tab must not show a blank screen", descendants(first).singleOrNull { it.tag == "history_loading" })
            val drawn = HistoryOverviewView(context) { range -> HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList()) }
            drawn.refreshSynchronously()
            drawn.refresh(silent = true)
            assertTrue("a drawn history reloads silently", descendants(drawn).none { it.tag == "history_loading" })
        }
    }

    @Test fun quickHistoryQueryIsNotDelayedAndNeverShowsTheOverlay() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        lateinit var view: HistoryOverviewView
        var startedAt = 0L
        var overlayEverShown = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range -> HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList()) }
            startedAt = android.os.SystemClock.elapsedRealtime()
            view.refresh()
            assertNotNull("pending state is announced with the query", descendants(view).singleOrNull { it.tag == "history_loading" })
        }
        var finished = false
        while (android.os.SystemClock.elapsedRealtime() < startedAt + 3_000 && !finished) {
            Thread.sleep(10)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                overlayEverShown = overlayEverShown || view.loadingOverlayShown
                finished = descendants(view).none { it.tag == "history_loading" } &&
                    descendants(view).any { it.tag == "history_range_row" }
            }
        }
        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
        assertTrue("fast query renders", finished)
        assertFalse("fast query never shows the pulsing overlay", overlayEverShown)
        assertTrue("fast query is not artificially extended: ${elapsed}ms", elapsed < 1_500)
    }

    @Test fun overlayThatAppearsStaysAtLeastThreeSeconds() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                Thread.sleep(900)
                HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList())
            }
            view.refresh()
        }
        var shownAt = 0L
        var hiddenAt = 0L
        val deadline = android.os.SystemClock.elapsedRealtime() + 8_000
        while (android.os.SystemClock.elapsedRealtime() < deadline && hiddenAt == 0L) {
            Thread.sleep(10)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val shown = view.loadingOverlayShown
                val t = android.os.SystemClock.elapsedRealtime()
                if (shown && shownAt == 0L) shownAt = t
                if (!shown && shownAt != 0L) hiddenAt = t
            }
        }
        assertTrue("a load slower than the delay shows the overlay", shownAt != 0L)
        assertTrue("overlay closes again", hiddenAt != 0L)
        assertTrue("overlay stays at least three seconds: ${hiddenAt - shownAt}ms", hiddenAt - shownAt >= 2_950)
    }

    @Test fun slowHistoryQueryKeepsTheOverlayUntilTheDatabaseReadFinishes() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val queryStarted = java.util.concurrent.CountDownLatch(1)
        val releaseQuery = java.util.concurrent.CountDownLatch(1)
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                queryStarted.countDown()
                releaseQuery.await(10, java.util.concurrent.TimeUnit.SECONDS)
                HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList())
            }
            view.refresh()
        }
        try {
            assertTrue("database read starts in the background", queryStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(3_200)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertNotNull("overlay stays visible while the query is still running",
                    descendants(view).singleOrNull { it.tag == "history_loading" })
            }
        } finally {
            releaseQuery.countDown()
        }
        val deadline = System.currentTimeMillis() + 5_000
        var finished = false
        while (System.currentTimeMillis() < deadline && !finished) {
            Thread.sleep(25)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                finished = descendants(view).none { it.tag == "history_loading" } &&
                    descendants(view).any { it.tag == "history_range_row" }
            }
        }
        assertTrue("overlay closes after the database read completes", finished)
    }

    @Test fun windowNavigationStepsBackAndForthAndDisablesTheNewestEnd() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val requested = mutableListOf<Int>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range, offset ->
                requested += offset
                val end = range.windowEnd(now, offset)
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            val prev = descendants(view).single { it.tag == "history_window_previous" }
            val next = descendants(view).single { it.tag == "history_window_next" }
            assertTrue(prev.isEnabled); assertFalse("newest window has no later one", next.isEnabled)
            assertTrue(descendants(view).single { it.tag == "history_window_title" }.contentDescription.contains("Aktuell"))
            assertEquals(listOf(0), requested)
        }
    }

    @Test fun previousDayNavigationShowsLoadingAndRendersTheRequestedWindow() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val requests = java.util.concurrent.CopyOnWriteArrayList<Pair<HistoryRange, Int>>()
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range, offset ->
                requests += range to offset
                val end = range.windowEnd(now, offset)
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            descendants(view).single { it.tag == "history_window_previous" }.performClick()
            assertNotNull("pending navigation is visible immediately", descendants(view).singleOrNull { it.tag == "history_loading" })
        }
        val deadline = System.currentTimeMillis() + 5000
        var rendered = false
        while (System.currentTimeMillis() < deadline && !rendered) {
            Thread.sleep(25)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                rendered = descendants(view).singleOrNull { it.tag == "history_loading" } == null &&
                    descendants(view).singleOrNull { it.tag == "history_window_title" }?.contentDescription?.contains("17.11.") == true
            }
        }
        assertTrue("previous day's window must replace the old chart", rendered)
        assertTrue(requests.contains(HistoryRange.DAY to 1))
    }

    @Test fun rangeSelectionUpdatesItsPendingLabelAndSelectedButtonImmediately() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val loadStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLoad = java.util.concurrent.CountDownLatch(1)
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                if (range == HistoryRange.WEEK) {
                    loadStarted.countDown()
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                val end = range.windowEnd(now, 0)
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            descendants(view).single { it.tag == "history_range_WEEK" }.performClick()
        }
        try {
            assertTrue("worker starts the requested range load", loadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val loading = descendants(view).single { it.tag == "history_loading" } as TextView
                val week = descendants(view).single { it.tag == "history_range_WEEK" } as TextView
                val day = descendants(view).single { it.tag == "history_range_DAY" } as TextView
                assertTrue(loading.text.contains("7 Tage"))
                assertTrue("new range is selected while it loads", week.isSelected)
                assertFalse("old range is no longer selected", day.isSelected)
                assertTrue(week.contentDescription.contains(week.text.toString()))
            }
        } finally {
            releaseLoad.countDown()
        }
    }

    @Test fun sameRangeLiveRefreshDoesNotCancelAnInFlightHistoryLoad() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val firstStarted = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val secondStarted = java.util.concurrent.CountDownLatch(1)
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                when (calls.incrementAndGet()) {
                    2 -> {
                        firstStarted.countDown()
                        releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    3 -> secondStarted.countDown()
                }
                val end = range.windowEnd(now, 0)
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            view.refresh()
        }
        assertTrue("first async history query starts", firstStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.refresh() }
        assertEquals("same-range polling does not start or cancel another query", 2, calls.get())
        releaseFirst.countDown()
        val deadline = System.currentTimeMillis() + 5000
        var rendered = false
        while (System.currentTimeMillis() < deadline && !rendered) {
            Thread.sleep(25)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                rendered = descendants(view).singleOrNull { it.tag == "history_loading" } == null
            }
        }
        assertTrue("active history result renders", rendered)
        assertEquals("no redundant query immediately follows the active request", 2, calls.get())
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.refresh() }
        assertTrue("a later poll may refresh the now-idle view", secondStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val refreshedDeadline = System.currentTimeMillis() + 5000
        var refreshed = false
        while (System.currentTimeMillis() < refreshedDeadline && !refreshed) {
            Thread.sleep(25)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                refreshed = descendants(view).singleOrNull { it.tag == "history_loading" } == null
            }
        }
        assertTrue("later refresh renders", refreshed)
        assertEquals(3, calls.get())
    }

    @Test fun databaseLoadFailureIsNotShownAsAnEmptyHistory() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { _, _ -> error("synthetic database failure") }
            view.refreshSynchronously()
            assertTrue(containsText(view, context.getString(R.string.hv_failed)))
            assertNotNull(descendants(view).singleOrNull { it.tag == "history_retry" })
            assertFalse(containsText(view, context.getString(R.string.hv_basis_phone_empty)))
        }
    }

    @Test fun compactSqlHistogramRendersSpO2WithoutIndividualPointObjects() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val start = HistoryRange.DAY.startAt(end)
        val compact = HistoryChartAggregation.build(listOf(
            HistoryChartAggregation.CountRow("spo2_percent", 12, 97, 8)
        ), start, end, HistoryResolution.forRange(HistoryRange.DAY))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, start, end, emptyList(), emptyList(), unified = emptyMap(), chartSeries = compact)
            }
            view.refreshSynchronously()
            val chart = descendants(view).single { it.tag == "history_series_Sauerstoffsättigung · SpO₂" }
            assertTrue(descendants(chart).any { it.contentDescription?.startsWith("8 gespeicherte Messwerte") == true })
        }
    }

    @Test fun compactSevenDayChartRenderingStaysResponsiveAtLargeCounts() {
        val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val start = HistoryRange.WEEK.startAt(end)
        val rows = (0 until 28).flatMap { slot ->
            listOf(
                HistoryChartAggregation.CountRow("bpm", slot, 75, 1_800),
                HistoryChartAggregation.CountRow("spo2_percent", slot, 97, 1_800)
            )
        }
        val compact = HistoryChartAggregation.build(rows, start, end, HistoryResolution.forRange(HistoryRange.WEEK))
        lateinit var view: HistoryOverviewView
        var elapsedMs = 0L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, start, end, emptyList(), emptyList(), unified = emptyMap(), chartSeries = compact)
            }
            val began = android.os.SystemClock.elapsedRealtime()
            view.refreshSynchronously()
            elapsedMs = android.os.SystemClock.elapsedRealtime() - began
            assertTrue("compact chart data should render under 3 seconds: ${elapsedMs}ms", elapsedMs < 3_000)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0,
            android.os.Bundle().apply { putString("history_render_ms", "${elapsedMs}ms") })
        android.util.Log.i("HistoryPerformanceTest", "seven_day_render elapsed_ms=$elapsedMs")
        assertTrue(descendants(view).any { it.tag == "history_series_Sauerstoffsättigung · SpO₂" })
    }
}
