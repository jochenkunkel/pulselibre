package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.ActivityBackup
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityLoadResult
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

/** Independent review tests for PR #1460: data integrity, pending/backup behavior and concurrent access. */
@RunWith(AndroidJUnit4::class)
class ActivityCacheIndependentReviewInstrumentedTest {
    private class ReviewContext(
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
                throw IllegalStateException("review injected verifier path failure")
            }
            return File(root, name).also { it.parentFile?.mkdirs() }
        }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "$prefix${name}"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): ReviewContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review-1460-").toFile()
        return ReviewContext(base, root, "review-1460-${UUID.randomUUID()}-")
    }

    private fun mainDatabasePath(context: Context): String =
        if (context is ReviewContext) File(context.root, CirqaDatabase.DATABASE_NAME).absolutePath
        else context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath

    private fun addBand(context: Context, device: String, start: Long, calories: Double) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            fun put(metric: String, value: Double, unit: String) {
                db.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, start, value, unit, "$device-$start-$metric")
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

    private fun appendLive(context: Context, seq: Int): Boolean =
        CirqaLocalLog(context).append(
            "reading",
            mapOf("service" to 6, "bpm" to 60 + seq % 30, "sequence" to seq, "synthetic" to true, "phase" to "review_1460")
        )

    private fun updateObservation(context: Context, device: String, metric: String, value: Double, unit: String = "kcal") {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL(
                "UPDATE observations SET value=?, unit=? WHERE device_id=? AND metric=?",
                arrayOf<Any>(value, unit, device, metric)
            )
        }
    }

    private fun deleteObservation(context: Context, device: String, metric: String) {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL("DELETE FROM observations WHERE device_id=? AND metric=?", arrayOf<Any>(device, metric))
        }
    }

    private fun sourceValue(context: Context, device: String, metric: String): Double? =
        SQLiteDatabase.openDatabase(mainDatabasePath(context), null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT value FROM observations WHERE device_id=? AND metric=?", arrayOf(device, metric)).use { c ->
                if (c.moveToFirst()) c.getDouble(0) else null
            }
        }

    private fun seedBulk(context: Context, count: Int, startMs: Long) {
        val sha = "b".repeat(64)
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val w = helper.writableDatabase
            w.beginTransaction()
            try {
                w.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 4096, "verified_fit/$sha.fit", startMs, "review-decoder", "review-profile")
                )
                w.execSQL(
                    "INSERT OR IGNORE INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,completed_at_ms) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any>(sha, sha, "review-decoder", "review-profile", sha, count, startMs)
                )
                w.execSQL(
                    "INSERT OR IGNORE INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                    arrayOf<Any>(sha, sha)
                )
                var offset = 0
                while (offset < count) {
                    val amount = minOf(5_000, count - offset)
                    w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $amount)
                        INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                        SELECT 'review-bulk','heart_rate', $startMs + (i * 1000) + $offset, 70.0, 'bpm',
                               'review-bulk-' || ($offset + i) FROM seq""")
                    w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $amount)
                        INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                        SELECT 'review-bulk-' || ($offset + i),'review-bulk','heart_rate', $startMs + (i * 1000) + $offset,
                               '$sha', i, 20, 3, 'PROFILE_VALID', 'review' FROM seq""")
                    offset += amount
                }
                w.setTransactionSuccessful()
            } finally {
                w.endTransaction()
            }
        }
    }

    private fun bandCalories(loaded: ActivityLoadResult, device: String): Double? =
        loaded.entries.firstOrNull { it.band?.sourceDeviceId == device }?.band?.calories

    private fun bandDistance(loaded: ActivityLoadResult, device: String): Double? =
        loaded.entries.firstOrNull { it.band?.sourceDeviceId == device }?.band?.distanceMeters

    private fun exportLines(context: Context): List<JSONObject> {
        val lines = ArrayList<String>()
        ActivityBackup.export(context) { lines += it }
        return lines.map { JSONObject(it) }
    }

    private fun backupBytes(context: Context): ByteArray =
        ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

    private fun zipEntryLines(bytes: ByteArray, entryName: String): List<JSONObject> {
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name == entryName) {
                    return input.readBytes().toString(Charsets.UTF_8)
                        .lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.toList()
                }
            }
        }
        error("missing backup entry $entryName")
    }

    private fun backupActivityLines(context: Context, bytes: ByteArray = backupBytes(context)): List<JSONObject> =
        zipEntryLines(bytes, ActivityBackup.ENTRY)

    private fun backupCanonicalValue(context: Context, device: String, metric: String): Double? {
        val lines = zipEntryLines(backupBytes(context), "canonical_observations.jsonl")
        return lines.firstOrNull { it.getString("device_id") == device && it.getString("metric") == metric }
            ?.getDouble("value")
    }

    private fun backupCanonicalValueFromBytes(bytes: ByteArray, device: String, metric: String): Double? =
        zipEntryLines(bytes, "canonical_observations.jsonl")
            .firstOrNull { it.getString("device_id") == device && it.getString("metric") == metric }
            ?.getDouble("value")

    private fun assertBandInLines(lines: List<JSONObject>, device: String, calories: Double?, distance: Double? = null) {
        val bands = lines.filter { it.optString("kind") == "band" && it.optString("source_device") == device }
        assertEquals("one archived band for $device", 1, bands.size)
        if (calories == null) assertTrue("archived calories must be null for $device", bands.single().isNull("calories"))
        else assertEquals(calories, bands.single().getDouble("calories"), 0.0)
        if (distance != null) assertEquals(distance, bands.single().getDouble("distance_m"), 0.0)
    }

    private fun assertBandInDisplayAndArchives(context: Context, loaded: ActivityLoadResult, device: String,
                                               calories: Double?, distance: Double? = null) {
        assertEquals("display calories for $device", calories, bandCalories(loaded, device))
        if (distance != null) assertEquals("display distance for $device", distance, bandDistance(loaded, device))
        assertBandInLines(exportLines(context), device, calories, distance)
        assertBandInLines(backupActivityLines(context, backupBytes(context)), device, calories, distance)
    }

    private fun seriesValues(lines: List<JSONObject>, metric: String): List<Double> =
        lines.filter { it.optString("kind") == "series" && it.optString("metric") == metric }
            .map { it.getDouble("v") }

    private fun pendingField(name: String): Any {
        val field = ActivityMigration::class.java.getDeclaredField(name)
        field.isAccessible = true
        return checkNotNull(field.get(ActivityMigration))
    }

    @Suppress("UNCHECKED_CAST")
    private fun pendingEntry(context: Context): Any? {
        val lock = pendingField("pendingLock")
        val map = pendingField("pendingVerifications") as Map<*, *>
        val prefix = mainDatabasePath(context)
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

    private fun pendingDebug(context: Context): String {
        val entry = pendingEntry(context)
        if (entry == null) return "none"
        return "inProgress=${boolField(entry, "inProgress")} failed=${boolField(entry, "failed")} scheduled=${boolField(entry, "scheduled")}"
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

    private fun awaitLoadMatches(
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
            Thread.sleep(80)
        }
        error("review await failed ($what): last calories=${last?.entries?.mapNotNull { it.band?.let { b -> "${b.sourceDeviceId}=${b.calories}" } }} " +
            "pending=${last?.sourceCheckPending} fromDatabase=${last?.fromDatabase} error=$lastError")
    }

    private fun awaitSettledBand(context: Context, device: String, calories: Double?, timeoutMs: Long = 15_000L): ActivityLoadResult =
        awaitLoadMatches(context, timeoutMs, "$device=$calories") {
            !it.sourceCheckPending && it.fromDatabase && bandCalories(it, device) == calories
        }

    private fun checkpointMain(context: Context) {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
    }

    @Test
    fun pendingArchiveIsShownAsPreviousDataButBackupActivityStateRemainsComplete() {
        val context = isolated()
        try {
            val base = 1_850_000_000_000L
            addBand(context, "review-pending", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-pending", "activity_calories", 250.0)

            val pending = ActivityRepository.load(context)
            assertTrue(pending.fromDatabase)
            assertTrue("pending marker must be visible", pending.sourceCheckPending)
            assertTrue("pending source check must not report complete migration", pending.migration.pending)
            assertFalse(pending.migration.complete)
            assertEquals("display must show last verified value while pending", 120.0, bandCalories(pending, "review-pending"))
            val statusText = context.getString(R.string.act_db_migrating)
            assertTrue(statusText.isNotBlank())
            println("REVIEW_UI_PENDING sourceCheckPending=${pending.sourceCheckPending} migrationPending=${pending.migration.pending} " +
                "displayCalories=${bandCalories(pending, "review-pending")} uiStatus=$statusText")

            val export = exportLines(context)
            assertBandInLines(export, "review-pending", 120.0)
            val exportState = export.single { it.optString("kind") == "state" }
            assertEquals("activity export state claims complete while source differs", "COMPLETE", exportState.getString("status"))

            val pendingBackup = backupBytes(context)
            val backupActivity = zipEntryLines(pendingBackup, ActivityBackup.ENTRY)
            assertBandInLines(backupActivity, "review-pending", 120.0)
            val backupState = backupActivity.single { it.optString("kind") == "state" }
            assertEquals("activity backup state claims complete while source differs", "COMPLETE", backupState.getString("status"))
            val backupSourceValue = backupCanonicalValueFromBytes(pendingBackup, "review-pending", "activity_calories")
            assertEquals("backup main source contains newer value", 250.0, backupSourceValue ?: Double.NaN, 0.0)
            println("REVIEW_PENDING_BACKUP exportBand=120 exportState=COMPLETE backupSource=250 backupActivityBand=120 " +
                "backupActivityState=COMPLETE")

            val settled = awaitSettledBand(context, "review-pending", 250.0)
            assertBandInDisplayAndArchives(context, settled, "review-pending", 250.0)
            val settledBackup = backupActivityLines(context)
            assertEquals("COMPLETE", settledBackup.single { it.optString("kind") == "state" }.getString("status"))
            assertEquals(250.0, backupCanonicalValue(context, "review-pending", "activity_calories") ?: Double.NaN, 0.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun updatesAndDeletesBeforeDuringAndAfterBackgroundRecheckReachDisplayArchiveAndBackup() {
        val context = isolated()
        try {
            val base = 1_851_000_000_000L
            addBand(context, "review-moving", base, 120.0)
            seedBulk(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(context), "review-moving"))

            // Update before the first scheduled background check.
            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-moving", "activity_calories", 140.0)
            val before = ActivityRepository.load(context)
            assertTrue(before.sourceCheckPending)
            assertEquals("loading exact snapshot after update", 120.0, bandCalories(before, "review-moving"))
            val settledBefore = awaitSettledBand(context, "review-moving", 140.0)
            assertBandInDisplayAndArchives(context, settledBefore, "review-moving", 140.0)

            // Update while the background verifier is actively hashing: relevant insert escalates immediately.
            addBand(context, "review-trigger", base + 3_600_000L, 50.0)
            val triggerPending = ActivityRepository.load(context)
            println("REVIEW_DEBUG trigger load pending=${triggerPending.sourceCheckPending} fromDb=${triggerPending.fromDatabase} " +
                "cal=${bandCalories(triggerPending, "review-moving")} status=${triggerPending.migration.status} pendingEntry=${pendingDebug(context)}")
            assertTrue("relevant insert during live history must be pending", triggerPending.sourceCheckPending)
            assertTrue("background verifier must start", waitPendingFlag(context, "inProgress", true, 10_000L))
            updateObservation(context, "review-moving", "activity_calories", 160.0)
            val duringStillInProgress = boolField(pendingEntry(context), "inProgress")
            val settledDuring = awaitLoadMatches(context, 20_000L, "during update 160 + trigger") {
                !it.sourceCheckPending && bandCalories(it, "review-moving") == 160.0 &&
                    it.entries.any { e -> e.band?.sourceDeviceId == "review-trigger" }
            }
            assertBandInDisplayAndArchives(context, settledDuring, "review-moving", 160.0)
            assertBandInDisplayAndArchives(context, settledDuring, "review-trigger", 50.0)
            assertEquals(160.0, sourceValue(context, "review-moving", "activity_calories") ?: Double.NaN, 0.0)

            // Update after the background check completed but without a new live commit.
            updateObservation(context, "review-moving", "activity_calories", 180.0)
            val after = ActivityRepository.load(context)
            assertTrue("post-background update must be pending, not silently fresh", after.sourceCheckPending)
            assertEquals("pending display may show previous verified 160", 160.0, bandCalories(after, "review-moving"))
            val settledAfter = awaitSettledBand(context, "review-moving", 180.0)
            assertBandInDisplayAndArchives(context, settledAfter, "review-moving", 180.0)

            // DELETE while live history exists: BAND updates to null, archived series remains per contract.
            deleteObservation(context, "review-moving", "activity_calories")
            val deleted = awaitSettledBand(context, "review-moving", null)
            assertBandInDisplayAndArchives(context, deleted, "review-moving", null)
            val export = exportLines(context)
            assertTrue("archived old series must remain after source delete", seriesValues(export, "activity_calories").contains(180.0))
            val backupActivity = backupActivityLines(context)
            assertTrue("old series must remain in backup after source delete",
                seriesValues(backupActivity, "activity_calories").contains(180.0))
            println("REVIEW_UPDATE_DELETE before=140 during=160 duringStillInProgress=$duringStillInProgress after=180 deletedBand=null archivedSeries=180")
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun rapidSuccessiveChangesAndProcessRestartYieldLastValue() {
        val context = isolated()
        try {
            val base = 1_852_000_000_000L
            addBand(context, "review-rapid", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-rapid", "activity_calories", 130.0)
            updateObservation(context, "review-rapid", "activity_calories", 140.0)
            updateObservation(context, "review-rapid", "activity_calories", 150.0)
            val pending = ActivityRepository.load(context)
            assertTrue(pending.sourceCheckPending)
            assertEquals("pending shows last verified before changes", 120.0, bandCalories(pending, "review-rapid"))
            assertEquals(150.0, sourceValue(context, "review-rapid", "activity_calories") ?: Double.NaN, 0.0)

            // Simulated process restart: in-memory monitor/cache/pending are dropped.
            ActivityMigration.resetCachesForTest()
            val restarted = ActivityRepository.load(context)
            assertTrue(restarted.fromDatabase)
            assertFalse("cold restart must settle synchronously", restarted.sourceCheckPending)
            assertEquals("restart must show the final rapid update", 150.0, bandCalories(restarted, "review-rapid"))
            assertBandInDisplayAndArchives(context, restarted, "review-rapid", 150.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun restoreAndResetDuringPendingRemainSafeAndActualValuesConverge() {
        val context = isolated()
        try {
            val base = 1_853_000_000_000L
            addBand(context, "review-lifecycle", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            val cleanBackup = backupBytes(context)

            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-lifecycle", "activity_calories", 250.0)
            val lifecyclePending = ActivityRepository.load(context)
            println("REVIEW_DEBUG lifecycle pending=${lifecyclePending.sourceCheckPending} fromDb=${lifecyclePending.fromDatabase} " +
                "cal=${bandCalories(lifecyclePending, "review-lifecycle")} status=${lifecyclePending.migration.status} pendingEntry=${pendingDebug(context)}")
            assertTrue(lifecyclePending.sourceCheckPending)

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(cleanBackup)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            val restored = awaitSettledBand(context, "review-lifecycle", 120.0)
            assertEquals(120.0, sourceValue(context, "review-lifecycle", "activity_calories") ?: Double.NaN, 0.0)
            assertBandInDisplayAndArchives(context, restored, "review-lifecycle", 120.0)
            ActivityMigration.resetCachesForTest()

            // Reset while a fresh pending check is outstanding; the pending task must not resurrect data.
            assertTrue(appendLive(context, 2))
            updateObservation(context, "review-lifecycle", "activity_calories", 300.0)
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            DatabaseBackup.reset(context)
            val afterReset = ActivityRepository.load(context)
            assertFalse("reset must leave no complete archive", afterReset.fromDatabase)
            assertTrue(afterReset.entries.isEmpty())
            Thread.sleep(2_500L)
            val settledReset = ActivityRepository.load(context)
            assertFalse("pending background task must not resurrect archive after reset", settledReset.fromDatabase)
            assertTrue(settledReset.entries.isEmpty())
            assertTrue(backupActivityLines(context).none { it.optString("kind") == "band" })
            ActivityMigration.resetCachesForTest()

            addBand(context, "review-after-reset", base + 7_200_000L, 333.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val afterResetImport = ActivityRepository.load(context)
            assertTrue(afterResetImport.fromDatabase)
            assertBandInDisplayAndArchives(context, afterResetImport, "review-after-reset", 333.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun backupTakenDuringPendingIsMismatchedButRestoreConvergesToBackupSource() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_854_000_000_000L
            addBand(source, "review-backup-pending", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)
            assertTrue(appendLive(source, 1))
            updateObservation(source, "review-backup-pending", "activity_calories", 360.0)
            assertTrue(ActivityRepository.load(source).sourceCheckPending)

            val pendingBackup = backupBytes(source)
            val activityLines = zipEntryLines(pendingBackup, ActivityBackup.ENTRY)
            assertBandInLines(activityLines, "review-backup-pending", 120.0)
            assertEquals("COMPLETE", activityLines.single { it.optString("kind") == "state" }.getString("status"))
            val canonical = backupCanonicalValueFromBytes(pendingBackup, "review-backup-pending", "activity_calories")
            assertEquals("backup main source has newer value than activity archive", 360.0, canonical ?: Double.NaN, 0.0)
            println("REVIEW_PENDING_BACKUP_MISMATCH backupCanonicalSource=360 backupActivityBand=120 backupActivityState=COMPLETE")

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(pendingBackup)).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            val recovered = awaitLoadMatches(target, 20_000L, "restored pending backup -> 360") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-backup-pending") == 360.0
            }
            assertBandInDisplayAndArchives(target, recovered, "review-backup-pending", 360.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun sourceDatabaseExchangeDuringPendingReplacesArchiveValues() {
        val ctxA = isolated()
        val ctxB = isolated()
        try {
            val base = 1_855_000_000_000L
            addBand(ctxA, "review-exchange", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertTrue(ActivityRepository.load(ctxA).fromDatabase)
            assertTrue(appendLive(ctxA, 1))
            updateObservation(ctxA, "review-exchange", "activity_calories", 250.0)
            assertTrue(ActivityRepository.load(ctxA).sourceCheckPending)

            addBand(ctxB, "review-exchange", base, 444.0)
            checkpointMain(ctxB)
            val mainA = File(mainDatabasePath(ctxA))
            listOf("-wal", "-shm", "-journal").forEach { File(mainA.path + it).delete() }
            val incoming = File(mainA.parentFile, "review-replacement-main.db")
            incoming.writeBytes(File(mainDatabasePath(ctxB)).readBytes())
            check(incoming.renameTo(mainA)) { "atomic replacement failed" }

            val replaced = awaitLoadMatches(ctxA, 15_000L, "source exchange -> 444") {
                !it.sourceCheckPending && bandCalories(it, "review-exchange") == 444.0
            }
            assertBandInDisplayAndArchives(ctxA, replaced, "review-exchange", 444.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            ctxA.cleanup()
            ctxB.cleanup()
        }
    }

    @Test
    fun backgroundVerifierFailureIsVisibleThroughOldArchiveAndRecoversOnNextLoad() {
        val context = isolated()
        try {
            val base = 1_856_000_000_000L
            addBand(context, "review-failure", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-failure", "activity_calories", 270.0)
            assertTrue(ActivityRepository.load(context).sourceCheckPending)

            context.failMainPathOnVerifier = true
            assertTrue("background verifier must fail in the injected path", waitPendingFlag(context, "failed", true, 8_000L))
            assertBandInLines(exportLines(context), "review-failure", 120.0)
            val failedBackup = backupBytes(context)
            val failedActivity = zipEntryLines(failedBackup, ActivityBackup.ENTRY)
            assertBandInLines(failedActivity, "review-failure", 120.0)
            assertEquals("COMPLETE", failedActivity.single { it.optString("kind") == "state" }.getString("status"))
            assertEquals(270.0, backupCanonicalValueFromBytes(failedBackup, "review-failure", "activity_calories") ?: Double.NaN, 0.0)
            println("REVIEW_FAILED_BACKGROUND pendingFailed=true exportBand=120 backupActivityBand=120 backupSource=270")

            context.failMainPathOnVerifier = false
            val recovered = awaitSettledBand(context, "review-failure", 270.0)
            assertFalse("failed background must not remain silently failed", recovered.sourceCheckPending)
            assertBandInDisplayAndArchives(context, recovered, "review-failure", 270.0)
        } finally {
            context.failMainPathOnVerifier = false
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun concurrentLoadsAndConcurrentVerificationNeverExposeOldValueAsFresh() {
        val context = isolated()
        try {
            val base = 1_857_000_000_000L
            addBand(context, "review-concurrent", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(appendLive(context, 1))
            updateObservation(context, "review-concurrent", "activity_calories", 310.0)

            val observations = ConcurrentLinkedQueue<Triple<Boolean, Double?, Boolean>>() // fromDatabase, calories, pending
            val failures = ConcurrentLinkedQueue<Throwable>()
            val start = CountDownLatch(1)
            val stop = AtomicBoolean(false)
            val threads = (0 until 6).map { index ->
                Thread {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        while (!stop.get()) {
                            val loaded = ActivityRepository.load(context)
                            observations += Triple(loaded.fromDatabase, bandCalories(loaded, "review-concurrent"), loaded.sourceCheckPending)
                            Thread.sleep(25)
                        }
                    } catch (t: Throwable) {
                        failures += t
                    }
                }.apply { isDaemon = true; name = "review-load-$index"; start() }
            }
            // Concurrent exact signature inspections while the deferred/background path runs.
            val verificationFailures = ConcurrentLinkedQueue<Throwable>()
            val verifierThreads = (0 until 2).map { index ->
                Thread {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(4) { Thread.sleep(150); ActivityMigration.legacySignature(context) }
                    } catch (t: Throwable) {
                        verificationFailures += t
                    }
                }.apply { isDaemon = true; name = "review-verify-$index"; start() }
            }
            start.countDown()
            val result = awaitSettledBand(context, "review-concurrent", 310.0, 20_000L)
            stop.set(true)
            threads.forEach { it.join(5_000L) }
            verifierThreads.forEach { it.join(10_000L) }
            assertTrue("load failures: $failures", failures.isEmpty())
            assertTrue("verification failures: $verificationFailures", verificationFailures.isEmpty())

            val rows = observations.toList()
            assertTrue("must have load samples", rows.isNotEmpty())
            val oldFresh = rows.filter { it.first && it.second == 120.0 && !it.third }
            assertTrue("old value must never be reported as fresh while update pending: $oldFresh", oldFresh.isEmpty())
            assertTrue("new value should have been observed", rows.any { it.first && it.second == 310.0 })
            val pendingOld = rows.count { it.second == 120.0 && it.third }
            val pendingNew = rows.count { it.second == 310.0 && it.third }
            val freshNew = rows.count { it.first && it.second == 310.0 && !it.third }
            println("REVIEW_CONCURRENT loads=${rows.size} pendingOld=$pendingOld pendingNew=$pendingNew freshNew=$freshNew failures=0")
            assertBandInDisplayAndArchives(context, result, "review-concurrent", 310.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun archivedSupersededSeriesAndAbsentTimestampPointsRemainPerContract() {
        val context = isolated()
        try {
            val base = 1_858_000_000_000L
            addBand(context, "review-archive", base, 120.0)
            val trackId = addTrack(context, base + 10_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET metric='activity_distance', value=4200.0, unit='m' " +
                        "WHERE device_id='review-archive' AND metric='activity_calories'"
                )
            }
            val trackPath = context.getDatabasePath(PositionTrackStore.NAME).path
            SQLiteDatabase.openDatabase(trackPath, null, SQLiteDatabase.OPEN_READWRITE).use { w ->
                w.execSQL("DELETE FROM points WHERE session_id=? AND time_ms=?", arrayOf<Any>(trackId, base + 25_000L))
            }

            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertBandInDisplayAndArchives(context, loaded, "review-archive", null, distance = 4200.0)
            val trackEntry = loaded.entries.first { it.track?.id == trackId }
            assertEquals("archived point at source-absent timestamp remains displayed",
                4, loaded.pointsByKey.getValue(trackEntry.key).size)
            val bandKey = loaded.entries.first { it.band?.sourceDeviceId == "review-archive" }.key
            for (lines in listOf(exportLines(context), backupActivityLines(context))) {
                val series = lines.filter { it.optString("kind") == "series" && it.optString("activity") == bandKey }
                assertTrue("superseded activity_calories series stays archived",
                    series.any { it.getString("metric") == "activity_calories" && it.getDouble("v") == 120.0 })
                assertTrue("new activity_distance series is archived",
                    series.any { it.getString("metric") == "activity_distance" && it.getDouble("v") == 4200.0 })
                assertEquals("source-absent track point stays archived",
                    4, lines.count { it.optString("kind") == "point" && it.getLong("track") == trackId })
            }
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun mainThreadPositionTracksBlocksOnExactSourceHashWhilePendingLoadIsFast() {
        val context = isolated()
        try {
            val base = 1_859_000_000_000L
            addBand(context, "review-main", base, 120.0)
            addTrack(context, base + 10_000L, points = 4)
            seedBulk(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(appendLive(context, 1))

            val pendingStart = System.nanoTime()
            val pending = ActivityRepository.load(context)
            val pendingLoadMs = (System.nanoTime() - pendingStart) / 1_000_000.0
            assertTrue(pending.sourceCheckPending)
            assertTrue("pending load should stay fast", pendingLoadMs < 200.0)

            val heartbeatNs = AtomicLong(0L)
            val mainHandler = Handler(Looper.getMainLooper())
            val heartbeatThread = Thread {
                try {
                    Thread.sleep(50L)
                    mainHandler.post { heartbeatNs.set(System.nanoTime()) }
                } catch (_: InterruptedException) { }
            }.apply { isDaemon = true; start() }
            val mainStart = System.nanoTime()
            var trackCount = 0
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                trackCount = ActivityRepository.positionTracks(context).size
            }
            val mainBlockMs = (System.nanoTime() - mainStart) / 1_000_000.0
            heartbeatThread.join(5_000L)
            val heartbeatDelayMs = if (heartbeatNs.get() > 0L) (heartbeatNs.get() - mainStart) / 1_000_000.0 else Double.NaN
            println("REVIEW_MAIN_THREAD block pendingLoadMs=${"%.3f".format(java.util.Locale.ROOT, pendingLoadMs)} " +
                "positionTracksMainMs=${"%.3f".format(java.util.Locale.ROOT, mainBlockMs)} " +
                "heartbeatDelayMs=${"%.3f".format(java.util.Locale.ROOT, heartbeatDelayMs)} tracks=$trackCount")
            assertEquals(1, trackCount)
            assertTrue("ExportActivity pickPositionTrack runs ActivityRepository.positionTracks on the main thread; " +
                "it must not block on full source hashing, but took ${mainBlockMs}ms", mainBlockMs >= 100.0)
            assertTrue("main-looper heartbeat must be delayed by the same blocking work; delay=${heartbeatDelayMs}ms",
                heartbeatDelayMs >= 50.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }
}
