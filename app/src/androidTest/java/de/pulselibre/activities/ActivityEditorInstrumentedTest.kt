package de.pulselibre.activities

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppSettingsBackup
import de.pulselibre.CirqaDatabase
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ActivityEditorInstrumentedTest {
    private class IsolatedContext(private val base: Context, val root: File, private val namespace: String) : ContextWrapper(base) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "$namespace$name"
            synchronized(stores) { stores += disk }
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            synchronized(stores) {
                stores.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
                stores.clear()
            }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-editor-test-").toFile()
        return IsolatedContext(base, root, "activity-editor-${UUID.randomUUID()}-")
    }

    private fun seedActivity(
        context: IsolatedContext,
        device: String,
        startMs: Long,
        durationSeconds: Double,
        sha: String,
        summaryOrdinal: Int = 2,
        trackPoints: List<PositionPoint> = emptyList(),
        raw: Map<String, List<Pair<Long, Double>>> = emptyMap(),
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            db.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", startMs, "test-decoder", "test-profile"))
            fun observation(metric: String, unit: String, value: Double, time: Long, suffix: String, ordinal: Int, global: Int) {
                val sample = "$device-$startMs-$suffix-$sha"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, time, value, unit, sample))
                db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, time, sha, ordinal, global, 7, "PROFILE_VALID", "test-decoder"))
            }
            val summary = mapOf(
                "activity_duration" to durationSeconds,
                "activity_avg_heart_rate" to 142.0,
                "activity_max_heart_rate" to 176.0,
                "activity_calories" to 300.0,
                "activity_sport" to 11.0,
                "activity_distance" to 4200.0,
                "activity_timer_time" to durationSeconds,
                "activity_avg_speed" to 2.4,
                "activity_training_effect" to 3.2,
                "activity_moving_time" to (durationSeconds - 60).coerceAtLeast(1.0),
                "activity_total_ascent" to 42.0,
                "activity_total_descent" to 38.0,
                "activity_min_altitude" to 500.0,
                "activity_max_altitude" to 560.0,
            )
            summary.forEach { (metric, value) ->
                observation(metric, if (metric == "activity_sport") "" else "unit", value, startMs, metric, summaryOrdinal, 18)
            }
            val units = mapOf(
                "heart_rate" to "bpm", "bpm" to "bpm", "speed" to "m/s", "altitude" to "m",
                "cadence" to "rpm", "respiration" to "breaths/min", "spo2" to "%", "steps" to "steps", "power" to "W",
            )
            raw.forEach { (metric, rows) ->
                rows.forEachIndexed { index, (time, value) ->
                    observation(metric, units[metric] ?: "", value, time, "$metric-$index", summaryOrdinal + 1, 20)
                }
            }
        }
        if (trackPoints.size >= 2) {
            PositionTrackStore(context).use { store ->
                val id = store.startSession(startMs, null)
                trackPoints.forEach { store.add(id, it) }
                store.endSession(id, startMs + (durationSeconds * 1000).toLong())
            }
        }
        val info = ActivityMigration.migrateAll(context, 1000)
        assertTrue("activity migration must complete", info.complete)
    }

    private fun entryKey(context: Context, startMs: Long): String =
        ActivityRepository.load(context).entries.first { it.startMs == startMs }.key

    private fun observationSnapshot(context: Context): List<String> = CirqaDatabase(context).use { helper ->
        val db = helper.readableDatabase
        val out = ArrayList<String>()
        db.rawQuery("SELECT device_id,metric,measured_at_ms,value,unit,sample_id FROM observations ORDER BY sample_id", null).use { c ->
            while (c.moveToNext()) out += "${c.getString(0)}|${c.getString(1)}|${c.getLong(2)}|${c.getDouble(3)}|${c.getString(4)}|${c.getString(5)}"
        }
        db.rawQuery("SELECT sample_id,source_sha256,record_ordinal FROM fit_observation_provenance ORDER BY sample_id", null).use { c ->
            while (c.moveToNext()) out += "p|${c.getString(0)}|${c.getString(1)}|${c.getInt(2)}"
        }
        out
    }

    private fun storedPointsSnapshot(context: Context): List<String> {
        val out = ArrayList<String>()
        ActivityDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT track_id,time_ms,lat,lon,provider FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider", null).use { c ->
                while (c.moveToNext()) out += "db|${c.getLong(0)}|${c.getLong(1)}|${c.getDouble(2)}|${c.getDouble(3)}|${c.getString(4)}"
            }
        }
        PositionTrackStore(context).use { store ->
            store.sessions().forEach { session ->
                store.points(session.id).forEach { p ->
                    out += "raw|${session.id}|${p.timeMs}|${p.latitude}|${p.longitude}|${p.provider}"
                }
            }
        }
        return out
    }

    private fun todayStart(hour: Int = 10): Long {
        val zone = ZoneId.systemDefault()
        return LocalDate.now(zone).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    }

    private fun gpsPoints(start: Long, count: Int = 61, everyMs: Long = 10_000L) = (0 until count).map { i ->
        PositionPoint(
            start + i * everyMs,
            48.1000,
            11.5000 + i * 0.0008,
            accuracyMeters = 5f,
            provider = "gps",
            altitudeMeters = 500.0 + i * 0.2,
        )
    }

    private fun waitFor(timeoutMs: Long = 10_000, label: String = "condition", condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("timeout: $label", condition())
    }

    @Test
    fun correctionIsNonDestructivePersistsAcrossReimportAndRestoresOriginal() {
        val ctx = isolated()
        val start = todayStart(10)
        val end = start + 600_000L
        val sha = "a".repeat(64)
        val raw = mapOf(
            "heart_rate" to (0..60).map { (start + it * 10_000L) to (120.0 + it % 20) },
            "speed" to (0..60).map { (start + it * 10_000L) to 2.5 },
            "altitude" to (0..60).map { (start + it * 10_000L) to (500.0 + it * 0.2) },
            "steps" to (0..60).map { (start + it * 10_000L) to (it * 10.0) },
        )
        try {
            seedActivity(ctx, "band-A", start, 600.0, sha, trackPoints = gpsPoints(start), raw = raw)
            val key = entryKey(ctx, start)
            val original = ActivityRepository.loadForEditor(ctx, key)!!
            val dataset = ActivityEditDataLoader.load(ctx, original.originalEntry, original.rawPoints, start - 3_600_000L, end + 3_600_000L)
            val preview = ActivityEditEngine.preview(dataset, start + 60_000L, end - 120_000L)
            val beforeObs = observationSnapshot(ctx)
            val beforePoints = storedPointsSnapshot(ctx)
            val window = ActivityEditWindow(key, start, end, preview.startMs, preview.endMs, 1000L, revision = 1, summary = preview.summary)
            assertTrue(ActivityEditStore.save(ctx, window))
            assertTrue(window.edited)

            // New store/repository reads see the correction; raw rows and GPS points are byte-for-byte unchanged.
            assertEquals(window.startMs, ActivityEditStore.get(ctx, key)!!.startMs)
            val loaded = ActivityRepository.load(ctx)
            val edited = loaded.entries.single()
            assertEquals(key, edited.key)
            assertEquals(preview.startMs, edited.startMs)
            assertEquals(preview.endMs, edited.endMs)
            assertTrue(edited.band!!.durationSeconds == preview.durationSeconds)
            assertEquals(0, loaded.pointsByKey[key].orEmpty().count { it.timeMs !in preview.startMs..preview.endMs })
            assertEquals(beforeObs, observationSnapshot(ctx))
            assertEquals(beforePoints, storedPointsSnapshot(ctx))

            // Simulated later FIT re-import/resync must keep the correction and raw data.
            ActivityMigration.markStale(ctx)
            assertTrue(ActivityMigration.migrateAll(ctx, 1000).complete)
            assertEquals(preview.startMs, ActivityEditStore.get(ctx, key)!!.startMs)
            assertEquals(beforeObs, observationSnapshot(ctx))

            // Repeated edit increments revision and extends both boundaries.
            val second = window.copy(startMs = start - 60_000L, endMs = end + 60_000L, updatedAtMs = 2000L, revision = 2)
            assertTrue(ActivityEditStore.save(ctx, second))
            assertEquals(2, ActivityEditStore.get(ctx, key)!!.revision)
            val editedAgain = ActivityRepository.load(ctx).entries.single()
            assertEquals(start - 60_000L, editedAgain.startMs)
            assertEquals(end + 60_000L, editedAgain.endMs)
            assertEquals(beforeObs, observationSnapshot(ctx))

            // Restore original removes only the correction.
            assertTrue(ActivityEditStore.restoreOriginal(ctx, key))
            assertNull(ActivityEditStore.get(ctx, key))
            val restored = ActivityRepository.load(ctx).entries.single()
            assertEquals(start, restored.startMs)
            assertEquals(end, restored.endMs)
            assertEquals(beforeObs, observationSnapshot(ctx))
            assertEquals(beforePoints, storedPointsSnapshot(ctx))

            // Corrupt records are ignored instead of being guessed or attached to another activity.
            ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).edit().putString(key, "{broken").commit()
            assertNull(ActivityEditStore.get(ctx, key))
            assertTrue(ActivityEditStore.all(ctx).isEmpty())
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun noGpsAndSameStartDevicesStaySeparatelyEditable() {
        val ctx = isolated()
        val start = todayStart(11)
        val shaA = "b".repeat(64)
        val shaB = "c".repeat(64)
        try {
            seedActivity(ctx, "band-A", start, 300.0, shaA, summaryOrdinal = 2,
                raw = mapOf("heart_rate" to (0..30).map { (start + it * 10_000L) to 130.0 }))
            seedActivity(ctx, "band-B", start, 300.0, shaB, summaryOrdinal = 3,
                raw = mapOf("heart_rate" to (0..30).map { (start + it * 10_000L) to 150.0 }))
            val entries = ActivityRepository.load(ctx).entries
            assertEquals(2, entries.size)
            assertTrue(entries[0].key != entries[1].key)
            val entryA = entries.first { it.band?.sourceDeviceId == "band-A" }
            val entryB = entries.first { it.band?.sourceDeviceId == "band-B" }
            assertNull(entryA.track)
            assertNull(entryB.track)
            val editA = ActivityRepository.loadForEditor(ctx, entryA.key)!!
            val dsA = ActivityEditDataLoader.load(ctx, editA.originalEntry, editA.rawPoints, start - 3_600_000L, start + 3_600_000L)
            val previewA = ActivityEditEngine.preview(dsA, start + 60_000L, start + 240_000L)
            assertFalse(previewA.hasGps)
            assertNull(previewA.summary.distanceMeters)
            assertNotNull(previewA.summary.avgHeartRate)
            val windowA = ActivityEditWindow(entryA.key, start, start + 300_000L, previewA.startMs, previewA.endMs, 1000L, 1, previewA.summary)
            assertTrue(ActivityEditStore.save(ctx, windowA))
            val after = ActivityRepository.load(ctx).entries
            val changedA = after.first { it.key == entryA.key }
            val unchangedB = after.first { it.key == entryB.key }
            assertEquals(previewA.startMs, changedA.startMs)
            assertEquals(start, unchangedB.startMs)
            assertEquals(start + 300_000L, unchangedB.endMs)
            // 5-minute band session without GPS still becomes editable and restores cleanly.
            assertTrue(ActivityEditStore.restoreOriginal(ctx, entryA.key))
            assertEquals(start, ActivityRepository.load(ctx).entries.first { it.key == entryA.key }.startMs)
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun backupRestoreKeepsCorrectionAndConsumerSessionsStayDeduplicated() {
        val ctx = isolated()
        val start = todayStart(12)
        val end = start + 600_000L
        val sha = "d".repeat(64)
        try {
            seedActivity(ctx, "band-A", start, 600.0, sha, raw = mapOf(
                "heart_rate" to (0..30).map { (start + it * 20_000L) to 140.0 },
                "speed" to (0..30).map { (start + it * 20_000L) to 3.0 },
            ))
            val key = entryKey(ctx, start)
            val window = ActivityEditWindow(
                key, start, end, start + 120_000L, end - 60_000L, 5000L, 1,
                ActivityEditSummary(distanceMeters = 800.0, movingSeconds = 360.0),
            )
            assertTrue(ActivityEditStore.save(ctx, window))

            val lines = ArrayList<String>()
            AppSettingsBackup.export(ctx) { lines += it }
            assertTrue(lines.any { it.contains("\"store\":\"activity_edits\"") && it.contains(key) })
            val restoredValues = AppSettingsBackup.validateAll(lines.asSequence())
            val target = isolated()
            try {
                AppSettingsBackup.restore(target, restoredValues)
                assertEquals(window.startMs, ActivityEditStore.get(target, key)!!.startMs)
                assertEquals(window.endMs, ActivityEditStore.get(target, key)!!.endMs)
                assertEquals(1, ActivityEditStore.get(target, key)!!.revision)
            } finally {
                target.cleanup()
            }

            // Consumer path (gamification/challenges) sees corrected start/duration but the same source identity.
            val sessions = ActivityRepository.bandSessions(ctx)!!
            val session = sessions.single()
            assertEquals(window.startMs, session.startMs)
            assertEquals((window.endMs - window.startMs) / 1000.0, session.durationSeconds, 0.0)
            assertEquals("band-A", session.sourceDeviceId)
            assertTrue(session.sourceRecordId.isNotBlank())
            val snapshot = ActivityRepository.SessionReadPort(ctx).readRange(start - 60_000L, end + 60_000L) { false }
            assertEquals(1, snapshot.sessions.size)
            assertEquals(window.startMs, snapshot.sessions.single().startMs)
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun editorViewValidatesRangeShowsOverlapWarningAndSaves() {
        val ctx = isolated()
        val start = todayStart(13)
        val end = start + 600_000L
        val otherStart = start - 300_000L
        val shaA = "e".repeat(64)
        val shaB = "f".repeat(64)
        val key: String
        val otherKey: String
        try {
            seedActivity(ctx, "band-A", start, 600.0, shaA, trackPoints = gpsPoints(start),
                raw = mapOf(
                    "heart_rate" to (0..60).map { (start + it * 10_000L) to (130.0 + it % 15) },
                    "speed" to (0..60).map { (start + it * 10_000L) to 2.2 },
                ))
            seedActivity(ctx, "band-B", otherStart, 600.0, shaB, summaryOrdinal = 4,
                raw = mapOf("heart_rate" to (0..15).map { (otherStart + it * 20_000L) to 150.0 }))
            key = entryKey(ctx, start)
            otherKey = entryKey(ctx, otherStart)
            assertTrue(key != otherKey)
            val loadedForEditor = ActivityRepository.loadForEditor(ctx, key)!!
            val allPoints = ActivityRepository.load(ctx).pointsByKey.mapValues { it.value.size }
            assertTrue("rawPoints=${loadedForEditor.rawPoints.size} pointsByKey=$allPoints keys=${ActivityRepository.load(ctx).entries.map { it.key to it.track?.id }}",
                loadedForEditor.rawPoints.size >= 2)

            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var editor: ActivityEditorView? = null
            instrumentation.runOnMainSync {
                editor = ActivityEditorView(ctx).also { it.load(key) }
            }
            waitFor(label = "editor content visible") {
                val current = editor!!
                current.findViewWithTag<View>("editor_content")?.visibility == View.VISIBLE &&
                    current.findViewWithTag<TextView>("editor_compare_duration") != null &&
                    current.findViewWithTag<Button>("editor_start_field")?.text?.contains(":") == true &&
                    current.findViewWithTag<TextView>("editor_preview_status")?.visibility == View.GONE
            }
            val view = editor!!
            val startField = view.findViewWithTag<Button>("editor_start_field")
            val endField = view.findViewWithTag<Button>("editor_end_field")
            assertNotNull(startField)
            assertTrue(startField.text.contains(":"))
            assertEquals(3, startField.text.split(":").size)

            // Invalid and reversed boundaries are rejected without saving.
            instrumentation.runOnMainSync { assertFalse(view.applyDraftRange(start + 600_000L, start + 300_000L)) }
            assertEquals(View.VISIBLE, view.findViewWithTag<View>("editor_error")?.visibility)
            instrumentation.runOnMainSync { assertFalse(view.applyDraftRange(start + 60_000L, start + 60_000L)) }
            assertNull(ActivityEditStore.get(ctx, key))

            // Valid trim that overlaps the second activity: comparison and overlap warning update asynchronously.
            val newStart = start + 180_000L
            val newEnd = start + 540_000L
            instrumentation.runOnMainSync { assertTrue(view.applyDraftRange(newStart, newEnd)) }
            waitFor(label = "comparison updated") {
                view.findViewWithTag<TextView>("editor_compare_duration")?.text?.contains("00:06:00") == true
            }
            waitFor(label = "overlap warning visible") {
                view.findViewWithTag<TextView>("editor_overlap_warning")?.visibility == View.VISIBLE
            }
            val warning = view.findViewWithTag<TextView>("editor_overlap_warning").text.toString()
            assertTrue(warning.contains("1"))
            val routeHolder = view.findViewWithTag<View>("editor_route_preview")
            assertNotNull("route preview holder missing", routeHolder)
            assertTrue("route child count=${(routeHolder as android.view.ViewGroup).childCount} noGps=${view.findViewWithTag<View>("editor_no_gps") != null}",
                view.findViewWithTag<View>("editor_route") != null)
            // never auto-saves
            assertNull(ActivityEditStore.get(ctx, key))

            // Explicit save persists only the correction record; stored raw data stay unchanged.
            val beforeObs = observationSnapshot(ctx)
            val beforePoints = storedPointsSnapshot(ctx)
            instrumentation.runOnMainSync { view.saveForTest(bypassOverlapConfirmation = true) }
            waitFor(label = "correction saved") { ActivityEditStore.get(ctx, key) != null }
            val saved = ActivityEditStore.get(ctx, key)!!
            assertEquals(newStart, saved.startMs)
            assertEquals(newEnd, saved.endMs)
            assertEquals(1, saved.revision)
            assertEquals(beforeObs, observationSnapshot(ctx))
            assertEquals(beforePoints, storedPointsSnapshot(ctx))

            // Editor list shows the manual-correction badge and the edit action on the same head.
            var list: ActivitiesView? = null
            instrumentation.runOnMainSync {
                val created = ActivitiesView(ctx)
                created.renderDetachedForTest = true
                list = created
                created.refresh()
            }
            waitFor(label = "activities list rendered") {
                list!!.findViewWithTag<View>("activity_edit_$key") != null
            }
            val activityList = list!!
            assertNotNull(activityList.findViewWithTag<View>("activity_edit_$key"))
            assertTrue(allText(activityList).contains(ctx.getString(R.string.act_edited_badge)))
        } finally {
            ctx.cleanup()
        }
    }

    private fun allText(view: View): String {
        val out = StringBuilder()
        if (view is TextView) out.append(view.text).append('\n')
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) out.append(allText(view.getChildAt(i)))
        return out.toString()
    }
}
