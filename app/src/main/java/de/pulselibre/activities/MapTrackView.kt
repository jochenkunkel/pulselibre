package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout
import de.pulselibre.AppPalette
import de.pulselibre.positiontracking.PositionPoint
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/**
 * #792 map: the ONLY place of the app that uses the internet (owner decision 28.11.2026, see
 * docs/product/MAP_INTERNET_EXCEPTION.md). It loads OpenFreeMap style and tiles; the track itself is handed to the
 * renderer as a local GeoJSON source and never leaves the phone. If the map cannot load (offline, provider down), the
 * offline [TrackView] is shown instead.
 */
@SuppressLint("ViewConstructor")
class MapTrackView(
    context: Context,
    private val points: List<PositionPoint>,
    selection: TrackSelection? = null,
    /** Deterministic local style JSON for synthetic render tests only; null uses the production style URL. */
    private val offlineStyleJsonForTest: String? = null,
) : FrameLayout(context) {
    private val palette = AppPalette.of(context)
    private val density = resources.displayMetrics.density
    private val map: MapView
    private var fallbackShown = false
    private var fallbackTrack: TrackView? = null
    private var currentSelection: TrackSelection? = selection
    private var mapLibreMap: org.maplibre.android.maps.MapLibreMap? = null
    private var styleApplied = false
    private var lastSelectedLineCount = 0
    private var lastExcludedLineCount = 0
    private var lastSelectedMarkerCount = 0
    private val smoothedSegments = TrackSpeeds.smoothed(points)
    private val scale = TrackSpeeds.scale(smoothedSegments)
    private val precisePoints = TrackSpeeds.precise(points).ifEmpty { points.sortedBy { it.timeMs } }

    init {
        MapLibre.getInstance(context.applicationContext)
        map = MapView(context)
        addView(map, LayoutParams(-1, -1))
        map.onCreate(null)
        map.addOnDidFailLoadingMapListener { showFallback() }
        map.getMapAsync { m ->
            m.uiSettings.isRotateGesturesEnabled = false
            m.uiSettings.isTiltGesturesEnabled = false
            if (mapReleased) return@getMapAsync
            mapLibreMap = m
            val styleBuilder = if (offlineStyleJsonForTest != null) {
                Style.Builder().fromJson(offlineStyleJsonForTest)
            } else {
                Style.Builder().fromUri(if (palette.dark) STYLE_DARK else STYLE_LIGHT)
            }
            m.setStyle(styleBuilder) { style ->
                if (!mapReleased) {
                    styleApplied = true
                    applyTrack(m, style, moveCamera = true)
                }
            }
        }
        map.onStart(); map.onResume()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * 0.75f).toInt().coerceAtMost((360 * density).toInt())
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    /** Pan and zoom the map without the surrounding page scrolling away. */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return false
    }

    /** Live update from the editor selection/time handles without touching stored points (#1419 AP5). */
    fun updateSelection(selection: TrackSelection?) {
        if (released) return
        currentSelection = selection
        fallbackTrack?.updateSelection(selection)
        if (fallbackShown) return
        val m = mapLibreMap ?: return
        val style = try { m.style } catch (_: Exception) { null } ?: return
        try { applyTrack(m, style, moveCamera = false) } catch (_: Exception) { }
    }

    private fun applyTrack(m: org.maplibre.android.maps.MapLibreMap, style: Style, moveCamera: Boolean) {
        val pts = precisePoints
        if (pts.size < 2) return
        val selection = currentSelection
        fun p(x: PositionPoint) = Point.fromLngLat(x.longitude, x.latitude)
        val excludedColor = if (palette.dark) "#77738A" else "#9A96AA"
        val selectedLines = ArrayList<Feature>()
        val excludedLines = ArrayList<Feature>()
        if (selection != null) {
            TrackSpeeds.segments(points).forEach { s ->
                val selected = (s.from.timeMs + s.to.timeMs) / 2 in selection.startMs..selection.endMs
                val feature = Feature.fromGeometry(LineString.fromLngLats(listOf(p(s.from), p(s.to))))
                if (selected) {
                    val color = if (scale != null) hex(TrackSpeeds.color(s.speedMps, scale)) else hex(palette.accent)
                    selectedLines += feature.apply { addStringProperty("color", color) }
                } else {
                    excludedLines += feature.apply { addStringProperty("color", excludedColor) }
                }
            }
        } else if (scale != null) {
            smoothedSegments.forEach { s ->
                selectedLines += Feature.fromGeometry(LineString.fromLngLats(listOf(p(s.from), p(s.to))))
                    .apply { addStringProperty("color", hex(TrackSpeeds.color(s.speedMps, scale))) }
            }
        } else {
            selectedLines += Feature.fromGeometry(LineString.fromLngLats(pts.map { p(it) }))
                .apply { addStringProperty("color", hex(palette.accent)) }
        }

        val selectedFeatures = selectedFeature(selection, pts)
        lastSelectedLineCount = selectedLines.size
        lastExcludedLineCount = excludedLines.size
        lastSelectedMarkerCount = selectedFeatures.size
        val selectedPts = if (selection != null) pts.filter { it.timeMs in selection.startMs..selection.endMs } else pts
        val startPoint = if (selection != null) selectedPts.firstOrNull() ?: pts.first() else pts.first()
        val endPoint = if (selection != null) selectedPts.lastOrNull() ?: pts.last() else pts.last()
        val lineSource = style.getSourceAs<GeoJsonSource>("pl-track")
        if (lineSource == null) {
            // Excluded segments keep the offline TrackView convention: grey and dashed, below the selected line.
            style.addSource(GeoJsonSource("pl-excluded", FeatureCollection.fromFeatures(excludedLines)))
            style.addLayer(LineLayer("pl-excluded-line", "pl-excluded").withProperties(
                PropertyFactory.lineColor(Expression.get("color")), PropertyFactory.lineWidth(3f),
                PropertyFactory.lineDasharray(arrayOf(2.5f, 2f)),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
            style.addSource(GeoJsonSource("pl-track", FeatureCollection.fromFeatures(selectedLines)))
            style.addLayer(LineLayer("pl-track-line", "pl-track").withProperties(
                PropertyFactory.lineColor(Expression.get("color")), PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
            style.addSource(GeoJsonSource("pl-start", FeatureCollection.fromFeatures(listOf(
                Feature.fromGeometry(p(startPoint)).apply { addStringProperty("color", "#2EBD59") }))))
            style.addLayer(CircleLayer("pl-start-dot", "pl-start").withProperties(
                PropertyFactory.circleRadius(8f), PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f)))
            val finishColor = if (selection != null) "#7C3AED" else "#111111"
            style.addSource(GeoJsonSource("pl-finish", FeatureCollection.fromFeatures(listOf(
                Feature.fromGeometry(p(endPoint)).apply { addStringProperty("color", finishColor) }))))
            style.addLayer(CircleLayer("pl-finish-dot", "pl-finish").withProperties(
                PropertyFactory.circleRadius(8f), PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f)))
            style.addSource(GeoJsonSource("pl-selected", FeatureCollection.fromFeatures(selectedFeatures)))
            style.addLayer(CircleLayer("pl-selected-dot", "pl-selected").withProperties(
                PropertyFactory.circleRadius(6f), PropertyFactory.circleColor(hex(palette.ink)),
                PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(2f)))
        } else {
            lineSource.setGeoJson(FeatureCollection.fromFeatures(selectedLines))
            style.getSourceAs<GeoJsonSource>("pl-excluded")?.setGeoJson(FeatureCollection.fromFeatures(excludedLines))
            style.getSourceAs<GeoJsonSource>("pl-start")?.setGeoJson(FeatureCollection.fromFeatures(listOf(
                Feature.fromGeometry(p(startPoint)).apply { addStringProperty("color", "#2EBD59") })))
            val finishColor = if (selection != null) "#7C3AED" else "#111111"
            style.getSourceAs<GeoJsonSource>("pl-finish")?.setGeoJson(FeatureCollection.fromFeatures(listOf(
                Feature.fromGeometry(p(endPoint)).apply { addStringProperty("color", finishColor) })))
            style.getSourceAs<GeoJsonSource>("pl-selected")?.setGeoJson(FeatureCollection.fromFeatures(selectedFeatures))
        }
        if (moveCamera) {
            val boundsPts = if (pts.isNotEmpty()) pts else points
            val bounds = LatLngBounds.Builder().includes(boundsPts.map { LatLng(it.latitude, it.longitude) }).build()
            m.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, (28 * density).toInt()))
        }
    }

    private fun selectedFeature(selection: TrackSelection?, pts: List<PositionPoint>): List<Feature> {
        val selected = selection?.selectedTimeMs ?: return emptyList()
        val nearest = pts.minByOrNull { kotlin.math.abs(it.timeMs - selected) } ?: return emptyList()
        if (kotlin.math.abs(nearest.timeMs - selected) > 15_000L) return emptyList()
        return listOf(Feature.fromGeometry(Point.fromLngLat(nearest.longitude, nearest.latitude)))
    }

    data class MapDebugState(
        val mapReady: Boolean,
        val styleApplied: Boolean,
        val fallbackShown: Boolean,
        val released: Boolean,
        val mapDestroyed: Boolean,
        val selectedLineCount: Int,
        val excludedLineCount: Int,
        val selectedMarkerCount: Int,
        val sourceIds: List<String>,
        val layerIds: List<String>,
        val cameraZoom: Double?,
        val cameraTargetLat: Double?,
        val cameraTargetLon: Double?,
        val fallbackSelection: TrackSelection?,
    )

    /** Read-only synthetic-test snapshot of the actual MapLibre/fallback state; production code never depends on it. */
    internal fun debugState(): MapDebugState {
        val style = runCatching { mapLibreMap?.style }.getOrNull()
        val camera = runCatching { mapLibreMap?.cameraPosition }.getOrNull()
        return MapDebugState(
            mapReady = mapLibreMap != null,
            styleApplied = styleApplied,
            fallbackShown = fallbackShown,
            released = released,
            mapDestroyed = runCatching { map.isDestroyed }.getOrDefault(false),
            selectedLineCount = lastSelectedLineCount,
            excludedLineCount = lastExcludedLineCount,
            selectedMarkerCount = lastSelectedMarkerCount,
            sourceIds = style?.sources?.map { it.id }?.sorted().orEmpty(),
            layerIds = style?.layers?.map { it.id }?.sorted().orEmpty(),
            cameraZoom = camera?.zoom,
            cameraTargetLat = camera?.target?.latitude,
            cameraTargetLon = camera?.target?.longitude,
            fallbackSelection = fallbackTrack?.selection,
        )
    }

    internal fun mapForTest(): org.maplibre.android.maps.MapLibreMap? = if (mapReleased) null else mapLibreMap

    internal fun mapViewForTest(): MapView = map

    internal fun fallbackTrackForTest(): TrackView? = fallbackTrack

    /** Synthetic failure seam using the exact same path as MapLibre’s did-fail-loading callback. */
    internal fun simulateMapLoadFailureForTest() {
        if (released) return
        showFallback()
    }

    private var released = false

    private fun showFallback() {
        if (fallbackShown || released) return
        fallbackShown = true
        releaseMap() // #803/4: a failed map is shut down like a closed one
        removeAllViews()
        val track = TrackView(context, points, currentSelection)
        fallbackTrack = track
        addView(track, LayoutParams(-1, -1))
    }

    /** Stops rendering and network use when the entry is closed or the list is rebuilt. */
    fun release() {
        releaseMap()
        released = true
    }

    private var mapReleased = false
    private fun releaseMap() {
        if (mapReleased) return
        mapReleased = true
        try { map.onPause(); map.onStop(); map.onDestroy() } catch (_: Exception) {}
    }

    private fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)

    companion object {
        /**
         * #792 share image: a static map picture of the track region (same OpenFreeMap tiles as the map view; only tiles
         * are loaded, the track never leaves the phone). [done] gets the bitmap and a projection lat/lon -> pixel, or
         * nulls when the map cannot load (offline) – the caller then draws the track on a neutral ground.
         */
        fun snapshot(context: Context, points: List<PositionPoint>, width: Int, height: Int, dark: Boolean,
                     done: (android.graphics.Bitmap?, ((Double, Double) -> android.graphics.PointF)?) -> Unit) {
            val pts = TrackSpeeds.precise(points).ifEmpty { points }
            if (pts.size < 2) { done(null, null); return }
            try {
                MapLibre.getInstance(context.applicationContext)
                // 18 % margin so the track does not touch the picture edges
                val la = pts.map { it.latitude }; val lo = pts.map { it.longitude }
                val dLa = ((la.max() - la.min()) * 0.18).coerceAtLeast(0.0008); val dLo = ((lo.max() - lo.min()) * 0.18).coerceAtLeast(0.0008)
                val bounds = LatLngBounds.Builder().include(LatLng(la.min() - dLa, lo.min() - dLo)).include(LatLng(la.max() + dLa, lo.max() + dLo)).build()
                val options = org.maplibre.android.snapshotter.MapSnapshotter.Options(width, height)
                    .withStyleBuilder(Style.Builder().fromUri(if (dark) STYLE_DARK else STYLE_LIGHT))
                    .withRegion(bounds).withLogo(false).withPixelRatio(1f)
                // owner 29.11.: the renderer's own attribution overlapped ours – the share image draws one combined,
                // complete credit line itself (ActivityShareImage), so the snapshot gets no overlay
                val snapper = object : org.maplibre.android.snapshotter.MapSnapshotter(context, options) {
                    override fun addOverlay(mapSnapshot: org.maplibre.android.snapshotter.MapSnapshot) {}
                }
                snapper.start({ snap ->
                    done(snap.bitmap) { lat, lon -> snap.pixelForLatLng(LatLng(lat, lon)) }
                }, { _ -> done(null, null) })
            } catch (_: Exception) { done(null, null) }
        }

        /** OpenFreeMap (OpenStreetMap data, ODbL; no key, no account). Exchangeable here only. */
        const val STYLE_LIGHT = "https://tiles.openfreemap.org/styles/positron"
        const val STYLE_DARK = "https://tiles.openfreemap.org/styles/dark"
    }
}
