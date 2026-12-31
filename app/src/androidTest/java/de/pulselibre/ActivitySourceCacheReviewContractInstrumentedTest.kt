package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityBackup
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityLoadResult
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/**
 * Independent review contract probes for PR #1460 on code head e4ff359d / doc head ac968af8.
 * Synthetic data only; no production or hardware path.
 */
@RunWith(AndroidJUnit4::class)
class ActivitySourceCacheReviewContractInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "$prefix$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review-1460-contract-").toFile()
        return IsolatedContext(base, root, "review-1460-contract-${UUID.randomUUID()}-")
    }

    private fun addBand(context: Context, device: String, start: Long, calories: Double) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            fun put(metric: String, value: Double, unit: String) {
                db.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, start, value, unit, "$device-$start-$metric"),
                )
            }
            put("activity_duration", 1800.0, "s")
            put("activity_calories", calories, "kcal")
        }
    }

    private fun addTrack(context: Context, start: Long, points: Int): Long =
        PositionTrackStore(context).use { store ->
            val id = store.startSession(start, null)
            repeat(points) { i ->
                store.add(id, PositionPoint(start + i * 5_000L, 48.0 + i * 0.001, 11.5 + i * 0.001, 5f, "gps", 600.0 + i, 1.2f, 45f))
            }
            store.endSession(id, start + 1_000_000L)
            id
        }

    private fun bandCalories(loaded: ActivityLoadResult, device: String): Double =
        loaded.entries.single { it.band?.sourceDeviceId == device }.band?.calories ?: Double.NaN

    private fun trackPoint(loaded: ActivityLoadResult, trackId: Long): PositionPoint =
        loaded.pointsByKey.getValue(loaded.entries.first { it.track?.id == trackId }.key).first()

    private fun updateCalories(context: Context, device: String, value: Double) {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL(
                "UPDATE observations SET value=? WHERE device_id=? AND metric='activity_calories'",
                arrayOf<Any>(value, device),
            )
        }
    }

    private fun exportActivityLines(context: Context): List<JSONObject> {
        val lines = ArrayList<String>()
        ActivityBackup.export(context) { lines += it }
        return lines.map { JSONObject(it) }
    }

    private fun backupBytes(context: Context): ByteArray =
        ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

    private fun zipLines(bytes: ByteArray, entryName: String): List<JSONObject> {
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name == entryName) {
                    return input.readBytes().toString(Charsets.UTF_8)
                        .lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.toList()
                }
            }
        }
        error("missing zip entry $entryName")
    }

    private fun awaitLoad(
        context: Context,
        timeoutMs: Long = 15_000L,
        what: String,
        predicate: (ActivityLoadResult) -> Boolean,
    ): ActivityLoadResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: ActivityLoadResult? = null
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                last = ActivityRepository.load(context)
                lastError = null
                if (predicate(last)) return last
            } catch (t: Throwable) {
                lastError = t
            }
            Thread.sleep(50)
        }
        error("review await failed ($what): last=$last error=$lastError")
    }

    private fun checkpointMain(context: Context) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
    }

    private fun findTag(view: View, tagName: String): View? {
        if (view.tag == tagName) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findTag(view.getChildAt(i), tagName)?.let { return it }
        }
        return null
    }

    private fun privateField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    @Test
    fun pendingArchiveIsExportedAsPendingAndRestoreConvergesToBackupSnapshot() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_900_000_000_000L
            addBand(source, "review-contract", base, 120.0)
            PositionTrackStore(source).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)
            assertTrue(CirqaLocalLog(source).append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true)))
            updateCalories(source, "review-contract", 250.0)

            val pending = ActivityRepository.load(source)
            assertTrue("source must be explicitly pending", pending.sourceCheckPending)
            assertTrue(pending.migration.pending)
            assertFalse(pending.migration.complete)
            assertFalse(pending.sourceCheckFailed)
            assertEquals("last verified value remains visible only with pending marker", 120.0, bandCalories(pending, "review-contract"), 0.0)

            val export = exportActivityLines(source)
            val exportState = export.single { it.optString("kind") == "state" }
            assertEquals("PENDING", exportState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, exportState.getString("error"))
            assertTrue("unverified export must not carry a source signature", exportState.isNull("signature"))
            assertEquals(0, exportState.getInt("bands"))
            assertEquals("archive rows stay exportable while pending", 120.0,
                export.single { it.optString("kind") == "band" && it.optString("source_device") == "review-contract" }.getDouble("calories"), 0.0)
            ActivityBackup.validateAll(export.map { it.toString() }.asSequence())

            val pendingBackup = backupBytes(source)
            val backupActivity = zipLines(pendingBackup, ActivityBackup.ENTRY)
            val backupState = backupActivity.single { it.optString("kind") == "state" }
            assertEquals("PENDING", backupState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, backupState.getString("error"))
            assertTrue(backupState.isNull("signature"))
            assertEquals(0, backupState.getInt("bands"))
            val canonical = zipLines(pendingBackup, "canonical_observations.jsonl")
                .first { it.getString("device_id") == "review-contract" && it.getString("metric") == "activity_calories" }
            assertEquals("backup main snapshot contains the newer source value", 250.0, canonical.getDouble("value"), 0.0)
            ActivityBackup.validateAll(backupActivity.map { it.toString() }.asSequence())

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(pendingBackup)).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            val recovered = awaitLoad(target, what = "restore pending backup") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    bandCalories(it, "review-contract") == 250.0
            }
            assertEquals(250.0, bandCalories(recovered, "review-contract"), 0.0)
            val freshExport = exportActivityLines(target)
            assertEquals("COMPLETE", freshExport.single { it.optString("kind") == "state" }.getString("status"))
            val freshBackup = zipLines(backupBytes(target), ActivityBackup.ENTRY)
            assertEquals("COMPLETE", freshBackup.single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun corruptSourceShowsFailedMarkerWithoutDeletingArchiveOrClaimingFresh() {
        val context = isolated()
        try {
            val base = 1_901_000_000_000L
            addBand(context, "review-corrupt", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            checkpointMain(context)
            val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            ActivityMigration.resetCachesForTest()
            listOf("-wal", "-shm", "-journal").forEach { File(main.path + it).delete() }
            main.writeBytes("not a sqlite database".toByteArray(Charsets.UTF_8))

            val failed = ActivityRepository.load(context)
            assertTrue("archive remains readable while source is unreadable", failed.fromDatabase)
            assertTrue("failed freshness check must be explicit", failed.sourceCheckFailed)
            assertFalse(failed.sourceCheckPending)
            assertTrue(failed.migration.failed)
            assertFalse(failed.migration.complete)
            assertEquals("only last secured archive value remains visible", 120.0, bandCalories(failed, "review-corrupt"), 0.0)

            val export = exportActivityLines(context)
            val state = export.single { it.optString("kind") == "state" }
            assertEquals("PENDING", state.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, state.getString("error"))
            assertTrue(state.isNull("signature"))
            assertEquals(0, state.getInt("bands"))
            assertEquals("failed check must not delete the last secured archive row", 120.0,
                export.single { it.optString("kind") == "band" && it.optString("source_device") == "review-corrupt" }.getDouble("calories"), 0.0)
            ActivityBackup.validateAll(export.map { it.toString() }.asSequence())
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun trackMutationAfterTrackSnapshotAndArchiveMigrationForcesPendingBackupAndRestoreUsesSnapshot() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_902_000_000_000L
            addBand(source, "review-split", base, 120.0)
            val trackId = addTrack(source, base + 10_000L, points = 3)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)

            var mutated = false
            DatabaseBackup.afterTrackSnapshotForTest = {
                if (!mutated) {
                    mutated = true
                    SQLiteDatabase.openDatabase(source.getDatabasePath(PositionTrackStore.NAME).path,
                        null, SQLiteDatabase.OPEN_READWRITE).use { writer ->
                        writer.execSQL("UPDATE points SET lat=49.5 WHERE session_id=? AND time_ms=?",
                            arrayOf<Any>(trackId, base + 10_000L))
                    }
                    ActivityMigration.resetCachesForTest()
                    assertTrue("archive must migrate the live track mutation during backup", ActivityMigration.migrateAll(source).complete)
                }
            }
            val backup = try { backupBytes(source) } finally { DatabaseBackup.afterTrackSnapshotForTest = null }
            assertTrue("track snapshot hook must run", mutated)

            val activityLines = zipLines(backup, ActivityBackup.ENTRY)
            val state = activityLines.single { it.optString("kind") == "state" }
            assertEquals("archive changed beyond backup source snapshot must not claim COMPLETE", "PENDING", state.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, state.getString("error"))
            assertTrue(state.isNull("signature"))
            assertTrue("backed-up activity archive still carries its migrated track rows",
                activityLines.any { it.optString("kind") == "point" && kotlin.math.abs(it.getDouble("lat") - 49.5) < 0.00001 })
            val trackSnapshotPoint = zipLines(backup, de.pulselibre.positiontracking.PositionTrackBackup.ENTRY)
                .single { it.optString("kind") == "point" && it.getLong("t") == base + 10_000L }
            assertEquals("position track snapshot was taken before the mutation", 48.0, trackSnapshotPoint.getDouble("lat"), 0.00001)
            ActivityBackup.validateAll(activityLines.map { it.toString() }.asSequence())

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(backup)).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            val recovered = awaitLoad(target, what = "restore split snapshot pending backup") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    it.entries.any { e -> e.track?.id == trackId }
            }
            assertEquals("restored archive must converge to the backup track snapshot, not the later mutation",
                48.0, trackPoint(recovered, trackId).latitude, 0.00001)
            assertEquals(120.0, bandCalories(recovered, "review-split"), 0.0)
        } finally {
            DatabaseBackup.afterTrackSnapshotForTest = null
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun pickerMessagesAreLocalizedDedicatedAndRejectErrorAsEmpty() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        for (tag in listOf("", "de", "es", "fr")) {
            val config = Configuration(base.resources.configuration)
            config.setLocale(if (tag.isEmpty()) Locale.ENGLISH else Locale.forLanguageTag(tag))
            val localized = base.createConfigurationContext(config)
            val failed = localized.getString(R.string.pos_export_load_failed)
            val empty = localized.getString(R.string.pos_export_none)
            val pending = localized.getString(R.string.act_source_check_pending)
            val checkFailed = localized.getString(R.string.act_source_check_failed)
            val migrating = localized.getString(R.string.act_db_migrating)
            assertTrue("$tag load failure text must be present", failed.isNotBlank())
            assertTrue("$tag empty text must be present", empty.isNotBlank())
            assertNotEquals("$tag load failure must not equal empty", empty, failed)
            assertTrue("$tag pending must be dedicated", pending.isNotBlank() && pending != migrating && pending != checkFailed)
            assertTrue("$tag failed must be dedicated", checkFailed.isNotBlank() && checkFailed != migrating && checkFailed != pending)
        }

        val original = ExportActivity.trackCatalogLoaderForTest
        val mode = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val worker = AtomicBoolean(false)
        val track = PositionSession(77L, 1_800_000_000_000L, 1_800_000_100_000L, "synthetic-review")
        try {
            ExportActivity.trackCatalogLoaderForTest = {
                calls.incrementAndGet()
                worker.set(Looper.myLooper() != Looper.getMainLooper())
                when (mode.get()) {
                    0 -> throw IllegalStateException("injected loader failure")
                    1 -> emptyList()
                    else -> listOf(track to 2)
                }
            }
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                fun click() {
                    scenario.onActivity { activity ->
                        val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")
                        assertNotNull(button)
                        assertTrue(button!!.isEnabled)
                        button.performClick()
                    }
                }
                fun awaitStatus(timeoutMs: Long = 5_000L): Pair<Boolean, String> {
                    val deadline = System.currentTimeMillis() + timeoutMs
                    var visible = false
                    var text = ""
                    while (System.currentTimeMillis() < deadline) {
                        scenario.onActivity { activity ->
                            val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status") as? TextView
                            assertNotNull(status)
                            visible = status!!.visibility == View.VISIBLE
                            text = status.text.toString()
                        }
                        if (visible && text.isNotBlank()) return true to text
                        Thread.sleep(20)
                    }
                    return visible to text
                }

                click()
                val (errorVisible, errorText) = awaitStatus()
                assertTrue(errorVisible)
                scenario.onActivity { activity ->
                    assertEquals(activity.getString(R.string.pos_export_load_failed), errorText)
                    assertNotEquals(activity.getString(R.string.pos_export_none), errorText)
                    assertNull("error must not open picker dialog", privateField(activity, "trackPickerDialog"))
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export") as View
                    assertTrue("retry must be enabled after error", button.isEnabled)
                }
                assertTrue("catalog load must run off the main thread", worker.get())

                scenario.recreate()
                scenario.onActivity { activity ->
                    val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status") as? TextView
                    assertNotNull(status)
                    assertFalse("recreated activity must not keep stale error", status!!.visibility == View.VISIBLE && status.text.isNotEmpty())
                    assertNull("recreated activity must not keep stale dialog", privateField(activity, "trackPickerDialog"))
                }

                mode.set(1)
                click()
                val (emptyVisible, emptyText) = awaitStatus()
                assertTrue(emptyVisible)
                scenario.onActivity { activity ->
                    assertEquals(activity.getString(R.string.pos_export_none), emptyText)
                    assertNotEquals(activity.getString(R.string.pos_export_load_failed), emptyText)
                    assertNull(privateField(activity, "trackPickerDialog"))
                }

                mode.set(2)
                click()
                val deadline = System.currentTimeMillis() + 5_000L
                var dialog: Any? = null
                while (System.currentTimeMillis() < deadline && dialog == null) {
                    scenario.onActivity { activity -> dialog = privateField(activity, "trackPickerDialog") }
                    if (dialog == null) Thread.sleep(20)
                }
                assertNotNull("successful retry must open the picker", dialog)
                scenario.onActivity { activity -> (dialog as android.app.Dialog).dismiss() }
                assertEquals(3, calls.get())
            }
        } finally {
            ExportActivity.trackCatalogLoaderForTest = original
        }
    }

    @Test
    fun pickerRepeatClickAndDestroyDropLateCatalogResult() {
        val original = ExportActivity.trackCatalogLoaderForTest
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val track = PositionSession(77L, 1_800_000_000_000L, 1_800_000_100_000L, null)
        try {
            ExportActivity.trackCatalogLoaderForTest = {
                calls.incrementAndGet()
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                listOf(track to 2)
            }
            var oldActivity: ExportActivity? = null
            val scenario = ActivityScenario.launch(ExportActivity::class.java)
            scenario.onActivity { activity ->
                oldActivity = activity
                val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")!!
                button.performClick()
            }
            assertTrue("catalog loader must start", entered.await(5, TimeUnit.SECONDS))
            scenario.onActivity { activity ->
                val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")!!
                assertFalse("button must be disabled while loading", button.isEnabled)
                button.performClick()
            }
            Thread.sleep(100)
            assertEquals("repeat click while loading must not start a second load", 1, calls.get())
            scenario.close()
            release.countDown()
            Thread.sleep(300)
            assertNull("late catalog result must not create a dialog after destroy", privateField(oldActivity!!, "trackPickerDialog"))
        } finally {
            ExportActivity.trackCatalogLoaderForTest = original
            release.countDown()
        }
    }

    @Test
    fun syntheticTrackExportsAsGeoJsonThroughActivityExecutor() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val base = 1_903_000_000_000L
        val store = PositionTrackStore(app)
        val trackId = store.startSession(base, "review-contract-export")
        repeat(3) { i ->
            store.add(trackId, PositionPoint(base + i * 1_000L, 48.2 + i * 0.001, 11.6 + i * 0.001, 4f, "gps", 500.0, 1.4f, 90f))
        }
        store.endSession(trackId, base + 2_000L)
        store.close()
        val outDir = File(app.cacheDir, "review_1460_export").apply { mkdirs() }
        val out = File(outDir, "synthetic_${trackId}_${System.nanoTime()}.geojson")
        try {
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val uri = FileProvider.getUriForFile(activity, activity.packageName + ".share", out)
                    activity.javaClass.getDeclaredField("selectedTrackId").apply {
                        isAccessible = true
                        set(activity, trackId)
                    }
                    activity.javaClass.getDeclaredMethod("writePositionTrack", android.net.Uri::class.java).apply {
                        isAccessible = true
                        invoke(activity, uri)
                    }
                }
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline && (!out.isFile || out.length() == 0L)) Thread.sleep(25)
                assertTrue("synthetic track export must write a non-empty GeoJSON file", out.isFile && out.length() > 0L)
                val json = out.readText(Charsets.UTF_8)
                assertTrue(json.contains("\"type\":\"FeatureCollection\""))
                assertTrue(json.contains("\"sessionId\":$trackId"))
                assertTrue(json.contains("\"points\":3"))
                assertTrue(json.contains("\"label\":\"review-contract-export\""))
                assertTrue(json.contains("\"type\":\"LineString\""))
            }
        } finally {
            try {
                val loaded = ActivityRepository.load(app)
                loaded.entries.firstOrNull { it.track?.id == trackId }?.let { ActivityRepository.delete(app, it) }
            } catch (_: Exception) { }
            PositionTrackStore(app).use { it.deleteSession(trackId) }
            out.delete()
            outDir.delete()
            ActivityMigration.resetCachesForTest()
        }
    }
}
