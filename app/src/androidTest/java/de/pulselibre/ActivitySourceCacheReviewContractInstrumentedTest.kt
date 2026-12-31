package de.pulselibre

import android.accessibilityservice.AccessibilityService
import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
 * Independent review contract probes for PR #1460 on code head 59554e35 / doc head 3672ea99.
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
        @Volatile var failMainPathOnVerifier = false

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File {
            if (failMainPathOnVerifier && name == CirqaDatabase.DATABASE_NAME &&
                Thread.currentThread().name.contains("activity-source-verification")) {
                throw IllegalStateException("injected review verifier path failure")
            }
            return File(root, name).also { it.parentFile?.mkdirs() }
        }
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

    private fun sourceValue(context: Context, device: String, metric: String): Double? =
        SQLiteDatabase.openDatabase(mainPath(context), null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT value FROM observations WHERE device_id=? AND metric=?", arrayOf(device, metric)).use { c ->
                if (c.moveToFirst()) c.getDouble(0) else null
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

    private fun storedBandCalories(context: Context, device: String): Double? =
        ActivityDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT calories FROM ${ActivityDatabase.BAND} WHERE source_device=? ORDER BY start_ms DESC LIMIT 1",
                arrayOf(device),
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getDouble(0) else null }
        }

    private fun stateRow(context: Context): String = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            """SELECT status||'|'||phase||'|'||migrated_bands||'|'||migrated_tracks||'|'||
               COALESCE(last_error,'')||'|'||COALESCE(legacy_signature,'') FROM ${ActivityDatabase.STATE} WHERE id=1""",
            null,
        ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
    }

    private fun mainPath(context: Context): String =
        if (context is IsolatedContext) File(context.root, CirqaDatabase.DATABASE_NAME).absolutePath
        else context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath

    private fun pendingField(name: String): Any {
        val field = ActivityMigration::class.java.getDeclaredField(name)
        field.isAccessible = true
        return checkNotNull(field.get(ActivityMigration))
    }

    @Suppress("UNCHECKED_CAST")
    private fun pendingEntry(context: Context): Any? {
        val lock = pendingField("pendingLock")
        val map = pendingField("pendingVerifications") as Map<*, *>
        val prefix = mainPath(context)
        synchronized(lock) {
            return map.entries.firstOrNull { (it.key as String).startsWith(prefix) }?.value
        }
    }

    private fun boolField(entry: Any?, name: String): Boolean {
        if (entry == null) return false
        val field = entry.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.getBoolean(entry)
    }

    private fun waitPendingFlag(context: Context, name: String, expected: Boolean, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val entry = pendingEntry(context)
            if (entry != null && boolField(entry, name) == expected) return true
            Thread.sleep(5)
        }
        return false
    }

    private fun waitPendingGone(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pendingEntry(context) == null) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun migrationLock(): Any = pendingField("MIGRATION_LOCK")

    private fun triggerPendingBackground(context: Context, device: String, base: Long, value: Double) {
        assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 70, "synthetic" to true)))
        updateCalories(context, device, value)
        addBand(context, "$device-trigger", base + 3_600_000L, 64.0)
        assertTrue("source change must schedule pending background check",
            ActivityRepository.load(context).sourceCheckPending)
    }

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun currentFocus(): String {
        val window = shell("dumpsys window")
        val activity = shell("dumpsys activity activities")
        return (window.lines() + activity.lines()).filter { line ->
            line.contains("mCurrentFocus") || line.contains("mFocusedApp") ||
                line.contains("topResumedActivity") || line.contains("mResumedActivity")
        }.take(12).joinToString("\n")
    }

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
            assertEquals("FAILED", state.getString("status"))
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
        val outDir = File(app.cacheDir, "activity_share").apply { mkdirs() }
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
            ActivityMigration.resetCachesForTest()
        }
    }

    @Test
    fun failedBackgroundVerificationWritesFailedMarkerAndRestoresViaCurrentV23Reader() {
        val context = isolated()
        val target = isolated()
        try {
            val base = 1_904_000_000_000L
            addBand(context, "review-failed", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            context.failMainPathOnVerifier = true
            triggerPendingBackground(context, "review-failed", base, 270.0)
            assertTrue("background verifier must fail in injected path",
                waitPendingFlag(context, "failed", true, 8_000L))

            val export = exportActivityLines(context)
            val state = export.single { it.optString("kind") == "state" }
            assertEquals("FAILED", state.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, state.getString("error"))
            assertTrue(state.isNull("signature"))
            assertEquals(0, state.getInt("bands"))
            assertEquals("archive row remains available under FAILED marker", 120.0,
                export.single { it.optString("kind") == "band" && it.optString("source_device") == "review-failed" }.getDouble("calories"), 0.0)
            ActivityBackup.validateAll(export.map { it.toString() }.asSequence())

            val failedBackup = backupBytes(context)
            val backupActivity = zipLines(failedBackup, ActivityBackup.ENTRY)
            val backupState = backupActivity.single { it.optString("kind") == "state" }
            assertEquals("FAILED", backupState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, backupState.getString("error"))
            assertTrue(backupState.isNull("signature"))
            assertEquals(270.0, zipLines(failedBackup, "canonical_observations.jsonl")
                .first { it.getString("device_id") == "review-failed" && it.getString("metric") == "activity_calories" }
                .getDouble("value"), 0.0)

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(failedBackup)).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            val recovered = awaitLoad(target, what = "restore FAILED marker backup") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    bandCalories(it, "review-failed") == 270.0
            }
            assertEquals(270.0, bandCalories(recovered, "review-failed"), 0.0)
            assertEquals("COMPLETE", exportActivityLines(target).single { it.optString("kind") == "state" }.getString("status"))
            assertEquals("COMPLETE", zipLines(backupBytes(target), ActivityBackup.ENTRY).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            context.failMainPathOnVerifier = false
            ActivityMigration.resetCachesForTest()
            context.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun independentActiveHashDefersToSuccessfulRestoreAndKeepsRestoredArchive() {
        val context = isolated()
        val restoreSource = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val hashEntered = CountDownLatch(1)
        val releaseHash = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_905_000_000_000L
            addBand(context, "review-restore-race", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            addBand(restoreSource, "review-restore-race", base, 300.0)
            PositionTrackStore(restoreSource).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(restoreSource).complete)
            assertTrue(ActivityRepository.load(restoreSource).fromDatabase)
            val backup300 = backupBytes(restoreSource)

            ActivityMigration.VerificationProbe.listener = { event ->
                if (event.trigger == "background_recheck" && event.mainHashed) {
                    hashEntered.countDown()
                    releaseHash.await(10, TimeUnit.SECONDS)
                }
            }
            triggerPendingBackground(context, "review-restore-race", base, 250.0)
            assertTrue("verifier must become inProgress", waitPendingFlag(context, "inProgress", true, 8_000L))
            assertTrue("verifier must enter background hash", hashEntered.await(5, TimeUnit.SECONDS))

            assertTrue("exclusive gate acquisition succeeds even while writer lease active",
                RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            assertFalse("verifier writer lease must be visible to restore waiter",
                RestoreQuiescenceGate.awaitWritersIdle(50L))
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup300)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            assertEquals(300.0, sourceValue(context, "review-restore-race", "activity_calories") ?: Double.NaN, 0.0)
            assertEquals(300.0, storedBandCalories(context, "review-restore-race") ?: Double.NaN, 0.0)
            val restoredState = stateRow(context)

            releaseHash.countDown()
            assertTrue("verifier must release inProgress without writing during exclusive restore",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            assertEquals("archived value must stay at restore value while gate is held",
                300.0, storedBandCalories(context, "review-restore-race") ?: Double.NaN, 0.0)
            assertEquals("archive state must stay restored while gate is held", restoredState, stateRow(context))

            RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            val converged = awaitLoad(context, what = "post-restore convergence") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    bandCalories(it, "review-restore-race") == 300.0
            }
            assertEquals(300.0, bandCalories(converged, "review-restore-race"), 0.0)
            assertFalse(ActivityMigration.hasFailedBackgroundVerification(context))
            assertEquals("COMPLETE", exportActivityLines(context).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            releaseHash.countDown()
            if (exclusiveHeld) RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
            restoreSource.cleanup()
        }
    }

    @Test
    fun independentMigrationStartDefersToResetAndCannotResurrectArchive() {
        val context = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val migrationEntered = CountDownLatch(1)
        val releaseMigration = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_906_000_000_000L
            addBand(context, "review-reset-race", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            ActivityMigration.VerificationProbe.listener = { event ->
                if (event.trigger == "background_mismatch_migration") {
                    migrationEntered.countDown()
                    releaseMigration.await(10, TimeUnit.SECONDS)
                }
            }
            triggerPendingBackground(context, "review-reset-race", base, 250.0)
            assertTrue("background verification must reach migration start", migrationEntered.await(8, TimeUnit.SECONDS))

            assertTrue(RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            DatabaseBackup.reset(context)
            releaseMigration.countDown()
            assertTrue("verifier must defer migration while reset gate is held",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            Thread.sleep(300)
            assertNull("reset clears raw source rows", sourceValue(context, "review-reset-race", "activity_calories"))
            assertNull("deferred verifier must not write archive after reset",
                storedBandCalories(context, "review-reset-race"))
            assertFalse("reset state must not be COMPLETE", stateRow(context).startsWith("COMPLETE"))
            assertTrue("reset state counters must be zero or empty", stateRow(context).contains("|0|0|") || stateRow(context).isEmpty())

            RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            Thread.sleep(2_600L)
            val afterReset = ActivityRepository.load(context)
            assertFalse("deferred background check must not resurrect reset archive", afterReset.fromDatabase)
            assertTrue(afterReset.entries.isEmpty())
            assertFalse(ActivityMigration.hasFailedBackgroundVerification(context))
        } finally {
            releaseMigration.countDown()
            if (exclusiveHeld) RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun independentFailedRestoreRollbackAndRestartConvergeWhileHashDeferred() {
        val context = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val hashEntered = CountDownLatch(1)
        val releaseHash = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_907_000_000_000L
            addBand(context, "review-rollback-race", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            val backup120 = backupBytes(context)

            ActivityMigration.VerificationProbe.listener = { event ->
                if (event.trigger == "background_recheck" && event.mainHashed) {
                    hashEntered.countDown()
                    releaseHash.await(10, TimeUnit.SECONDS)
                }
            }
            triggerPendingBackground(context, "review-rollback-race", base, 250.0)
            assertTrue("verifier inProgress", waitPendingFlag(context, "inProgress", true, 8_000L))
            assertTrue("verifier hash entered", hashEntered.await(5, TimeUnit.SECONDS))

            assertTrue(RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup120)).use { plan ->
                var failed = false
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, plan, DatabaseBackup.RestorePhase.DATABASE)
                } catch (_: IllegalStateException) { failed = true }
                assertTrue("injected restore failure must be reported", failed)
            }
            assertEquals("failed restore rollback keeps current source 250", 250.0,
                sourceValue(context, "review-rollback-race", "activity_calories") ?: Double.NaN, 0.0)
            assertEquals("rollback keeps previous archive 120", 120.0,
                storedBandCalories(context, "review-rollback-race") ?: Double.NaN, 0.0)

            releaseHash.countDown()
            assertTrue("verifier must defer after failed restore while gate held",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            assertEquals("pre-restore hash must not migrate archive during rollback", 120.0,
                storedBandCalories(context, "review-rollback-race") ?: Double.NaN, 0.0)

            ActivityMigration.resetCachesForTest()
            RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            val recovered = awaitLoad(context, what = "restart after rollback") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    bandCalories(it, "review-rollback-race") == 250.0
            }
            assertEquals(250.0, bandCalories(recovered, "review-rollback-race"), 0.0)
            assertEquals("COMPLETE", exportActivityLines(context).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            releaseHash.countDown()
            if (exclusiveHeld) RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun independentGapAfterLastRestoreCheckStillCannotResurrectDataOrFalseComplete() {
        val context = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val hashEntered = CountDownLatch(1)
        val releaseHash = CountDownLatch(1)
        val mismatchReached = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_908_000_000_000L
            addBand(context, "review-gap", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            ActivityMigration.VerificationProbe.listener = { event ->
                if (event.trigger == "background_recheck" && event.mainHashed) {
                    hashEntered.countDown()
                    releaseHash.await(10, TimeUnit.SECONDS)
                }
                if (event.trigger == "background_mismatch_migration") mismatchReached.countDown()
            }
            val lock = migrationLock()
            synchronized(lock) {
                triggerPendingBackground(context, "review-gap", base, 250.0)
                assertTrue(waitPendingFlag(context, "inProgress", true, 8_000L))
                assertTrue(hashEntered.await(5, TimeUnit.SECONDS))
                releaseHash.countDown()
                assertTrue("verifier must emit mismatch before migration", mismatchReached.await(8, TimeUnit.SECONDS))
                val deadline = System.currentTimeMillis() + 3_000L
                var blockedOnMigrationLock = false
                while (System.currentTimeMillis() < deadline && !blockedOnMigrationLock) {
                    val verifier = Thread.getAllStackTraces().keys.firstOrNull { it.name == "activity-source-verification" }
                    blockedOnMigrationLock = verifier != null && verifier.state == Thread.State.BLOCKED
                    if (!blockedOnMigrationLock) Thread.sleep(10)
                }
                assertTrue("verifier must pass last restore check and wait on MIGRATION_LOCK", blockedOnMigrationLock)
                assertTrue(RestoreQuiescenceGate.acquire(exclusive))
                exclusiveHeld = true
                // Contract gap probe: caller holds exclusive gate but does not wait for the writer lease.
                DatabaseBackup.reset(context)
            }
            val deadline2 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline2 && pendingEntry(context) != null) Thread.sleep(20)
            val gapState = stateRow(context)
            val gapBand = storedBandCalories(context, "review-gap")
            val exportGap = exportActivityLines(context).single { it.optString("kind") == "state" }
            val exportStatus = exportGap.getString("status") + "/" + exportGap.optString("error")
            val backupStatus = try {
                zipLines(backupBytes(context), ActivityBackup.ENTRY).single { it.optString("kind") == "state" }.getString("status")
            } catch (e: Exception) { "blocked:${e.javaClass.simpleName}" }
            println("REVIEW_GAP_RESET stateDuringGate=$gapState gapBand=$gapBand exportDuringGate=$exportStatus backupDuringGate=$backupStatus")

            assertNull("gap migration must not resurrect reset band data", gapBand)
            assertNotEquals("gap migration must not produce COMPLETE export for stale signature",
                "COMPLETE", exportStatus.substringBefore("/"))
            assertNotEquals("backup must not claim COMPLETE using stale archive signature", "COMPLETE", backupStatus)

            RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            val converged = awaitLoad(context, what = "gap reset convergence") {
                it.entries.isEmpty() && !it.sourceCheckPending && !it.sourceCheckFailed
            }
            assertTrue(converged.entries.isEmpty())
            assertNull("reset band must stay absent after convergence", storedBandCalories(context, "review-gap"))
            assertTrue("export must not contain gap band after convergence",
                exportActivityLines(context).none { it.optString("kind") == "band" && it.optString("source_device") == "review-gap" })
        } finally {
            releaseHash.countDown()
            if (exclusiveHeld) RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun selectedTrackIdSurvivesActualDocumentPickerRecreateCancelAndReturn() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val base = 1_909_000_000_000L + (System.nanoTime() % 1_000_000L)
        val store = PositionTrackStore(app)
        val trackId = store.startSession(base, "review-picker-lifecycle")
        repeat(2) { i ->
            store.add(trackId, PositionPoint(base + i * 1_000L, 48.2 + i * 0.001, 11.6 + i * 0.001, 4f, "gps", 500.0, 1.4f, 90f))
        }
        store.endSession(trackId, base + 2_000L)
        store.close()
        val originalLoader = ExportActivity.trackCatalogLoaderForTest
        val outDir = File(app.cacheDir, "activity_share").apply { mkdirs() }
        val out = File(outDir, "review_picker_return_${trackId}_${System.nanoTime()}.geojson")
        try {
            val session = PositionSession(trackId, base, base + 2_000L, "review-picker-lifecycle")
            ExportActivity.trackCatalogLoaderForTest = { listOf(session to 2) }
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")!!
                    button.performClick()
                }
                val dialogDeadline = System.currentTimeMillis() + 8_000L
                var dialog: AlertDialog? = null
                var diagnosis = ""
                while (System.currentTimeMillis() < dialogDeadline && dialog == null) {
                    scenario.onActivity { activity ->
                        dialog = privateField(activity, "trackPickerDialog") as? AlertDialog
                        val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status") as? TextView
                        val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")
                        diagnosis = "loading=${privateField(activity, "trackPickerLoading")} enabled=${button?.isEnabled} " +
                            "statusVisible=${status?.visibility} statusText=${status?.text}"
                    }
                    if (dialog == null) Thread.sleep(20)
                }
                assertNotNull("track selection dialog must open; $diagnosis", dialog)
                var clicked = false
                val clickDeadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < clickDeadline && !clicked) {
                    scenario.onActivity { activity ->
                        val d = privateField(activity, "trackPickerDialog") as? AlertDialog
                        val list = d?.listView
                        if (list != null && list.childCount > 0) {
                            list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0))
                            clicked = true
                        }
                    }
                    if (!clicked) Thread.sleep(20)
                }
                assertTrue("track dialog item must launch document picker", clicked)

                val pickerDeadline = System.currentTimeMillis() + 15_000L
                var pickerFocus = ""
                while (System.currentTimeMillis() < pickerDeadline) {
                    pickerFocus = currentFocus()
                    if (pickerFocus.contains("documents", ignoreCase = true) ||
                        pickerFocus.contains("DocumentsActivity", ignoreCase = true)) break
                    Thread.sleep(100)
                }
                assertTrue("actual system document picker must be foreground, focus=$pickerFocus",
                    pickerFocus.contains("documents", ignoreCase = true) || pickerFocus.contains("DocumentsActivity", ignoreCase = true))
                scenario.onActivity { activity ->
                    assertEquals("selected track id is set before picker result",
                        trackId, privateField(activity, "selectedTrackId"))
                    // Recreate the Activity while the actual system document picker is foreground.
                    activity.recreate()
                }
                Thread.sleep(700)
                InstrumentationRegistry.getInstrumentation().uiAutomation
                    .performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                val returnDeadline = System.currentTimeMillis() + 15_000L
                var returnedFocus = ""
                while (System.currentTimeMillis() < returnDeadline) {
                    returnedFocus = currentFocus()
                    if (returnedFocus.contains("ExportActivity")) break
                    Thread.sleep(100)
                }
                assertTrue("returning from cancelled document picker must resume ExportActivity, focus=$returnedFocus",
                    returnedFocus.contains("ExportActivity"))
                scenario.onActivity { activity ->
                    assertEquals("selectedTrackId must remain after picker cancel/return",
                        trackId, privateField(activity, "selectedTrackId"))
                    assertNull("picker dialog must not remain open after return", privateField(activity, "trackPickerDialog"))
                    assertFalse("cancelled picker must not create the direct output file", out.isFile)
                    val uri = FileProvider.getUriForFile(activity, activity.packageName + ".share", out)
                    activity.javaClass.getDeclaredMethod("writePositionTrack", android.net.Uri::class.java).apply {
                        isAccessible = true
                        invoke(activity, uri)
                    }
                }
                val outDeadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < outDeadline && (!out.isFile || out.length() == 0L)) Thread.sleep(25)
                assertTrue("write after cancelled picker return must use restored selectedTrackId", out.isFile && out.length() > 0L)
                assertTrue(out.readText(Charsets.UTF_8).contains("\"sessionId\":$trackId"))
            }
        } finally {
            ExportActivity.trackCatalogLoaderForTest = originalLoader
            try {
                val loaded = ActivityRepository.load(app)
                loaded.entries.firstOrNull { it.track?.id == trackId }?.let { ActivityRepository.delete(app, it) }
            } catch (_: Exception) { }
            PositionTrackStore(app).use { it.deleteSession(trackId) }
            out.delete()
            ActivityMigration.resetCachesForTest()
        }
    }
}
