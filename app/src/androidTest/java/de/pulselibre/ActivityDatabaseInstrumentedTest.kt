package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityHiddenStore
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityMigrationInfo
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.ActivitySavedStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** P0 #1439: separate activity database, resumable migration, parity, backup/restore/reset and read performance. */
@RunWith(AndroidJUnit4::class)
class ActivityDatabaseInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        val namespace: String,
    ) : ContextWrapper(base) {
        private val prefix = namespace
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$namespace$name"; synchronized(stores) { stores += isolated }
            return base.getSharedPreferences(isolated, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: android.database.DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPreferences() {
            synchronized(stores) {
                stores.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
                stores.clear()
            }
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-db-test-").toFile()
        return IsolatedContext(base, root, "activity-db-${UUID.randomUUID()}-")
    }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun addBand(
        context: Context,
        device: String,
        start: Long,
        duration: Double = 1800.0,
        sha: String? = null,
        ordinal: Int = 2,
        extra: Map<String, Double> = emptyMap(),
        laps: List<Pair<Long, Double>> = emptyList(),
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) {
                db.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", start, "test-decoder", "test-profile"))
            }
            fun add(metric: String, value: Double, unit: String, at: Long, suffix: String, ord: Int = ordinal) {
                val sample = "$device-$start-$suffix${if (sha != null) "-$sha" else ""}"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, at, value, unit, sample))
                if (sha != null) db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, at, sha, ord, 18, 7, "PROFILE_VALID", "test-decoder"))
            }
            add("activity_duration", duration, "s", start, "duration")
            extra.forEach { (k, v) -> add(k, v, if (k == "activity_sport") "" else "unit", start, k) }
            laps.forEachIndexed { i, (offset, value) -> add("lap_elapsed_time", value, "s", start + offset, "lap$i", ordinal + 1) }
        }
    }

    private fun addProfile(context: Context, device: String, heart: List<Pair<Long, Double>>, oxygen: List<Pair<Long, Double>> = emptyList(),
                           sha: String? = null) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            fun add(metric: String, unit: String, t: Long, v: Double, message: Int, suffix: String) {
                db.execSQL("INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band',?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, t, v, unit, message))
                val sample = "$device-$t-$suffix${if (sha != null) "-$sha" else ""}"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, t, v, unit, sample))
                if (sha != null) db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, t, sha, 2, message, 3, "PROFILE_VALID", "test-decoder"))
            }
            heart.forEach { (t, v) -> add("heart_rate", "bpm", t, v, 20, "heart") }
            oxygen.forEach { (t, v) -> add("spo2_percent", "percent", t, v, 269, "spo2") }
        }
    }

    private fun addTrack(context: Context, start: Long, end: Long?, points: Int = 3): Long =
        PositionTrackStore(context).use { store ->
            val id = store.startSession(start, null)
            repeat(points) { i -> store.add(id, PositionPoint(start + i * 5_000L, 48.0 + i * 0.001, 11.5 + i * 0.001, 5f, "gps", 600.0 + i, 1.2f, 45f)) }
            if (end != null) store.endSession(id, end)
            id
        }

    private fun bands(context: Context) = CirqaDatabase(context).use { helper ->
        DatabaseActivitiesReadPort.readBandSessions(helper.writableDatabase).sortedBy { it.startMs }
    }

    @Test
    fun migrationCopiesBandTracksSeriesLapsProfilesAndManualMetadataThenReadsFromActivityDatabase() {
        val context = isolated()
        try {
            val sha = "a".repeat(64)
            val start = 1_800_000_000_000L
            val legacyStart = start - 3_600_000L
            addBand(context, "band-a", start, 1800.0, sha = sha,
                extra = mapOf("activity_sport" to 1.0, "activity_calories" to 320.0, "activity_distance" to 4200.0),
                laps = listOf(300_000L to 300.0, 600_000L to 310.0))
            addBand(context, "band-b", legacyStart, 900.0, extra = mapOf("activity_calories" to 120.0))
            addProfile(context, "band-a", listOf(start + 60_000L to 120.0, start + 120_000L to 150.0),
                listOf(start + 60_000L to 97.0), sha = sha)
            val trackId = addTrack(context, start + 30_000L, start + 900_000L, points = 4)
            val seededBands = bands(context)
            assertEquals(2, seededBands.size)
            val a = seededBands.first { it.sourceDeviceId == "band-a" }
            val b = seededBands.first { it.sourceDeviceId == "band-b" }
            ActivityTypeStore.set(context, a.sessionKey, 17)
            ActivityHiddenStore.hide(context, b.sessionKey)
            ActivitySavedStore.save(context, a.sessionKey, """{"saved":true}""")

            val pending = ActivityMigration.status(context)
            assertFalse("migration must not report complete before any batch", pending.complete)
            val fallback = ActivityRepository.load(context)
            assertFalse("pending migration must use the legacy read path", fallback.fromDatabase)
            assertEquals(2, fallback.entries.size)
            assertTrue(fallback.entries.any { it.track?.id == trackId })

            val migrated = ActivityMigration.migrateAll(context)
            assertTrue("migration failed: ${migrated.lastError}", migrated.complete)
            assertEquals(2, migrated.migratedBands)
            assertEquals(1, migrated.migratedTracks)

            val loaded = ActivityRepository.load(context)
            assertTrue("completed migration must read from activity database", loaded.fromDatabase)
            assertEquals(setOf(a.sessionKey, b.sessionKey), loaded.entries.mapNotNull { it.band?.sessionKey }.toSet())
            val dbA = loaded.entries.first { it.band?.sourceRecordId == "$sha:2" }
            assertEquals("band-a", dbA.band?.sourceDeviceId)
            assertEquals(1800.0, dbA.band?.durationSeconds ?: -1.0, 0.0)
            assertEquals(320.0, dbA.band?.calories ?: -1.0, 0.0)
            assertEquals(2, dbA.band?.laps?.size)
            val points = loaded.pointsByKey.getValue(dbA.key)
            assertEquals(4, points.size)
            assertEquals(48.0, points.first().latitude, 0.00001)
            assertEquals(listOf(120.0, 150.0), loaded.profilesByKey.getValue(a.sessionKey).heart.map { it.value })
            assertEquals(listOf(97.0), loaded.profilesByKey.getValue(a.sessionKey).oxygen.map { it.value })

            ActivityDatabase(context).use { database ->
                val db = database.readableDatabase
                assertEquals(2L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                assertEquals(4L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.POINTS}"))
                assertTrue(db.count("SELECT COUNT(*) FROM ${ActivityDatabase.LAPS}") >= 2)
                assertTrue(db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES} WHERE activity_key=?", arrayOf(a.sessionKey)) >= 8)
                assertEquals(1L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND manual_sport=17", arrayOf(a.sessionKey)))
                assertEquals(1L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND hidden=1", arrayOf(b.sessionKey)))
                assertEquals(1L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND saved_json IS NOT NULL", arrayOf(a.sessionKey)))
                assertNotNull(db.rawQuery("SELECT source_sha256 FROM ${ActivityDatabase.BAND} WHERE source_device='band-a'", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun migrationIsBoundedResumableIdempotentAndFailsClosedThenRetries() {
        val context = isolated()
        try {
            val base = 1_801_000_000_000L
            addBand(context, "band-a", base)
            addBand(context, "band-b", base + 3_600_000L)
            addTrack(context, base + 60_000L, base + 600_000L, points = 2)
            // Create schema/state, then force a failure on the first series write.
            ActivityMigration.status(context)
            ActivityDatabase(context).use { database ->
                database.writableDatabase.execSQL("""CREATE TRIGGER fail_series BEFORE INSERT ON ${ActivityDatabase.SERIES}
                    BEGIN SELECT RAISE(ABORT, 'synthetic migration failure'); END""")
            }
            val failed = ActivityMigration.migrateBatch(context, 2)
            assertEquals("FAILED", failed.status)
            assertTrue("unexpected failure: ${failed.lastError}", failed.lastError!!.startsWith("SQLite"))
            val fallback = ActivityRepository.load(context)
            assertFalse("failed migration must fall back to legacy data", fallback.fromDatabase)
            assertEquals(2, fallback.entries.size)
            ActivityDatabase(context).use { it.writableDatabase.execSQL("DROP TRIGGER fail_series") }

            // Bounded batches with restart: a fresh wrapper/process object resumes from the same durable state.
            var info = ActivityMigration.status(context)
            val restarted = IsolatedContext(ApplicationProvider.getApplicationContext(), context.root, context.namespace)
            var rounds = 0
            while (!info.complete && rounds < 50) {
                info = ActivityMigration.migrateBatch(restarted, 1)
                assertFalse("unexpected failure: ${info.lastError}", info.failed)
                rounds++
            }
            assertTrue("migration must finish in bounded batches", info.complete)
            assertEquals(2, info.migratedBands)
            assertEquals(1, info.migratedTracks)
            ActivityDatabase(context).use { database ->
                val db = database.readableDatabase
                val seriesBefore = db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}")
                val bandsBefore = db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}")
                val again = ActivityMigration.migrateAll(context)
                assertTrue(again.complete)
                assertEquals(bandsBefore, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                assertEquals(seriesBefore, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}"))
            }
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun lateCorrectionOverlapsAndExplicitDeletionStayConsistent() {
        val context = isolated()
        try {
            val start = 1_802_000_000_000L
            val shaA = "b".repeat(64)
            val shaB = "c".repeat(64)
            addBand(context, "band-a", start, 1800.0, sha = shaA, extra = mapOf("activity_calories" to 100.0))
            addBand(context, "band-b", start, 1800.0, sha = shaB, extra = mapOf("activity_calories" to 200.0))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            var loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals(2, loaded.entries.size)
            assertEquals(setOf("band-a", "band-b"), loaded.entries.mapNotNull { it.band?.sourceDeviceId }.toSet())
            assertEquals(setOf(100.0, 200.0), loaded.entries.mapNotNull { it.band?.calories }.toSet())

            // Correct a stored value in the legacy source; the signature must invalidate the old copy.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("UPDATE observations SET value=555 WHERE device_id='band-a' AND metric='activity_calories'")
            }
            assertTrue("value correction must make the activity copy stale", ActivityMigration.isStale(context))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals(555.0, loaded.entries.first { it.band?.sourceDeviceId == "band-a" }.band?.calories ?: -1.0, 0.0)
            assertEquals(200.0, loaded.entries.first { it.band?.sourceDeviceId == "band-b" }.band?.calories ?: -1.0, 0.0)
            // A stale archive stays readable through the bounded resync path as well.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("UPDATE observations SET value=556 WHERE device_id='band-a' AND metric='activity_calories'")
            }
            val resynced = ActivityRepository.load(context)
            assertTrue(resynced.fromDatabase)
            assertEquals(556.0, resynced.entries.first { it.band?.sourceDeviceId == "band-a" }.band?.calories ?: -1.0, 0.0)

            // Manual metadata updates are mirrored and explicit deletion removes the archived activity.
            val a = loaded.entries.first { it.band?.sourceDeviceId == "band-a" }
            val aKey = requireNotNull(a.band).sessionKey
            ActivityTypeStore.set(context, aKey, 2)
            ActivityMigration.syncPreferences(context)
            ActivityDatabase(context).use { db ->
                assertEquals(1L, db.readableDatabase.count(
                    "SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND manual_sport=2",
                    arrayOf(aKey)))
            }
            ActivityRepository.delete(context, a)
            ActivityDatabase(context).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(aKey)))
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES} WHERE activity_key=?", arrayOf(aKey)))
            }
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun runningTrackIsIncompleteAndBackupRestoreResetRoundTripKeepsConsistency() {
        val context = isolated()
        try {
            val start = 1_803_000_000_000L
            addBand(context, "band-a", start, 1200.0, sha = "d".repeat(64), extra = mapOf("activity_calories" to 90.0))
            addProfile(context, "band-a", listOf(start + 60_000L to 130.0), listOf(start + 120_000L to 98.0), sha = "d".repeat(64))
            val trackId = addTrack(context, start + 10_000L, null, points = 3)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            var loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val runningKey = loaded.entries.first { it.track?.id == trackId }.key
            assertTrue("running track must be explicitly incomplete", runningKey in loaded.incompleteKeys)

            PositionTrackStore(context).use { it.closeDangling() }
            assertTrue("ending track must invalidate legacy signature", ActivityMigration.isStale(context))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            loaded = ActivityRepository.load(context)
            assertFalse(loaded.incompleteKeys.contains(runningKey))
            val finishedKey = loaded.entries.first { it.track?.id == trackId }.key
            assertEquals(3, loaded.pointsByKey.getValue(finishedKey).size)

            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            ActivityDatabase(context).use { it.clearAll() }
            assertFalse(ActivityMigration.status(context).complete)
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use { DatabaseBackup.restore(context, it) }
            val restored = ActivityRepository.load(context)
            assertTrue("backup v23 must restore the activity database", restored.fromDatabase)
            assertEquals(loaded.entries.size, restored.entries.size)
            assertEquals(130.0, restored.profilesByKey.values.first().heart.first().value, 0.0)
            assertEquals(3, restored.pointsByKey.getValue(finishedKey).size)

            DatabaseBackup.reset(context)
            ActivityDatabase(context).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"))
            }
            val afterReset = ActivityRepository.load(context)
            assertFalse(afterReset.fromDatabase)
            assertTrue(afterReset.entries.isEmpty())
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun securedActivitySurvivesMainRawCleanupAndManualDeleteRemovesArchive() {
        val context = isolated()
        try {
            val start = 1_805_000_000_000L
            val sha = "e".repeat(64)
            addBand(context, "band-a", start, 1500.0, sha = sha, extra = mapOf("activity_calories" to 250.0))
            addProfile(context, "band-a", listOf(start + 60_000L to 140.0), listOf(start + 120_000L to 96.0), sha = sha)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val before = ActivityRepository.load(context)
            assertTrue(before.fromDatabase)
            val archived = before.entries.single { it.band?.sourceDeviceId == "band-a" }
            val archivedBand = requireNotNull(archived.band)
            val archivedKey = archivedBand.sessionKey
            assertEquals(250.0, archivedBand.calories ?: -1.0, 0.0)

            // Simulate later cleanup of the main activity source rows: the secured archive must stay readable.
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL("DELETE FROM observations WHERE device_id='band-a' AND (metric LIKE 'activity\\_%' ESCAPE '\\' OR metric LIKE 'lap\\_%' ESCAPE '\\' OR metric IN ('heart_rate','spo2_percent'))")
                db.execSQL("DELETE FROM unified_measurements WHERE origin='band' AND device_id='band-a'")
            }
            assertTrue("source cleanup must be detected", ActivityMigration.isStale(context))
            val after = ActivityRepository.load(context)
            assertTrue("cleanup must still be served from the activity archive", after.fromDatabase)
            val kept = after.entries.single { it.band?.sourceDeviceId == "band-a" }
            assertEquals(250.0, kept.band?.calories ?: -1.0, 0.0)
            assertEquals(140.0, after.profilesByKey.getValue(archivedKey).heart.single().value, 0.0)
            assertEquals(96.0, after.profilesByKey.getValue(archivedKey).oxygen.single().value, 0.0)
            ActivityRepository.delete(context, kept)
            ActivityDatabase(context).use { database ->
                val db = database.readableDatabase
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(archivedKey)))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES} WHERE activity_key=?", arrayOf(archivedKey)))
            }
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    private fun percentile(samples: List<Long>, fraction: Double): Long {
        val sorted = samples.sorted()
        val index = ((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    @Test
    fun perfProbeActivityRepositoryAndLegacyPhases() {
        val context = isolated()
        try {
            val base = 1_804_000_000_000L
            repeat(30) { i ->
                val start = base + i * 3_600_000L
                val sha = "%064x".format(i + 1)
                addBand(context, "band-$i", start, 1800.0, sha = sha,
                    extra = mapOf("activity_calories" to 100.0 + i, "activity_distance" to 3000.0 + i * 10.0))
                addProfile(context, "band-$i", listOf(start + 60_000L to (100.0 + i % 40)), listOf(start + 120_000L to 97.0), sha = sha)
                addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            legacyPort.read { false }
            ActivityRepository.load(context)

            fun timeLegacy(): Long {
                val t0 = System.nanoTime()
                val legacy = legacyPort.read { false }
                PositionTrackStore(context).use { store ->
                    val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                    for (entry in entries) entry.track?.let { store.points(it.id) }
                }
                return System.nanoTime() - t0
            }
            val legacyTimes = ArrayList<Long>()
            val activityTimes = ArrayList<Long>()
            val signatureTimes = ArrayList<Long>()
            repeat(15) {
                legacyTimes += timeLegacy()
                val t1 = System.nanoTime()
                val stored = ActivityRepository.load(context)
                assertTrue(stored.fromDatabase)
                activityTimes += System.nanoTime() - t1
                val t2 = System.nanoTime()
                ActivityMigration.legacySignature(context)
                signatureTimes += System.nanoTime() - t2
            }
            val trackId = ActivityRepository.load(context).entries.first().track!!.id
            val dbPointTimes = ArrayList<Long>()
            val legacyPointTimes = ArrayList<Long>()
            repeat(15) {
                val t0 = System.nanoTime()
                ActivityRepository.points(context, trackId)
                dbPointTimes += System.nanoTime() - t0
                val t1 = System.nanoTime()
                PositionTrackStore(context).use { it.points(trackId) }
                legacyPointTimes += System.nanoTime() - t1
            }
            fun ms(v: Long) = "%.3f".format(java.util.Locale.ROOT, v / 1_000_000.0)
            fun summary(label: String, samples: List<Long>) =
                "$label p50=${ms(percentile(samples, 0.5))} p95=${ms(percentile(samples, 0.95))} " +
                    "min=${ms(samples.min())} max=${ms(samples.max())}"
            println("ACTIVITY_DB_PERF2 " + summary("legacyList", legacyTimes) + " " +
                summary("activityLoad", activityTimes) + " " + summary("signature", signatureTimes))
            println("ACTIVITY_DB_PERF2 " + summary("dbPoints", dbPointTimes) + " " +
                summary("legacyPoints", legacyPointTimes))

            // Direct phase breakdown of the legacy source signature on the same fixture.
            val mainPath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path
            val trackPath = context.getDatabasePath(PositionTrackStore.NAME).path
            fun directSql(db: SQLiteDatabase, sql: String, args: Array<String>? = null): Long {
                val t0 = System.nanoTime()
                db.rawQuery(sql, args).use { c -> if (c.moveToFirst()) c.getString(0) }
                return System.nanoTime() - t0
            }
            val mainOpen = ArrayList<Long>()
            val trackOpen = ArrayList<Long>()
            val activityObs = ArrayList<Long>()
            val bandUnified = ArrayList<Long>()
            val rawProfile = ArrayList<Long>()
            val provenance = ArrayList<Long>()
            val thUnified = ArrayList<Long>()
            val thObs = ArrayList<Long>()
            val trackSig = ArrayList<Long>()
            val healthFrom = base + 10_000L + 5_000L - 60_000L
            val healthTo = base + 29 * 3_600_000L + 1_000_000L + 60_000L
            repeat(10) {
                val t0 = System.nanoTime()
                val main = SQLiteDatabase.openDatabase(mainPath, null, SQLiteDatabase.OPEN_READONLY)
                mainOpen += System.nanoTime() - t0
                val t1 = System.nanoTime()
                val track = SQLiteDatabase.openDatabase(trackPath, null, SQLiteDatabase.OPEN_READONLY)
                trackOpen += System.nanoTime() - t1
                try {
                    activityObs += directSql(main, """SELECT COUNT(*)||':'||COALESCE(MAX(measured_at_ms),0)||':'||COALESCE(TOTAL(value),0)||':'||COALESCE(TOTAL(value * value),0)
                        FROM observations WHERE metric LIKE 'activity\\_%' ESCAPE '\' OR metric LIKE 'lap\\_%' ESCAPE '\'
                        OR metric IN ('bpm','heart_rate','spo2','spo2_percent','steps','active_calories','calories','total_calories',
                        'speed','distance','active_time','cadence','power','altitude','stress','respiration','hrv','rr_ms')""")
                    bandUnified += directSql(main, """SELECT COUNT(*)||':'||COALESCE(MAX(measured_at_ms),0)||':'||COALESCE(TOTAL(value),0)||':'||COALESCE(TOTAL(value * value),0)
                        FROM unified_measurements WHERE origin='band' AND display_duplicate=0 AND (metric LIKE 'activity\\_%' ESCAPE '\'
                        OR metric LIKE 'lap\\_%' ESCAPE '\' OR metric IN ('bpm','heart_rate','spo2','spo2_percent','steps','active_calories',
                        'calories','total_calories','speed','distance','active_time','cadence','power','altitude','stress','respiration','hrv','rr_ms'))""")
                    rawProfile += directSql(main, """SELECT COUNT(*)||':'||COALESCE(TOTAL(o.value),0)
                        FROM observations a JOIN observations o
                          ON o.device_id=a.device_id AND o.metric IN ('bpm','heart_rate','spo2','spo2_percent')
                         AND o.measured_at_ms >= a.measured_at_ms
                         AND o.measured_at_ms <= a.measured_at_ms + CAST(a.value * 1000 AS INTEGER)
                        WHERE a.metric='activity_duration' AND a.value>0""")
                    provenance += directSql(main, """SELECT COUNT(*)||':'||COALESCE(TOTAL(record_ordinal),0)||':'||
                        COALESCE(TOTAL(measured_at_ms),0)||':'||COALESCE(TOTAL(length(quality)),0) FROM fit_observation_provenance""")
                    thUnified += directSql(main, """SELECT COUNT(*)||':'||COALESCE(TOTAL(value),0)||':'||COALESCE(MAX(measured_at_ms),0)
                        FROM unified_measurements WHERE display_duplicate=0 AND metric IN ('bpm','heart_rate','spo2','spo2_percent')
                        AND measured_at_ms>=? AND measured_at_ms<?""", arrayOf(healthFrom.toString(), healthTo.toString()))
                    thObs += directSql(main, """SELECT COUNT(*)||':'||COALESCE(TOTAL(value),0)||':'||COALESCE(MAX(measured_at_ms),0)
                        FROM observations WHERE metric IN ('heart_rate','spo2') AND measured_at_ms>=? AND measured_at_ms<?""",
                        arrayOf(healthFrom.toString(), healthTo.toString()))
                    val t2 = System.nanoTime()
                    track.rawQuery("""SELECT start_ms,COALESCE(end_ms,(SELECT MAX(time_ms) FROM points WHERE session_id=sessions.id),start_ms)
                        FROM sessions ORDER BY start_ms,id""", null).use { c -> while (c.moveToNext()) { c.getLong(0); c.getLong(1) } }
                    track.rawQuery("""SELECT COUNT(*)||':'||COALESCE(MAX(id),0)||':'||COALESCE(TOTAL(COALESCE(end_ms,0)),0)||':'||COALESCE(TOTAL(length(COALESCE(label,''))),0) FROM sessions""", null).use { it.moveToFirst() }
                    track.rawQuery("""SELECT COUNT(*)||':'||COALESCE(TOTAL(lat),0)||':'||COALESCE(TOTAL(lon),0)||':'||COALESCE(TOTAL(time_ms),0) FROM points""", null).use { it.moveToFirst() }
                    trackSig += System.nanoTime() - t2
                } finally {
                    track.close(); main.close()
                }
            }
            println("ACTIVITY_DB_PERF2 direct " + summary("mainOpen", mainOpen) + " " + summary("trackOpen", trackOpen) + " " +
                summary("activityObs", activityObs) + " " + summary("bandUnified", bandUnified) + " " +
                summary("rawProfile", rawProfile) + " " + summary("provenance", provenance) + " " +
                summary("trackHealthUnified", thUnified) + " " + summary("trackHealthObs", thObs) + " " +
                summary("trackSigQueries", trackSig))
            assertTrue("probe produced no samples", activityTimes.isNotEmpty())
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun perfProbeMainDatabaseScale() {
        for (bulk in listOf(0, 20_000, 100_000)) {
            val context = isolated()
            try {
                val base = 1_804_000_000_000L
                repeat(30) { i ->
                    val start = base + i * 3_600_000L
                    val sha = "%064x".format(i + 1)
                    addBand(context, "band-$i", start, 1800.0, sha = sha,
                        extra = mapOf("activity_calories" to 100.0 + i, "activity_distance" to 3000.0 + i * 10.0))
                    addProfile(context, "band-$i", listOf(start + 60_000L to (100.0 + i % 40)), listOf(start + 120_000L to 97.0), sha = sha)
                    addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
                }
                if (bulk > 0) {
                    val sha = "f".repeat(64)
                    CirqaDatabase(context).use { db ->
                        db.ensureHistoricalStoreCopied()
                        val w = db.writableDatabase
                        w.beginTransaction()
                        try {
                            w.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", base, "test-decoder", "test-profile"))
                            var offset = 0
                            while (offset < bulk) {
                                val count = minOf(5_000, bulk - offset)
                                w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                                    INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                                    SELECT 'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, 70.0, 'bpm', 'scale-' || ($offset + i) FROM seq""")
                                w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                                    INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                                    SELECT 'scale-' || ($offset + i),'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, '$sha', i, 20, 3, 'PROFILE_VALID', 'test' FROM seq""")
                                offset += count
                            }
                            w.setTransactionSuccessful()
                        } finally { w.endTransaction() }
                    }
                }
                assertTrue(ActivityMigration.migrateAll(context).complete)
                val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
                legacyPort.read { false }
                ActivityRepository.load(context)
                fun timeLegacy(): Long {
                    val t0 = System.nanoTime()
                    val legacy = legacyPort.read { false }
                    PositionTrackStore(context).use { store ->
                        val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                        for (entry in entries) entry.track?.let { store.points(it.id) }
                    }
                    return System.nanoTime() - t0
                }
                val legacyTimes = ArrayList<Long>()
                val activityTimes = ArrayList<Long>()
                val signatureTimes = ArrayList<Long>()
                repeat(7) {
                    legacyTimes += timeLegacy()
                    val t1 = System.nanoTime()
                    assertTrue(ActivityRepository.load(context).fromDatabase)
                    activityTimes += System.nanoTime() - t1
                    val t2 = System.nanoTime()
                    ActivityMigration.legacySignature(context)
                    signatureTimes += System.nanoTime() - t2
                }
                fun ms(v: Long) = "%.3f".format(java.util.Locale.ROOT, v / 1_000_000.0)
                fun p50(v: List<Long>) = ms(v.sorted()[v.size / 2])
                val dbSize = CirqaDatabase(context).use { File(it.readableDatabase.path!!).length() }
                println("ACTIVITY_DB_PERF3 bulkObservations=$bulk dbBytes=$dbSize " +
                    "legacyListP50=${p50(legacyTimes)} activityLoadP50=${p50(activityTimes)} signatureP50=${p50(signatureTimes)}")
            } finally { context.clearPreferences(); context.root.deleteRecursively() }
        }
    }


    @Test
    fun perfProbeMigrationColdParityPhasesAndPlans() {
        val context = isolated()
        try {
            val base = 1_804_000_000_000L
            fun msNs(ns: Long) = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
            val seedStart = System.nanoTime()
            repeat(30) { i ->
                val start = base + i * 3_600_000L
                val sha = "%064x".format(i + 1)
                addBand(context, "band-$i", start, 1800.0, sha = sha,
                    extra = mapOf("activity_calories" to 100.0 + i, "activity_distance" to 3000.0 + i * 10.0))
                addProfile(context, "band-$i", listOf(start + 60_000L to (100.0 + i % 40)), listOf(start + 120_000L to 97.0), sha = sha)
                addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
            }
            val seedNs = System.nanoTime() - seedStart
            val migrationStart = System.nanoTime()
            val migrated = ActivityMigration.migrateAll(context)
            val migrationNs = System.nanoTime() - migrationStart
            assertTrue("migration failed: ${migrated.lastError}", migrated.complete)

            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            fun readLegacy(): Long {
                val t0 = System.nanoTime()
                val legacy = legacyPort.read { false }
                PositionTrackStore(context).use { store ->
                    val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                    for (entry in entries) entry.track?.let { store.points(it.id) }
                }
                return System.nanoTime() - t0
            }
            val coldLegacyNs = readLegacy()
            val coldDbStart = System.nanoTime()
            val coldDb = ActivityRepository.load(context)
            val coldDbNs = System.nanoTime() - coldDbStart
            assertTrue(coldDb.fromDatabase)
            val coldSigStart = System.nanoTime()
            val coldSig = ActivityMigration.legacySignature(context)
            val coldSigNs = System.nanoTime() - coldSigStart
            assertTrue(coldSig.isNotEmpty())

            repeat(3) { readLegacy(); ActivityRepository.load(context); ActivityMigration.legacySignature(context) }
            val legacyTimes = ArrayList<Long>()
            val dbTimes = ArrayList<Long>()
            val sigTimes = ArrayList<Long>()
            repeat(21) { sample ->
                if (sample % 2 == 0) {
                    legacyTimes += readLegacy()
                    var t = System.nanoTime(); assertTrue(ActivityRepository.load(context).fromDatabase); dbTimes += System.nanoTime() - t
                    t = System.nanoTime(); ActivityMigration.legacySignature(context); sigTimes += System.nanoTime() - t
                } else {
                    var t = System.nanoTime(); ActivityMigration.legacySignature(context); sigTimes += System.nanoTime() - t
                    t = System.nanoTime(); assertTrue(ActivityRepository.load(context).fromDatabase); dbTimes += System.nanoTime() - t
                    legacyTimes += readLegacy()
                }
            }

            // Full parity: entries, all track points and band profiles must match the legacy read path.
            val legacySnap = legacyPort.read { false }
            val (legacyMerged, legacyPoints) = PositionTrackStore(context).use { store ->
                val merged = ActivityCatalog.merge(legacySnap.sessions, store.sessions(), System.currentTimeMillis())
                merged to merged.associate { entry -> entry.key to entry.track?.let { store.points(it.id) }.orEmpty() }
            }
            val dbLoaded = ActivityRepository.load(context)
            assertTrue(dbLoaded.fromDatabase)
            assertEquals("entry count parity", legacyMerged.size, dbLoaded.entries.size)
            for (entry in dbLoaded.entries) {
                val legacyEntry = legacyMerged.firstOrNull { it.key == entry.key }
                assertNotNull("legacy entry missing for ${entry.key}", legacyEntry)
                assertEquals("entry parity ${entry.key}", legacyEntry, entry)
                assertEquals("point parity ${entry.key}", legacyPoints.getValue(entry.key), dbLoaded.pointsByKey.getValue(entry.key))
            }
            assertEquals("profile parity", legacySnap.profilesBySessionKey, dbLoaded.profilesByKey)

            // Activity DB query/cursor phases on separate warm helper openings.
            val openTimes = ArrayList<Long>()
            val stateTimes = ArrayList<Long>()
            val bandTimes = ArrayList<Long>()
            val lapTimes = ArrayList<Long>()
            val trackTimes = ArrayList<Long>()
            val pointTimes = ArrayList<Long>()
            val seriesTimes = ArrayList<Long>()
            repeat(11) {
                val openT0 = System.nanoTime()
                val helper = ActivityDatabase(context)
                val db = helper.readableDatabase
                openTimes += System.nanoTime() - openT0
                try {
                    var t = System.nanoTime(); ActivityMigration.state(db); stateTimes += System.nanoTime() - t
                    t = System.nanoTime()
                    db.rawQuery("""SELECT activity_key,legacy_key,start_ms,duration_s,end_ms,avg_hr,max_hr,calories,sport,distance_m,
                        timer_s,avg_speed_mps,training_effect,moving_s,extras_json,source_device,source_record,source_sha256,
                        completeness FROM ${ActivityDatabase.BAND} ORDER BY start_ms DESC, activity_key""", null).use { c -> while (c.moveToNext()) { c.getString(0) } }
                    bandTimes += System.nanoTime() - t
                    t = System.nanoTime()
                    db.rawQuery("SELECT activity_key,at_ms,metric,value,device_id,source_sha256 FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric", null).use { c -> while (c.moveToNext()) { c.getString(0) } }
                    lapTimes += System.nanoTime() - t
                    t = System.nanoTime()
                    db.rawQuery("SELECT track_id,start_ms,end_ms,label FROM ${ActivityDatabase.TRACKS} ORDER BY start_ms DESC, track_id", null).use { c -> while (c.moveToNext()) { c.getLong(0) } }
                    trackTimes += System.nanoTime() - t
                    t = System.nanoTime()
                    db.rawQuery("""SELECT track_id,time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg
                        FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider""", null).use { c -> while (c.moveToNext()) { c.getLong(0) } }
                    pointTimes += System.nanoTime() - t
                    t = System.nanoTime()
                    db.rawQuery("""SELECT activity_key,metric,measured_at_ms,value,origin FROM ${ActivityDatabase.SERIES}
                        WHERE metric IN ('bpm','heart_rate','spo2','spo2_percent') ORDER BY activity_key,measured_at_ms""", null).use { c -> while (c.moveToNext()) { c.getString(0) } }
                    seriesTimes += System.nanoTime() - t
                } finally { helper.close() }
            }
            val plans = ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                fun plan(sql: String, args: Array<String>? = null) = db.rawQuery("EXPLAIN QUERY PLAN $sql", args)
                    .use { c -> buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString(" | ") }
                mapOf(
                    "band" to plan("SELECT activity_key FROM ${ActivityDatabase.BAND} ORDER BY start_ms DESC, activity_key"),
                    "laps" to plan("SELECT activity_key FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric"),
                    "tracks" to plan("SELECT track_id FROM ${ActivityDatabase.TRACKS} ORDER BY start_ms DESC, track_id"),
                    "points" to plan("SELECT track_id FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider"),
                    "series" to plan("SELECT activity_key FROM ${ActivityDatabase.SERIES} WHERE metric IN ('bpm','heart_rate','spo2','spo2_percent') ORDER BY activity_key,measured_at_ms"),
                )
            }
            fun p50(v: List<Long>) = v.sorted()[v.size / 2]
            println("ACTIVITY_AP1_PROBE seedMs=${msNs(seedNs)} migrationMs=${msNs(migrationNs)} " +
                "coldLegacyMs=${msNs(coldLegacyNs)} coldDbLoadMs=${msNs(coldDbNs)} coldSignatureMs=${msNs(coldSigNs)}")
            println("ACTIVITY_AP1_PROBE warm21 legacyP50Ms=${msNs(p50(legacyTimes))} dbLoadP50Ms=${msNs(p50(dbTimes))} " +
                "signatureP50Ms=${msNs(p50(sigTimes))} dbMinusSignatureP50Ms=${msNs(p50(dbTimes) - p50(sigTimes))} " +
                "parityEntries=${dbLoaded.entries.size} points=${dbLoaded.pointsByKey.values.sumOf { it.size }} profiles=${dbLoaded.profilesByKey.size}")
            println("ACTIVITY_AP1_PROBE phases openP50Ms=${msNs(p50(openTimes))} stateP50Ms=${msNs(p50(stateTimes))} " +
                "bandQueryP50Ms=${msNs(p50(bandTimes))} lapsP50Ms=${msNs(p50(lapTimes))} tracksP50Ms=${msNs(p50(trackTimes))} " +
                "pointsP50Ms=${msNs(p50(pointTimes))} seriesP50Ms=${msNs(p50(seriesTimes))}")
            println("ACTIVITY_AP1_PROBE plans " + plans.entries.joinToString(" ; ") { "${it.key}=${it.value}" })
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }

    @Test
    fun separateDatabaseListAndDetailReadsStayCorrectAndDoNotRunSlowerOnSyntheticFixture() {
        val context = isolated()
        try {
            val base = 1_804_000_000_000L
            repeat(30) { i ->
                val start = base + i * 3_600_000L
                val sha = "%064x".format(i + 1)
                addBand(context, "band-$i", start, 1800.0, sha = sha,
                    extra = mapOf("activity_calories" to 100.0 + i, "activity_distance" to 3000.0 + i * 10.0))
                addProfile(context, "band-$i", listOf(start + 60_000L to (100.0 + i % 40)), listOf(start + 120_000L to 97.0), sha = sha)
                addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            // Warm up SQLite and the page cache once.
            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            legacyPort.read { false }
            ActivityRepository.load(context)

            val legacyTimes = ArrayList<Long>()
            val dbTimes = ArrayList<Long>()
            repeat(3) {
                val t0 = System.nanoTime()
                val legacy = legacyPort.read { false }
                PositionTrackStore(context).use { store ->
                    val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                    for (entry in entries) entry.track?.let { store.points(it.id) }
                    assertEquals(30, entries.size)
                }
                legacyTimes += System.nanoTime() - t0
                val t1 = System.nanoTime()
                val stored = ActivityRepository.load(context)
                assertTrue(stored.fromDatabase)
                assertEquals(30, stored.entries.size)
                dbTimes += System.nanoTime() - t1
            }
            val legacyMs = legacyTimes.minOrNull()!! / 1_000_000.0
            val dbMs = dbTimes.minOrNull()!! / 1_000_000.0
            println("ACTIVITY_DB_PERF listLegacyMs=${"%.3f".format(java.util.Locale.ROOT, legacyMs)} " +
                "listDatabaseMs=${"%.3f".format(java.util.Locale.ROOT, dbMs)} activities=30")

            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val entry = loaded.entries.first()
            val trackId = entry.track!!.id
            val dbPointsTime = System.nanoTime()
            val fromDb = ActivityRepository.points(context, trackId)
            val dbPointMs = (System.nanoTime() - dbPointsTime) / 1_000_000.0
            val legacyPointsTime = System.nanoTime()
            val fromLegacy = PositionTrackStore(context).use { it.points(trackId) }
            val legacyPointMs = (System.nanoTime() - legacyPointsTime) / 1_000_000.0
            assertEquals(fromLegacy.size, fromDb.size)
            assertEquals(fromLegacy.first().timeMs, fromDb.first().timeMs)
            println("ACTIVITY_DB_PERF detailPointsLegacyMs=${"%.3f".format(java.util.Locale.ROOT, legacyPointMs)} " +
                "detailPointsDatabaseMs=${"%.3f".format(java.util.Locale.ROOT, dbPointMs)} points=${fromDb.size}")
            assertTrue("activity database list read ($dbMs ms) must not be slower than legacy ($legacyMs ms)", dbMs <= legacyMs)
            assertTrue("activity database detail points ($dbPointMs ms) must not be slower than legacy ($legacyPointMs ms)",
                dbPointMs <= maxOf(legacyPointMs, 5.0))
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }
}
