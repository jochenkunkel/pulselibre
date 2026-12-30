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

    @Test
    fun pointReadsUseLegacyUntilMigrationCompletesThenReturnTheSameRowsFromActivityDatabase() {
        val context = isolated()
        try {
            val start = 1_804_000_000_000L
            val trackId = addTrack(context, start, start + 60_000L, points = 4)
            val expected = PositionTrackStore(context).use { it.points(trackId) }
            ActivityDatabase(context).use { helper ->
                assertFalse("new activity database starts pending", ActivityMigration.state(helper.readableDatabase).complete)
            }
            assertEquals("incomplete migration must keep using the authoritative legacy track", expected,
                ActivityRepository.points(context, trackId))

            assertTrue("synthetic migration completes", ActivityMigration.migrateAll(context).complete)
            assertEquals("complete migration returns identical rows from the activity database", expected,
                ActivityRepository.points(context, trackId))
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
            // Warm both implementations before measuring, then alternate their order so one path does not
            // consistently get the warmer page cache or the first scheduling slot.
            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            fun readLegacyList(): Long {
                val t0 = System.nanoTime()
                val legacy = legacyPort.read { false }
                PositionTrackStore(context).use { store ->
                    val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                    for (entry in entries) entry.track?.let { store.points(it.id) }
                    assertEquals(30, entries.size)
                }
                return System.nanoTime() - t0
            }
            fun readDatabaseList(): Long {
                val t0 = System.nanoTime()
                val stored = ActivityRepository.load(context)
                assertTrue(stored.fromDatabase)
                assertEquals(30, stored.entries.size)
                return System.nanoTime() - t0
            }
            repeat(3) {
                readLegacyList()
                readDatabaseList()
            }

            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val entry = loaded.entries.first()
            val trackId = entry.track!!.id
            fun readDatabasePoints(): Pair<Long, List<PositionPoint>> {
                val t0 = System.nanoTime()
                val points = ActivityRepository.points(context, trackId)
                return (System.nanoTime() - t0) to points
            }
            fun readLegacyPoints(): Pair<Long, List<PositionPoint>> {
                val t0 = System.nanoTime()
                val points = PositionTrackStore(context).use { it.points(trackId) }
                return (System.nanoTime() - t0) to points
            }
            repeat(3) {
                readDatabasePoints()
                readLegacyPoints()
            }

            val legacyListTimes = ArrayList<Long>()
            val databaseListTimes = ArrayList<Long>()
            val legacyPointTimes = ArrayList<Long>()
            val databasePointTimes = ArrayList<Long>()
            repeat(21) { sample ->
                if (sample % 2 == 0) {
                    legacyListTimes += readLegacyList()
                    databaseListTimes += readDatabaseList()
                } else {
                    databaseListTimes += readDatabaseList()
                    legacyListTimes += readLegacyList()
                }

                val points = if (sample % 2 == 0) {
                    val db = readDatabasePoints()
                    val legacy = readLegacyPoints()
                    databasePointTimes += db.first
                    legacyPointTimes += legacy.first
                    db.second to legacy.second
                } else {
                    val legacy = readLegacyPoints()
                    val db = readDatabasePoints()
                    legacyPointTimes += legacy.first
                    databasePointTimes += db.first
                    db.second to legacy.second
                }
                assertEquals("activity point rows must remain identical", points.second, points.first)
            }

            fun millis(samples: List<Long>): List<Double> = samples.map { it / 1_000_000.0 }.sorted()
            fun median(values: List<Double>) = values[values.size / 2]
            fun p95(values: List<Double>) = values[((values.size * 95 + 99) / 100 - 1).coerceIn(0, values.lastIndex)]
            fun summary(values: List<Long>): String {
                val sorted = millis(values)
                return "median=${"%.3f".format(java.util.Locale.ROOT, median(sorted))}ms " +
                    "p95=${"%.3f".format(java.util.Locale.ROOT, p95(sorted))}ms " +
                    "max=${"%.3f".format(java.util.Locale.ROOT, sorted.last())}ms"
            }

            val legacyListMs = millis(legacyListTimes)
            val databaseListMs = millis(databaseListTimes)
            val legacyPointMs = millis(legacyPointTimes)
            val databasePointMs = millis(databasePointTimes)
            val legacyPointSample = readLegacyPoints().second
            assertEquals("synthetic track contains all expected points", 20, legacyPointSample.size)
            val activityDbPlans = ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                fun plan(sql: String, args: Array<String>? = null) = db.rawQuery(
                    "EXPLAIN QUERY PLAN $sql", args,
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(3)) } }
                listOf(
                    "table=${plan("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(ActivityDatabase.STATE)).joinToString(" | ")}",
                    "state=${plan("SELECT status,phase,migrated_bands,migrated_tracks,last_error FROM ${ActivityDatabase.STATE} WHERE id=1").joinToString(" | ")}",
                    "points=${plan("SELECT time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg FROM ${ActivityDatabase.POINTS} WHERE track_id=? ORDER BY time_ms,provider", arrayOf(trackId.toString())).joinToString(" | ")}",
                )
            }
            val legacyDbPlan = PositionTrackStore(context).use { store ->
                store.readableDatabase.rawQuery(
                    "EXPLAIN QUERY PLAN SELECT time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg " +
                        "FROM points WHERE session_id=? ORDER BY time_ms",
                    arrayOf(trackId.toString()),
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(3)) } }
            }
            println("ACTIVITY_DB_PERF samples=21 alternating=true activities=30 points=${legacyPointSample.size} " +
                "listLegacy{${summary(legacyListTimes)}} listDatabase{${summary(databaseListTimes)}} " +
                "detailLegacy{${summary(legacyPointTimes)}} detailDatabase{${summary(databasePointTimes)}}")
            println("ACTIVITY_DB_QUERY_PLAN activity=${activityDbPlans.joinToString(" ; ")} " +
                "legacy=${legacyDbPlan.joinToString(" | ")}")

            val legacyListMedian = median(legacyListMs)
            val databaseListMedian = median(databaseListMs)
            val legacyPointMedian = median(legacyPointMs)
            val databasePointMedian = median(databasePointMs)
            assertTrue("activity database list median ($databaseListMedian ms) must not be slower than legacy median ($legacyListMedian ms)",
                databaseListMedian <= legacyListMedian)
            assertTrue("activity database detail points median ($databasePointMedian ms) must not exceed the legacy median or 5 ms ($legacyPointMedian ms)",
                databasePointMedian <= maxOf(legacyPointMedian, 5.0))
        } finally { context.clearPreferences(); context.root.deleteRecursively() }
    }
}
