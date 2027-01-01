package de.pulselibre.activities

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
import de.pulselibre.AppSettingsBackup
import de.pulselibre.CirqaDatabase
import de.pulselibre.DatabaseBackup
import de.pulselibre.FitHistoricalObservations
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Independent review counter-tests for #1419 / PR #1471. Synthetic data only, isolated databases/preferences.
 * No product code is modified by this class.
 */
@RunWith(AndroidJUnit4::class)
class ActivityEditorIndependentReviewInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()

    private inner class IsolatedContext(
        private val baseContext: Context,
        private val root: File,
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
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            synchronized(stores) {
                stores.forEach { base.deleteSharedPreferences(it) }
                stores.clear()
            }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review-1419-$label-").toFile()
        return IsolatedContext(base, root, "review1419-$label-${UUID.randomUUID()}-")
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
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", startMs, "review-decoder", "review-profile"))
            fun observation(metric: String, unit: String, value: Double, time: Long, suffix: String, ordinal: Int, global: Int) {
                val sample = "$device-$startMs-$suffix-$sha"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, time, value, unit, sample))
                db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, time, sha, ordinal, global, 7, "PROFILE_VALID", "review-decoder"))
            }
            mapOf(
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
            ).forEach { (metric, value) ->
                observation(metric, "unit", value, startMs, metric, summaryOrdinal, 18)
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

    private fun commitFitHeartRate(context: Context, device: String, sha: String, samples: List<Pair<Long, Double>>) {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val observations = samples.mapIndexed { index, (time, value) ->
                FitHistoricalObservations.Observation(
                    metric = FitHistoricalObservations.Metric.HEART_RATE,
                    timestampEpochMillis = time,
                    value = value,
                    unit = "bpm",
                    sourceFileSha256 = sha,
                    recordOrdinal = 100 + index,
                    globalMessageNumber = 20,
                    fieldNumber = 3,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "review-$device-$sha-$index",
                    duplicateFingerprint = "review-fp-$device-$sha-$index",
                )
            }
            val written = db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 512,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = samples.maxOf { it.first } + 100L,
                decoderVersion = "review-decoder",
                profileVersion = "review-profile",
                observations = observations,
                deviceMetadata = emptyList(),
                unmappedFields = emptyList(),
                deviceKey = device,
                reviewCandidates = emptyList(),
                decodedFields = emptyList(),
            )
            assertTrue("synthetic FIT heart-rate series must commit", written > 0)
        }
    }

    private fun entryKey(context: Context, startMs: Long): String =
        ActivityRepository.load(context).entries.first { it.startMs == startMs }.key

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

    private fun observationSnapshot(context: Context): List<String> = CirqaDatabase(context).use { helper ->
        val db = helper.readableDatabase
        val out = ArrayList<String>()
        db.rawQuery("SELECT device_id,metric,measured_at_ms,value,unit,sample_id FROM observations ORDER BY sample_id", null).use { c ->
            while (c.moveToNext()) out += "${c.getString(0)}|${c.getString(1)}|${c.getLong(2)}|${java.lang.Double.doubleToRawLongBits(c.getDouble(3))}|${c.getString(4)}|${c.getString(5)}"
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
        return out.sorted()
    }

    private fun pointsFingerprintIgnoringTrackIds(context: Context): List<String> {
        val out = ArrayList<String>()
        ActivityDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT time_ms,lat,lon,provider FROM ${ActivityDatabase.POINTS} ORDER BY time_ms,lat,lon,provider", null).use { c ->
                while (c.moveToNext()) out += "db|${c.getLong(0)}|${c.getDouble(1)}|${c.getDouble(2)}|${c.getString(3)}"
            }
        }
        PositionTrackStore(context).use { store ->
            store.sessions().forEach { session ->
                store.points(session.id).forEach { p ->
                    out += "raw|${p.timeMs}|${p.latitude}|${p.longitude}|${p.provider}"
                }
            }
        }
        return out.sorted()
    }

    private fun dbBandKeys(context: Context): List<String> = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery("SELECT activity_key FROM ${ActivityDatabase.BAND} ORDER BY activity_key", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    private fun todayStart(hour: Int = 10): Long {
        val zone = ZoneId.systemDefault()
        return LocalDate.now(zone).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    }

    private fun waitForMain(timeoutMs: Long = 12_000, label: String = "condition", condition: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            Thread.sleep(20)
        }
        var finalOk = false
        instrumentation.runOnMainSync { finalOk = condition() }
        assertTrue("timeout: $label", finalOk)
    }

    private fun layoutDetached(view: View, widthPx: Int): Int {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var height = 0
        instrumentation.runOnMainSync {
            view.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            height = view.measuredHeight
            view.layout(0, 0, widthPx, height)
        }
        return height
    }

    private fun openEditor(context: IsolatedContext, key: String): ActivityEditorView {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var editor: ActivityEditorView? = null
        instrumentation.runOnMainSync { editor = ActivityEditorView(context).also { it.load(key) } }
        waitForMain(label = "editor loaded") {
            val current = editor!!
            current.findViewWithTag<View>("editor_content")?.visibility == View.VISIBLE &&
                current.findViewWithTag<TextView>("editor_compare_duration") != null &&
                current.findViewWithTag<TextView>("editor_preview_status")?.visibility == View.GONE
        }
        return editor!!
    }

    private fun clickOnMain(view: View) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.performClick() }
    }

    private fun fieldLong(view: Any, name: String): Long {
        val field = view.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.getLong(view)
    }

    private fun dispatchDrag(view: View, fromX: Float, toX: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val events = listOf(
            MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, fromX, y, 0),
            MotionEvent.obtain(downTime, downTime + 20, MotionEvent.ACTION_MOVE, toX, y, 0),
            MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, toX, y, 0),
        )
        try {
            events.forEach { view.dispatchTouchEvent(it) }
        } finally {
            events.forEach { it.recycle() }
        }
    }

    private fun dispatchTap(view: View, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val events = listOf(
            MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0),
            MotionEvent.obtain(downTime, downTime + 30, MotionEvent.ACTION_UP, x, y, 0),
        )
        try {
            events.forEach { view.dispatchTouchEvent(it) }
        } finally {
            events.forEach { it.recycle() }
        }
    }

    private fun parseDateTime(view: ActivityEditorView, input: String): Long? {
        val method = ActivityEditorView::class.java.getDeclaredMethod("parseDateTime", String::class.java)
        method.isAccessible = true
        return method.invoke(view, input) as Long?
    }

    // --- Pure engine counter-tests -------------------------------------------------------------------------------------

    @Test
    fun interiorGapIsNotReportedAsPause() {
        val start = 1_700_000_000_000L
        val moving = 2.0
        val speeds = ArrayList<ActivityEditSample>()
        for (i in 0..6) speeds += ActivityEditSample(start + i * 10_000L, moving)
        // A 49-minute unobserved gap, then again a fully observed tail. Both boundaries are near the window edges.
        for (i in 0..60) speeds += ActivityEditSample(start + 3_000_000L + i * 10_000L, moving)
        val end = start + 3_600_000L
        val dataset = ActivityEditDataset(
            activityKey = "review-gap",
            originalStartMs = start,
            originalEndMs = end,
            points = emptyList(),
            series = mapOf("speed" to speeds),
        )
        val preview = ActivityEditEngine.preview(dataset, start, end)
        assertEquals("moving time is observed movement only", 660.0, preview.summary.movingSeconds!!, 1.0)
        assertNull(
            "An unobserved interior gap must not be declared as pause time (observed pause=${preview.summary.pauseSeconds})",
            preview.summary.pauseSeconds,
        )
    }

    @Test
    fun cumulativeStepsAreDifferencedOnlyForMonotoneSeriesAndResetIsNeverInvented() {
        val start = 1_700_000_000_000L
        val end = start + 600_000L
        val monotone = (0..12).map { ActivityEditSample(start + it * 50_000L, it * 10.0) }
        val dataset = ActivityEditDataset("review-steps", start, end, emptyList(), mapOf("steps" to monotone))
        assertEquals(120.0, ActivityEditEngine.preview(dataset, start, end).summary.steps!!, 0.0)

        val resetAtMidnight = listOf(
            ActivityEditSample(start, 100.0), ActivityEditSample(start + 300_000L, 140.0),
            ActivityEditSample(start + 600_000L, 10.0), // cumulative daily counter reset
            ActivityEditSample(start + 900_000L, 30.0),
        )
        val multiDay = ActivityEditDataset("review-steps-reset", start, start + 900_000L, emptyList(), mapOf("steps" to resetAtMidnight))
        val summary = ActivityEditEngine.preview(multiDay, start, start + 900_000L).summary
        assertNull("counter reset must not produce a fabricated or negative delta", summary.steps)
    }

    @Test
    fun overlapBoundariesEmptyWindowsAndMultiDayMathAreDeterministic() {
        val start = 1_700_000_000_000L
        // 2028 is a leap year; a 49-hour activity crosses multiple midnights and 29 February.
        val leapStart = LocalDateTime.of(2028, 2, 28, 22, 0).atZone(ZoneOffset.UTC).toInstant().toEpochMilli()
        val leapEnd = leapStart + 49 * 3_600_000L
        val empty = ActivityEditDataset("review-empty", leapStart, leapEnd, emptyList(), emptyMap())
        val preview = ActivityEditEngine.preview(empty, leapStart, leapEnd)
        assertEquals(49 * 3600.0, preview.durationSeconds, 0.0)
        assertNull(preview.summary.avgHeartRate)
        assertNull(preview.summary.distanceMeters)
        assertNull(preview.summary.pauseSeconds)
        assertNull(preview.summary.steps)
        assertEquals(0, preview.selectedPointCount)

        val adjacent = ActivityEditEngine.overlaps(start, start + 1000L,
            listOf(ActivityEditRange("adjacent", start + 1000L, start + 2000L)))
        assertTrue("touching boundaries are not an overlap", adjacent.isEmpty())
        val overlapping = ActivityEditEngine.overlaps(start, start + 1000L,
            listOf(ActivityEditRange("overlap", start + 500L, start + 1500L)))
        assertEquals(listOf("overlap"), overlapping.map { it.key })

        val equal = ActivityEditWindow("gps:$start", start, start + 1000L, start, start + 1000L, 1L)
        assertFalse(equal.edited)
        try {
            ActivityEditEngine.preview(empty, leapEnd, leapStart)
            fail("reversed range must be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    // --- Repository / identity / data path counter-tests --------------------------------------------------------------

    @Test
    fun readRangeFindsCorrectedActivityInItsNewDay() {
        val ctx = isolated("range-new-day")
        try {
            val zone = ZoneId.systemDefault()
            val dayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val originalStart = dayStart - 600_000L // 23:50 previous day
            seedActivity(ctx, "band-A", originalStart, 1_200.0, "a".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (originalStart + it * 100_000L) to 130.0 }))
            val key = entryKey(ctx, originalStart)
            val window = ActivityEditWindow(key, originalStart, dayStart + 600_000L,
                dayStart, dayStart + 600_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, window))
            assertEquals(dayStart, ActivityRepository.load(ctx).entries.single().startMs)

            val viaPort = ActivityRepository.SessionReadPort(ctx)
                .readRange(dayStart, dayStart + 86_400_000L) { false }
            assertEquals(
                "corrected activity starting at 00:00 must be returned by the new day's readRange",
                listOf(dayStart), viaPort.sessions.map { it.startMs },
            )
        } finally { ctx.cleanup() }
    }

    @Test
    fun readRangeDoesNotReturnCorrectedActivityInItsOldDay() {
        val ctx = isolated("range-old-day")
        try {
            val zone = ZoneId.systemDefault()
            val dayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val originalStart = dayStart - 600_000L // 23:50 previous day
            seedActivity(ctx, "band-A", originalStart, 1_200.0, "b".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (originalStart + it * 100_000L) to 130.0 }))
            val key = entryKey(ctx, originalStart)
            val window = ActivityEditWindow(key, originalStart, dayStart + 600_000L,
                dayStart, dayStart + 600_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, window))

            val oldDay = ActivityRepository.bandSessions(ctx, dayStart - 86_400_000L, dayStart)
            assertEquals(
                "readRange must not return a session whose corrected start lies outside the requested day",
                0, oldDay.orEmpty().count { it.startMs == dayStart },
            )
        } finally { ctx.cleanup() }
    }

    @Test
    fun fullDatabaseBackupRestoreKeepsCorrectionRawDataAndReset() {
        val source = isolated("backup-source")
        val target = isolated("backup-target")
        try {
            val start = todayStart(10)
            val end = start + 600_000L
            seedActivity(source, "band-A", start, 600.0, "c".repeat(64),
                trackPoints = gpsPoints(start),
                raw = mapOf(
                    "heart_rate" to (0..60).map { (start + it * 10_000L) to (120.0 + it % 20) },
                    "speed" to (0..60).map { (start + it * 10_000L) to 2.5 },
                    "steps" to (0..60).map { (start + it * 10_000L) to it * 10.0 },
                ))
            val key = entryKey(source, start)
            val rawObs = observationSnapshot(source)
            val rawPoints = storedPointsSnapshot(source)
            val preview = ActivityEditEngine.preview(
                ActivityEditDataLoader.load(source, ActivityRepository.loadForEditor(source, key)!!.originalEntry,
                    ActivityRepository.loadForEditor(source, key)!!.rawPoints, start - 3_600_000L, end + 3_600_000L),
                start + 60_000L, end - 120_000L,
            )
            val window = ActivityEditWindow(key, start, end, preview.startMs, preview.endMs, 2000L, 1, preview.summary)
            assertTrue(ActivityEditStore.save(source, window))

            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                DatabaseBackup.restore(target, plan)
            }

            val restored = ActivityEditStore.get(target, key)
            assertNotNull("correction must survive full backup/restore", restored)
            assertEquals(window.startMs, restored!!.startMs)
            assertEquals(window.endMs, restored.endMs)
            assertEquals(rawObs, observationSnapshot(target))
            assertEquals(pointsFingerprintIgnoringTrackIds(source), pointsFingerprintIgnoringTrackIds(target))

            val loaded = ActivityRepository.load(target)
            assertEquals(1, loaded.entries.size)
            assertEquals(key, loaded.entries.single().key)
            assertEquals(window.startMs, loaded.entries.single().startMs)
            assertEquals(window.endMs, loaded.entries.single().endMs)

            // A pre-v23 restore clears the activity archive and rebuilds it from legacy rows. The correction must
            // still bind to the same source-qualified identity and the raw rows must stay untouched.
            ActivityDatabase(target).use { it.clearAll() }
            assertTrue(ActivityMigration.migrateAll(target, 1000).complete)
            val rebuilt = ActivityRepository.load(target).entries.single()
            assertEquals("rebuild from legacy rows keeps stable identity", key, rebuilt.key)
            assertEquals(window.startMs, rebuilt.startMs)
            assertEquals(window.endMs, rebuilt.endMs)
            assertEquals(rawObs, observationSnapshot(target))

            assertTrue(ActivityEditStore.restoreOriginal(target, key))
            assertNull(ActivityEditStore.get(target, key))
            val originalAgain = ActivityRepository.load(target).entries.single()
            assertEquals(start, originalAgain.startMs)
            assertEquals(end, originalAgain.endMs)
            assertEquals(rawObs, observationSnapshot(target))
            assertEquals(pointsFingerprintIgnoringTrackIds(source), pointsFingerprintIgnoringTrackIds(target))
            assertEquals(rawPoints.isNotEmpty(), storedPointsSnapshot(target).isNotEmpty())
        } finally {
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun legacySettingsWithoutEditsClearsCorrectionsAndMalformedRecordsAreIgnoredNotGuessed() {
        val ctx = isolated("legacy-settings")
        try {
            val start = todayStart(11)
            seedActivity(ctx, "band-A", start, 600.0, "d".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (start + it * 60_000L) to 130.0 }))
            val key = entryKey(ctx, start)
            val window = ActivityEditWindow(key, start, start + 600_000L,
                start + 60_000L, start + 540_000L, 1000L, 1,
                ActivityEditSummary(avgHeartRate = 128.0))
            assertTrue(ActivityEditStore.save(ctx, window))

            val exported = ArrayList<String>()
            AppSettingsBackup.export(ctx) { exported += it }
            val legacyLines = exported.filterNot { it.contains("\"store\":\"activity_edits\"") }
            AppSettingsBackup.restore(ctx, AppSettingsBackup.validateAll(legacyLines.asSequence()), AppSettingsBackup.LEGACY_STORES)
            assertNull("a backup without activity_edits must not resurrect/keep an old correction", ActivityEditStore.get(ctx, key))
            assertEquals(start, ActivityRepository.load(ctx).entries.single().startMs)

            // Malformed correction JSON is currently accepted by backup validation (type only), but never guessed on read.
            val malformed = """{"store":"activity_edits","key":"$key","type":"string","value":"{broken"}"""
            val parsed = AppSettingsBackup.validateAll(sequenceOf(malformed))
            assertEquals(1, parsed.size)
            AppSettingsBackup.restore(ctx, parsed, listOf("activity_edits"))
            assertNull(ActivityEditStore.get(ctx, key))
            assertEquals(start, ActivityRepository.load(ctx).entries.single().startMs)

            // A valid-looking record with reversed bounds is rejected by ActivityEditWindow.fromJson.
            val reversed = """{"store":"activity_edits","key":"$key","type":"string","value":"{\"schema\":1,\"activityKey\":\"$key\",\"originalStartMs\":$start,\"originalEndMs\":${start + 600_000L},\"startMs\":${start + 600_000L},\"endMs\":$start,\"updatedAtMs\":1,\"revision\":1}"}"""
            AppSettingsBackup.restore(ctx, AppSettingsBackup.validateAll(sequenceOf(reversed)), listOf("activity_edits"))
            assertNull(ActivityEditStore.get(ctx, key))
            assertEquals(start, ActivityRepository.load(ctx).entries.single().startMs)
        } finally { ctx.cleanup() }
    }

    @Test
    fun corruptOverlayAndNonStringRecordNeverCreateFalseDataOrAffectOtherActivity() {
        val ctx = isolated("corrupt-overlay")
        try {
            val startA = todayStart(10)
            val startB = startA + 3_600_000L
            seedActivity(ctx, "band-A", startA, 600.0, "e".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (startA + it * 60_000L) to 125.0 }))
            seedActivity(ctx, "band-B", startB, 600.0, "f".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (startB + it * 60_000L) to 145.0 }))
            val keyA = entryKey(ctx, startA)
            val keyB = entryKey(ctx, startB)
            val windowB = ActivityEditWindow(keyB, startB, startB + 600_000L,
                startB + 60_000L, startB + 540_000L, 1000L, 1, ActivityEditSummary(avgHeartRate = 140.0))
            assertTrue(ActivityEditStore.save(ctx, windowB))
            ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).edit()
                .putString(keyA, "{broken").commit()

            val rawBefore = observationSnapshot(ctx)
            val loaded = ActivityRepository.load(ctx)
            assertEquals(2, loaded.entries.size)
            val editedB = loaded.entries.first { it.key == keyB }
            assertEquals(startB + 60_000L, editedB.startMs)
            val originalA = loaded.entries.first { it.key == keyA }
            assertEquals(startA, originalA.startMs)
            assertEquals(startA + 600_000L, originalA.endMs)
            assertNull(loaded.correctionsByKey[keyA])
            assertEquals(rawBefore, observationSnapshot(ctx))

            // A corrupt value with the wrong SharedPreferences type is ignored by the reader, but currently blocks
            // the entire settings export because AppSettingsBackup enforces a string type for activity_edits.
            ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).edit()
                .putLong(keyA, 42L).commit()
            assertEquals(originalA.endMs, ActivityRepository.load(ctx).entries.first { it.key == keyA }.endMs)
            var blocked = false
            try {
                AppSettingsBackup.export(ctx) { }
            } catch (_: AppSettingsBackup.ExportException) {
                blocked = true
            }
            assertTrue("expected current export block for wrong-typed overlay value", blocked)
        } finally { ctx.cleanup() }
    }

    @Test
    fun deleteRemovesOnlyTheTargetCorrectionAndLeavesOtherRawRowsAndCorrection() {
        val ctx = isolated("delete")
        try {
            val startA = todayStart(10)
            val startB = startA + 3_600_000L
            seedActivity(ctx, "band-A", startA, 600.0, "1".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (startA + it * 60_000L) to 120.0 }))
            seedActivity(ctx, "band-B", startB, 600.0, "2".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (startB + it * 60_000L) to 150.0 }))
            val keyA = entryKey(ctx, startA)
            val keyB = entryKey(ctx, startB)
            assertTrue(ActivityEditStore.save(ctx, ActivityEditWindow(keyA, startA, startA + 600_000L,
                startA + 60_000L, startA + 540_000L, 1000L, 1, ActivityEditSummary(avgHeartRate = 120.0))))
            assertTrue(ActivityEditStore.save(ctx, ActivityEditWindow(keyB, startB, startB + 600_000L,
                startB + 60_000L, startB + 540_000L, 1000L, 1, ActivityEditSummary(avgHeartRate = 145.0))))
            val rawBefore = observationSnapshot(ctx)
            val entryA = ActivityRepository.load(ctx).entries.first { it.key == keyA }
            val staleBefore = ActivityMigration.isStale(ctx)
            val keysBefore = dbBandKeys(ctx)
            ActivityRepository.delete(ctx, entryA)
            val keysAfter = dbBandKeys(ctx)
            val staleAfter = ActivityMigration.isStale(ctx)

            assertNull("target correction must be removed on deletion", ActivityEditStore.get(ctx, keyA))
            assertNotNull("other activity's correction must survive", ActivityEditStore.get(ctx, keyB))
            assertEquals(rawBefore, observationSnapshot(ctx))
            val remaining = ActivityRepository.load(ctx).entries
            assertEquals(
                "diag staleBefore=$staleBefore keysBefore=$keysBefore keysAfter=$keysAfter staleAfter=$staleAfter",
                listOf(keyB), remaining.map { it.key },
            )
            assertEquals(startB + 60_000L, remaining.single().startMs)
            assertEquals(150.0, remaining.single().band?.avgHeartRate)
        } finally { ctx.cleanup() }
    }

    @Test
    fun extensionUsesOnlySameDeviceDataOutsideOriginalWindowAndDoesNotInventGps() {
        val ctx = isolated("extension")
        try {
            val start = todayStart(10)
            val end = start + 600_000L
            seedActivity(ctx, "band-A", start, 600.0, "3".repeat(64),
                trackPoints = gpsPoints(start),
                raw = mapOf(
                    "heart_rate" to (0..30).map { (start + it * 20_000L) to 130.0 },
                    "speed" to (0..30).map { (start + it * 20_000L) to 3.0 },
                ))
            commitFitHeartRate(ctx, "band-A", "4".repeat(64),
                listOf((start - 300_000L) to 99.0, (end + 300_000L) to 101.0))
            commitFitHeartRate(ctx, "band-B", "5".repeat(64),
                listOf((start - 300_000L) to 177.0, (end + 300_000L) to 178.0))
            val key = entryKey(ctx, start)
            val editCtx = ActivityRepository.loadForEditor(ctx, key)!!
            val windowStart = start - 600_000L
            val windowEnd = end + 600_000L
            val dataset = ActivityEditDataLoader.load(ctx, editCtx.originalEntry, editCtx.rawPoints, windowStart, windowEnd)
            val hrTimes = dataset.series["heart_rate"].orEmpty().map { it.timeMs }
            assertTrue("earlier unified same-device HR must be available", hrTimes.contains(start - 300_000L))
            assertTrue("later unified same-device HR must be available", hrTimes.contains(end + 300_000L))
            assertFalse("other device's HR must not leak in", dataset.series["heart_rate"].orEmpty().any { it.value == 177.0 || it.value == 178.0 })
            assertTrue("no GPS points exist outside the original track", dataset.points.all { it.timeMs in start..end })

            val extended = ActivityEditEngine.preview(dataset, start - 300_000L, end + 300_000L)
            assertTrue(extended.hasGps)
            assertNull("pause time cannot be asserted across unobserved extension edges", extended.summary.pauseSeconds)
            val original = ActivityEditEngine.preview(dataset, start, end)
            assertEquals(
                "extended GPS distance must not change without new GPS points",
                original.summary.distanceMeters!!, extended.summary.distanceMeters!!, 0.001,
            )
            assertEquals(61, extended.selectedPointCount)
            val extWindow = ActivityEditWindow(key, start, end, start - 300_000L, end + 300_000L, 4000L, 1, extended.summary)
            assertTrue(ActivityEditStore.save(ctx, extWindow))
            val after = ActivityRepository.load(ctx).entries.single()
            assertEquals(start - 300_000L, after.startMs)
            assertEquals(end + 300_000L, after.endMs)
            assertEquals(61, ActivityRepository.load(ctx).pointsByKey[key].orEmpty().size)
        } finally { ctx.cleanup() }
    }

    // --- UI / accessibility / interaction counter-tests ----------------------------------------------------------------

    @Test
    fun editorHandlesDragZoomPanSecondStepsSuggestionsMetricTogglesTapAndReset() {
        val ctx = isolated("ui-controls")
        try {
            val start = todayStart(13)
            val end = start + 600_000L
            // Speed is low for the first minute and last minute, moving in between -> suggestions exist.
            val speeds = (0..60).map { i ->
                val s = start + i * 10_000L
                val value = if (i <= 6) 0.0 else if (i >= 54) 0.0 else 3.0
                s to value
            }
            seedActivity(ctx, "band-A", start, 600.0, "6".repeat(64),
                raw = mapOf(
                    "heart_rate" to (0..60).map { (start + it * 10_000L) to (120.0 + it % 20) },
                    "speed" to speeds,
                    "altitude" to (0..60).map { (start + it * 10_000L) to (500.0 + it * 0.2) },
                    "steps" to (0..60).map { (start + it * 10_000L) to it * 8.0 },
                ))
            val key = entryKey(ctx, start)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val editor = openEditor(ctx, key)
            try {
                val widthPx = 1080
                layoutDetached(editor, widthPx)
                val startField = editor.findViewWithTag<Button>("editor_start_field")
                val endField = editor.findViewWithTag<Button>("editor_end_field")
                val delta = editor.findViewWithTag<TextView>("editor_delta")
                val timeline = editor.findViewWithTag<View>("editor_timeline") as ActivityEditorTimelineView
                val density = editor.resources.displayMetrics.density
                val formatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault())

                // ±1 s buttons and visible delta.
                clickOnMain(editor.findViewWithTag<View>("editor_start_plus")!!)
                assertEquals(formatter.format(Instant.ofEpochMilli(start + 1000L)), startField.text.toString())
                clickOnMain(editor.findViewWithTag<View>("editor_end_minus")!!)
                assertEquals(formatter.format(Instant.ofEpochMilli(end - 1000L)), endField.text.toString())
                assertTrue(delta.text.toString().contains("+1 s"))
                clickOnMain(editor.findViewWithTag<View>("editor_start_minus")!!)
                clickOnMain(editor.findViewWithTag<View>("editor_end_plus")!!)
                assertEquals(formatter.format(Instant.ofEpochMilli(start)), startField.text.toString())
                assertEquals(formatter.format(Instant.ofEpochMilli(end)), endField.text.toString())

                // Metric toggle updates selected state and localized content description.
                val heartButton = editor.findViewWithTag<Button>("editor_metric_heart_rate")!!
                assertTrue(heartButton.isSelected)
                val oldDescription = heartButton.contentDescription.toString()
                clickOnMain(heartButton)
                assertFalse(heartButton.isSelected)
                assertTrue(heartButton.contentDescription.toString() != oldDescription)
                waitForMain(label = "metric toggle preview settles") {
                    editor.findViewWithTag<TextView>("editor_preview_status")?.visibility == View.GONE
                }
                clickOnMain(heartButton)
                assertTrue(heartButton.isSelected)

                // Suggestions are visible, never auto-applied; explicit apply changes only the draft.
                val suggestionApply = editor.findViewWithTag<Button>("editor_suggestion_apply_0")
                assertNotNull("expected a deterministic speed-boundary suggestion", suggestionApply)
                assertNull(ActivityEditStore.get(ctx, key))
                clickOnMain(suggestionApply!!)
                waitForMain(label = "suggestion applied to draft") {
                    startField.text.toString() != formatter.format(Instant.ofEpochMilli(start)) ||
                        endField.text.toString() != formatter.format(Instant.ofEpochMilli(end))
                }
                assertNull("suggestion must not save automatically", ActivityEditStore.get(ctx, key))

                // Zoom, pan and fit controls change the visible timeline span.
                val initialSpan = timeline.visibleSpanMs()
                clickOnMain(editor.findViewWithTag<View>("editor_zoom_in")!!)
                waitForMain(label = "zoom in") { timeline.visibleSpanMs() < initialSpan }
                val zoomedSpan = timeline.visibleSpanMs()
                clickOnMain(editor.findViewWithTag<View>("editor_zoom_out")!!)
                waitForMain(label = "zoom out") { timeline.visibleSpanMs() > zoomedSpan }
                clickOnMain(editor.findViewWithTag<View>("editor_fit")!!)
                waitForMain(label = "fit original") { timeline.visibleSpanMs() == initialSpan }
                val viewStartBefore = fieldLong(timeline, "viewStartMs")
                clickOnMain(editor.findViewWithTag<View>("editor_pan_right")!!)
                waitForMain(label = "pan right") { fieldLong(timeline, "viewStartMs") > viewStartBefore }
                val viewStartAfterRight = fieldLong(timeline, "viewStartMs")
                clickOnMain(editor.findViewWithTag<View>("editor_pan_left")!!)
                waitForMain(label = "pan left") { fieldLong(timeline, "viewStartMs") < viewStartAfterRight }

                // Actual handle drags on the timeline in both directions + selection constraints.
                layoutDetached(editor, widthPx)
                val left = 68f * density
                val right = timeline.width - 10f * density
                val plotW = right - left
                fun xFor(time: Long): Float =
                    left + ((time - fieldLong(timeline, "viewStartMs")).toDouble() /
                        (fieldLong(timeline, "viewEndMs") - fieldLong(timeline, "viewStartMs")).coerceAtLeast(1L) * plotW).toFloat()

                val selStart0 = fieldLong(timeline, "selectionStartMs")
                val startX = xFor(selStart0)
                instrumentation.runOnMainSync { dispatchDrag(timeline, startX, startX + plotW * 0.12f, 150f) }
                waitForMain(label = "start dragged forward") { fieldLong(timeline, "selectionStartMs") > selStart0 }
                val selStart1 = fieldLong(timeline, "selectionStartMs")
                val startX1 = xFor(selStart1)
                instrumentation.runOnMainSync { dispatchDrag(timeline, startX1, startX1 - plotW * 0.06f, 150f) }
                waitForMain(label = "start dragged backward") { fieldLong(timeline, "selectionStartMs") < selStart1 }

                val selEnd0 = fieldLong(timeline, "selectionEndMs")
                val endX = xFor(selEnd0)
                instrumentation.runOnMainSync { dispatchDrag(timeline, endX, endX - plotW * 0.10f, 150f) }
                waitForMain(label = "end dragged backward") { fieldLong(timeline, "selectionEndMs") < selEnd0 }
                val selEnd1 = fieldLong(timeline, "selectionEndMs")
                val endX1 = xFor(selEnd1)
                instrumentation.runOnMainSync { dispatchDrag(timeline, endX1, endX1 + plotW * 0.05f, 150f) }
                waitForMain(label = "end dragged forward") { fieldLong(timeline, "selectionEndMs") > selEnd1 }
                assertTrue("handles must not cross", fieldLong(timeline, "selectionEndMs") > fieldLong(timeline, "selectionStartMs"))

                // Tap on the timeline selects a time and fills the readout without saving.
                val readout = editor.findViewWithTag<TextView>("editor_readout")
                val centerX = left + plotW * 0.5f
                instrumentation.runOnMainSync { dispatchTap(timeline, centerX, timeline.height / 2f) }
                waitForMain(label = "time readout updated") {
                    readout.text.toString() != ctx.getString(R.string.act_edit_readout_none) &&
                        readout.text.toString().matches(Regex(".*\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}.*"))
                }

                // Restore button without a stored correction resets the draft without touching data.
                clickOnMain(editor.findViewWithTag<View>("editor_restore_original")!!)
                waitForMain(label = "draft reset") {
                    startField.text.toString() == formatter.format(Instant.ofEpochMilli(start)) &&
                        endField.text.toString() == formatter.format(Instant.ofEpochMilli(end))
                }
                assertNull(ActivityEditStore.get(ctx, key))
            } finally {
                instrumentation.runOnMainSync { editor.release() }
            }
        } finally { ctx.cleanup() }
    }

    @Test
    fun dateInputParsesSecondsLeapDayAndAmbiguousFallBackDeterministically() {
        val oldZone = TimeZone.getDefault()
        val ctx = isolated("date-valid")
        var view: ActivityEditorView? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { view = ActivityEditorView(ctx) }
            val editor = view!!
            assertEquals(
                LocalDateTime.of(2026, 3, 29, 3, 30, 0).atZone(zone).toInstant().toEpochMilli(),
                parseDateTime(editor, "2026-03-29 03:30:00"),
            )
            assertEquals(
                "leap day 2028-02-29 must be accepted",
                LocalDateTime.of(2028, 2, 29, 12, 0, 0).atZone(zone).toInstant().toEpochMilli(),
                parseDateTime(editor, "2028-02-29 12:00:00"),
            )
            assertNull(parseDateTime(editor, "not-a-date"))
            // Ambiguous fall-back time currently resolves deterministically to the earlier (summer) offset.
            assertEquals(
                LocalDateTime.of(2026, 10, 25, 2, 30, 0).toInstant(ZoneOffset.ofHours(2)).toEpochMilli(),
                parseDateTime(editor, "2026-10-25 02:30:00"),
            )
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { view?.release() }
            TimeZone.setDefault(oldZone)
            ctx.cleanup()
        }
    }

    @Test
    fun dateInputRejectsNonexistentDstGapLocalTime() {
        val oldZone = TimeZone.getDefault()
        val ctx = isolated("date-dst-gap")
        var view: ActivityEditorView? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { view = ActivityEditorView(ctx) }
            val editor = view!!
            // A non-existent local time (spring-forward gap) is silently shifted to 03:30 instead of rejected.
            assertNull(
                "non-existent DST local time should be rejected rather than silently shifted",
                parseDateTime(editor, "2026-03-29 02:30:00"),
            )
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { view?.release() }
            TimeZone.setDefault(oldZone)
            ctx.cleanup()
        }
    }

    @Test
    fun dateInputRejectsImpossibleCalendarDate() {
        val oldZone = TimeZone.getDefault()
        val ctx = isolated("date-calendar")
        var view: ActivityEditorView? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { view = ActivityEditorView(ctx) }
            val editor = view!!
            assertNull(
                "calendar-invalid 2026-02-30 should be rejected rather than silently normalized",
                parseDateTime(editor, "2026-02-30 10:00:00"),
            )
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { view?.release() }
            TimeZone.setDefault(oldZone)
            ctx.cleanup()
        }
    }

    @Test
    fun editorFitsSmallWidthLargeFontInAllFourLocalesWithLabelsAndTouchTargets() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review-1419-locales-").toFile()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val oldLanguage = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).getString("language", null)
        try {
            for (tag in listOf("de", "en", "es", "fr")) {
                base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit().putString("language", tag).commit()
                val localizedContext = AppLanguageSettings.wrap(base)
                val config = Configuration(localizedContext.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(tag))
                    fontScale = 2.0f
                }
                val resourceContext = localizedContext.createConfigurationContext(config)
                val ctx = IsolatedContext(resourceContext, File(root, tag).apply { mkdirs() },
                    "review1419-locale-$tag-${UUID.randomUUID()}-")
                try {
                    val start = todayStart(13)
                    seedActivity(ctx, "band-$tag", start, 600.0, ("7" + tag).padEnd(64, 'a').take(64),
                        trackPoints = gpsPoints(start),
                        raw = mapOf(
                            "heart_rate" to (0..10).map { (start + it * 60_000L) to 130.0 },
                            "speed" to (0..10).map { (start + it * 60_000L) to 2.0 },
                        ))
                    val key = entryKey(ctx, start)
                    val editor = openEditor(ctx, key)
                    try {
                        val widthPx = (320 * resourceContext.resources.displayMetrics.density).toInt()
                        layoutDetached(editor, widthPx)
                        val head = editor.findViewWithTag<TextView>("editor_title")
                        assertNotNull("$tag title", head)
                        val titleText = head!!.text.toString()
                        assertFalse("$tag title blank", titleText.isBlank())
                        assertFalse("$tag untranslated placeholder", titleText.contains("%1\$s"))
                        for (buttonTag in listOf("editor_start_plus", "editor_end_minus", "editor_save",
                                "editor_cancel", "editor_restore_original", "editor_extend_range")) {
                            val button = editor.findViewWithTag<Button>(buttonTag)
                            assertNotNull("$tag missing $buttonTag", button)
                            val target = button!!
                            assertFalse("$tag empty label $buttonTag", target.text.isNullOrBlank())
                            assertTrue("$tag touch height $buttonTag=${target.height}px density=${editor.resources.displayMetrics.density}",
                                target.height + 1 >= (48 * editor.resources.displayMetrics.density).toInt())
                        }
                        val timeline = editor.findViewWithTag<View>("editor_timeline")
                        assertNotNull("$tag timeline", timeline)
                        assertTrue("$tag timeline contentDescription", !timeline!!.contentDescription.isNullOrBlank())
                        val startField = editor.findViewWithTag<Button>("editor_start_field")
                        assertNotNull("$tag start field", startField)
                        assertTrue("$tag start field label", !startField!!.contentDescription.isNullOrBlank())

                        // No non-scrollable interactive control may extend beyond the 320 dp viewport.
                        val rootWidth = editor.width
                        fun walk(v: View) {
                            if (v is android.widget.HorizontalScrollView || v is android.widget.ScrollView) return
                            if (v !== editor && (v.right > rootWidth + 1 || v.left < -1)) {
                                fail("$tag ${v.javaClass.simpleName} tag=${v.tag} extends beyond ${rootWidth}px: [${v.left},${v.right}]")
                            }
                            if (v is ViewGroup) {
                                for (i in 0 until v.childCount) walk(v.getChildAt(i))
                            }
                        }
                        walk(editor)
                    } finally {
                        instrumentation.runOnMainSync { editor.release() }
                    }
                } finally {
                    ctx.cleanup()
                }
            }
        } finally {
            base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit().apply {
                if (oldLanguage != null) putString("language", oldLanguage) else remove("language")
            }.commit()
            root.deleteRecursively()
        }
    }
}
