package de.pulselibre.activities

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.view.View
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.CirqaDatabase
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

/** Synthetic API-35 regressions for #1419 B3: edited GeoJSON export semantics and transparency. */
@RunWith(AndroidJUnit4::class)
class ActivityTrackExportInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()

    private class IsolatedContext(
        private val baseContext: Context,
        val root: File,
        private val namespace: String,
    ) : ContextWrapper(baseContext) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = namespace + name
            synchronized(stores) { stores += disk }
            return baseContext.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            synchronized(stores) {
                stores.forEach { baseContext.deleteSharedPreferences(it) }
                stores.clear()
            }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String, language: String? = null): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "export-1419-$label-").toFile()
        val baseContext = if (language == null) base else {
            val config = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            base.createConfigurationContext(config)
        }
        return IsolatedContext(baseContext, root, "export1419-$label-${UUID.randomUUID()}-")
    }

    private fun seedActivity(
        context: Context,
        device: String,
        startMs: Long,
        durationSeconds: Double,
        sha: String,
        trackPoints: List<PositionPoint>,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            db.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", startMs, "test-decoder", "test-profile"))
            fun observation(metric: String, unit: String, value: Double, suffix: String, ordinal: Int) {
                val sample = "$device-$startMs-$suffix-$sha"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, startMs, value, unit, sample))
                db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, startMs, sha, ordinal, 18, 7, "PROFILE_VALID", "test-decoder"))
            }
            mapOf(
                "activity_duration" to durationSeconds, "activity_avg_heart_rate" to 142.0,
                "activity_max_heart_rate" to 176.0, "activity_calories" to 300.0, "activity_sport" to 11.0,
                "activity_distance" to 4200.0, "activity_timer_time" to durationSeconds, "activity_avg_speed" to 2.4,
                "activity_training_effect" to 3.2, "activity_moving_time" to (durationSeconds - 60).coerceAtLeast(1.0),
                "activity_total_ascent" to 42.0, "activity_total_descent" to 38.0,
                "activity_min_altitude" to 500.0, "activity_max_altitude" to 560.0,
            ).forEach { (metric, value) -> observation(metric, if (metric == "activity_sport") "" else "unit", value, metric, 2) }
        }
        PositionTrackStore(context).use { store ->
            val id = store.startSession(startMs, null)
            trackPoints.forEach { store.add(id, it) }
            store.endSession(id, startMs + (durationSeconds * 1000).toLong())
        }
        assertTrue("activity migration must complete", ActivityMigration.migrateAll(context, 1000).complete)
    }

    private fun gpsPoints(start: Long, count: Int = 61, everyMs: Long = 10_000L, lat: Double = 48.1000) =
        (0 until count).map { i ->
            PositionPoint(
                start + i * everyMs, lat, 11.5000 + i * 0.0008,
                accuracyMeters = 5f, provider = "gps", altitudeMeters = 500.0 + i * 0.2,
            )
        }

    private fun featureTimes(json: String): List<Long> {
        val features = JSONObject(json).getJSONArray("features")
        val times = ArrayList<Long>()
        for (i in 0 until features.length()) {
            val feature = features.getJSONObject(i)
            val props = feature.getJSONObject("properties")
            if (props.optString("kind") == "position") times += props.getLong("timeMs")
        }
        return times.sorted()
    }

    private fun trackFeature(json: String): JSONObject {
        val features = JSONObject(json).getJSONArray("features")
        for (i in 0 until features.length()) {
            val props = features.getJSONObject(i).getJSONObject("properties")
            if (props.optString("kind") == "track") return props
        }
        error("no track feature in $json")
    }

    private fun labelMarker(context: Context, edited: Boolean): String {
        val raw = if (edited) {
            context.getString(R.string.pos_track_item_edited, "START", "END", 1)
        } else {
            context.getString(R.string.pos_track_item_original, "START", "END", 1)
        }
        return raw.substringBefore(" ·")
    }

    @Test
    fun editedActivityOffersCorrectedSectionFirstAndLabelsOriginalNotTrimmed() {
        val ctx = isolated("catalog", "en")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(ctx, "band-A", start, 600.0, "a".repeat(64), gpsPoints(start))
            val entry = ActivityRepository.load(ctx).entries.single { it.track != null }
            val key = entry.key
            val rawTrackId = entry.track!!.id
            val rawStoredTimes = PositionTrackStore(ctx).use { it.points(rawTrackId) }.map { it.timeMs }.sorted()
            val edit = ActivityEditWindow(key, start, end, start + 60_000L, start + 420_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, edit))

            val catalog = ActivityTrackExport.catalog(ctx)
            assertEquals("one edited item plus separately labelled original", 2, catalog.size)
            val edited = catalog[0]
            val original = catalog[1]
            assertTrue(edited.edited)
            assertFalse(edited.showOriginalLabel)
            assertEquals(start + 60_000L, edited.session.startMs)
            assertEquals(start + 420_000L, edited.session.endMs)
            assertEquals(37, edited.points.size)
            assertFalse(original.edited)
            assertTrue(original.showOriginalLabel)
            assertEquals(start, original.session.startMs)
            assertEquals(end, original.session.endMs)
            assertEquals(61, original.points.size)
            assertEquals(rawTrackId, edited.session.id)
            assertEquals(rawTrackId, original.session.id)
            assertTrue(ActivityTrackExport.label(ctx, edited).contains(labelMarker(ctx, edited = true)))
            assertTrue(ActivityTrackExport.label(ctx, original).contains(labelMarker(ctx, edited = false)))

            val editedJson = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(rawTrackId, edited = true, activityKey = key, originalLabeled = false))!!
            val props = trackFeature(editedJson)
            assertEquals(rawTrackId, props.getLong("sessionId"))
            assertEquals(start + 60_000L, props.getLong("startMs"))
            assertEquals(start + 420_000L, props.getLong("endMs"))
            assertEquals(37, props.getInt("points"))
            assertTrue("edited export must carry explicit metadata", props.getBoolean("edited"))
            assertEquals(start, props.getLong("originalStartMs"))
            assertEquals(end, props.getLong("originalEndMs"))
            val expectedTimes = (6..42).map { start + it * 10_000L }
            assertEquals("exported edited times are only stored GPS times inside the corrected range",
                expectedTimes, featureTimes(editedJson))

            val originalJson = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(rawTrackId, originalLabeled = true))!!
            val originalProps = trackFeature(originalJson)
            assertEquals(start, originalProps.getLong("startMs"))
            assertEquals(end, originalProps.getLong("endMs"))
            assertEquals(61, originalProps.getInt("points"))
            assertEquals((0..60).map { start + it * 10_000L }, featureTimes(originalJson))
            assertEquals("raw track points must not be rewritten by export",
                rawStoredTimes, PositionTrackStore(ctx).use { it.points(rawTrackId) }.map { it.timeMs }.sorted())
        } finally { ctx.cleanup() }
    }

    @Test
    fun editedWindowWithoutStoredGpsPointsFallsBackOnlyToLabelledOriginal() {
        val ctx = isolated("no-points", "en")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(ctx, "band-A", start, 600.0, "b".repeat(64), gpsPoints(start))
            val entry = ActivityRepository.load(ctx).entries.single { it.track != null }
            val key = entry.key
            val trackId = entry.track!!.id
            // Trim to a range with no stored GPS point at all (edit allows extending beyond the original end).
            val edit = ActivityEditWindow(key, start, end, start + 650_000L, start + 900_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, edit))

            val catalog = ActivityTrackExport.catalog(ctx)
            assertEquals("no synthetic edited item without stored points", 1, catalog.size)
            val item = catalog.single()
            assertFalse(item.edited)
            assertTrue("original must be clearly labelled when no corrected section exists", item.showOriginalLabel)
            assertEquals(61, item.points.size)
            assertTrue(ActivityTrackExport.label(ctx, item).contains(labelMarker(ctx, edited = false)))
            assertNull("an edited selection must fail rather than silently exporting raw data",
                ActivityTrackExport.export(ctx,
                    ActivityTrackExport.Selection(trackId, edited = true, activityKey = key)))
            val json = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(trackId, originalLabeled = true))!!
            assertEquals(start, trackFeature(json).getLong("startMs"))
            assertEquals(61, featureTimes(json).size)
        } finally { ctx.cleanup() }
    }

    @Test
    fun gpsGapExportKeepsStoredTimesAndInventingNothing() {
        val ctx = isolated("gap", "en")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            val points = (0..10).map {
                PositionPoint(start + it * 10_000L, 48.1, 11.5 + it * 0.0008, 5f, "gps", 500.0)
            } + (40..60).map {
                PositionPoint(start + it * 10_000L, 48.1, 11.5 + it * 0.0008, 5f, "gps", 500.0)
            }
            seedActivity(ctx, "band-A", start, 600.0, "c".repeat(64), points)
            val entry = ActivityRepository.load(ctx).entries.single { it.track != null }
            val key = entry.key
            val trackId = entry.track!!.id
            // Extend both sides: no point before start or after end may be invented and the 290 s gap stays empty.
            val edit = ActivityEditWindow(key, start, end, start - 10_000L, end + 10_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, edit))
            val catalog = ActivityTrackExport.catalog(ctx)
            val edited = catalog.first { it.edited }
            assertEquals(points.size, edited.points.size)
            val json = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(trackId, edited = true, activityKey = key))!!
            val times = featureTimes(json)
            assertEquals("only stored timestamps are exported", points.map { it.timeMs }.sorted(), times)
            assertFalse(times.any { it > start + 100_000L && it < start + 400_000L })
            assertTrue(times.all { it in start..end })
            assertEquals(start - 10_000L, trackFeature(json).getLong("startMs"))
            assertEquals(end + 10_000L, trackFeature(json).getLong("endMs"))
        } finally { ctx.cleanup() }
    }

    @Test
    fun restoreOriginalReturnsToUneditedOriginalExport() {
        val ctx = isolated("reset", "en")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(ctx, "band-A", start, 600.0, "d".repeat(64), gpsPoints(start))
            val entry = ActivityRepository.load(ctx).entries.single { it.track != null }
            val key = entry.key
            val trackId = entry.track!!.id
            assertTrue(ActivityEditStore.save(ctx, ActivityEditWindow(key, start, end, start + 60_000L, end - 60_000L, 1000L, 1)))
            assertTrue(ActivityTrackExport.catalog(ctx).any { it.edited })
            assertTrue(ActivityEditStore.restoreOriginal(ctx, key))
            val catalog = ActivityTrackExport.catalog(ctx)
            assertEquals(1, catalog.size)
            assertFalse(catalog.single().edited)
            assertFalse(catalog.single().showOriginalLabel)
            val json = ActivityTrackExport.export(ctx, ActivityTrackExport.Selection(trackId))!!
            assertEquals(start, trackFeature(json).getLong("startMs"))
            assertEquals(end, trackFeature(json).getLong("endMs"))
            assertEquals(61, featureTimes(json).size)
        } finally { ctx.cleanup() }
    }

    @Test
    fun sameStartDevicesKeepTheirOwnTrackIdentityInEditedExport() {
        val ctx = isolated("devices", "en")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(ctx, "band-A", start, 600.0, "e".repeat(64), gpsPoints(start, lat = 48.1))
            seedActivity(ctx, "band-B", start, 600.0, "f".repeat(64), gpsPoints(start, lat = 49.1))
            val entries = ActivityRepository.load(ctx).entries.filter { it.track != null }
            assertEquals(2, entries.size)
            val entryA = entries.first { it.band?.sourceDeviceId == "band-A" }
            val entryB = entries.first { it.band?.sourceDeviceId == "band-B" }
            assertTrue(entryA.key != entryB.key)
            val trackA = entryA.track!!
            val trackB = entryB.track!!
            assertTrue(trackA.id != trackB.id)
            assertTrue(ActivityEditStore.save(ctx, ActivityEditWindow(entryA.key, start, end, start + 60_000L, start + 300_000L, 1000L, 1)))
            assertTrue(ActivityEditStore.save(ctx, ActivityEditWindow(entryB.key, start, end, start + 120_000L, start + 480_000L, 1000L, 1)))
            val rawPointsA = ActivityRepository.points(ctx, trackA.id)
            val rawPointsB = ActivityRepository.points(ctx, trackB.id)
            assertTrue(rawPointsA.all { kotlin.math.abs(it.latitude - 48.1) < 0.001 })
            assertTrue(rawPointsB.all { kotlin.math.abs(it.latitude - 49.1) < 0.001 })

            val editedItems = ActivityTrackExport.catalog(ctx).filter { it.edited }
            assertEquals(2, editedItems.size)
            val itemA = editedItems.first { it.activityKey == entryA.key }
            val itemB = editedItems.first { it.activityKey == entryB.key }
            assertEquals(trackA.id, itemA.session.id)
            assertEquals(trackB.id, itemB.session.id)
            assertEquals(25, itemA.points.size)
            assertEquals(37, itemB.points.size)
            assertTrue(itemA.points.all { kotlin.math.abs(it.latitude - 48.1) < 0.001 })
            assertTrue(itemB.points.all { kotlin.math.abs(it.latitude - 49.1) < 0.001 })
            val jsonA = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(trackA.id, edited = true, activityKey = entryA.key, originalLabeled = false))!!
            val jsonB = ActivityTrackExport.export(ctx,
                ActivityTrackExport.Selection(trackB.id, edited = true, activityKey = entryB.key, originalLabeled = false))!!
            assertEquals(trackA.id, trackFeature(jsonA).getLong("sessionId"))
            assertEquals(trackB.id, trackFeature(jsonB).getLong("sessionId"))
            assertEquals(start + 60_000L, trackFeature(jsonA).getLong("startMs"))
            assertEquals(start + 120_000L, trackFeature(jsonB).getLong("startMs"))
        } finally { ctx.cleanup() }
    }

    @Test
    fun editedLabelsAndNotesExistInAllFourLocales() {
        val start = 1_800_000_000_000L
        val session = PositionSession(1L, start, start + 600_000L, null)
        val points = gpsPoints(start, count = 3)
        val edited = ActivityTrackExport.Item(session, points, edited = true, activityKey = "gps:$start", showOriginalLabel = false)
        val original = ActivityTrackExport.Item(session, points, edited = false, activityKey = "gps:$start", showOriginalLabel = true, displayCount = 3)
        val markers = mapOf(
            "de" to ("Bearbeiteter Abschnitt" to "Originalstrecke (nicht gekürzt)"),
            "en" to ("Edited section" to "Original track (not trimmed)"),
            "es" to ("Tramo editado" to "Traza original (sin recortar)"),
            "fr" to ("Section modifiée" to "Trace d’origine (non raccourcie)"),
        )
        for ((tag, pair) in markers) {
            val ctx = isolated("locale-$tag", tag)
            try {
                assertTrue("$tag edited label", ActivityTrackExport.label(ctx, edited).contains(pair.first))
                assertTrue("$tag original label", ActivityTrackExport.label(ctx, original).contains(pair.second))
                assertFalse("$tag edited note missing", ctx.getString(R.string.pos_export_edited_note).isBlank())
                assertFalse("$tag done strings missing",
                    ctx.getString(R.string.pos_export_edited_done).isBlank() || ctx.getString(R.string.pos_export_original_done).isBlank())
            } finally { ctx.cleanup() }
        }
    }

    @Test
    fun pickerLabelsAndEditedExportSurviveActivityRecreationAndWriteCorrectFile() {
        val app = base
        val start = 1_853_000_000_000L
        val end = start + 600_000L
        val store = PositionTrackStore(app)
        val trackId = store.startSession(start, "synthetic-export-edit-ui")
        gpsPoints(start).forEach { store.add(trackId, it) }
        store.endSession(trackId, end)
        store.close()
        val entry = ActivityRepository.load(app).entries.firstOrNull { it.track?.id == trackId }
        val key = entry?.key ?: "gps:$start"
        val edit = ActivityEditWindow(key, start, end, start + 60_000L, start + 420_000L, 1000L, 1)
        assertTrue(ActivityEditStore.save(app, edit))
        val shareDir = File(app.cacheDir, "activity_share").apply { mkdirs() }
        val out = File(shareDir, "synthetic_export_edit_${trackId}_${System.nanoTime()}.geojson")
        try {
            val scenario = androidx.test.core.app.ActivityScenario.launch(de.pulselibre.ExportActivity::class.java)
            scenario.use {
                it.onActivity { activity ->
                    // Pick the edited item via the real picker dialog adapter labels.
                    val button = activity.findViewById<View>(android.R.id.content)?.let { root ->
                        findTag(root, "data_track_export")
                    }
                    assertNotNull("track export button", button)
                    button!!.performClick()
                    val deadline = System.currentTimeMillis() + 5_000L
                    var labels = emptyList<String>()
                    while (System.currentTimeMillis() < deadline && labels.isEmpty()) {
                        it.onActivity { act ->
                            val dialog = privateField(act, "trackPickerDialog") as? android.app.AlertDialog
                            val list = dialog?.listView
                            val adapter = list?.adapter
                            if (adapter != null && adapter.count > 0) {
                                labels = (0 until adapter.count).map { index ->
                                    adapter.getItem(index)?.toString().orEmpty()
                                }
                            }
                        }
                        if (labels.isEmpty()) Thread.sleep(20)
                    }
                    val originalMarker = labelMarker(activity, edited = false)
                    val editedMarker = labelMarker(activity, edited = true)
                    assertTrue("picker must label original not trimmed: $labels", labels.any { it.contains(originalMarker) })
                    assertTrue("picker must offer edited section: $labels", labels.any { it.contains(editedMarker) })
                    (privateField(activity, "trackPickerDialog") as? android.app.Dialog)?.dismiss()
                    // Select edited item fields and simulate activity recreation while the document picker is open.
                    activity.javaClass.getDeclaredField("selectedTrackId").apply { isAccessible = true; set(activity, trackId) }
                    activity.javaClass.getDeclaredField("selectedTrackEdited").apply { isAccessible = true; setBoolean(activity, true) }
                    activity.javaClass.getDeclaredField("selectedTrackActivityKey").apply { isAccessible = true; set(activity, key) }
                    activity.javaClass.getDeclaredField("selectedTrackOriginalLabeled").apply { isAccessible = true; setBoolean(activity, false) }
                }
                it.recreate()
                it.onActivity { activity ->
                    assertEquals(trackId, privateField(activity, "selectedTrackId"))
                    assertEquals(true, privateField(activity, "selectedTrackEdited"))
                    assertEquals(key, privateField(activity, "selectedTrackActivityKey"))
                    val uri = FileProvider.getUriForFile(activity, activity.packageName + ".share", out)
                    val write = activity.javaClass.getDeclaredMethod("writePositionTrack", Uri::class.java)
                    write.isAccessible = true
                    write.invoke(activity, uri)
                }
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline && (!out.isFile || out.length() == 0L)) Thread.sleep(25)
                assertTrue("edited export must write a non-empty file", out.isFile && out.length() > 0L)
                val json = out.readText(Charsets.UTF_8)
                val props = trackFeature(json)
                assertEquals(trackId, props.getLong("sessionId"))
                assertEquals(start + 60_000L, props.getLong("startMs"))
                assertEquals(start + 420_000L, props.getLong("endMs"))
                assertEquals(37, props.getInt("points"))
                assertTrue(props.getBoolean("edited"))
                assertEquals(start, props.getLong("originalStartMs"))
                assertEquals(end, props.getLong("originalEndMs"))
                assertEquals((6..42).map { start + it * 10_000L }, featureTimes(json))
            }
        } finally {
            try {
                val loaded = ActivityRepository.load(app)
                loaded.entries.firstOrNull { it.track?.id == trackId }?.let { ActivityRepository.delete(app, it) }
            } catch (_: Exception) { }
            ActivityEditStore.restoreOriginal(app, key)
            PositionTrackStore(app).use { it.deleteSession(trackId) }
            out.delete()
            de.pulselibre.FileProviderTestIsolation.resetCacheForTest()
        }
    }

    private fun findTag(view: View, tag: String): View? {
        if (view.tag == tag) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) findTag(view.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    private fun privateField(instance: Any, name: String): Any? =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)
}
