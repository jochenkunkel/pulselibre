package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Agent 2 Q1: cached read-only source signature must stay fresh and make warm Activity loads fast at scale. */
@RunWith(AndroidJUnit4::class)
class ActivitySourceSignatureCacheInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String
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
            val disk = "${prefix}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-cache-").toFile()
        return IsolatedContext(base, root, "activity-cache-${UUID.randomUUID()}-")
    }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun addBand(context: Context, device: String, start: Long, calories: Double = 120.0) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val w = helper.writableDatabase
            fun add(metric: String, value: Double, unit: String, suffix: String) {
                w.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any?>(device, metric, start, value, unit, "$device-$start-$suffix")
                )
            }
            add("activity_duration", 1800.0, "s", "duration")
            add("activity_calories", calories, "kcal", "calories")
        }
    }

    private fun addTrack(context: Context, start: Long, end: Long, points: Int): Long =
        PositionTrackStore(context).use { store ->
            val id = store.startSession(start, null)
            repeat(points) { i ->
                store.add(
                    id,
                    PositionPoint(start + i * 5_000L, 48.0 + i * 0.001, 11.5 + i * 0.001, 5f, "gps", 600.0 + i, 1.2f, 45f)
                )
            }
            store.endSession(id, end)
            id
        }

    private fun stateRow(context: Context): String = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            """SELECT status||'|'||phase||'|'||migrated_bands||'|'||migrated_tracks||'|'||
               COALESCE(legacy_signature,'') FROM ${ActivityDatabase.STATE} WHERE id=1""",
            null
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else "" }
    }

    @Test
    fun cachedSignatureStaysStableAndInvalidatesOnSourceCorrectionCleanupAndNewTrack() {
        val context = isolated()
        try {
            val start = 1_700_000_000_000L
            addBand(context, "band-cache", start)
            addTrack(context, start + 10_000L, start + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)

            val initial = ActivityMigration.legacySignature(context)
            assertEquals(initial, ActivityMigration.legacySignature(context))
            val stateBefore = stateRow(context)
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals(1, loaded.entries.count { it.band != null })
            assertEquals("warm cached load must not rewrite migration state", stateBefore, stateRow(context))
            assertFalse(ActivityMigration.isStale(context))

            // A value correction from another connection must invalidate the cached signature immediately.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=245.0 WHERE device_id='band-cache' AND metric='activity_calories'"
                )
            }
            val refreshed = ActivityRepository.load(context)
            assertTrue(refreshed.fromDatabase)
            assertEquals(245.0, refreshed.entries.single { it.band?.sourceDeviceId == "band-cache" }.band?.calories ?: -1.0, 0.0)
            val corrected = ActivityMigration.legacySignature(context)
            assertNotEquals(initial, corrected)
            assertFalse(ActivityMigration.isStale(context))

            // A new track invalidates the cached track/main signature and triggers archive resync on load.
            addTrack(context, start + 2_000_000L, start + 2_500_000L, points = 2)
            assertTrue(ActivityMigration.isStale(context))
            assertNotEquals(corrected, ActivityMigration.legacySignature(context))
            val withTrack = ActivityRepository.load(context)
            assertTrue(withTrack.fromDatabase)
            assertEquals(2L, ActivityDatabase(context).use { helper ->
                helper.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}")
            })
            assertFalse(ActivityMigration.isStale(context))

            // Source cleanup invalidates the signature but the secured archive stays served and readable.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("DELETE FROM observations WHERE device_id='band-cache'")
            }
            assertTrue(ActivityMigration.isStale(context))
            val afterCleanup = ActivityRepository.load(context)
            assertTrue(afterCleanup.fromDatabase)
            assertTrue(afterCleanup.entries.any { it.band?.sourceDeviceId == "band-cache" })
            assertFalse(ActivityMigration.isStale(context))
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun absentAndEmptyTrackStoresKeepTheSameStableCachedSignature() {
        val absent = isolated()
        val empty = isolated()
        try {
            val start = 1_703_000_000_000L
            addBand(absent, "band-absent", start)
            addBand(empty, "band-empty", start)
            assertTrue(ActivityMigration.migrateAll(absent).complete)
            PositionTrackStore(empty).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(empty).complete)
            val absentSignature = ActivityMigration.legacySignature(absent)
            val emptySignature = ActivityMigration.legacySignature(empty)
            assertEquals(absentSignature.substringAfterLast('|'), emptySignature.substringAfterLast('|'))
            val absentState = stateRow(absent)
            val emptyState = stateRow(empty)
            repeat(5) {
                assertEquals(absentSignature, ActivityMigration.legacySignature(absent))
                assertEquals(emptySignature, ActivityMigration.legacySignature(empty))
            }
            assertTrue(ActivityRepository.load(absent).fromDatabase)
            assertTrue(ActivityRepository.load(empty).fromDatabase)
            assertEquals(absentState, stateRow(absent))
            assertEquals(emptyState, stateRow(empty))
            assertFalse(ActivityMigration.isStale(absent))
            assertFalse(ActivityMigration.isStale(empty))
        } finally {
            absent.cleanup()
            empty.cleanup()
        }
    }


    @Test
    fun profileLoadStaysBoundedToActiveBandsWhenArchiveSeriesGrows() {
        val context = isolated()
        try {
            val base = 1_704_500_000_000L
            val bandCount = 30
            repeat(bandCount) { index ->
                val start = base + index * 3_600_000L
                addBand(context, "profile-band", start, calories = 100.0 + index)
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val bandKeys = ActivityDatabase(context).use { helper ->
                val db = helper.writableDatabase
                val keys = ArrayList<String>()
                db.rawQuery("SELECT activity_key,start_ms,end_ms FROM ${ActivityDatabase.BAND} ORDER BY start_ms", null).use { c ->
                    while (c.moveToNext()) keys += c.getString(0)
                }
                db.beginTransaction()
                try {
                    val insert = db.compileStatement("""INSERT OR REPLACE INTO ${ActivityDatabase.SERIES}(
                        activity_key,metric,unit,measured_at_ms,value,source,device_id,sample_id,origin)
                        VALUES(?,?,?,?,?,?,?,?,?)""")
                    for ((index, key) in keys.withIndex()) {
                        for (offset in 0..1) {
                            insert.clearBindings()
                            insert.bindString(1, key); insert.bindString(2, "heart_rate")
                            insert.bindString(3, "bpm")
                            insert.bindLong(4, base + index * 3_600_000L + 60_000L + offset * 60_000L)
                            insert.bindDouble(5, 70.0 + offset * 10.0); insert.bindString(6, "FIT")
                            insert.bindString(7, "profile-band"); insert.bindString(8, "p-$index-$offset")
                            insert.bindString(9, "unified_band"); insert.executeInsert()
                        }
                    }
                    var offset = 0
                    while (offset < 100_000) {
                        val count = minOf(5_000, 100_000 - offset)
                        db.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT OR IGNORE INTO ${ActivityDatabase.SERIES}(
                                activity_key,metric,unit,measured_at_ms,value,source,device_id,sample_id,origin)
                            SELECT 'archive-' || ((i + $offset) % 1000),'heart_rate','bpm',
                                1700000000000 + (i + $offset) * 1000, 70.0 + ((i + $offset) % 30),
                                'FIT','archive-device','arch-' || (i + $offset), 'observation' FROM seq""")
                        offset += count
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                keys
            }
            assertEquals(bandCount, bandKeys.size)
            repeat(3) { ActivityRepository.load(context) }
            val times = ArrayList<Long>()
            var loaded = ActivityRepository.load(context)
            repeat(9) {
                val t0 = System.nanoTime()
                loaded = ActivityRepository.load(context)
                times += System.nanoTime() - t0
            }
            assertTrue(loaded.fromDatabase)
            assertEquals("all active bands must keep their profiles", bandCount, loaded.profilesByKey.size)
            assertEquals(bandKeys.toSet(), loaded.profilesByKey.keys)
            assertEquals("archived non-band series must not create profiles", 0, loaded.profilesByKey.keys.count { it.startsWith("archive-") })
            val sample = loaded.profilesByKey.getValue(bandKeys.first())
            assertTrue("profile values must be read for active bands", sample.heart.any { it.value >= 70.0 })
            val plan = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    """EXPLAIN QUERY PLAN SELECT activity_key,metric,measured_at_ms,value,origin
                       FROM ${ActivityDatabase.SERIES}
                       WHERE metric IN ('bpm','heart_rate','spo2','spo2_percent') AND activity_key IN (?,?)""",
                    arrayOf("a", "b")
                ).use { c -> buildList { while (c.moveToNext()) add(c.getString(3)) } }
            }
            assertTrue("profile query must search the activity index: $plan", plan.any { it.contains("SEARCH activity_series") })
            assertTrue("profile query must not sort the archive: $plan", plan.none { it.contains("TEMP B-TREE") })
            val p50 = times.sorted()[times.size / 2] / 1_000_000.0
            println(
                "ACTIVITY_PROFILE_BOUND_SCALE bands=$bandCount archiveSeries=100000 activityLoadP50Ms=${
                    "%.3f".format(java.util.Locale.ROOT, p50)
                } plan=${plan.joinToString(" | ")}"
            )
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun warmActivityListStaysFasterThanLegacyWithLargeMainDatabase() {
        val context = isolated()
        try {
            val start = System.currentTimeMillis() - 4_800_000L
            addBand(context, "band-scale", start)
            addTrack(context, start + 600_000L, start + 1_200_000L, points = 20)
            val bulk = 100_000
            val bulkSha = "e".repeat(64)
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val w = helper.writableDatabase
                w.beginTransaction()
                try {
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any>(bulkSha, 4096, "verified_fit/$bulkSha.fit", start, "test-decoder", "test-profile")
                    )
                    var offset = 0
                    while (offset < bulk) {
                        val count = minOf(5_000, bulk - offset)
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                            SELECT 'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, 70.0, 'bpm', 'scale-' || ($offset + i) FROM seq""")
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                            SELECT 'scale-' || ($offset + i),'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, '$bulkSha', i, 20, 3, 'PROFILE_VALID', 'test' FROM seq""")
                        offset += count
                    }
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            repeat(3) {
                legacyPort.read { false }
                ActivityRepository.load(context)
            }
            val legacyTimes = ArrayList<Long>()
            val databaseTimes = ArrayList<Long>()
            repeat(11) { sample ->
                if (sample % 2 == 0) {
                    var t0 = System.nanoTime()
                    legacyPort.read { false }
                    legacyTimes += System.nanoTime() - t0
                    t0 = System.nanoTime()
                    val loaded = ActivityRepository.load(context)
                    databaseTimes += System.nanoTime() - t0
                    assertTrue(loaded.fromDatabase)
                } else {
                    var t0 = System.nanoTime()
                    val loaded = ActivityRepository.load(context)
                    databaseTimes += System.nanoTime() - t0
                    assertTrue(loaded.fromDatabase)
                    t0 = System.nanoTime()
                    legacyPort.read { false }
                    legacyTimes += System.nanoTime() - t0
                }
            }
            val legacyMedian = legacyTimes.sorted()[legacyTimes.size / 2] / 1_000_000.0
            val databaseMedian = databaseTimes.sorted()[databaseTimes.size / 2] / 1_000_000.0
            println(
                "ACTIVITY_SIGNATURE_CACHE_SCALE bulkObservations=$bulk legacyMedianMs=${"%.3f".format(java.util.Locale.ROOT, legacyMedian)} " +
                    "databaseMedianMs=${"%.3f".format(java.util.Locale.ROOT, databaseMedian)}"
            )
            assertTrue(
                "warm Activity load ($databaseMedian ms) must not be slower than legacy ($legacyMedian ms) with 100k main rows",
                databaseMedian <= legacyMedian
            )
        } finally {
            context.cleanup()
        }
    }
}
