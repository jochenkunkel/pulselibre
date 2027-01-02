package de.pulselibre.activities

import android.content.Context
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ExportActivity
import de.pulselibre.positiontracking.PositionPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.style.sources.GeoJsonSource

/** Synthetic API-35 map render-path checks for #1419 B5/B11 without external tile network. */
@RunWith(AndroidJUnit4::class)
class MapTrackViewRenderInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val start = 1_800_000_000_000L
    private val end = start + 600_000L
    private val points = (0..60).map { i ->
        PositionPoint(
            start + i * 10_000L, 48.1000 + i * 0.0001, 11.5000 + i * 0.0008,
            accuracyMeters = 5f, provider = "gps", altitudeMeters = 500.0, speedMps = 2.5f,
        )
    }
    private val selection = TrackSelection(start + 60_000L, start + 420_000L, start, end, start + 200_000L)
    private val offlineStyleJson = """{"version":8,"name":"synthetic-offline","sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#102030"}}]}"""

    private fun waitFor(timeoutMs: Long = 15_000L, label: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            Thread.sleep(30)
        }
        var final = false
        instrumentation.runOnMainSync { final = condition() }
        assertTrue("timeout: $label", final)
    }

    private fun attach(context: Context, view: MapTrackView): FrameLayout {
        val parent = FrameLayout(context)
        parent.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 600))
        val widthPx = 800
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(widthPx, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, widthPx, view.measuredHeight)
        return parent
    }

    @Test
    fun offlineLocalStyleRendersSyntheticTrackUpdatesSelectionAndMovesCamera() {
        var view: MapTrackView? = null
        fun v(): MapTrackView = view ?: error("MapTrackView not attached")
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    val map = MapTrackView(activity, points, selection, offlineStyleJson)
                    view = map
                    activity.setContentView(attach(activity, map))
                }
                waitFor(label = "MapLibre map ready with local offline style") {
                    val state = v().debugState()
                    state.mapReady && state.styleApplied
                }
                val initial = v().debugState()
                assertTrue("pl-track source in style: ${initial.sourceIds}", "pl-track" in initial.sourceIds)
                assertTrue("pl-excluded source in style: ${initial.sourceIds}", "pl-excluded" in initial.sourceIds)
                assertTrue("pl-start source in style", "pl-start" in initial.sourceIds)
                assertTrue("pl-finish source in style", "pl-finish" in initial.sourceIds)
                assertTrue("pl-selected source in style", "pl-selected" in initial.sourceIds)
                assertTrue("track layer: ${initial.layerIds}", "pl-track-line" in initial.layerIds)
                assertTrue("excluded dashed layer", "pl-excluded-line" in initial.layerIds)
                assertTrue("start marker layer", "pl-start-dot" in initial.layerIds)
                assertTrue("finish marker layer", "pl-finish-dot" in initial.layerIds)
                assertTrue("selected-time marker layer", "pl-selected-dot" in initial.layerIds)
                assertTrue("selected segments rendered", initial.selectedLineCount > 0)
                assertTrue("excluded segments rendered", initial.excludedLineCount > 0)
                assertEquals("selected time marker near a GPS point", 1, initial.selectedMarkerCount)

                // Inspect the actual MapLibre sources (not just our counters).
                waitFor(label = "MapLibre track source contains features") {
                    val style = v().mapForTest()?.style ?: return@waitFor false
                    val source = style.getSourceAs<GeoJsonSource>("pl-track") ?: return@waitFor false
                    source.querySourceFeatures(null).isNotEmpty()
                }
                scenario.onActivity {
                    val style = v().mapForTest()!!.style!!
                    val selectedSource = style.getSourceAs<GeoJsonSource>("pl-track")!!
                    val excludedSource = style.getSourceAs<GeoJsonSource>("pl-excluded")!!
                    assertTrue("pl-track query features", selectedSource.querySourceFeatures(null).isNotEmpty())
                    assertTrue("pl-excluded query features", excludedSource.querySourceFeatures(null).isNotEmpty())
                    val content = v().mapViewForTest().getViewContent()
                    assertNotNull("MapView must render non-null content in offline local style", content)
                    assertTrue(content!!.width > 0 && content.height > 0)
                }

                // Live selection update: narrower selection moves segments to excluded, removes selected marker.
                instrumentation.runOnMainSync {
                    v().updateSelection(TrackSelection(start + 120_000L, start + 300_000L, start, end, null))
                }
                waitFor(label = "selection update reflected in MapLibre sources") {
                    val state = v().debugState()
                    state.selectedLineCount < initial.selectedLineCount &&
                        state.excludedLineCount > initial.excludedLineCount &&
                        state.selectedMarkerCount == 0
                }
                val updated = v().debugState()
                assertTrue(updated.selectedLineCount > 0)
                assertTrue(updated.excludedLineCount > 0)
                assertEquals(0, updated.selectedMarkerCount)

                // Zoom/pan path through the actual MapLibre camera and a further repaint without crash.
                val beforeCamera = updated
                instrumentation.runOnMainSync {
                    val map = v().mapForTest()!!
                    val camera = map.cameraPosition
                    map.moveCamera(CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder(camera)
                            .zoom(camera.zoom + 1.2)
                            .target(LatLng(48.106, 11.530))
                            .build()
                    ))
                }
                waitFor(label = "camera zoom/pan applied") {
                    val state = v().debugState()
                    state.cameraZoom != null && beforeCamera.cameraZoom != null &&
                        state.cameraZoom > beforeCamera.cameraZoom + 0.5 &&
                        state.cameraTargetLat != null &&
                        kotlin.math.abs(state.cameraTargetLat - 48.106) < 0.001 &&
                        state.cameraTargetLon != null &&
                        kotlin.math.abs(state.cameraTargetLon - 11.530) < 0.001
                }
                // Offline/missing tile path still keeps the local track sources after the camera change.
                scenario.onActivity {
                    val style = v().mapForTest()!!.style!!
                    assertTrue(style.getSourceAs<GeoJsonSource>("pl-track")!!.querySourceFeatures(null).isNotEmpty())
                }
            } finally {
                view?.let { current -> instrumentation.runOnMainSync { current.release() } }
            }
        }
    }

    @Test
    fun missingBasemapShowsOfflineFallbackUpdatesSelectionAndReleasesMapResources() {
        var view: MapTrackView? = null
        fun v(): MapTrackView = view ?: error("MapTrackView not attached")
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    val map = MapTrackView(activity, points, selection, offlineStyleJson)
                    view = map
                    activity.setContentView(attach(activity, map))
                }
                waitFor(label = "map ready before synthetic tile/style failure") {
                    v().debugState().mapReady
                }
                instrumentation.runOnMainSync { v().simulateMapLoadFailureForTest() }
                waitFor(label = "offline fallback shown after missing tiles/style") {
                    val state = v().debugState()
                    state.fallbackShown && state.mapDestroyed && v().fallbackTrackForTest() != null
                }
                val fallback = v().fallbackTrackForTest()
                assertNotNull("offline TrackView fallback must be present", fallback)
                assertEquals(selection, fallback!!.selection)
                val next = TrackSelection(start + 30_000L, start + 240_000L, start, end, start + 100_000L)
                instrumentation.runOnMainSync { v().updateSelection(next) }
                assertEquals("fallback selection must follow live editor changes", next, fallback.selection)

                instrumentation.runOnMainSync {
                    v().release()
                    v().release() // idempotent
                    val before = fallback.selection
                    v().updateSelection(TrackSelection(start, end, start, end, null))
                    assertEquals("released view ignores later selection updates", before, fallback.selection)
                }
                val released = v().debugState()
                assertTrue(released.released)
                assertTrue(released.mapDestroyed)
                assertNull("released view must not expose a live map", v().mapForTest())
            } finally {
                view?.let { current -> instrumentation.runOnMainSync { current.release() } }
            }
        }
    }

    @Test
    fun releaseBeforeStyleLoadIsSafeAndDestroysTheMapView() {
        var view: MapTrackView? = null
        fun v(): MapTrackView = view ?: error("MapTrackView not attached")
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    val map = MapTrackView(activity, points, selection, offlineStyleJson)
                    view = map
                    activity.setContentView(attach(activity, map))
                    map.release()
                }
                waitFor(label = "early release marks map destroyed") {
                    val state = v().debugState()
                    state.released && state.mapDestroyed
                }
                instrumentation.runOnMainSync { v().updateSelection(selection) }
                val state = v().debugState()
                assertTrue(state.released)
                assertNull(v().mapForTest())
                assertFalse(state.fallbackShown && state.mapReady)
            } finally {
                view?.let { current -> instrumentation.runOnMainSync { current.release() } }
            }
        }
    }
}
