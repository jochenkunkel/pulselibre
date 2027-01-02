package de.pulselibre.activities

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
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
import java.util.Locale
import java.util.UUID

/** Focused #1419 review-fix regressions: range reads, read-only editor load/delete and live map/export notice. */
@RunWith(AndroidJUnit4::class)
class ActivityEditorReviewFixesInstrumentedTest {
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

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fixes-1419-$label-").toFile()
        return IsolatedContext(base, root, "fixes1419-$label-${UUID.randomUUID()}-")
    }

    private fun seedActivity(
        context: IsolatedContext,
        device: String,
        startMs: Long,
        durationSeconds: Double,
        sha: String,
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
                observation(metric, if (metric == "activity_sport") "" else "unit", value, startMs, metric, 2, 18)
            }
            val units = mapOf(
                "heart_rate" to "bpm", "bpm" to "bpm", "speed" to "m/s", "altitude" to "m",
                "cadence" to "rpm", "respiration" to "breaths/min", "spo2" to "%", "steps" to "steps", "power" to "W",
            )
            raw.forEach { (metric, rows) ->
                rows.forEachIndexed { index, (time, value) ->
                    observation(metric, units[metric] ?: "", value, time, "$metric-$index", 3, 20)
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
        assertTrue("activity migration must complete", ActivityMigration.migrateAll(context, 1000).complete)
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

    @Test
    fun correctedStartCrossesDayBoundaryForBothRangeReadsAndNeverLeavesOldDay() {
        val ctx = isolated("range")
        try {
            val zone = ZoneId.systemDefault()
            val dayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val originalStart = dayStart - 600_000L // previous day 23:50
            seedActivity(ctx, "band-A", originalStart, 1_200.0, "a".repeat(64),
                raw = mapOf("heart_rate" to (0..10).map { (originalStart + it * 100_000L) to 130.0 }))
            val key = entryKey(ctx, originalStart)
            val window = ActivityEditWindow(key, originalStart, dayStart + 600_000L,
                dayStart, dayStart + 600_000L, 1000L, 1)
            assertTrue(ActivityEditStore.save(ctx, window))

            val port = ActivityRepository.SessionReadPort(ctx)
            val newDay = port.readRange(dayStart, dayStart + 86_400_000L) { false }
            assertEquals(listOf(dayStart), newDay.sessions.map { it.startMs })
            assertEquals(key, newDay.sessions.single().sessionKey)
            assertEquals(dayStart + 600_000L, newDay.sessions.single().endMs)

            val oldDay = port.readRange(dayStart - 86_400_000L, dayStart) { false }
            assertTrue("moved activity must disappear from the old day", oldDay.sessions.none { it.sessionKey == key })
            val bandOld = ActivityRepository.bandSessions(ctx, dayStart - 86_400_000L, dayStart).orEmpty()
            assertTrue(bandOld.none { it.startMs >= dayStart })

            // Repeated range reads stay idempotent and the raw archive row is still at its original start.
            val newDayAgain = port.readRange(dayStart, dayStart + 86_400_000L) { false }
            assertEquals(listOf(dayStart), newDayAgain.sessions.map { it.startMs })
            val rawStart = ActivityDatabase(ctx).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT start_ms FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(key)
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
            }
            assertEquals(originalStart, rawStart)
        } finally { ctx.cleanup() }
    }

    @Test
    fun editorLoadAndDeleteKeepSourceSignatureFreshAndDeleteIsNotResurrected() {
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

            val signatureBefore = ActivityMigration.legacySignature(ctx)
            assertFalse("archive must start fresh", ActivityMigration.isStale(ctx))
            // Opening the editor/loading data must be read-only and must not refresh the derived projection.
            val editCtx = ActivityRepository.loadForEditor(ctx, keyA)!!
            ActivityEditDataLoader.load(ctx, editCtx.originalEntry, editCtx.rawPoints,
                startA - 3_600_000L, startA + 3_600_000L)
            assertEquals(signatureBefore, ActivityMigration.legacySignature(ctx))
            assertFalse("editor read must not stale the archive", ActivityMigration.isStale(ctx))
            val loaded = ActivityRepository.load(ctx)
            assertFalse("corrected load must not stale the archive", ActivityMigration.isStale(ctx))
            assertEquals(2, loaded.entries.size)

            val entryA = loaded.entries.first { it.key == keyA }
            ActivityRepository.delete(ctx, entryA)
            assertFalse("delete must not stale the archive", ActivityMigration.isStale(ctx))
            assertNull(ActivityEditStore.get(ctx, keyA))
            assertNotNull(ActivityEditStore.get(ctx, keyB))
            val remaining = ActivityRepository.load(ctx).entries
            assertEquals(listOf(keyB), remaining.map { it.key })
            assertEquals("deleted activity must not be resurrected by legacy resync", 1, remaining.size)
            assertEquals(startB + 60_000L, remaining.single().startMs)
            assertEquals(150.0, remaining.single().band?.avgHeartRate)
        } finally { ctx.cleanup() }
    }

    @Test
    fun editorShowsRawExportNoticeAndMapPreviewFollowsSelectionLive() {
        val ctx = isolated("map")
        var editor: ActivityEditorView? = null
        try {
            val start = todayStart(13)
            seedActivity(ctx, "band-A", start, 600.0, "c".repeat(64),
                trackPoints = gpsPoints(start),
                raw = mapOf(
                    "heart_rate" to (0..60).map { (start + it * 10_000L) to 130.0 },
                    "speed" to (0..60).map { (start + it * 10_000L) to 2.5 },
                ))
            val key = entryKey(ctx, start)
            val ed = openEditor(ctx, key)
            editor = ed
            val widthPx = 1080
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ed.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                ed.layout(0, 0, widthPx, ed.measuredHeight)
            }
            val note = ed.findViewWithTag<TextView>("editor_export_original_note")
            assertNotNull("export notice missing", note)
            val noteView = note!!
            assertEquals(ctx.getString(R.string.act_edit_export_original_note), noteView.text.toString())
            assertFalse(noteView.text.isBlank())

            val mapButton = ed.findViewWithTag<Button>("editor_map_button")!!
            assertEquals(View.VISIBLE, mapButton.visibility)
            assertEquals(ctx.getString(R.string.act_edit_open_map), mapButton.text.toString())
            InstrumentationRegistry.getInstrumentation().runOnMainSync { mapButton.performClick() }
            waitForMain(label = "inline map added") {
                ed.findViewWithTag<View>("editor_inline_map") != null
            }
            val inlineMap = ed.findViewWithTag<View>("editor_inline_map") as MapTrackView
            assertEquals(ctx.getString(R.string.act_edit_close_map), mapButton.text.toString())
            val selectionField = MapTrackView::class.java.getDeclaredField("currentSelection")
            selectionField.isAccessible = true
            val before = selectionField.get(inlineMap) as TrackSelection?
            assertNotNull(before)

            // A real handle/step change must update the MapLibre selection live (no dialog snapshot).
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ed.findViewWithTag<View>("editor_start_plus")!!.performClick()
            }
            waitForMain(label = "selection propagated to inline map") {
                val after = selectionField.get(inlineMap) as TrackSelection?
                after != null && after.startMs == before!!.startMs + 1000L
            }

            InstrumentationRegistry.getInstrumentation().runOnMainSync { mapButton.performClick() }
            waitForMain(label = "inline map removed") {
                ed.findViewWithTag<View>("editor_inline_map") == null
            }
            val releasedField = MapTrackView::class.java.getDeclaredField("released")
            releasedField.isAccessible = true
            assertTrue("inline map must be released when closed", releasedField.getBoolean(inlineMap))
            assertEquals(ctx.getString(R.string.act_edit_open_map), mapButton.text.toString())
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { editor?.release() }
            ctx.cleanup()
        }
    }
    @Test
    fun wrappedControlsStayInsideSmallWidthLargeFontInAllLocales() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fixes-1419-locales-").toFile()
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val oldLanguagePresent = prefs.contains("language")
        val oldLanguage = prefs.getString("language", null)
        try {
            for (tag in listOf("de", "en", "es", "fr")) {
                prefs.edit().putString("language", tag).commit()
                val localized = AppLanguageSettings.wrap(base)
                val config = Configuration(localized.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(tag))
                    fontScale = 2.0f
                }
                val resourceContext = localized.createConfigurationContext(config)
                val ctx = IsolatedContext(resourceContext, File(root, tag).apply { mkdirs() },
                    "fixes1419-locale-$tag-${UUID.randomUUID()}-")
                try {
                    val start = todayStart(13)
                    seedActivity(ctx, "band-$tag", start, 600.0, ("8" + tag).padEnd(64, 'a').take(64),
                        trackPoints = gpsPoints(start),
                        raw = mapOf(
                            "heart_rate" to (0..10).map { (start + it * 60_000L) to 130.0 },
                            "speed" to (0..10).map { (start + it * 60_000L) to 2.0 },
                            "steps" to (0..10).map { (start + it * 60_000L) to it * 5.0 },
                        ))
                    val key = entryKey(ctx, start)
                    val editor = openEditor(ctx, key)
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    val widthPx = (320 * resourceContext.resources.displayMetrics.density).toInt()
                    instrumentation.runOnMainSync {
                        editor.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        editor.layout(0, 0, widthPx, editor.measuredHeight)
                    }
                    try {
                        val minTouch = (48 * editor.resources.displayMetrics.density).toInt()
                        val tags = listOf(
                            "editor_zoom_in", "editor_zoom_out", "editor_pan_left", "editor_pan_right", "editor_fit",
                            "editor_metric_heart_rate", "editor_metric_speed", "editor_metric_steps",
                            "editor_start_plus", "editor_end_minus", "editor_save", "editor_cancel",
                        )
                        for (buttonTag in tags) {
                            val button = editor.findViewWithTag<Button>(buttonTag)
                            assertNotNull("$tag missing $buttonTag", button)
                            val b = button!!
                            assertFalse("$tag/$buttonTag blank label", b.text.isNullOrBlank())
                            assertTrue("$tag/$buttonTag not laid out width=${b.width} height=${b.height}", b.width > 0 && b.height > 0)
                            assertTrue("$tag/$buttonTag touch height ${b.height}px < $minTouch",
                                b.height + 1 >= minTouch)
                            assertTrue("$tag/$buttonTag clipped horizontally: [${b.left},${b.right}] root=$widthPx",
                                b.left >= 0 && b.right <= widthPx + 1)
                            if (buttonTag.contains("zoom_") || buttonTag.contains("pan_") || buttonTag == "editor_fit" ||
                                buttonTag.startsWith("editor_metric_")) {
                                assertTrue("$tag/$buttonTag must wrap in FlowRowLayout instead of clipping in a scroll row",
                                    b.parent is FlowRowLayout)
                            }
                        }
                        val metric = editor.findViewWithTag<Button>("editor_metric_steps")!!
                        val before = metric.isSelected
                        instrumentation.runOnMainSync { metric.performClick() }
                        assertEquals("$tag metric toggle must remain reachable", !before, metric.isSelected)
                    } finally {
                        instrumentation.runOnMainSync { editor.release() }
                    }
                } finally {
                    ctx.cleanup()
                }
            }
        } finally {
            prefs.edit().apply {
                if (oldLanguagePresent) putString("language", oldLanguage) else remove("language")
            }.commit()
            root.deleteRecursively()
        }
    }

}
