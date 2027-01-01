package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityBackup
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityKeys
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        @Volatile var failMainPathOnVerifier = false
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File {
            if (failMainPathOnVerifier && name == CirqaDatabase.DATABASE_NAME &&
                Thread.currentThread().name.contains("activity-source-verification")) {
                throw IllegalStateException("injected verifier path failure")
            }
            return File(root, name).also { it.parentFile?.mkdirs() }
        }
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

    private fun bandCalories(loaded: de.pulselibre.activities.ActivityLoadResult, device: String): Double =
        loaded.entries.single { it.band?.sourceDeviceId == device }.band?.calories ?: Double.NaN
    private fun storedBandCalories(context: Context, device: String): Double? =
        ActivityDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT calories FROM ${ActivityDatabase.BAND} WHERE source_device=? ORDER BY start_ms DESC LIMIT 1",
                arrayOf(device)
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getDouble(0) else null }
        }

    private fun triggerPendingBackground(context: Context, device: String, base: Long, value: Double) {
        assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 70, "synthetic" to true)))
        updateCalories(context, device, value)
        addBand(context, "$device-trigger", base + 3_600_000L, 64.0)
        assertTrue("source change must schedule a pending background check",
            ActivityRepository.load(context).sourceCheckPending)
    }


    private fun trackPoint(loaded: de.pulselibre.activities.ActivityLoadResult, trackId: Long): PositionPoint =
        loaded.pointsByKey.getValue(loaded.entries.first { it.track?.id == trackId }.key).first()

    private fun addUnifiedProfile(
        context: Context,
        device: String,
        start: Long,
        metric: String = "heart_rate",
        at: Long = start + 60_000L,
        value: Double = 140.0
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            db.execSQL(
                "INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band',?,?,?,?,?,?)",
                arrayOf<Any>(device, metric, at, value, if (metric == "heart_rate") "bpm" else "percent", if (metric == "heart_rate") 20 else 269)
            )
        }
    }

    private fun insertProfileBands(
        context: Context,
        count: Int,
        base: Long = 1_705_000_000_000L,
        missingIndex: Int = -1
    ): List<String> {
        val keys = ArrayList<String>()
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                val bandInsert = db.compileStatement("""INSERT INTO ${ActivityDatabase.BAND}(
                    activity_key,legacy_key,start_ms,duration_s,end_ms,extras_json,source_device,source_record,
                    completeness,updated_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?)""")
                val seriesInsert = db.compileStatement("""INSERT INTO ${ActivityDatabase.SERIES}(
                    activity_key,metric,unit,measured_at_ms,value,source,device_id,sample_id,origin)
                    VALUES(?,?,?,?,?,?,?,?,?)""")
                for (i in 0 until count) {
                    val start = base + i * 3_600_000L
                    val device = "band-prof-$i"
                    val record = "rec-$i"
                    val key = ActivityKeys.sourceKey(start, device, record)
                    keys += key
                    bandInsert.clearBindings()
                    bandInsert.bindString(1, key); bandInsert.bindString(2, ActivityKeys.legacyBandKey(start))
                    bandInsert.bindLong(3, start); bandInsert.bindDouble(4, 1800.0); bandInsert.bindLong(5, start + 1_800_000L)
                    bandInsert.bindString(6, "{}"); bandInsert.bindString(7, device); bandInsert.bindString(8, record)
                    bandInsert.bindString(9, "COMPLETE"); bandInsert.bindLong(10, System.currentTimeMillis())
                    bandInsert.executeInsert()
                    if (i != missingIndex) {
                        val metric = if (i % 2 == 0) "heart_rate" else "spo2_percent"
                        val unit = if (metric == "heart_rate") "bpm" else "percent"
                        val first = if (metric == "heart_rate") 110.0 + (i % 20) else 95.0
                        for (offset in 0..1) {
                            seriesInsert.clearBindings()
                            seriesInsert.bindString(1, key); seriesInsert.bindString(2, metric); seriesInsert.bindString(3, unit)
                            seriesInsert.bindLong(4, start + 60_000L + offset * 60_000L)
                            seriesInsert.bindDouble(5, first + offset); seriesInsert.bindString(6, "FIT")
                            seriesInsert.bindString(7, device); seriesInsert.bindString(8, "s-$i-$offset")
                            seriesInsert.bindString(9, "unified_band"); seriesInsert.executeInsert()
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return keys
    }

    private fun insertRawBand(
        context: Context,
        key: String,
        start: Long,
        device: String,
        record: String,
        series: List<Triple<String, String, Pair<Long, Double>>> = emptyList()
    ) {
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("""INSERT INTO ${ActivityDatabase.BAND}(
                    activity_key,legacy_key,start_ms,duration_s,end_ms,extras_json,source_device,source_record,
                    completeness,updated_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(key, ActivityKeys.legacyBandKey(start), start, 1800.0, start + 1_800_000L,
                        "{}", device, record, "COMPLETE", System.currentTimeMillis()))
                for ((metric, origin, tv) in series) {
                    val unit = when (metric) {
                        "heart_rate", "bpm" -> "bpm"
                        "spo2_percent", "spo2" -> "percent"
                        else -> "unit"
                    }
                    db.execSQL("""INSERT OR REPLACE INTO ${ActivityDatabase.SERIES}(
                        activity_key,metric,unit,measured_at_ms,value,source,device_id,sample_id,origin)
                        VALUES(?,?,?,?,?,?,?,?,?)""",
                        arrayOf<Any>(key, metric, unit, tv.first, tv.second, "FIT", device,
                            "raw-${tv.first}-$metric-$origin", origin))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun closeMonitorConnections() {
        val migrationClass = ActivityMigration::class.java
        val instance = try {
            migrationClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        } catch (_: Exception) { null }
        val monitorField = migrationClass.getDeclaredField("sourceMonitor").apply { isAccessible = true }
        val monitor = monitorField.get(
            if (java.lang.reflect.Modifier.isStatic(monitorField.modifiers)) null else instance
        ) ?: error("sourceMonitor not found")
        val entriesField = monitor.javaClass.getDeclaredField("entries").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val entries = entriesField.get(monitor) as Map<String, Any?>
        for (entry in entries.values.toList()) {
            val connectionField = entry!!.javaClass.getDeclaredField("connection").apply { isAccessible = true }
            (connectionField.get(entry) as SQLiteDatabase).close()
        }
    }

    private fun checkpointMain(context: Context) {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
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
        error("missing backup entry $entryName")
    }

    private fun backupArchiveStateCode(context: Context): JSONObject =
        zipLines(backupBytes(context), ActivityBackup.ENTRY).single { it.optString("kind") == "state" }

    private fun backupCanonicalValue(bytes: ByteArray, device: String, metric: String): Double? =
        zipLines(bytes, "canonical_observations.jsonl")
            .firstOrNull { it.getString("device_id") == device && it.getString("metric") == metric }
            ?.getDouble("value")

    private data class BackupAudit(val status: String, val error: String?, val consistent: Boolean, val detail: String)

    /** Streaming audit of the live-load backup: state must be COMPLETE+consistent or an honest PENDING marker. */
    private fun auditLiveBackup(bytes: ByteArray, devices: List<String>): BackupAudit {
        val sourceValues = HashMap<String, Double?>()
        var status: String? = null
        var error: String? = null
        var signaturePresent = false
        var bands = -1
        var tracks = -1
        val bandValues = HashMap<String, Double?>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            var entry = input.nextEntry
            while (entry != null) {
                if (entry.name == "canonical_observations.jsonl") {
                    val reader = input.bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (devices.any { line.contains("\"device_id\":\"$it\"") } &&
                            line.contains("\"metric\":\"activity_calories\"")) {
                            val obj = JSONObject(line)
                            val device = obj.getString("device_id")
                            if (device in devices) sourceValues[device] = if (obj.isNull("value")) null else obj.getDouble("value")
                        }
                    }
                } else if (entry.name == ActivityBackup.ENTRY) {
                    val reader = input.bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = JSONObject(line)
                        when (obj.optString("kind")) {
                            "state" -> {
                                status = obj.getString("status")
                                error = if (obj.isNull("error")) null else obj.getString("error")
                                signaturePresent = !obj.isNull("signature")
                                bands = obj.optInt("bands", -1)
                                tracks = obj.optInt("tracks", -1)
                            }
                            "band" -> {
                                val device = obj.optString("source_device")
                                if (device in devices) {
                                    bandValues[device] = if (obj.isNull("calories")) null else obj.optDouble("calories", Double.NaN)
                                }
                            }
                        }
                    }
                }
                input.closeEntry()
                entry = input.nextEntry
            }
        }
        val stateStatus = status ?: "missing"
        val consistent = if (stateStatus == "COMPLETE") {
            signaturePresent && bands > 0 && tracks > 0 && devices.all { device ->
                sourceValues.containsKey(device) && bandValues.containsKey(device) &&
                    sourceValues[device] == bandValues[device]
            }
        } else {
            stateStatus == "PENDING" && !signaturePresent && bands == 0 && tracks == 0 &&
                (error == ActivityMigration.BACKUP_SOURCE_CHECK_PENDING ||
                    error == ActivityMigration.BACKUP_SOURCE_CHECK_FAILED)
        }
        val detail = "state=$stateStatus error=$error signature=$signaturePresent bands=$bands tracks=$tracks " +
            "sourceValues=$sourceValues bandValues=$bandValues"
        return BackupAudit(stateStatus, error, consistent, detail)
    }

    private fun awaitLoadMatches(
        context: Context,
        timeoutMs: Long = 20_000L,
        what: String,
        predicate: (de.pulselibre.activities.ActivityLoadResult) -> Boolean,
    ): de.pulselibre.activities.ActivityLoadResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: de.pulselibre.activities.ActivityLoadResult? = null
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                last = ActivityRepository.load(context)
                lastError = null
                if (predicate(last)) return last
            } catch (t: Throwable) { lastError = t }
            Thread.sleep(60)
        }
        error("await failed ($what): last=$last error=$lastError")
    }

    private fun seedBulkObservations(context: Context, count: Int, startMs: Long) {
        val sha = "c".repeat(64)
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val w = helper.writableDatabase
            w.beginTransaction()
            try {
                w.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 4096, "verified_fit/$sha.fit", startMs, "review2-decoder", "review2-profile")
                )
                w.execSQL(
                    "INSERT OR IGNORE INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,completed_at_ms) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any>(sha, sha, "review2-decoder", "review2-profile", sha, count, startMs)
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
                        SELECT 'review2-bulk','heart_rate', $startMs + (i * 1000) + $offset, 70.0, 'bpm',
                               'review2-bulk-' || ($offset + i) FROM seq""")
                    w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $amount)
                        INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                        SELECT 'review2-bulk-' || ($offset + i),'review2-bulk','heart_rate', $startMs + (i * 1000) + $offset,
                               '$sha', i, 20, 3, 'PROFILE_VALID', 'review' FROM seq""")
                    offset += amount
                }
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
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

    private fun exportArchiveLines(context: Context): List<JSONObject> {
        val lines = ArrayList<String>()
        ActivityBackup.export(context) { lines += it }
        return lines.map { JSONObject(it) }
    }

    private fun backupArchiveLines(context: Context): List<JSONObject> {
        val bytes = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name == ActivityBackup.ENTRY) {
                    return input.readBytes().toString(Charsets.UTF_8)
                        .lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.toList()
                }
            }
        }
        error("activity archive missing in backup")
    }

    private fun archiveCopies(context: Context): List<List<JSONObject>> =
        listOf(exportArchiveLines(context), backupArchiveLines(context))

    private fun assertBandArchiveValue(context: Context, device: String, expectedCalories: Double?) {
        for (lines in archiveCopies(context)) {
            val bands = lines.filter { it.optString("kind") == "band" && it.optString("source_device") == device }
            assertEquals("one archived band for $device", 1, bands.size)
            if (expectedCalories == null) assertTrue("calories must be null", bands.single().isNull("calories"))
            else assertEquals(expectedCalories, bands.single().getDouble("calories"), 0.0)
        }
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
    fun warmListAndDetailStayFasterThanLegacyAcrossMainDatabaseSizes() {
        for (bulk in listOf(0, 20_000, 100_000, 300_000)) {
            val context = isolated()
            try {
                assertTrue("insufficient free space before $bulk fixture", context.root.usableSpace > 512L * 1024L * 1024L)
                val base = 1_804_000_000_000L
                repeat(30) { i ->
                    val start = base + i * 3_600_000L
                    addBand(context, "scale-band-$i", start, 100.0 + i)
                    addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
                }
                if (bulk > 0) {
                    val bulkSha = "e".repeat(64)
                    CirqaDatabase(context).use { helper ->
                        helper.ensureHistoricalStoreCopied()
                        val w = helper.writableDatabase
                        w.beginTransaction()
                        try {
                            w.execSQL(
                                "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                                arrayOf<Any>(bulkSha, 4096, "verified_fit/$bulkSha.fit", base, "test-decoder", "test-profile")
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
                }
                val coldSigStart = System.nanoTime()
                val coldSignature = ActivityMigration.legacySignature(context)
                val coldSigNs = System.nanoTime() - coldSigStart
                assertTrue(coldSignature.isNotEmpty())
                val migrationStart = System.nanoTime()
                val migrated = ActivityMigration.migrateAll(context)
                val migrationNs = System.nanoTime() - migrationStart
                assertTrue("migration failed for bulk=$bulk: ${migrated.lastError}", migrated.complete)

                val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
                fun timeLegacy(): Long {
                    val t0 = System.nanoTime()
                    val legacy = legacyPort.read { false }
                    PositionTrackStore(context).use { store ->
                        val entries = ActivityCatalog.merge(legacy.sessions, store.sessions(), System.currentTimeMillis())
                        for (entry in entries) entry.track?.let { store.points(it.id) }
                        assertEquals(30, entries.size)
                    }
                    return System.nanoTime() - t0
                }
                fun timeDatabase(): Long {
                    val t0 = System.nanoTime()
                    val stored = ActivityRepository.load(context)
                    assertTrue(stored.fromDatabase)
                    assertEquals(30, stored.entries.count { it.band != null })
                    assertEquals(600, stored.pointsByKey.values.sumOf { it.size })
                    return System.nanoTime() - t0
                }
                fun timeSignature(): Long {
                    val t0 = System.nanoTime()
                    assertTrue(ActivityMigration.legacySignature(context).isNotEmpty())
                    return System.nanoTime() - t0
                }
                repeat(3) { timeLegacy(); timeDatabase(); timeSignature() }
                val legacyTimes = ArrayList<Long>()
                val dbTimes = ArrayList<Long>()
                val sigTimes = ArrayList<Long>()
                repeat(11) { sample ->
                    if (sample % 2 == 0) {
                        legacyTimes += timeLegacy()
                        dbTimes += timeDatabase()
                        sigTimes += timeSignature()
                    } else {
                        sigTimes += timeSignature()
                        dbTimes += timeDatabase()
                        legacyTimes += timeLegacy()
                    }
                }
                fun stats(samples: List<Long>): String {
                    val sorted = samples.map { it / 1_000_000.0 }.sorted()
                    val median = sorted[sorted.size / 2]
                    val p95 = sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
                    val mean = sorted.average()
                    val sd = kotlin.math.sqrt(sorted.sumOf { (it - mean) * (it - mean) } / sorted.size)
                    return "median=${"%.3f".format(java.util.Locale.ROOT, median)}ms " +
                        "p95=${"%.3f".format(java.util.Locale.ROOT, p95)}ms " +
                        "max=${"%.3f".format(java.util.Locale.ROOT, sorted.last())}ms " +
                        "sd=${"%.3f".format(java.util.Locale.ROOT, sd)}ms"
                }
                val legacyMedian = legacyTimes.sorted()[legacyTimes.size / 2] / 1_000_000.0
                val dbMedian = dbTimes.sorted()[dbTimes.size / 2] / 1_000_000.0
                val dbBytes = File(CirqaDatabase(context).use { it.readableDatabase.path!! }).length()
                println(
                    "ACTIVITY_SCALE bulkObservations=$bulk dbBytes=$dbBytes " +
                        "coldSignatureMs=${"%.3f".format(java.util.Locale.ROOT, coldSigNs / 1_000_000.0)} " +
                        "migrationMs=${"%.3f".format(java.util.Locale.ROOT, migrationNs / 1_000_000.0)} " +
                        "legacyListAndPoints{${stats(legacyTimes)}} databaseListAndPoints{${stats(dbTimes)}} " +
                        "warmSignature{${stats(sigTimes)}} activities=30 points=600 samples=11"
                )
                assertTrue(
                    "warm database list+points at bulk=$bulk ($dbMedian ms) must not be slower than legacy ($legacyMedian ms)",
                    dbMedian <= legacyMedian
                )
            } finally {
                context.cleanup()
            }
        }
    }

    @Test
    fun readOnlyMonitorConnectionSemanticsDetectOtherConnectionCommitsAndRejectWrites() {
        val context = isolated()
        try {
            addBand(context, "band-semantics", 1_710_000_000_000L)
            val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path
            val monitor = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
            val writer = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                fun dataVersion(db: SQLiteDatabase): Long = db.rawQuery("PRAGMA data_version", null).use {
                    assertTrue(it.moveToFirst()); it.getLong(0)
                }
                var rejected = false
                try {
                    monitor.execSQL("UPDATE observations SET value=value+1 WHERE device_id='band-semantics'")
                } catch (_: Exception) {
                    rejected = true
                }
                assertTrue("OPEN_READONLY monitor connection must reject writes", rejected)

                val monitorBefore = dataVersion(monitor)
                val writerBefore = dataVersion(writer)
                writer.beginTransaction()
                try {
                    writer.execSQL("UPDATE observations SET value=999.0 WHERE device_id='band-semantics' AND metric='activity_calories'")
                } finally {
                    writer.endTransaction() // rollback
                }
                assertEquals("rollback must not change writer data_version", writerBefore, dataVersion(writer))
                assertEquals("rollback must not change monitor data_version", monitorBefore, dataVersion(monitor))

                writer.execSQL("UPDATE observations SET value=321.0 WHERE device_id='band-semantics' AND metric='activity_calories'")
                assertEquals("same-connection commit does not change its own data_version", writerBefore, dataVersion(writer))
                assertNotEquals("another connection sees the commit immediately", monitorBefore, dataVersion(monitor))
                val seen = writer.rawQuery(
                    "SELECT value FROM observations WHERE device_id='band-semantics' AND metric='activity_calories'", null
                ).use { it.moveToFirst(); it.getDouble(0) }
                assertEquals(321.0, seen, 0.0)
            } finally {
                monitor.close()
                writer.close()
            }
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheInvalidatesOnCommittedChangesWhileUncommittedAndRolledBackWritesStayInvisible() {
        val context = isolated()
        try {
            val start = 1_711_000_000_000L
            addBand(context, "band-tx", start, 120.0)
            val trackId = addTrack(context, start + 10_000L, start + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(context), "band-tx"), 0.0)

            val mainPath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path
            CirqaDatabase(context).use { helper ->
                val writer = helper.writableDatabase
                writer.beginTransaction()
                try {
                    writer.execSQL("UPDATE observations SET value=333.0 WHERE device_id='band-tx' AND metric='activity_calories'")
                    val during = ActivityRepository.load(context)
                    assertTrue("uncommitted write must keep archive readable", during.fromDatabase)
                    assertEquals("uncommitted write must stay invisible", 120.0, bandCalories(during, "band-tx"), 0.0)
                } finally {
                    writer.endTransaction() // rollback
                }
            }
            val afterRollback = ActivityRepository.load(context)
            assertEquals("rolled-back write must stay invisible", 120.0, bandCalories(afterRollback, "band-tx"), 0.0)
            SQLiteDatabase.openDatabase(mainPath, null, SQLiteDatabase.OPEN_READWRITE).use { writer ->
                writer.execSQL("UPDATE observations SET value=245.0 WHERE device_id='band-tx' AND metric='activity_calories'")
            }
            val afterRawCommit = ActivityRepository.load(context)
            assertTrue(afterRawCommit.fromDatabase)
            assertEquals("raw other-connection commit must be visible", 245.0, bandCalories(afterRawCommit, "band-tx"), 0.0)

            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=260.0 WHERE device_id='band-tx' AND metric='activity_calories'"
                )
            }
            val afterHelperCommit = ActivityRepository.load(context)
            assertEquals("helper-connection commit must be visible", 260.0, bandCalories(afterHelperCommit, "band-tx"), 0.0)

            val trackPath = context.getDatabasePath(PositionTrackStore.NAME).path
            SQLiteDatabase.openDatabase(trackPath, null, SQLiteDatabase.OPEN_READWRITE).use { writer ->
                writer.execSQL(
                    "UPDATE points SET altitude_m=123.5, speed_mps=7.5 WHERE session_id=? AND time_ms=?",
                    arrayOf<Any>(trackId, start + 10_000L)
                )
            }
            val correctedTrack = ActivityRepository.load(context)
            val correctedPoint = correctedTrack.entries.first { it.track?.id == trackId }.let {
                correctedTrack.pointsByKey.getValue(it.key).first()
            }
            assertEquals("track altitude correction must be visible", 123.5, correctedPoint.altitudeMeters!!, 0.001)
            assertEquals("track speed correction must be visible", 7.5f, correctedPoint.speedMps!!, 0.001f)
            assertEquals("track provider must stay unchanged", "gps", correctedPoint.provider)
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheInvalidatesOnLateImportCorrectionUnifiedSourceAndSourceDeletion() {
        val context = isolated()
        try {
            val start = 1_712_000_000_000L
            addBand(context, "band-a", start, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(1, ActivityRepository.load(context).entries.count { it.band != null })

            // Late import: a new source activity becomes visible on the next load without a manual migration call.
            addBand(context, "band-late", start + 3_600_000L, 180.0)
            val afterImport = ActivityRepository.load(context)
            assertTrue(afterImport.fromDatabase)
            assertEquals(setOf("band-a", "band-late"), afterImport.entries.mapNotNull { it.band?.sourceDeviceId }.toSet())
            assertEquals(180.0, bandCalories(afterImport, "band-late"), 0.0)

            // Unified projection change: profile appears, then corrected value is visible.
            addUnifiedProfile(context, "band-a", start, at = start + 60_000L, value = 140.0)
            val withProfile = ActivityRepository.load(context)
            val keyA = withProfile.entries.single { it.band?.sourceDeviceId == "band-a" }.key
            assertTrue("unified profile must appear after source change",
                withProfile.profilesByKey[keyA]?.heart?.any { it.value == 140.0 } == true)
            addUnifiedProfile(context, "band-a", start, at = start + 60_000L, value = 160.0)
            val correctedProfile = ActivityRepository.load(context)
            assertTrue("corrected unified profile value must be visible",
                correctedProfile.profilesByKey.getValue(keyA).heart.any { it.value == 160.0 })
            assertFalse("stale profile value must not be served",
                correctedProfile.profilesByKey.getValue(keyA).heart.any { it.value == 140.0 })

            // Deleting the unified source row removes it from the projection, but secured archive rows remain.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "DELETE FROM unified_measurements WHERE device_id='band-a' AND metric='heart_rate'"
                )
            }
            val afterUnifiedDelete = ActivityRepository.load(context)
            assertTrue(afterUnifiedDelete.fromDatabase)
            assertTrue(afterUnifiedDelete.profilesByKey.containsKey(keyA))

            // Deleting main source observations must not erase the archive; later reload must remain consistent.
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL("DELETE FROM observations WHERE device_id='band-late'")
            }
            val afterSourceDelete = ActivityRepository.load(context)
            assertTrue(afterSourceDelete.fromDatabase)
            assertTrue("secured late-import archive must survive source deletion",
                afterSourceDelete.entries.any { it.band?.sourceDeviceId == "band-late" })
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheInvalidatesAcrossBackupRestoreResetAndPostResetImport() {
        val context = isolated()
        try {
            val start = 1_713_000_000_000L
            addBand(context, "band-restore", start, 120.0)
            addTrack(context, start + 10_000L, start + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val original = ActivityRepository.load(context)
            assertEquals(120.0, bandCalories(original, "band-restore"), 0.0)
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=250.0 WHERE device_id='band-restore' AND metric='activity_calories'"
                )
            }
            assertEquals(250.0, bandCalories(ActivityRepository.load(context), "band-restore"), 0.0)

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            val restored = ActivityRepository.load(context)
            assertTrue(restored.fromDatabase)
            assertEquals("restore must serve restored content, not cached post-backup content",
                120.0, bandCalories(restored, "band-restore"), 0.0)
            assertEquals(1, restored.entries.count { it.track != null })

            DatabaseBackup.reset(context)
            val afterReset = ActivityRepository.load(context)
            assertFalse("reset must leave no complete archive", afterReset.fromDatabase)
            assertTrue("reset must not serve archived activities", afterReset.entries.isEmpty())
            assertTrue("reset must not serve archived profiles", afterReset.profilesByKey.isEmpty())

            val newStart = 1_714_000_000_000L
            addBand(context, "band-after-reset", newStart, 300.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val afterResetImport = ActivityRepository.load(context)
            assertTrue(afterResetImport.fromDatabase)
            assertEquals(setOf("band-after-reset"), afterResetImport.entries.mapNotNull { it.band?.sourceDeviceId }.toSet())
            assertEquals(300.0, bandCalories(afterResetImport, "band-after-reset"), 0.0)
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheInvalidatesWhenMainAndTrackDatabaseFilesAreRecreated() {
        val context = isolated()
        try {
            val start = 1_715_000_000_000L
            addBand(context, "band-file", start, 120.0)
            addTrack(context, start + 10_000L, start + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(context), "band-file"), 0.0)

            // Delete and recreate the main database at the same path while the monitor holds the old inode open.
            val mainPath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            listOf("", "-wal", "-shm", "-journal").forEach { File(mainPath.path + it).delete() }
            addBand(context, "band-file", start, 240.0)
            val replacedMain = ActivityRepository.load(context)
            assertTrue(replacedMain.fromDatabase)
            assertEquals("recreated main DB content must not be hidden", 240.0, bandCalories(replacedMain, "band-file"), 0.0)

            // Delete and recreate the track database with a different point count.
            val trackPath = context.getDatabasePath(PositionTrackStore.NAME)
            listOf("", "-wal", "-shm", "-journal").forEach { File(trackPath.path + it).delete() }
            val newTrackId = addTrack(context, start + 10_000L, start + 1_000_000L, points = 6)
            val replacedTrack = ActivityRepository.load(context)
            assertTrue(replacedTrack.fromDatabase)
            val entry = replacedTrack.entries.first { it.track?.id == newTrackId }
            assertEquals("recreated track DB content must not be hidden", 6, replacedTrack.pointsByKey.getValue(entry.key).size)
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheEvictsBoundedEntriesAndFallsBackToContentWhenMonitorConnectionIsBroken() {
        val contexts = ArrayList<IsolatedContext>()
        try {
            repeat(10) { index ->
                val context = isolated()
                contexts += context
                val start = 1_716_000_000_000L + index * 10_000_000L
                addBand(context, "band-evict-$index", start, 100.0 + index)
                assertTrue(ActivityMigration.migrateAll(context).complete)
                assertEquals(100.0 + index, bandCalories(ActivityRepository.load(context), "band-evict-$index"), 0.0)
            }
            // Revisit after cache/monitor eviction: content must still be exact.
            assertEquals(100.0, bandCalories(ActivityRepository.load(contexts.first()), "band-evict-0"), 0.0)
            assertEquals(109.0, bandCalories(ActivityRepository.load(contexts.last()), "band-evict-9"), 0.0)

            // Break the monitor's held read-only connection; the next load must fall back to a fresh read path.
            closeMonitorConnections()
            val first = contexts.first()
            val fallback = ActivityRepository.load(first)
            assertTrue("fallback load must still use the complete archive", fallback.fromDatabase)
            assertEquals(100.0, bandCalories(fallback, "band-evict-0"), 0.0)
            val recovered = ActivityRepository.load(first)
            assertTrue(recovered.fromDatabase)
            assertEquals(100.0, bandCalories(recovered, "band-evict-0"), 0.0)
            CirqaDatabase(first).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=211.0 WHERE device_id='band-evict-0' AND metric='activity_calories'"
                )
            }
            assertEquals(211.0, bandCalories(ActivityRepository.load(first), "band-evict-0"), 0.0)
        } finally {
            contexts.forEach { it.cleanup() }
        }
    }

    @Test
    fun profileQueryHandlesZeroOneBoundaryAndManyActiveBands() {
        for (count in listOf(0, 1, 400, 401, 850)) {
            val context = isolated()
            try {
                assertTrue("empty migration must complete", ActivityMigration.migrateAll(context).complete)
                val keys = insertProfileBands(context, count)
                val loaded = ActivityRepository.load(context)
                assertTrue("count=$count archive must be read", loaded.fromDatabase)
                assertEquals("count=$count entry count", count, loaded.entries.count { it.band != null })
                if (count == 0) {
                    assertTrue("no bands must yield no profiles", loaded.profilesByKey.isEmpty())
                } else {
                    assertEquals("count=$count profile key set", keys.toSet(), loaded.profilesByKey.keys)
                    assertEquals("count=$count profile coverage", count, loaded.profilesByKey.size)
                    assertTrue("count=$count profiles must carry values",
                        loaded.profilesByKey.values.all { it.heart.isNotEmpty() || it.oxygen.isNotEmpty() })
                }
            } finally {
                context.cleanup()
            }
        }
    }

    @Test
    fun profileQueryIgnoresForeignAndMissingSeriesAndKeepsAmbiguousActivitiesSeparate() {
        val context = isolated()
        try {
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val base = 1_706_000_000_000L
            val keys = insertProfileBands(context, 4, base, missingIndex = 3) // index 3 has no series
            val missingKey = keys[3]
            val withProfiles = keys.take(3).toSet()

            // Foreign series key with no BAND row must be ignored.
            ActivityDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    """INSERT INTO ${ActivityDatabase.SERIES}(
                        activity_key,metric,unit,measured_at_ms,value,source,device_id,sample_id,origin)
                        VALUES('archive-foreign','heart_rate','bpm',?,80.0,'FIT','foreign','foreign-1','observation')""",
                    arrayOf<Any>(base + 60_000L)
                )
            }

            // Two ambiguous activities at the same start time on different devices: each keeps its own profile.
            val start = base + 10_000_000L
            val keyA = ActivityKeys.sourceKey(start, "amb-device-a", "amb-a")
            val keyB = ActivityKeys.sourceKey(start, "amb-device-b", "amb-b")
            insertRawBand(context, keyA, start, "amb-device-a", "amb-a", listOf(
                Triple("heart_rate", "unified_band", (start + 60_000L) to 140.0),
                Triple("heart_rate", "observation", (start + 70_000L) to 80.0),
                Triple("spo2_percent", "unified_band", (start + 60_000L) to 96.0),
                Triple("spo2_percent", "observation", (start + 70_000L) to 88.0),
            ))
            insertRawBand(context, keyB, start, "amb-device-b", "amb-b", listOf(
                Triple("heart_rate", "observation", (start + 60_000L) to 110.0),
                Triple("spo2_percent", "observation", (start + 60_000L) to 92.0),
            ))

            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertFalse("missing profile must not be invented", loaded.profilesByKey.containsKey(missingKey))
            assertFalse("foreign series key must not produce a profile", loaded.profilesByKey.containsKey("archive-foreign"))
            assertEquals("only bands with qualified series get profiles",
                withProfiles + setOf(keyA, keyB), loaded.profilesByKey.keys)
            val profileA = loaded.profilesByKey.getValue(keyA)
            val profileB = loaded.profilesByKey.getValue(keyB)
            assertTrue("unified profile must win over observation fallback for A",
                profileA.heart.any { it.value == 140.0 } && profileA.heart.none { it.value == 80.0 })
            assertTrue("unified oxygen must win over observation fallback for A",
                profileA.oxygen.any { it.value == 96.0 } && profileA.oxygen.none { it.value == 88.0 })
            assertTrue("same-start other device must keep its own heart profile",
                profileB.heart.any { it.value == 110.0 } && profileB.heart.none { it.value == 140.0 })
            assertTrue("same-start other device must keep its own oxygen profile",
                profileB.oxygen.any { it.value == 92.0 } && profileB.oxygen.none { it.value == 96.0 })
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun concurrentWritesAndLoadsDoNotLeavePermanentlyStaleContent() {
        val context = isolated()
        try {
            val start = 1_718_000_000_000L
            addBand(context, "band-race", start, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(context), "band-race"), 0.0)

            val mainPath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path
            val failure = AtomicReference<Throwable?>()
            val done = AtomicBoolean(false)
            SQLiteDatabase.openDatabase(mainPath, null, SQLiteDatabase.OPEN_READWRITE).use { writer ->
                val thread = Thread {
                    try {
                        for (i in 0 until 12) {
                            writer.execSQL(
                                "UPDATE observations SET value=? WHERE device_id='band-race' AND metric='activity_calories'",
                                arrayOf<Any>(300.0 + i)
                            )
                            Thread.sleep(4)
                        }
                    } catch (t: Throwable) {
                        failure.set(t)
                    } finally {
                        done.set(true)
                    }
                }
                thread.start()
                var reads = 0
                while (!done.get() && reads < 300) {
                    val loaded = ActivityRepository.load(context)
                    val calories = loaded.entries.firstOrNull { it.band?.sourceDeviceId == "band-race" }?.band?.calories
                    if (calories != null) {
                        assertTrue("concurrent load must return a valid committed value, got $calories",
                            calories in setOf(120.0) || calories >= 300.0)
                    }
                    reads++
                }
                thread.join(10_000)
                assertFalse("writer did not finish", thread.isAlive)
                assertTrue("writer failure: ${failure.get()}", failure.get() == null)
            }
            val final = ActivityRepository.load(context)
            assertTrue(final.fromDatabase)
            assertEquals("final committed value must be visible", 311.0, bandCalories(final, "band-race"), 0.0)
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun cacheInvalidatesWhenDatabaseFilesAreOverwrittenInPlaceAtSamePath() {
        val ctxA = isolated()
        val ctxB = isolated()
        try {
            val base = 1_719_000_000_000L
            addBand(ctxA, "overwrite-band", base, 120.0)
            val trackIdA = addTrack(ctxA, base + 10_000L, base + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(ctxA), "overwrite-band"), 0.0)

            // Build a different valid main DB with the same fixture shape but changed visible content.
            addBand(ctxB, "overwrite-band", base, 333.0)
            CirqaDatabase(ctxB).use { db ->
                db.ensureHistoricalStoreCopied()
                db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
            val bMain = ctxB.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val replacementMain = bMain.readBytes()
            val bValue = SQLiteDatabase.openDatabase(bMain.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT value FROM observations WHERE device_id='overwrite-band' AND metric='activity_calories'", null)
                    .use { it.moveToFirst(); it.getDouble(0) }
            }
            assertEquals("replacement fixture must contain the new value", 333.0, bValue, 0.0)
            val aMain = ctxA.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            listOf("-wal", "-shm", "-journal").forEach { File(aMain.path + it).delete() }
            FileOutputStream(aMain, false).use { it.write(replacementMain) }

            val afterMainOverwrite = ActivityRepository.load(ctxA)
            assertTrue("overwritten main DB archive must still be readable", afterMainOverwrite.fromDatabase)
            assertEquals("same-inode main DB overwrite must be detected by content",
                333.0, bandCalories(afterMainOverwrite, "overwrite-band"), 0.0)

            // Build a different valid track DB with same track id/times but changed coordinates and swap it in place.
            val trackIdB = PositionTrackStore(ctxB).use { store ->
                val id = store.startSession(base + 10_000L, null)
                repeat(4) { i ->
                    store.add(id, PositionPoint(base + 10_000L + i * 5_000L, 49.0 + i * 0.001, 12.5 + i * 0.001, 5f, "gps", 600.0 + i, 1.2f, 45f))
                }
                store.endSession(id, base + 1_000_000L)
                id
            }
            assertEquals(trackIdA, trackIdB)
            val bTrack = ctxB.getDatabasePath(PositionTrackStore.NAME)
            val replacementTrack = bTrack.readBytes()
            val aTrack = ctxA.getDatabasePath(PositionTrackStore.NAME)
            listOf("-wal", "-shm", "-journal").forEach { File(aTrack.path + it).delete() }
            FileOutputStream(aTrack, false).use { it.write(replacementTrack) }

            val afterTrackOverwrite = ActivityRepository.load(ctxA)
            assertTrue("overwritten track DB archive must still be readable", afterTrackOverwrite.fromDatabase)
            val point = trackPoint(afterTrackOverwrite, trackIdA)
            assertEquals("same-inode track DB overwrite must be detected by content",
                49.0, point.latitude, 0.00001)
        } finally {
            ctxA.cleanup()
            ctxB.cleanup()
        }
    }

    @Test
    fun collisionActivityValueSwapUpdatesDisplayArchiveAndBackup() {
        val context = isolated()
        try {
            val base = 1_827_000_000_000L
            addBand(context, "swap-value-a", base, 120.0)
            addBand(context, "swap-value-b", base + 3_600_000L, 240.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals(120.0, bandCalories(ActivityRepository.load(context), "swap-value-a"), 0.0)

            CirqaDatabase(context).use { helper ->
                val w = helper.writableDatabase
                w.beginTransaction()
                try {
                    w.execSQL("UPDATE observations SET value=CASE WHEN device_id='swap-value-a' THEN 240.0 ELSE 120.0 END " +
                        "WHERE device_id IN ('swap-value-a','swap-value-b') AND metric='activity_calories'")
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals("swapped value A", 240.0, bandCalories(loaded, "swap-value-a"), 0.0)
            assertEquals("swapped value B", 120.0, bandCalories(loaded, "swap-value-b"), 0.0)
            assertBandArchiveValue(context, "swap-value-a", 240.0)
            assertBandArchiveValue(context, "swap-value-b", 120.0)
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun collisionActivityTimestampSwapUpdatesArchiveAndBackup() {
        val context = isolated()
        try {
            val base = 1_828_000_000_000L
            addBand(context, "swap-time-a", base, 120.0)
            addBand(context, "swap-time-b", base + 3_600_000L, 240.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            CirqaDatabase(context).use { helper ->
                val w = helper.writableDatabase
                w.beginTransaction()
                try {
                    w.execSQL("UPDATE observations SET measured_at_ms=CASE WHEN device_id='swap-time-a' THEN ${base + 3_600_000L} ELSE $base END " +
                        "WHERE device_id IN ('swap-time-a','swap-time-b') AND metric IN ('activity_duration','activity_calories')")
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertTrue("corrected source session A must be archived/displayed",
                loaded.entries.any { it.band?.let { band -> band.sourceDeviceId == "swap-time-a" && band.startMs == base + 3_600_000L } == true })
            assertTrue("corrected source session B must be archived/displayed",
                loaded.entries.any { it.band?.let { band -> band.sourceDeviceId == "swap-time-b" && band.startMs == base } == true })
            for (lines in archiveCopies(context)) {
                assertTrue(lines.any { it.optString("kind") == "band" && it.optString("source_device") == "swap-time-a" && it.getLong("start_ms") == base + 3_600_000L })
                assertTrue(lines.any { it.optString("kind") == "band" && it.optString("source_device") == "swap-time-b" && it.getLong("start_ms") == base })
            }
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun collisionEqualLengthProviderAndLabelSwapUpdatesArchiveAndBackup() {
        val context = isolated()
        try {
            val base = 1_829_000_000_000L
            val trackId = PositionTrackStore(context).use { store ->
                val id = store.startSession(base, "Alpha")
                store.add(id, PositionPoint(base + 1_000L, 48.0, 11.5, 5f, "gps-aa", 600.0, 1.2f, 45f))
                store.add(id, PositionPoint(base + 2_000L, 48.1, 11.6, 5f, "gps-bb", 601.0, 1.2f, 45f))
                store.endSession(id, base + 60_000L)
                id
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            SQLiteDatabase.openDatabase(context.getDatabasePath(PositionTrackStore.NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { w ->
                w.beginTransaction()
                try {
                    w.execSQL("UPDATE points SET provider=CASE WHEN provider='gps-aa' THEN 'gps-bb' ELSE 'gps-aa' END WHERE session_id=? AND provider IN ('gps-aa','gps-bb')", arrayOf<Any>(trackId))
                    w.execSQL("UPDATE sessions SET label='Bravo' WHERE id=?", arrayOf<Any>(trackId))
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals("swapped label", "Bravo", loaded.entries.first { it.track?.id == trackId }.track?.label)
            val points = loaded.pointsByKey.getValue(loaded.entries.first { it.track?.id == trackId }.key)
            assertEquals("swapped provider first", "gps-bb", points.first().provider)
            assertEquals("swapped provider second", "gps-aa", points.last().provider)
            for (lines in archiveCopies(context)) {
                assertEquals("Bravo", lines.single { it.optString("kind") == "track" && it.getLong("id") == trackId }.getString("label"))
                val providers = lines.filter { it.optString("kind") == "point" && it.getLong("track") == trackId }
                    .sortedBy { it.getLong("t") }.map { it.getString("prov") }
                assertEquals(listOf("gps-bb", "gps-aa"), providers)
            }
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun collisionMetricUnitChangeUpdatesArchiveAndBackup() {
        val context = isolated()
        try {
            val base = 1_830_000_000_000L
            addBand(context, "metric-change", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val initial = ActivityRepository.load(context)
            assertTrue(initial.fromDatabase)
            assertEquals(120.0, bandCalories(initial, "metric-change"), 0.0)

            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET metric='activity_distance', value=4200.0, unit='m' WHERE device_id='metric-change' AND metric='activity_calories'"
                )
            }
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val band = loaded.entries.single { it.band?.sourceDeviceId == "metric-change" }.band!!
            assertTrue("calories must be cleared when source row becomes distance", band.calories == null)
            assertEquals(4200.0, band.distanceMeters ?: Double.NaN, 0.0)
            assertBandArchiveValue(context, "metric-change", null)
            val key = loaded.entries.single { it.band?.sourceDeviceId == "metric-change" }.key
            for (lines in archiveCopies(context)) {
                val bandLine = lines.single { it.optString("kind") == "band" && it.optString("source_device") == "metric-change" }
                assertTrue("archived band calories must be cleared", bandLine.isNull("calories"))
                assertEquals(4200.0, bandLine.getDouble("distance_m"), 0.0)
                val series = lines.filter { it.optString("kind") == "series" && it.optString("activity") == key }
                assertTrue("distance series must be archived", series.any { it.getString("metric") == "activity_distance" && it.getDouble("v") == 4200.0 })
            }
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun collisionDatabaseFileExchangeAndInPlaceOverwriteUpdateArchiveAndBackup() {
        val ctxA = isolated()
        val ctxB = isolated()
        val ctxC = isolated()
        val ctxD = isolated()
        try {
            val base = 1_831_000_000_000L
            addBand(ctxA, "file-swap-a", base, 120.0)
            addBand(ctxA, "file-swap-b", base + 3_600_000L, 240.0)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertTrue(ActivityRepository.load(ctxA).fromDatabase)

            addBand(ctxB, "file-swap-a", base, 240.0)
            addBand(ctxB, "file-swap-b", base + 3_600_000L, 120.0)
            checkpointMain(ctxB)
            val mainA = ctxA.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            listOf("-wal", "-shm", "-journal").forEach { File(mainA.path + it).delete() }
            val incoming = File(mainA.parentFile, "replacement-main.db")
            incoming.writeBytes(ctxB.getDatabasePath(CirqaDatabase.DATABASE_NAME).readBytes())
            check(incoming.renameTo(mainA)) { "atomic replacement failed" }
            val afterSwap = ActivityRepository.load(ctxA)
            assertEquals(240.0, bandCalories(afterSwap, "file-swap-a"), 0.0)
            assertEquals(120.0, bandCalories(afterSwap, "file-swap-b"), 0.0)
            assertBandArchiveValue(ctxA, "file-swap-a", 240.0)
            assertBandArchiveValue(ctxA, "file-swap-b", 120.0)

            // Same-path same-inode copy-over with different values.
            addBand(ctxC, "copy-swap-a", base, 120.0)
            addBand(ctxC, "copy-swap-b", base + 3_600_000L, 240.0)
            assertTrue(ActivityMigration.migrateAll(ctxC).complete)
            assertTrue(ActivityRepository.load(ctxC).fromDatabase)
            addBand(ctxD, "copy-swap-a", base, 400.0)
            addBand(ctxD, "copy-swap-b", base + 3_600_000L, 500.0)
            checkpointMain(ctxD)
            val mainC = ctxC.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            listOf("-wal", "-shm", "-journal").forEach { File(mainC.path + it).delete() }
            FileOutputStream(mainC, false).use { it.write(ctxD.getDatabasePath(CirqaDatabase.DATABASE_NAME).readBytes()) }
            val afterOverwrite = ActivityRepository.load(ctxC)
            assertEquals(400.0, bandCalories(afterOverwrite, "copy-swap-a"), 0.0)
            assertEquals(500.0, bandCalories(afterOverwrite, "copy-swap-b"), 0.0)
            assertBandArchiveValue(ctxC, "copy-swap-a", 400.0)
            assertBandArchiveValue(ctxC, "copy-swap-b", 500.0)
        } finally {
            ctxA.cleanup(); ctxB.cleanup(); ctxC.cleanup(); ctxD.cleanup()
        }
    }

    @Test
    fun liveCommitsInvalidateCacheAndMeasureRehashCostWithoutBlockingLiveWrites() {
        val context = isolated()
        try {
            val base = 1_832_000_000_000L
            repeat(30) { i ->
                val start = base + i * 3_600_000L
                addBand(context, "live-scale-$i", start, 100.0 + i)
                addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
            }
            val bulk = 20_000
            val bulkSha = "d".repeat(64)
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val w = helper.writableDatabase
                w.beginTransaction()
                try {
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any>(bulkSha, 4096, "verified_fit/$bulkSha.fit", base, "test-decoder", "test-profile")
                    )
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,completed_at_ms) VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any>(bulkSha, bulkSha, "test-decoder", "test-profile", bulkSha, bulk, base)
                    )
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                        arrayOf<Any>(bulkSha, bulkSha)
                    )
                    var offset = 0
                    while (offset < bulk) {
                        val count = minOf(5_000, bulk - offset)
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                            SELECT 'live-bulk','heart_rate', 1000000 + (i * 1000) + $offset, 70.0, 'bpm', 'live-bulk-' || ($offset + i) FROM seq""")
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                            SELECT 'live-bulk-' || ($offset + i),'live-bulk','heart_rate', 1000000 + (i * 1000) + $offset, '$bulkSha', i, 20, 3, 'PROFILE_VALID', 'test' FROM seq""")
                        offset += count
                    }
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            val log = CirqaLocalLog(context)
            val warmTimes = ArrayList<Long>()
            repeat(3) {
                val t0 = System.nanoTime(); assertTrue(ActivityMigration.legacySignature(context).startsWith("v4:")); warmTimes += System.nanoTime() - t0
            }
            assertTrue(log.append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true)))
            val rehashStart = System.nanoTime()
            val rehashed = ActivityMigration.legacySignature(context)
            val rehashNs = System.nanoTime() - rehashStart
            assertTrue(rehashed.startsWith("v4:"))

            val stop = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>()
            val appended = AtomicInteger(0)
            val appendNs = ArrayList<Long>()
            val writer = Thread {
                try {
                    val liveLog = CirqaLocalLog(context)
                    var i = 0
                    while (!stop.get() && i < 30) {
                        val t0 = System.nanoTime()
                        if (liveLog.append("reading", mapOf("service" to 6, "bpm" to 70 + i % 20, "synthetic" to true, "live" to i))) {
                            appendNs += System.nanoTime() - t0
                            appended.incrementAndGet()
                        }
                        i++
                        Thread.sleep(15)
                    }
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            writer.start()
            val loadTimes = ArrayList<Long>()
            repeat(3) {
                val t0 = System.nanoTime()
                val loaded = ActivityRepository.load(context)
                loadTimes += System.nanoTime() - t0
                assertTrue(loaded.fromDatabase)
                Thread.sleep(20)
            }
            stop.set(true)
            writer.join(10_000)
            assertFalse("live writer must finish", writer.isAlive)
            assertTrue("live writer failed: ${failure.get()}", failure.get() == null)
            assertTrue("live writes must persist during Activity rehash", appended.get() > 0)
            CirqaDatabase(context).use { db ->
                assertTrue("all live rows must persist",
                    db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'") >= appended.get().toLong())
            }
            fun ms(ns: Long) = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
            println(
                "ACTIVITY_HASH_LIVE extraObservations=$bulk extraProvenance=$bulk warmSignatureMedianMs=${ms(warmTimes.sorted()[warmTimes.size / 2])} " +
                    "rehashAfterLiveCommitMs=${ms(rehashNs)} loadTimesMs=${loadTimes.map { ms(it) }} " +
                    "liveAppends=${appended.get()} liveAppendMedianMs=${ms(appendNs.sorted().let { if (it.isEmpty()) 0L else it[it.size / 2] })} " +
                    "liveAppendMaxMs=${ms(appendNs.maxOrNull() ?: 0L)} scope=synthetic_no_hardware"
            )
        } finally {
            context.cleanup()
        }
    }

    private fun awaitLoadMatches(
        context: Context,
        timeoutMs: Long = 12_000L,
        predicate: (de.pulselibre.activities.ActivityLoadResult) -> Boolean,
    ): de.pulselibre.activities.ActivityLoadResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ActivityRepository.load(context)
        while (System.currentTimeMillis() < deadline) {
            if (predicate(last)) return last
            Thread.sleep(80)
            last = ActivityRepository.load(context)
        }
        assertTrue("condition not reached within ${timeoutMs}ms; last pending=${last.sourceCheckPending} " +
            "calories=${last.entries.mapNotNull { it.band?.let { b -> b.sourceDeviceId + "=" + b.calories } }}",
            predicate(last))
        return last
    }

    private fun awaitNoPending(context: Context, timeoutMs: Long = 12_000L): de.pulselibre.activities.ActivityLoadResult =
        awaitLoadMatches(context, timeoutMs) { !it.sourceCheckPending }

    @Test
    fun liveOnlyCommitsDeferFullRehashAndStayVisiblyPendingUntilBoundedRecheck() {
        val context = isolated()
        val events = java.util.Collections.synchronizedList(ArrayList<de.pulselibre.activities.ActivityMigration.VerificationEvent>())
        try {
            val base = 1_833_000_000_000L
            addBand(context, "defer-live", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            ActivityMigration.VerificationProbe.listener = { events += it }
            val log = CirqaLocalLog(context)
            assertTrue(log.append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true)))

            val first = ActivityRepository.load(context)
            assertTrue("live-only commit must still serve the complete archive", first.fromDatabase)
            assertTrue("live-only check must be visibly pending, not falsely fresh", first.sourceCheckPending)
            assertEquals(120.0, bandCalories(first, "defer-live"), 0.0)
            assertEquals("no synchronous full main hash for live-only commit",
                0, events.count { it.mainHashed && it.trigger != "background_recheck" && !it.pending })
            assertTrue("pending source check must be visible as non-complete migration status", first.migration.pending)
            val deferred = events.filter { it.trigger == "deferred_live_only" }
            assertEquals("deferral must be emitted once per pending episode", 1, deferred.size)
            assertTrue("deferral event must be marked pending", deferred.single().pending)

            val again = ActivityRepository.load(context)
            assertTrue("pending state must stay visible across repeated loads", again.sourceCheckPending)
            assertEquals("repeated loads during pending must not schedule duplicate deferrals",
                1, events.count { it.trigger == "deferred_live_only" })

            val settled = awaitNoPending(context, 10_000L)
            assertEquals(120.0, bandCalories(settled, "defer-live"), 0.0)
            val rechecks = events.count { it.trigger == "background_recheck" && it.mainHashed && !it.pending }
            assertTrue("background recheck must perform the deferred full hash; events=$events", rechecks >= 1)
            assertBandArchiveValue(context, "defer-live", 120.0)
        } finally {
            ActivityMigration.VerificationProbe.listener = null
            context.cleanup()
        }
    }

    @Test
    fun relevantInsertDuringLiveLoadIsDeferredAndUnknownUpdateIsBoundedButNotLost() {
        val context = isolated()
        val events = java.util.Collections.synchronizedList(ArrayList<de.pulselibre.activities.ActivityMigration.VerificationEvent>())
        try {
            val base = 1_834_000_000_000L
            addBand(context, "reinsert-base", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            ActivityMigration.VerificationProbe.listener = { events += it }

            val log = CirqaLocalLog(context)
            assertTrue(log.append("reading", mapOf("service" to 6, "bpm" to 72, "synthetic" to true)))
            addBand(context, "reinsert-new", base + 3_600_000L, 222.0)

            val insertStart = System.nanoTime()
            val immediate = ActivityRepository.load(context)
            assertTrue(immediate.fromDatabase)
            assertTrue("relevant insert concurrent with live commits must stay visibly pending",
                immediate.sourceCheckPending)
            assertTrue("pending source check must be visible as non-complete migration status",
                immediate.migration.pending)
            assertFalse("pending archive must not pretend the new activity is already present",
                immediate.entries.any { it.band?.sourceDeviceId == "reinsert-new" })
            assertTrue("relevant insert must schedule an immediate background hash",
                events.any { it.trigger == "deferred_live_relevant_insert" && it.pending })
            val inserted = awaitLoadMatches(context, 12_000L) {
                !it.sourceCheckPending && it.entries.any { e -> e.band?.sourceDeviceId == "reinsert-new" && e.band.calories == 222.0 }
            }
            assertEquals(222.0, bandCalories(inserted, "reinsert-new"), 0.0)
            assertTrue("relevant insert background hash must run",
                events.any { it.trigger == "background_recheck" && it.mainHashed && !it.pending })
            assertTrue("inserted activity must be present in archive export",
                exportArchiveLines(context).any { it.optString("kind") == "band" &&
                    it.optString("source_device") == "reinsert-new" && it.optDouble("calories", Double.NaN) == 222.0 })
            val insertLatencyMs = (System.nanoTime() - insertStart) / 1_000_000L
            assertTrue("relevant insert must update within the bound, took ${insertLatencyMs}ms", insertLatencyMs <= 11_000L)

            // An unclassified UPDATE concurrent with a live commit cannot be distinguished by row-insert markers;
            // it must stay visibly pending and be corrected by the bounded background verification (not lost).
            assertTrue(log.append("reading", mapOf("service" to 6, "bpm" to 73, "synthetic" to true)))
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=333.0 WHERE device_id='reinsert-new' AND metric='activity_calories'"
                )
            }
            val pending = ActivityRepository.load(context)
            assertTrue(pending.fromDatabase)
            assertTrue("unknown concurrent update must stay visibly pending", pending.sourceCheckPending)
            assertEquals("old verified value may be shown only while visibly pending",
                222.0, bandCalories(pending, "reinsert-new"), 0.0)
            val started = System.currentTimeMillis()
            val corrected = awaitLoadMatches(context, 12_000L) {
                !it.sourceCheckPending && it.entries.any { e -> e.band?.sourceDeviceId == "reinsert-new" && e.band.calories == 333.0 }
            }
            val elapsedMs = System.currentTimeMillis() - started
            assertTrue("bounded background update should complete within the documented window, took ${elapsedMs}ms",
                elapsedMs in 0..11_000L)
            assertEquals(333.0, bandCalories(corrected, "reinsert-new"), 0.0)
            assertBandArchiveValue(context, "reinsert-new", 333.0)
        } finally {
            ActivityMigration.VerificationProbe.listener = null
            context.cleanup()
        }
    }

    @Test
    fun pendingLiveCheckSurvivesRestartAbortRestoreResetAndFileExchangeWithoutHidingData() {
        val ctxA = isolated()
        val ctxB = isolated()
        val base = 1_835_000_000_000L
        try {
            addBand(ctxA, "lifecycle-pending", base, 120.0)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertTrue(ActivityRepository.load(ctxA).fromDatabase)
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(ctxA, it) }.toByteArray()
            val warmedAfterBackup = ActivityRepository.load(ctxA)
            assertTrue(warmedAfterBackup.fromDatabase)
            assertFalse("warm load after backup must verify/settle before pending test",
                warmedAfterBackup.sourceCheckPending)

            // Enter the deferred live-only state, then apply an unclassified UPDATE in the same file.
            assertTrue(CirqaLocalLog(ctxA).append("reading", mapOf("service" to 6, "bpm" to 74, "synthetic" to true)))
            val pending = ActivityRepository.load(ctxA)
            assertTrue(pending.sourceCheckPending)
            assertEquals(120.0, bandCalories(pending, "lifecycle-pending"), 0.0)
            CirqaDatabase(ctxA).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=250.0 WHERE device_id='lifecycle-pending' AND metric='activity_calories'"
                )
            }
            val stillPending = ActivityRepository.load(ctxA)
            assertTrue("pending state must remain explicit while verification is outstanding", stillPending.sourceCheckPending)

            // Simulate a process abort/restart while pending: in-memory monitor/cache/pending are lost; cold load
            // must re-hash the source and not serve the stale archive permanently.
            ActivityMigration.resetCachesForTest()
            val restarted = ActivityRepository.load(ctxA)
            assertFalse("restart must settle with an exact verified state", restarted.sourceCheckPending)
            assertEquals("restart must surface the concurrent correction", 250.0, bandCalories(restarted, "lifecycle-pending"), 0.0)
            assertBandArchiveValue(ctxA, "lifecycle-pending", 250.0)

            // Restore must still win over the cached post-update value.
            DatabaseBackup.prepareRestore(ctxA, ByteArrayInputStream(backup)).use { plan -> DatabaseBackup.restore(ctxA, plan) }
            val restored = awaitLoadMatches(ctxA, 12_000L) { result ->
                !result.sourceCheckPending &&
                    result.entries.any { it.band?.sourceDeviceId == "lifecycle-pending" && it.band.calories == 120.0 }
            }
            assertTrue(restored.fromDatabase)
            assertBandArchiveValue(ctxA, "lifecycle-pending", 120.0)

            // Reset while a live-only deferral is pending must leave no archive and must not be undone by the task.
            assertTrue(CirqaLocalLog(ctxA).append("reading", mapOf("service" to 6, "bpm" to 75, "synthetic" to true)))
            assertTrue(ActivityRepository.load(ctxA).sourceCheckPending || ActivityRepository.load(ctxA).fromDatabase)
            DatabaseBackup.reset(ctxA)
            val afterReset = ActivityRepository.load(ctxA)
            assertFalse("reset must not be masked by pending cache state", afterReset.fromDatabase)
            assertTrue(afterReset.entries.isEmpty())
            Thread.sleep(2_300L)
            val afterResetSettled = ActivityRepository.load(ctxA)
            assertFalse("pending task must not resurrect a reset archive", afterResetSettled.fromDatabase)
            ActivityMigration.resetCachesForTest()

            // New import after reset + file exchange while pending must detect a replaced main database immediately.
            val newBase = base + 7_200_000L
            addBand(ctxA, "lifecycle-after-reset", newBase, 300.0)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertEquals(300.0, bandCalories(ActivityRepository.load(ctxA), "lifecycle-after-reset"), 0.0)

            addBand(ctxA, "exchange-band", base + 14_400_000L, 120.0)
            assertTrue(ActivityMigration.migrateAll(ctxA).complete)
            assertTrue(ActivityRepository.load(ctxA).fromDatabase)
            assertTrue(CirqaLocalLog(ctxA).append("reading", mapOf("service" to 6, "bpm" to 76, "synthetic" to true)))
            assertTrue(ActivityRepository.load(ctxA).sourceCheckPending)

            addBand(ctxB, "exchange-band", base + 14_400_000L, 444.0)
            checkpointMain(ctxB)
            val mainA = ctxA.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            listOf("-wal", "-shm", "-journal").forEach { File(mainA.path + it).delete() }
            val incoming = File(mainA.parentFile, "replacement-pending-main.db")
            incoming.writeBytes(ctxB.getDatabasePath(CirqaDatabase.DATABASE_NAME).readBytes())
            check(incoming.renameTo(mainA)) { "atomic replacement failed" }
            val exchanged = ActivityRepository.load(ctxA)
            assertFalse("file replacement must not be hidden behind pending live state", exchanged.sourceCheckPending)
            assertEquals(444.0, bandCalories(exchanged, "exchange-band"), 0.0)
            assertBandArchiveValue(ctxA, "exchange-band", 444.0)
        } finally {
            ActivityMigration.VerificationProbe.listener = null
            ActivityMigration.resetCachesForTest()
            ctxA.cleanup()
            ctxB.cleanup()
        }
    }

    private fun resetCachesForTestReflect() {
        try {
            val method = ActivityMigration::class.java.methods.firstOrNull { it.name == "resetCachesForTest" }
            method?.invoke(ActivityMigration)
        } catch (_: Exception) { }
    }

    private fun commitFitActivity(
        context: Context,
        sha: String,
        startMs: Long,
        device: String,
        calories: Double,
    ): Int {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        fun add(metric: FitHistoricalObservations.Metric, at: Long, value: Double, ordinal: Int,
                message: Int, field: Int, suffix: String) {
            observations += FitHistoricalObservations.Observation(
                metric = metric, timestampEpochMillis = at, value = value, unit = metric.unit,
                sourceFileSha256 = sha, recordOrdinal = ordinal, globalMessageNumber = message, fieldNumber = field,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "$sha-$suffix", duplicateFingerprint = "$sha-fp-$suffix"
            )
        }
        add(FitHistoricalObservations.Metric.ACTIVITY_DURATION, startMs, 1800.0, 1, 18, 7, "duration")
        add(FitHistoricalObservations.Metric.ACTIVITY_CALORIES, startMs, calories, 1, 18, 11, "calories")
        repeat(12) { i ->
            add(FitHistoricalObservations.Metric.HEART_RATE, startMs + i * 5_000L, 110.0 + i, 2 + i, 20, 3, "hr-$i")
        }
        return CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 4096,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = System.currentTimeMillis(),
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                unmappedFields = emptyList(),
                deviceKey = device,
                reviewCandidates = emptyList(),
                decodedFields = emptyList(),
            )
        }
    }

    private fun seedScaleFixture(context: Context, base: Long, bulk: Int): Long {
        var firstTrackId = -1L
        repeat(30) { i ->
            val start = base + i * 3_600_000L
            addBand(context, "live-scale-$i", start, 100.0 + i)
            val trackId = addTrack(context, start + 10_000L, start + 1_000_000L, points = 20)
            if (i == 0) firstTrackId = trackId
        }
        if (bulk > 0) {
            val bulkSha = "f".repeat(64)
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                val w = helper.writableDatabase
                w.beginTransaction()
                try {
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any>(bulkSha, 4096, "verified_fit/$bulkSha.fit", base, "test-decoder", "test-profile")
                    )
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,completed_at_ms) VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any>(bulkSha, bulkSha, "test-decoder", "test-profile", bulkSha, bulk, base)
                    )
                    w.execSQL(
                        "INSERT OR IGNORE INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                        arrayOf<Any>(bulkSha, bulkSha)
                    )
                    var offset = 0
                    while (offset < bulk) {
                        val count = minOf(5_000, bulk - offset)
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                            SELECT 'live-bulk','heart_rate', 1000000 + (i * 1000) + $offset, 70.0, 'bpm', 'live-bulk-' || ($offset + i) FROM seq""")
                        w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                            INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                            SELECT 'live-bulk-' || ($offset + i),'live-bulk','heart_rate', 1000000 + (i * 1000) + $offset, '$bulkSha', i, 20, 3, 'PROFILE_VALID', 'test' FROM seq""")
                        offset += count
                    }
                    w.setTransactionSuccessful()
                } finally {
                    w.endTransaction()
                }
            }
        }
        return firstTrackId
    }

    private fun filePair(context: Context, name: String): Pair<Long, Long> {
        val main = File(context.getDatabasePath(name).path)
        val wal = File(main.path + "-wal")
        return main.length() to wal.length()
    }

    private fun statsMs(valuesNs: List<Long>): String {
        if (valuesNs.isEmpty()) return "p50=0.000ms p95=0.000ms max=0.000ms n=0"
        val sorted = valuesNs.map { it / 1_000_000.0 }.sorted()
        val p50 = sorted[sorted.size / 2]
        val p95 = sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
        return "p50=${"%.3f".format(java.util.Locale.ROOT, p50)}ms " +
            "p95=${"%.3f".format(java.util.Locale.ROOT, p95)}ms " +
            "max=${"%.3f".format(java.util.Locale.ROOT, sorted.last())}ms n=${sorted.size}"
    }

    private fun pctsMs(valuesNs: List<Long>): String {
        if (valuesNs.isEmpty()) return "p50=0.000ms p95=0.000ms max=0.000ms n=0"
        return statsMs(valuesNs)
    }

    private fun directoryBytes(root: File): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun pendingFlag(result: Any): Boolean = try {
        result.javaClass.methods.firstOrNull { it.name == "getSourceCheckPending" }?.invoke(result) as? Boolean ?: false
    } catch (_: Exception) { false }

    @Test
    fun repeatedLiveLoadMeasuresRehashesUpdateLatencyQueueGateDbWalAndMemory() {
        val sizes = listOf(0, 20_000, 100_000, 300_000)
        val base = 1_840_000_000_000L
        val durationMs = 60_000L
        val oldProbe = ActivityMigration.VerificationProbe.listener
        try {
            for (bulk in sizes) {
                val context = isolated()
                try {
                    val freeBefore = context.root.usableSpace
                    assertTrue("insufficient free space for bulk=$bulk: $freeBefore", freeBefore > 512L * 1024L * 1024L)
                    val detailTrackId = seedScaleFixture(context, base, bulk)

                    val coldStart = System.nanoTime()
                    val coldSignature = ActivityMigration.legacySignature(context)
                    val coldMs = (System.nanoTime() - coldStart) / 1_000_000.0
                    assertTrue(coldSignature.startsWith("v4:"))
                    val warmSig = ArrayList<Long>()
                    repeat(5) {
                        val t0 = System.nanoTime()
                        assertEquals(coldSignature, ActivityMigration.legacySignature(context))
                        warmSig += System.nanoTime() - t0
                    }
                    val migrationStart = System.nanoTime()
                    val migrated = ActivityMigration.migrateAll(context)
                    val initialMigrationMs = (System.nanoTime() - migrationStart) / 1_000_000.0
                    assertTrue("migration failed bulk=$bulk: ${migrated.lastError}", migrated.complete)
                    val initialLoad = ActivityRepository.load(context)
                    assertTrue(initialLoad.fromDatabase)
                    assertEquals(30, initialLoad.entries.count { it.band != null })
                    val mainBefore = filePair(context, CirqaDatabase.DATABASE_NAME)
                    val activityBefore = filePair(context, ActivityDatabase.NAME)
                    val trackBefore = filePair(context, PositionTrackStore.NAME)
                    val pssBefore = try { Debug.getPss() } catch (_: Exception) { -1 }
                    val dirBefore = directoryBytes(context.root)

                    val events = CopyOnWriteArrayList<ActivityMigration.VerificationEvent>()
                    ActivityMigration.VerificationProbe.listener = { events += it }
                    val gateDurationsNs = ConcurrentLinkedQueue<Long>()
                    val gateQueuePeak = AtomicInteger(0)
                    val pssPeak = AtomicLong(pssBefore)
                    val stopGate = AtomicBoolean(false)
                    val gateThread = Thread {
                        val gate = CirqaSqliteWriteGate.lock
                        var locked = false
                        var lockStartedNs = 0L
                        var lastPssNs = 0L
                        try {
                            while (!stopGate.get()) {
                                val nowNs = System.nanoTime()
                                val nowLocked = gate.isLocked
                                gateQueuePeak.accumulateAndGet(gate.queueLength, ::maxOf)
                                if (nowLocked && !locked) lockStartedNs = nowNs
                                if (!nowLocked && locked) gateDurationsNs += (nowNs - lockStartedNs).coerceAtLeast(0L)
                                locked = nowLocked
                                if (nowNs - lastPssNs >= 500_000_000L) {
                                    lastPssNs = nowNs
                                    try { pssPeak.accumulateAndGet(Debug.getPss(), ::maxOf) } catch (_: Exception) { }
                                }
                                Thread.sleep(1)
                            }
                        } catch (_: InterruptedException) { }
                        if (locked) gateDurationsNs += (System.nanoTime() - lockStartedNs).coerceAtLeast(0L)
                    }.apply { isDaemon = true; name = "activity-harness-gate-$bulk"; start() }

                    val offered = AtomicInteger(0)
                    val rejectedOffers = AtomicInteger(0)
                    val completed = AtomicInteger(0)
                    val persisted = AtomicInteger(0)
                    val failed = AtomicInteger(0)
                    val queueWaitNs = ConcurrentLinkedQueue<Long>()
                    val writeNs = ConcurrentLinkedQueue<Long>()
                    val endToEndNs = ConcurrentLinkedQueue<Long>()
                    val acceptedOffers = AtomicInteger(0)
                    val liveExecutor = Executors.newSingleThreadExecutor { r ->
                        Thread(r, "activity-harness-live-$bulk").apply { isDaemon = true }
                    }
                    val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = 64)
                    val liveStore = CirqaDatabaseEventLineStore(context)
                    val liveLog = CirqaLocalLog(liveStore)
                    liveLog.onAppendMetrics = { m ->
                        queue.recordStoreMetrics(m.sqliteCallNs, m.busyRetryWaitNs, m.busyRetries)
                    }
                    val scheduler = Executors.newScheduledThreadPool(3) { r ->
                        Thread(r, "activity-harness-ops-$bulk").apply { isDaemon = true }
                    }
                    val fitSha = ("%064x".format(bulk + 17)).takeLast(64).replace(' ', '0')
                    val fitStart = base + 30L * 3_600_000L
                    val fitDevice = "harness-fit-$bulk"
                    val fitDoneNs = AtomicLong(0L)
                    val fitDurationMs = AtomicLong(-1L)
                    val fitError = AtomicReference<String?>(null)
                    val correctionAppliedNs = AtomicLong(0L)
                    val correctionDurationMs = AtomicLong(-1L)
                    val correctionError = AtomicReference<String?>(null)
                    val backupDoneNs = AtomicLong(0L)
                    val backupDurationMs = AtomicLong(-1L)
                    val backupBytes = AtomicLong(-1L)
                    val backupEvents = AtomicLong(-1L)
                    val backupError = AtomicReference<String?>(null)
                    val backupAudit = AtomicReference<String>("not-run")
                    var sequence = 0
                    fun offerLive() {
                        val submittedNs = System.nanoTime()
                        val seq = sequence++
                        val result = queue.submit(
                            onComplete = { completion ->
                                completed.incrementAndGet()
                                endToEndNs += System.nanoTime() - submittedNs
                                if (completion == LiveWriteTaskResult.PERSISTED) persisted.incrementAndGet()
                                else failed.incrementAndGet()
                            }
                        ) {
                            val startedNs = System.nanoTime()
                            queueWaitNs += startedNs - submittedNs
                            val ok = liveLog.append(
                                "reading",
                                mapOf("service" to 6, "bpm" to 60 + seq % 40, "sequence" to seq,
                                    "synthetic" to true, "phase" to "repeated_live_load")
                            )
                            writeNs += System.nanoTime() - startedNs
                            if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                        }
                        offered.incrementAndGet()
                        if (result.accepted) acceptedOffers.incrementAndGet() else rejectedOffers.incrementAndGet()
                    }

                    val liveFuture = scheduler.scheduleAtFixedRate({ offerLive() }, 0L, 250L, TimeUnit.MILLISECONDS)
                    val correctionFuture = scheduler.schedule({
                        val t0 = System.nanoTime()
                        try {
                            CirqaDatabase(context).use { helper ->
                                helper.writableDatabase.execSQL(
                                    "UPDATE observations SET value=555.0 WHERE device_id='live-scale-0' AND metric='activity_calories'"
                                )
                            }
                            correctionAppliedNs.set(System.nanoTime())
                        } catch (t: Throwable) {
                            correctionError.set(t.javaClass.simpleName + ":" + t.message)
                        } finally {
                            correctionDurationMs.set((System.nanoTime() - t0) / 1_000_000L)
                        }
                    }, 5_000L, TimeUnit.MILLISECONDS)
                    val fitFuture = scheduler.schedule({
                        val t0 = System.nanoTime()
                        try {
                            val written = commitFitActivity(context, fitSha, fitStart, fitDevice, 777.0)
                            check(written > 0) { "FIT import wrote no observations" }
                            fitDoneNs.set(System.nanoTime())
                        } catch (t: Throwable) {
                            fitError.set(t.javaClass.simpleName + ":" + t.message)
                        } finally {
                            fitDurationMs.set((System.nanoTime() - t0) / 1_000_000L)
                        }
                    }, 15_000L, TimeUnit.MILLISECONDS)
                    val backupFuture = scheduler.schedule({
                        val t0 = System.nanoTime()
                        try {
                            val out = ByteArrayOutputStream()
                            val report = DatabaseBackup.write(context, out)
                            backupDurationMs.set((System.nanoTime() - t0) / 1_000_000L)
                            val bytes = out.toByteArray()
                            backupBytes.set(bytes.size.toLong())
                            backupEvents.set(report.events)
                            backupDoneNs.set(System.nanoTime())
                            val audit = auditLiveBackup(bytes, listOf(fitDevice, "live-scale-0"))
                            backupAudit.set(audit.detail)
                            if (!audit.consistent) throw IllegalStateException("inconsistent backup: ${audit.detail}")
                        } catch (t: Throwable) {
                            backupError.set(t.javaClass.simpleName + ":" + t.message)
                        } finally {
                            if (backupDurationMs.get() < 0L) backupDurationMs.set((System.nanoTime() - t0) / 1_000_000L)
                        }
                    }, 25_000L, TimeUnit.MILLISECONDS)

                    val loadTimesNs = ArrayList<Long>()
                    val detailTimesNs = ArrayList<Long>()
                    val loadErrors = CopyOnWriteArrayList<String>()
                    var pendingLoads = 0
                    var fitObservedNs = 0L
                    var correctionObservedNs = 0L
                    val simStartMs = System.currentTimeMillis()
                    val simStartNs = System.nanoTime()
                    val hardDeadlineMs = simStartMs + durationMs + 240_000L
                    while (true) {
                        val t0 = System.nanoTime()
                        try {
                            val loaded = ActivityRepository.load(context)
                            val t1 = System.nanoTime()
                            loadTimesNs += t1 - t0
                            if (pendingFlag(loaded)) pendingLoads++
                            val fitSeen = loaded.entries.any {
                                it.band?.sourceDeviceId == fitDevice && it.band.calories == 777.0
                            }
                            if (fitSeen && fitObservedNs == 0L) fitObservedNs = System.nanoTime()
                            val correctedSeen = loaded.entries.any {
                                it.band?.sourceDeviceId == "live-scale-0" && it.band.calories == 555.0
                            }
                            if (correctedSeen && correctionObservedNs == 0L) correctionObservedNs = System.nanoTime()
                            val td0 = System.nanoTime()
                            val pts = ActivityRepository.points(context, detailTrackId)
                            detailTimesNs += System.nanoTime() - td0
                            if (pts.size != 20) loadErrors += "detailPoints=${pts.size}"
                        } catch (t: Throwable) {
                            loadErrors += "load:${t.javaClass.simpleName}:${t.message}"
                        }
                        val elapsedMs = System.currentTimeMillis() - simStartMs
                        val updatesSeen = fitObservedNs > 0L && correctionObservedNs > 0L
                        if (elapsedMs >= durationMs && updatesSeen) break
                        if (System.currentTimeMillis() > hardDeadlineMs) {
                            loadErrors += "hardDeadline(bulk=$bulk fit=${fitObservedNs > 0} correction=${correctionObservedNs > 0})"
                            break
                        }
                        val nextWakeMs = 500L - ((System.nanoTime() - t0) / 1_000_000L)
                        if (nextWakeMs > 0L) Thread.sleep(nextWakeMs)
                    }
                    val actualSimMs = (System.nanoTime() - simStartNs) / 1_000_000L
                    liveFuture.cancel(false)
                    scheduler.shutdownNow()
                    val drained = CountDownLatch(1)
                    queue.shutdown { drained.countDown() }
                    assertTrue("live queue must drain (bulk=$bulk)", drained.await(20, TimeUnit.SECONDS))
                    assertTrue("live executor must terminate", liveExecutor.awaitTermination(20, TimeUnit.SECONDS))
                    try { correctionFuture.get(10, TimeUnit.SECONDS) } catch (_: Exception) { }
                    try { fitFuture.get(120, TimeUnit.SECONDS) } catch (t: Throwable) { fitError.compareAndSet(null, "future:${t.javaClass.simpleName}") }
                    try { backupFuture.get(180, TimeUnit.SECONDS) } catch (t: Throwable) { backupError.compareAndSet(null, "future:${t.javaClass.simpleName}") }
                    liveLog.onAppendMetrics = null
                    liveStore.close()
                    stopGate.set(true)
                    gateThread.join(5_000)
                    scheduler.shutdownNow()

                    val snapshot = queue.snapshot()
                    val pssAfter = try { Debug.getPss() } catch (_: Exception) { -1 }
                    val mainAfter = filePair(context, CirqaDatabase.DATABASE_NAME)
                    val activityAfter = filePair(context, ActivityDatabase.NAME)
                    val trackAfter = filePair(context, PositionTrackStore.NAME)
                    val dirAfter = directoryBytes(context.root)
                    val finalLoad = ActivityRepository.load(context)
                    val finalBandA = finalLoad.entries.firstOrNull { it.band?.sourceDeviceId == "live-scale-0" }?.band
                    val finalBandFit = finalLoad.entries.firstOrNull { it.band?.sourceDeviceId == fitDevice }?.band
                    if (finalBandA?.calories != 555.0) loadErrors += "finalCorrection=${finalBandA?.calories}"
                    if (finalBandFit?.calories != 777.0) loadErrors += "finalFit=${finalBandFit?.calories}"
                    val exported = try { exportArchiveLines(context) } catch (t: Throwable) {
                        loadErrors += "export:${t.javaClass.simpleName}"; emptyList()
                    }
                    if (exported.none { it.optString("kind") == "band" && it.optString("source_device") == fitDevice && it.optDouble("calories", Double.NaN) == 777.0 }) {
                        loadErrors += "exportMissingFit"
                    }
                    if (exported.none { it.optString("kind") == "band" && it.optString("source_device") == "live-scale-0" && it.optDouble("calories", Double.NaN) == 555.0 }) {
                        loadErrors += "exportMissingCorrection"
                    }
                    val expectedOffers = acceptedOffers.get()
                    assertTrue("no live offers accepted bulk=$bulk", expectedOffers > 0)
                    assertEquals("all accepted live offers must complete (bulk=$bulk)", expectedOffers, completed.get())
                    assertEquals("all accepted live offers must persist (bulk=$bulk)", expectedOffers, persisted.get())
                    assertEquals("failed live writes must be zero (bulk=$bulk)", 0, failed.get())
                    assertEquals("offered must equal accepted+rejected", offered.get(), expectedOffers + rejectedOffers.get())
                    assertEquals("queue must have no in-flight work", 0, snapshot.inFlight)
                    CirqaDatabase(context).use { db ->
                        assertEquals("persisted live rows must match events table (bulk=$bulk)",
                            expectedOffers.toLong(), db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                    }
                    val errors = listOfNotNull(
                        fitError.get()?.let { "fit=$it" },
                        correctionError.get()?.let { "correction=$it" },
                        backupError.get()?.let { "backup=$it" },
                    ) + loadErrors
                    assertTrue("harness errors bulk=$bulk: $errors", errors.isEmpty())
                    assertTrue("FIT update not observed bulk=$bulk", fitObservedNs > 0L)
                    assertTrue("correction update not observed bulk=$bulk", correctionObservedNs > 0L)
                    assertTrue("backup produced bytes bulk=$bulk", backupBytes.get() > 0L)

                    val simEvents = events.toList()
                    val exactMainEvents = simEvents.filter { it.mainHashed }
                    val byTrigger = exactMainEvents.groupingBy { it.trigger }.eachCount().toSortedMap()
                    val mainRehashMs = exactMainEvents.map { it.mainHashMs * 1_000_000L }
                    val gateHolds = gateDurationsNs.toList()
                    val waits = queueWaitNs.toList()
                    val writes = writeNs.toList()
                    val endToEnd = endToEndNs.toList()
                    // Observed timestamps are monotonic relative to event completion and loop observations.
                    val fitLatencyMs = if (fitObservedNs > 0L && fitDoneNs.get() > 0L) (fitObservedNs - fitDoneNs.get()) / 1_000_000.0 else Double.NaN
                    val correctionLatencyMs = if (correctionObservedNs > 0L && correctionAppliedNs.get() > 0L) (correctionObservedNs - correctionAppliedNs.get()) / 1_000_000.0 else Double.NaN
                    println(
                        "ACTIVITY_LIVE_LOAD bulk=$bulk durationMs=$actualSimMs offers=${offered.get()} accepted=${acceptedOffers.get()} " +
                            "rejected=${rejectedOffers.get()} completed=${completed.get()} persisted=${persisted.get()} failed=${failed.get()} " +
                            "queuePeak=${snapshot.peakInFlight} queueWait{${pctsMs(waits)}} liveWrite{${pctsMs(writes)}} " +
                            "liveEndToEnd{${pctsMs(endToEnd)}} storeCallMaxMs=${snapshot.maxStoreCallMs} busyRetries=${snapshot.busyRetries} " +
                            "busyWaitMs=${snapshot.totalBusyRetryWaitMs} gateQueuePeak=${gateQueuePeak.get()} gateHoldMs{${pctsMs(gateHolds)}} " +
                            "loadMs{${statsMs(loadTimesNs)}} detailMs{${statsMs(detailTimesNs)}} pendingLoads=$pendingLoads " +
                            "coldSignatureMs=${"%.3f".format(java.util.Locale.ROOT, coldMs)} warmSignatureMs=${"%.3f".format(java.util.Locale.ROOT, warmSig.sorted()[warmSig.size / 2] / 1_000_000.0)} " +
                            "initialMigrationMs=${"%.3f".format(java.util.Locale.ROOT, initialMigrationMs)} " +
                            "fitCommitMs=${fitDurationMs.get()} fitUpdateObservedMs=${"%.3f".format(java.util.Locale.ROOT, fitLatencyMs)} " +
                            "correctionMs=${correctionDurationMs.get()} correctionUpdateObservedMs=${"%.3f".format(java.util.Locale.ROOT, correctionLatencyMs)} " +
                            "backupMs=${backupDurationMs.get()} backupBytes=${backupBytes.get()} backupEvents=${backupEvents.get()} " +
                            "backupAudit{${backupAudit.get()}} " +
                            "rehashes=${exactMainEvents.size} triggers=$byTrigger rehashMs{${statsMs(mainRehashMs)}} " +
                            "deferred=${simEvents.count { it.pending }} backgroundMismatches=${simEvents.count { it.trigger == "background_mismatch_migration" }} " +
                            "mainDbBefore=${mainBefore.first}/${mainBefore.second} mainDbAfter=${mainAfter.first}/${mainAfter.second} " +
                            "activityDbBefore=${activityBefore.first}/${activityBefore.second} activityDbAfter=${activityAfter.first}/${activityAfter.second} " +
                            "trackDbAfter=${trackAfter.first}/${trackAfter.second} dirBytesBefore=$dirBefore dirBytesAfter=$dirAfter " +
                            "pssBeforeKb=$pssBefore pssPeakKb=${pssPeak.get()} pssAfterKb=$pssAfter scope=synthetic_no_hardware"
                    )
                } finally {
                    ActivityMigration.VerificationProbe.listener = oldProbe
                    resetCachesForTestReflect()
                    context.cleanup()
                }
            }
        } finally {
            ActivityMigration.VerificationProbe.listener = oldProbe
        }
    }

    @Test
    fun securedArchiveKeepsSupersededSeriesAndAbsentTimestampPointsAndShowsThemInExport() {
        val context = isolated()
        try {
            val base = 1_836_000_000_000L
            addBand(context, "archive-old-series", base, 120.0)
            val trackId = addTrack(context, base + 10_000L, base + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)

            // Change metric/unit of the source summary row; the old metric row is superseded in the BAND row
            // but remains a secured archive series (append-only contract).
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET metric='activity_distance', value=4200.0, unit='m' " +
                        "WHERE device_id='archive-old-series' AND metric='activity_calories'"
                )
            }
            // Remove one source track timestamp; timestamps still present in source would be replaced, but an
            // absent timestamp stays as the secured archive point.
            PositionTrackStore(context).use { store ->
                SQLiteDatabase.openDatabase(context.getDatabasePath(PositionTrackStore.NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { w ->
                    w.execSQL("DELETE FROM points WHERE session_id=? AND time_ms=?", arrayOf<Any>(trackId, base + 25_000L))
                }
            }
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val band = loaded.entries.single { it.band?.sourceDeviceId == "archive-old-series" }.band!!
            assertTrue("displayed BAND summary must reflect current metric", band.calories == null && band.distanceMeters == 4200.0)
            val trackEntry = loaded.entries.first { it.track?.id == trackId }
            assertEquals("archived point at source-absent timestamp remains displayed",
                4, loaded.pointsByKey.getValue(trackEntry.key).size)
            val bandKey = loaded.entries.single { it.band?.sourceDeviceId == "archive-old-series" }.key
            for (lines in archiveCopies(context)) {
                val bandLine = lines.single { it.optString("kind") == "band" && it.optString("source_device") == "archive-old-series" }
                assertTrue("exported BAND calories must be null", bandLine.isNull("calories"))
                assertEquals(4200.0, bandLine.getDouble("distance_m"), 0.0)
                val series = lines.filter { it.optString("kind") == "series" && it.optString("activity") == bandKey }
                assertTrue("old superseded calories series remains exported in secured archive",
                    series.any { it.getString("metric") == "activity_calories" && it.getDouble("v") == 120.0 })
                assertTrue("new distance series is exported",
                    series.any { it.getString("metric") == "activity_distance" && it.getDouble("v") == 4200.0 })
                assertEquals("source-absent track timestamp remains exported",
                    4, lines.count { it.optString("kind") == "point" && it.getLong("track") == trackId })
            }
        } finally {
            context.cleanup()
        }
    }

    @Test
    fun backupAndExportsMarkPendingSourceCheckAsIncompleteAndRestoreRecovers() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_840_000_000_000L
            addBand(source, "review-b1", base, 120.0)
            PositionTrackStore(source).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)
            assertTrue(CirqaLocalLog(source).append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true)))
            CirqaDatabase(source).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=250.0 WHERE device_id='review-b1' AND metric='activity_calories'"
                )
            }
            val pending = ActivityRepository.load(source)
            assertTrue(pending.sourceCheckPending)

            val export = exportArchiveLines(source)
            val exportState = export.single { it.optString("kind") == "state" }
            assertEquals("PENDING", exportState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, exportState.getString("error"))
            assertTrue(exportState.isNull("signature"))
            assertEquals(0, exportState.getInt("bands"))

            val pendingBackup = backupBytes(source)
            val backupActivity = zipLines(pendingBackup, ActivityBackup.ENTRY)
            val backupState = backupActivity.single { it.optString("kind") == "state" }
            assertEquals("PENDING", backupState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, backupState.getString("error"))
            assertEquals(0, backupState.getInt("bands"))
            assertEquals(250.0, backupCanonicalValue(pendingBackup, "review-b1", "activity_calories") ?: Double.NaN, 0.0)

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(pendingBackup)).use { DatabaseBackup.restore(target, it) }
            val recovered = awaitLoadMatches(target, 20_000L, "restore pending backup") {
                it.fromDatabase && !it.sourceCheckPending && !it.sourceCheckFailed &&
                    it.entries.any { e -> e.band?.sourceDeviceId == "review-b1" && e.band.calories == 250.0 }
            }
            assertEquals(250.0, recovered.entries.first { it.band?.sourceDeviceId == "review-b1" }.band?.calories ?: Double.NaN, 0.0)
            val freshExport = exportArchiveLines(target)
            assertEquals("COMPLETE", freshExport.single { it.optString("kind") == "state" }.getString("status"))
            val freshBackup = backupBytes(target)
            assertEquals("COMPLETE", zipLines(freshBackup, ActivityBackup.ENTRY).single { it.optString("kind") == "state" }.getString("status"))
            assertEquals(250.0, backupCanonicalValue(freshBackup, "review-b1", "activity_calories") ?: Double.NaN, 0.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun failedBackgroundCheckAlsoMarksBackupIncompleteAndNextLoadRecovers() {
        val context = isolated()
        val target = isolated()
        try {
            val base = 1_841_000_000_000L
            addBand(context, "review-b1-fail", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 72, "synthetic" to true)))
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=270.0 WHERE device_id='review-b1-fail' AND metric='activity_calories'"
                )
            }
            context.failMainPathOnVerifier = true
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            assertTrue("background verifier must fail in injected path", waitPendingFlag(context, "failed", true, 8_000L))

            val failedExport = exportArchiveLines(context)
            val failedState = failedExport.single { it.optString("kind") == "state" }
            assertEquals("known failed background check must be FAILED, not pending", "FAILED", failedState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, failedState.getString("error"))
            val failedBackup = backupBytes(context)
            val failedActivity = zipLines(failedBackup, ActivityBackup.ENTRY)
            val failedActivityState = failedActivity.single { it.optString("kind") == "state" }
            assertEquals("FAILED", failedActivityState.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, failedActivityState.getString("error"))
            assertTrue(failedActivityState.isNull("signature"))
            assertEquals(270.0, backupCanonicalValue(failedBackup, "review-b1-fail", "activity_calories") ?: Double.NaN, 0.0)

            // The existing v23 reader accepts the FAILED marker and the first load recovers from the snapshot source.
            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(failedBackup)).use { DatabaseBackup.restore(target, it) }
            val restored = awaitLoadMatches(target, 20_000L, "restore failed-background backup") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-b1-fail") == 270.0
            }
            assertEquals(270.0, bandCalories(restored, "review-b1-fail"), 0.0)
            assertEquals("COMPLETE", backupArchiveStateCode(target).getString("status"))

            context.failMainPathOnVerifier = false
            val recovered = awaitLoadMatches(context, 20_000L, "recover after failed background") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    it.entries.any { e -> e.band?.sourceDeviceId == "review-b1-fail" && e.band.calories == 270.0 }
            }
            assertEquals(270.0, recovered.entries.first { it.band?.sourceDeviceId == "review-b1-fail" }.band?.calories ?: Double.NaN, 0.0)
            assertEquals("COMPLETE", exportArchiveLines(context).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            context.failMainPathOnVerifier = false
            ActivityMigration.resetCachesForTest()
            context.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun backupDuringConcurrentSourceChangeNeverClaimsCompleteMismatch() {
        val context = isolated()
        try {
            val base = 1_842_000_000_000L
            addBand(context, "review-b1-concurrent", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 73, "synthetic" to true)))

            val stop = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>()
            val updater = Thread {
                try {
                    var value = 130.0
                    while (!stop.get()) {
                        CirqaDatabase(context).use { helper ->
                            helper.writableDatabase.execSQL(
                                "UPDATE observations SET value=? WHERE device_id='review-b1-concurrent' AND metric='activity_calories'",
                                arrayOf<Any>(value)
                            )
                        }
                        value = if (value >= 190.0) 130.0 else value + 10.0
                        Thread.sleep(8)
                    }
                } catch (t: Throwable) { failure.set(t) }
            }.apply { isDaemon = true; start() }
            val statuses = ArrayList<String>()
            repeat(3) {
                val bytes = backupBytes(context)
                val activity = zipLines(bytes, ActivityBackup.ENTRY)
                val state = activity.single { it.optString("kind") == "state" }
                val status = state.getString("status")
                statuses += status
                val sourceValue = backupCanonicalValue(bytes, "review-b1-concurrent", "activity_calories")
                val band = activity.single { it.optString("kind") == "band" && it.optString("source_device") == "review-b1-concurrent" }
                val bandValue = if (band.isNull("calories")) null else band.getDouble("calories")
                if (status == "COMPLETE") {
                    assertEquals("COMPLETE backup must match its own source snapshot",
                        checkNotNull(sourceValue), checkNotNull(bandValue), 0.0)
                } else {
                    assertEquals("PENDING", status)
                    assertTrue(state.getString("error") == ActivityMigration.BACKUP_SOURCE_CHECK_PENDING ||
                        state.getString("error") == ActivityMigration.BACKUP_SOURCE_CHECK_FAILED)
                    assertTrue(state.isNull("signature"))
                }
            }
            stop.set(true)
            updater.join(5_000L)
            assertFalse("concurrent updater must finish", updater.isAlive)
            assertTrue("concurrent updater failed: ${failure.get()}", failure.get() == null)
            assertTrue("at least one snapshot must have been taken", statuses.isNotEmpty())
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun concurrentLoadDoesNotWaitForFullBackgroundHashAndStillConverges() {
        val context = isolated()
        val events = CopyOnWriteArrayList<ActivityMigration.VerificationEvent>()
        val oldListener = ActivityMigration.VerificationProbe.listener
        try {
            val base = 1_843_000_000_000L
            addBand(context, "review-p1", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            seedBulkObservations(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            ActivityMigration.VerificationProbe.listener = { events += it }
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 74, "synthetic" to true)))
            CirqaDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "UPDATE observations SET value=140.0 WHERE device_id='review-p1' AND metric='activity_calories'"
                )
            }
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            addBand(context, "review-p1-trigger", base + 3_600_000L, 50.0)
            val pending = ActivityRepository.load(context)
            assertTrue(pending.sourceCheckPending)
            assertTrue("background hash must start", waitPendingFlag(context, "inProgress", true, 10_000L))

            val t0 = System.nanoTime()
            val concurrent = ActivityRepository.load(context)
            val loadMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("concurrent load must stay pending while hash runs", concurrent.sourceCheckPending)
            assertEquals("concurrent load must serve last verified value", 120.0, bandCalories(concurrent, "review-p1"), 0.0)
            assertTrue("load must not wait for full background hash (took ${loadMs}ms)", loadMs < 250.0)

            val settled = awaitLoadMatches(context, 25_000L, "settle background hash") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-p1") == 140.0 &&
                    it.entries.any { e -> e.band?.sourceDeviceId == "review-p1-trigger" }
            }
            assertEquals(140.0, bandCalories(settled, "review-p1"), 0.0)
            val backgroundHashMs = events.filter { it.trigger == "background_recheck" && it.mainHashed }.sumOf { it.mainHashMs }.toDouble()
            println("REVIEW_P1 loadDuringHashMs=${"%.3f".format(Locale.ROOT, loadMs)} backgroundHashMs=$backgroundHashMs " +
                "loadsConcurrent=pending+lastVerified")
            val export = exportArchiveLines(context)
            assertEquals(140.0, export.single { it.optString("kind") == "band" && it.optString("source_device") == "review-p1" }.getDouble("calories"), 0.0)
        } finally {
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun generationChangeDuringBackgroundHashCannotMarkOlderSnapshotFresh() {
        val context = isolated()
        try {
            val base = 1_845_000_000_000L
            addBand(context, "review-race", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            seedBulkObservations(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 76, "synthetic" to true)))
            updateCalories(context, "review-race", 140.0)
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            addBand(context, "review-race-trigger", base + 3_600_000L, 64.0)
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            assertTrue("background hash must start", waitPendingFlag(context, "inProgress", true, 10_000L))

            // Bump source generation while the background hash is running: value changes AND a new source row arrives.
            updateCalories(context, "review-race", 160.0)
            addBand(context, "review-race-late", base + 7_200_000L, 66.0)

            val first = ActivityRepository.load(context)
            if (first.sourceCheckPending) {
                assertEquals("pending display must remain last verified archive", 120.0, bandCalories(first, "review-race"), 0.0)
            } else {
                assertEquals("non-pending load after generation bump must not show stale 140", 160.0, bandCalories(first, "review-race"), 0.0)
            }
            val wrongFresh = ArrayList<Double>()
            val deadline = System.currentTimeMillis() + 25_000L
            var settled: de.pulselibre.activities.ActivityLoadResult? = null
            while (System.currentTimeMillis() < deadline) {
                val loaded = ActivityRepository.load(context)
                if (loaded.fromDatabase && !loaded.sourceCheckPending) {
                    val value = bandCalories(loaded, "review-race")
                    if (value != 160.0) wrongFresh += value
                    if (value == 160.0 &&
                        loaded.entries.any { it.band?.sourceDeviceId == "review-race-late" && it.band.calories == 66.0 }) {
                        settled = loaded
                        break
                    }
                }
                Thread.sleep(40)
            }
            assertTrue("stale completion/generation race reported wrong fresh values: $wrongFresh", wrongFresh.isEmpty())
            val result = checkNotNull(settled) { "generation race did not converge to 160 + late band" }
            assertEquals(160.0, bandCalories(result, "review-race"), 0.0)
            val export = exportArchiveLines(context)
            assertEquals("COMPLETE", export.single { it.optString("kind") == "state" }.getString("status"))
            assertEquals(160.0, export.single { it.optString("kind") == "band" && it.optString("source_device") == "review-race" }.getDouble("calories"), 0.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun schemaChangeDuringLiveHistoryStaysPendingInsteadOfSyncBlocking() {
        val context = isolated()
        val events = CopyOnWriteArrayList<ActivityMigration.VerificationEvent>()
        val oldListener = ActivityMigration.VerificationProbe.listener
        try {
            val base = 1_845_500_000_000L
            addBand(context, "review-schema", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 76, "synthetic" to true)))
            assertTrue(ActivityRepository.load(context).sourceCheckPending)
            // Let one background verification succeed so the cached signature knows about live history.
            assertTrue(awaitLoadMatches(context, 10_000L, "live history warmed") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-schema") == 120.0
            }.fromDatabase)

            ActivityMigration.VerificationProbe.listener = { events += it }
            CirqaDatabase(context).use { helper -> ObservationRollups.ensureSchema(helper.writableDatabase) }
            val t0 = System.nanoTime()
            val afterSchema = ActivityRepository.load(context)
            val loadMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("schema change with live history must not hash synchronously; took ${loadMs}ms", loadMs < 250.0)
            assertTrue("schema change must be visibly pending until background verification completes", afterSchema.sourceCheckPending)
            assertFalse("schema change must not trigger synchronous sync_source_changed hash on a load",
                events.any { it.trigger == "sync_source_changed" && it.mainHashed })
            val settled = awaitLoadMatches(context, 10_000L, "schema change convergence") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-schema") == 120.0
            }
            assertEquals(120.0, bandCalories(settled, "review-schema"), 0.0)
            assertTrue("background verifier must eventually hash the schema-changed source",
                events.any { it.mainHashed && it.trigger != "sync_source_changed" })
            println("REVIEW_SYNC_LOAD schemaChangeLoadMs=${"%.3f".format(Locale.ROOT, loadMs)} " +
                "pendingAfter=${afterSchema.sourceCheckPending} syncTrigger=${events.any { it.trigger == "sync_source_changed" && it.mainHashed }}")
        } finally {
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun checkpointMetadataChangeStaysFastPendingAndConvergesWithoutSyncHash() {
        val context = isolated()
        val events = CopyOnWriteArrayList<ActivityMigration.VerificationEvent>()
        val oldListener = ActivityMigration.VerificationProbe.listener
        try {
            val base = 1_846_000_000_000L
            addBand(context, "review-checkpoint", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            seedBulkObservations(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 77, "synthetic" to true)))
            val pending = ActivityRepository.load(context)
            assertTrue(pending.sourceCheckPending)

            // A checkpoint rewrites WAL pages into the main DB file without changing SQLite data_version.
            val helper = CirqaDatabase(context)
            var afterCheckpoint: de.pulselibre.activities.ActivityLoadResult? = null
            var loadMs = Double.NaN
            try {
                helper.ensureHistoricalStoreCopied()
                helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { it.moveToFirst() }
                ActivityMigration.VerificationProbe.listener = { events += it }
                val t0 = System.nanoTime()
                afterCheckpoint = ActivityRepository.load(context)
                loadMs = (System.nanoTime() - t0) / 1_000_000.0
            } finally {
                helper.close()
            }
            val checkpointLoaded = checkNotNull(afterCheckpoint)
            assertTrue("checkpoint load must not run a synchronous hash; took ${loadMs}ms, events=${events.map { it.trigger }}",
                loadMs < 250.0)
            assertTrue("checkpoint metadata change must stay visibly pending until re-verified", checkpointLoaded.sourceCheckPending)
            assertEquals("pending display must keep last verified archive", 120.0, bandCalories(checkpointLoaded, "review-checkpoint"), 0.0)
            assertFalse("checkpoint metadata change must be verified in background, not synchronously on load",
                events.any { it.trigger == "sync_source_changed" && it.mainHashed })

            addBand(context, "review-checkpoint-late", base + 3_600_000L, 140.0)
            val settled = awaitLoadMatches(context, 25_000L, "checkpoint convergence") {
                !it.sourceCheckPending && it.fromDatabase &&
                    it.entries.any { e -> e.band?.sourceDeviceId == "review-checkpoint-late" && e.band.calories == 140.0 }
            }
            assertEquals(120.0, bandCalories(settled, "review-checkpoint"), 0.0)
            assertTrue("background verification must eventually hash the checkpointed source",
                events.any { it.mainHashed && it.trigger != "sync_source_changed" })
            println("REVIEW_SYNC_LOAD checkpointLoadMs=${"%.3f".format(Locale.ROOT, loadMs)} " +
                "pendingAfter=${checkpointLoaded.sourceCheckPending} syncTrigger=${events.any { it.trigger == "sync_source_changed" && it.mainHashed }}")
        } finally {
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun activitiesViewRefreshKeepsMainLooperResponsiveDuringSyncSourceHash() {
        val context = isolated()
        val events = CopyOnWriteArrayList<ActivityMigration.VerificationEvent>()
        val oldListener = ActivityMigration.VerificationProbe.listener
        try {
            val base = 1_847_000_000_000L
            addBand(context, "review-ui-hash", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            seedBulkObservations(context, 100_000, base + 10_000_000_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            updateCalories(context, "review-ui-hash", 160.0)
            ActivityMigration.VerificationProbe.listener = { events += it }

            val heartbeat = CountDownLatch(1)
            val heartbeatNs = AtomicLong(0L)
            val startNs = AtomicLong(0L)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = de.pulselibre.activities.ActivitiesView(context)
                startNs.set(System.nanoTime())
                view.refresh()
                Handler(Looper.getMainLooper()).post {
                    heartbeatNs.set(System.nanoTime())
                    heartbeat.countDown()
                }
            }
            assertTrue("main loop must deliver heartbeat while ActivitiesView refresh runs", heartbeat.await(2, TimeUnit.SECONDS))
            val heartbeatMs = (heartbeatNs.get() - startNs.get()) / 1_000_000.0
            assertTrue("ActivitiesView.refresh must not run the exact source hash on the UI thread (heartbeat=${heartbeatMs}ms)",
                heartbeatMs < 250.0)

            val deadline = System.currentTimeMillis() + 15_000L
            var syncHash: ActivityMigration.VerificationEvent? = null
            while (System.currentTimeMillis() < deadline && syncHash == null) {
                syncHash = events.firstOrNull { it.trigger == "sync_source_changed" && it.mainHashed }
                if (syncHash == null) Thread.sleep(20)
            }
            val syncEvent = requireNotNull(syncHash) {
                "ActivitiesView background load must perform the synchronous source hash off-main"
            }
            assertTrue("source hash should be substantial for 100k rows; was ${syncEvent.mainHashMs}ms", syncEvent.mainHashMs >= 50L)
            assertTrue("heartbeat must be delivered before the long source hash finishes", heartbeatMs < syncEvent.mainHashMs.toDouble())
            val loaded = awaitLoadMatches(context, 10_000L, "ActivitiesView hash result") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-ui-hash") == 160.0
            }
            assertEquals(160.0, bandCalories(loaded, "review-ui-hash"), 0.0)
            println("REVIEW_UI_SYNC_HASH mainHeartbeatMs=${"%.3f".format(Locale.ROOT, heartbeatMs)} " +
                "syncHashMs=${syncEvent.mainHashMs} source=ActivitiesView.refresh")
        } finally {
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun archiveMigrationDuringBackupEmitsPendingMarkerAndRestoreRecoversSnapshot() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_848_000_000_000L
            addBand(source, "review-backup-mid", base, 120.0)
            PositionTrackStore(source).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)

            DatabaseBackup.beforeActivityBackupForTest = {
                updateCalories(source, "review-backup-mid", 250.0)
                ActivityMigration.resetCachesForTest()
                assertTrue("concurrent archive migration during backup must complete", ActivityMigration.migrateAll(source).complete)
            }
            val pendingBackup = try { backupBytes(source) } finally { DatabaseBackup.beforeActivityBackupForTest = null }
            val activity = zipLines(pendingBackup, ActivityBackup.ENTRY)
            val state = activity.single { it.optString("kind") == "state" }
            assertEquals("archive changed after the backup snapshot must not be marked COMPLETE", "PENDING", state.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_PENDING, state.getString("error"))
            assertTrue(state.isNull("signature"))
            assertEquals(0, state.getInt("bands"))
            val validated = ActivityBackup.validateAll(activity.map { it.toString() }.asSequence())
            assertEquals("PENDING", validated.single { it.optString("kind") == "state" }.getString("status"))
            assertEquals("backup main snapshot keeps its own pre-change source value",
                120.0, backupCanonicalValue(pendingBackup, "review-backup-mid", "activity_calories") ?: Double.NaN, 0.0)

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(pendingBackup)).use { DatabaseBackup.restore(target, it) }
            val recovered = awaitLoadMatches(target, 20_000L, "restore post-snapshot archive migration") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-backup-mid") == 120.0
            }
            assertEquals("restored archive must converge to the backup main snapshot value",
                120.0, bandCalories(recovered, "review-backup-mid"), 0.0)
        } finally {
            DatabaseBackup.beforeActivityBackupForTest = null
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun failedSnapshotSignatureDuringBackupEmitsFailedMarkerAndRestoreRecovers() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_849_000_000_000L
            addBand(source, "review-backup-signature-fail", base, 120.0)
            PositionTrackStore(source).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)

            DatabaseBackup.beforeSourceSignatureForTest = {
                throw IllegalStateException("injected snapshot signature failure")
            }
            val failedBackup = try { backupBytes(source) } finally { DatabaseBackup.beforeSourceSignatureForTest = null }
            val activity = zipLines(failedBackup, ActivityBackup.ENTRY)
            val state = activity.single { it.optString("kind") == "state" }
            assertEquals("FAILED", state.getString("status"))
            assertEquals(ActivityMigration.BACKUP_SOURCE_CHECK_FAILED, state.getString("error"))
            assertTrue(state.isNull("signature"))
            assertEquals(0, state.getInt("bands"))
            ActivityBackup.validateAll(activity.map { it.toString() }.asSequence())
            assertEquals(120.0, backupCanonicalValue(failedBackup, "review-backup-signature-fail", "activity_calories") ?: Double.NaN, 0.0)

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(failedBackup)).use { DatabaseBackup.restore(target, it) }
            val recovered = awaitLoadMatches(target, 20_000L, "restore failed-signature backup") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-backup-signature-fail") == 120.0
            }
            assertEquals(120.0, bandCalories(recovered, "review-backup-signature-fail"), 0.0)
        } finally {
            DatabaseBackup.beforeSourceSignatureForTest = null
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun trackChangeAfterTrackSnapshotDoesNotLeakIntoBackupAndRestore() {
        val source = isolated()
        val target = isolated()
        try {
            val base = 1_850_000_000_000L
            addBand(source, "review-split-snapshots", base, 120.0)
            val trackId = addTrack(source, base + 10_000L, base + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            assertTrue(ActivityRepository.load(source).fromDatabase)

            var mutated = false
            DatabaseBackup.afterTrackSnapshotForTest = {
                if (!mutated) {
                    mutated = true
                    SQLiteDatabase.openDatabase(source.getDatabasePath(PositionTrackStore.NAME).path,
                        null, SQLiteDatabase.OPEN_READWRITE).use { w ->
                        w.execSQL("UPDATE points SET lat=49.5 WHERE session_id=? AND time_ms=?",
                            arrayOf<Any>(trackId, base + 10_000L))
                    }
                }
            }
            val backup = try { backupBytes(source) } finally { DatabaseBackup.afterTrackSnapshotForTest = null }
            assertTrue("track snapshot hook must run", mutated)
            val state = zipLines(backup, ActivityBackup.ENTRY).single { it.optString("kind") == "state" }
            assertEquals("backup stays COMPLETE for its own main/track snapshots", "COMPLETE", state.getString("status"))
            val backupPoint = zipLines(backup, de.pulselibre.positiontracking.PositionTrackBackup.ENTRY)
                .single { it.optString("kind") == "point" && it.getLong("session") == trackId && it.getLong("t") == base + 10_000L }
            assertEquals("backup must contain the track snapshot taken before the live mutation",
                48.0, backupPoint.getDouble("lat"), 0.00001)

            CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(target, it) }
            val restored = awaitLoadMatches(target, 20_000L, "restore split snapshot backup") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase && it.entries.any { e -> e.track?.id == trackId }
            }
            assertEquals("restored track must use the backup track snapshot",
                48.0, trackPoint(restored, trackId).latitude, 0.00001)
            assertEquals(120.0, bandCalories(restored, "review-split-snapshots"), 0.0)

            val live = awaitLoadMatches(source, 20_000L, "live source converges to mutated track") {
                !it.sourceCheckPending && it.fromDatabase && it.entries.any { e -> e.track?.id == trackId } &&
                    trackPoint(it, trackId).latitude == 49.5
            }
            assertEquals(49.5, trackPoint(live, trackId).latitude, 0.00001)
        } finally {
            DatabaseBackup.afterTrackSnapshotForTest = null
            ActivityMigration.resetCachesForTest()
            source.cleanup()
            target.cleanup()
        }
    }

    @Test
    fun failedRestoreAndProcessAbortKeepPreviousValuesThenRecover() {
        val context = isolated()
        try {
            val base = 1_851_000_000_000L
            addBand(context, "review-failed-restore", base, 120.0)
            val trackId = addTrack(context, base + 10_000L, base + 1_000_000L, points = 4)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            val backup120 = backupBytes(context)

            updateCalories(context, "review-failed-restore", 250.0)
            SQLiteDatabase.openDatabase(context.getDatabasePath(PositionTrackStore.NAME).path,
                null, SQLiteDatabase.OPEN_READWRITE).use { w ->
                w.execSQL("UPDATE points SET lat=48.5 WHERE session_id=? AND time_ms=?",
                    arrayOf<Any>(trackId, base + 10_000L))
            }
            val current250 = awaitLoadMatches(context, 20_000L, "move live source before failed restore") {
                !it.sourceCheckPending && it.fromDatabase && bandCalories(it, "review-failed-restore") == 250.0 &&
                    trackPoint(it, trackId).latitude == 48.5
            }
            assertEquals(250.0, sourceValue(context, "review-failed-restore", "activity_calories") ?: Double.NaN, 0.0)

            // Failure after the main DB phase must roll back every store and keep the previous live values.
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup120)).use { plan ->
                var failed = false
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, plan, DatabaseBackup.RestorePhase.DATABASE)
                } catch (_: IllegalStateException) { failed = true }
                assertTrue("injected restore failure must be reported", failed)
            }
            assertEquals("source value after failed restore must equal value before",
                250.0, sourceValue(context, "review-failed-restore", "activity_calories") ?: Double.NaN, 0.0)
            val afterFailure = ActivityRepository.load(context)
            assertTrue(afterFailure.fromDatabase)
            assertEquals("archive value after failed restore must equal value before",
                250.0, bandCalories(afterFailure, "review-failed-restore"), 0.0)
            assertEquals("track value after failed restore must equal value before",
                48.5, trackPoint(afterFailure, trackId).latitude, 0.00001)

            // Simulated process abort leaves the restore journal pending; startup recovery restores the same before-image.
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup120)).use { plan ->
                var aborted = false
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, plan, DatabaseBackup.RestorePhase.DATABASE,
                        simulateProcessAbort = true)
                } catch (_: DatabaseBackup.SimulatedRestoreProcessAbort) { aborted = true }
                assertTrue("simulated restore process abort must be reported", aborted)
            }
            DatabaseBackup.recoverPendingRestore(context)
            assertEquals("source value after interrupted restore recovery must equal value before",
                250.0, sourceValue(context, "review-failed-restore", "activity_calories") ?: Double.NaN, 0.0)
            val afterAbortRecovery = ActivityRepository.load(context)
            assertTrue(afterAbortRecovery.fromDatabase)
            assertEquals(250.0, bandCalories(afterAbortRecovery, "review-failed-restore"), 0.0)
            assertEquals(48.5, trackPoint(afterAbortRecovery, trackId).latitude, 0.00001)

            // A correct restore afterwards still converges to the backup values.
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup120)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }
            val restored = awaitLoadMatches(context, 20_000L, "restore old values after failure") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-failed-restore") == 120.0 && trackPoint(it, trackId).latitude == 48.0
            }
            assertEquals(120.0, bandCalories(restored, "review-failed-restore"), 0.0)
            assertEquals(48.0, trackPoint(restored, trackId).latitude, 0.00001)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun backgroundVerificationDefersWhileRestoreHoldsExclusiveGateAndDoesNotOverwriteRestoredArchive() {
        val context = isolated()
        val restoreSource = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val hashEntered = CountDownLatch(1)
        val releaseHash = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_853_000_000_000L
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
            assertTrue("pending verification must enter background hash", waitPendingFlag(context, "inProgress", true, 8_000L))
            assertTrue("background hash latch must be reached", hashEntered.await(5, TimeUnit.SECONDS))

            assertTrue("restore exclusive gate must be acquirable while verifier holds writer lease",
                de.pulselibre.RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup300)).use { DatabaseBackup.restore(context, it) }
            val restoredState = stateRow(context)
            assertEquals("restore sets the restored source value", 300.0,
                sourceValue(context, "review-restore-race", "activity_calories") ?: Double.NaN, 0.0)
            assertEquals("restore sets the restored archive value", 300.0,
                storedBandCalories(context, "review-restore-race") ?: Double.NaN, 0.0)

            releaseHash.countDown()
            assertTrue("verifier must defer and release inProgress without writing during exclusive restore",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            assertEquals("archived value must stay at restored value while restore gate is held", 300.0,
                storedBandCalories(context, "review-restore-race") ?: Double.NaN, 0.0)
            assertEquals("archive state must not be overwritten by pre-restore hash while restore gate is held",
                restoredState, stateRow(context))
            assertEquals(300.0, sourceValue(context, "review-restore-race", "activity_calories") ?: Double.NaN, 0.0)

            de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            val converged = awaitLoadMatches(context, 20_000L, "post-restore background verification") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-restore-race") == 300.0
            }
            assertEquals(300.0, bandCalories(converged, "review-restore-race"), 0.0)
            assertFalse("no failed verification remains after restore", ActivityMigration.hasFailedBackgroundVerification(context))
            assertEquals("COMPLETE", exportArchiveLines(context).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            releaseHash.countDown()
            if (exclusiveHeld) de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
            restoreSource.cleanup()
        }
    }

    @Test
    fun backgroundVerificationDefersAtMigrationStartDuringResetAndCannotResurrectArchive() {
        val context = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val migrationEntered = CountDownLatch(1)
        val releaseMigration = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_854_000_000_000L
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

            assertTrue("reset exclusive gate must be acquirable at migration start",
                de.pulselibre.RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            DatabaseBackup.reset(context)
            releaseMigration.countDown()
            assertTrue("verifier must defer migration when reset holds exclusive gate",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            Thread.sleep(300)
            assertNull("reset must clear raw source rows", sourceValue(context, "review-reset-race", "activity_calories"))
            assertNull("verifier must not write archive rows during reset", storedBandCalories(context, "review-reset-race"))
            assertFalse("verifier must not create a COMPLETE archive state during reset",
                stateRow(context).startsWith("COMPLETE"))
            assertTrue("reset state must stay empty of migrated counters", stateRow(context).contains("|0|0|") || stateRow(context).isEmpty())

            de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            Thread.sleep(2_600L)
            val afterReset = ActivityRepository.load(context)
            assertFalse("deferred background verification must not resurrect a reset archive", afterReset.fromDatabase)
            assertTrue("reset archive must stay empty", afterReset.entries.isEmpty())
            assertFalse("no failed background state remains after deferred retry", ActivityMigration.hasFailedBackgroundVerification(context))
        } finally {
            releaseMigration.countDown()
            if (exclusiveHeld) de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun backgroundVerificationDefersDuringFailedRestoreRollbackAndRestartConverges() {
        val context = isolated()
        val oldListener = ActivityMigration.VerificationProbe.listener
        val hashEntered = CountDownLatch(1)
        val releaseHash = CountDownLatch(1)
        val exclusive = Any()
        var exclusiveHeld = false
        try {
            val base = 1_855_000_000_000L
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
            assertTrue("pending verification must enter background hash", waitPendingFlag(context, "inProgress", true, 8_000L))
            assertTrue("background hash latch must be reached", hashEntered.await(5, TimeUnit.SECONDS))

            assertTrue(de.pulselibre.RestoreQuiescenceGate.acquire(exclusive))
            exclusiveHeld = true
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup120)).use { plan ->
                var failed = false
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, plan, DatabaseBackup.RestorePhase.DATABASE)
                } catch (_: IllegalStateException) { failed = true }
                assertTrue("injected restore failure must be reported", failed)
            }
            assertEquals("failed restore rollback keeps current source value", 250.0,
                sourceValue(context, "review-rollback-race", "activity_calories") ?: Double.NaN, 0.0)
            val preRollbackArchive = storedBandCalories(context, "review-rollback-race") ?: Double.NaN
            assertEquals("rollback before background write keeps previous archive value", 120.0, preRollbackArchive, 0.0)

            releaseHash.countDown()
            assertTrue("verifier must defer after failed restore while exclusive gate is held",
                waitPendingFlag(context, "inProgress", false, 5_000L))
            assertEquals("pre-restore hash must not migrate archive during rollback/exclusive phase", 120.0,
                storedBandCalories(context, "review-rollback-race") ?: Double.NaN, 0.0)

            // Simulated process restart drops deferred in-memory work; first load must verify exact source.
            ActivityMigration.resetCachesForTest()
            de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            exclusiveHeld = false
            val recovered = awaitLoadMatches(context, 20_000L, "restart after failed restore rollback") {
                !it.sourceCheckPending && !it.sourceCheckFailed && it.fromDatabase &&
                    bandCalories(it, "review-rollback-race") == 250.0
            }
            assertEquals(250.0, bandCalories(recovered, "review-rollback-race"), 0.0)
            assertEquals("COMPLETE", exportArchiveLines(context).single { it.optString("kind") == "state" }.getString("status"))
        } finally {
            releaseHash.countDown()
            if (exclusiveHeld) de.pulselibre.RestoreQuiescenceGate.release(exclusive)
            ActivityMigration.VerificationProbe.listener = oldListener
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    @Test
    fun exportTrackPickerShowsLoadErrorDistinctFromEmptyTrackList() {
        val originalLoader = ExportActivity.trackCatalogLoaderForTest
        val mode = AtomicInteger(0) // 0 = load failure, 1 = genuinely empty, 2 = one synthetic track
        val syntheticTrack = PositionSession(77L, 1_800_000_000_000L, 1_800_000_100_000L, "synthetic-export")
        try {
            ExportActivity.trackCatalogLoaderForTest = {
                when (mode.get()) {
                    0 -> throw IllegalStateException("injected track catalog load failure")
                    1 -> emptyList()
                    else -> listOf(syntheticTrack to 2)
                }
            }
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                fun clickExport() {
                    scenario.onActivity { activity ->
                        val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")
                        assertNotNull("track export button must exist", button)
                        assertTrue("track export button must be enabled", button!!.isEnabled)
                        button.performClick()
                    }
                }
                fun awaitStatus(timeoutMs: Long = 5_000L): Pair<Boolean, String> {
                    val deadline = System.currentTimeMillis() + timeoutMs
                    var visible = false
                    var text = ""
                    while (System.currentTimeMillis() < deadline) {
                        scenario.onActivity { activity ->
                            val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status")
                                as? android.widget.TextView
                            assertNotNull("track picker status view must exist", status)
                            visible = status!!.visibility == View.VISIBLE
                            text = status.text.toString()
                        }
                        if (visible && text.isNotBlank()) return true to text
                        Thread.sleep(20)
                    }
                    return visible to text
                }

                clickExport()
                val (errorVisible, errorText) = awaitStatus()
                scenario.onActivity { activity ->
                    val errorExpected = activity.getString(R.string.pos_export_load_failed)
                    val emptyExpected = activity.getString(R.string.pos_export_none)
                    assertTrue("load error must be visible to the user", errorVisible)
                    assertEquals("load error must use its own message", errorExpected, errorText)
                    assertNotEquals("load error must not masquerade as an empty track list", emptyExpected, errorText)
                    assertFalse("load error message must not be blank", errorText.isBlank())
                    assertNull("load error must not open the track picker", privateField(activity, "trackPickerDialog"))
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export") as View
                    assertTrue("button must be re-enabled after load error", button.isEnabled)
                }

                // Rotation must drop late/stale state; a fresh activity starts enabled with no error/dialog.
                scenario.recreate()
                scenario.onActivity { activity ->
                    val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status")
                        as? android.widget.TextView
                    assertNotNull("track picker status view must exist after recreation", status)
                    val recreatedStatus = status!!
                    assertFalse("recreated activity must not keep a stale error",
                        recreatedStatus.visibility == View.VISIBLE && recreatedStatus.text.isNotEmpty())
                    assertNull("recreated activity must not keep a stale dialog", privateField(activity, "trackPickerDialog"))
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export") as View
                    assertTrue("button must be enabled after recreation", button.isEnabled)
                }

                // The same UI must still distinguish a genuinely empty track list from a load failure.
                mode.set(1)
                clickExport()
                val (emptyVisible, emptyText) = awaitStatus()
                scenario.onActivity { activity ->
                    assertEquals("empty list must show the dedicated empty message",
                        activity.getString(R.string.pos_export_none), emptyText)
                    assertNotEquals("empty list must not show the load error message",
                        activity.getString(R.string.pos_export_load_failed), emptyText)
                    assertTrue("empty-list message must be visible", emptyVisible)
                    assertNull("empty list must not open the track picker", privateField(activity, "trackPickerDialog"))
                }

                // Successful retry after an earlier failure opens the picker with the synthetic track and clears the error.
                mode.set(2)
                clickExport()
                val deadline = System.currentTimeMillis() + 5_000L
                var successDialog: android.app.Dialog? = null
                while (System.currentTimeMillis() < deadline && successDialog == null) {
                    scenario.onActivity { activity ->
                        successDialog = privateField(activity, "trackPickerDialog") as? android.app.Dialog
                    }
                    if (successDialog == null) Thread.sleep(20)
                }
                scenario.onActivity { activity ->
                    assertNotNull("successful retry after load error must open the picker", successDialog)
                    val status = findTag(activity.findViewById(android.R.id.content), "track_picker_status")
                        as? android.widget.TextView
                    assertNotNull(status)
                    val retryStatus = status!!
                    assertFalse("successful retry must clear the status message",
                        retryStatus.visibility == View.VISIBLE && retryStatus.text.isNotEmpty())
                    successDialog!!.dismiss()
                }
            }
        } finally {
            ExportActivity.trackCatalogLoaderForTest = originalLoader
        }
    }

    @Test
    fun exportTrackPickerWritesSyntheticTrackGeoJsonOffMainThread() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val base = 1_852_000_000_000L
        val store = PositionTrackStore(app)
        val trackId = store.startSession(base, "synthetic-export-ui")
        repeat(3) { i ->
            store.add(trackId, PositionPoint(base + i * 1_000L, 48.2 + i * 0.001, 11.6 + i * 0.001,
                4f, "gps", 500.0, 1.4f, 90f))
        }
        store.endSession(trackId, base + 2_000L)
        store.close()
        val shareDir = File(app.cacheDir, "activity_share").apply { mkdirs() }
        val out = File(shareDir, "synthetic_export_${trackId}_${System.nanoTime()}.geojson")
        FileProviderTestIsolation.resetCacheForTest()
        try {
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.javaClass.getDeclaredField("selectedTrackId").apply {
                        isAccessible = true
                        set(activity, trackId)
                    }
                }
                // Simulate Activity/Picker recreation while the system document picker is open.
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals("selectedTrackId must survive Activity recreation for the document picker",
                        trackId, privateField(activity, "selectedTrackId"))
                    val uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".share", out)
                    val write = activity.javaClass.getDeclaredMethod("writePositionTrack", android.net.Uri::class.java)
                    write.isAccessible = true
                    write.invoke(activity, uri)
                }
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline && (!out.isFile || out.length() == 0L)) {
                    Thread.sleep(25)
                }
                assertTrue("synthetic track export must write a non-empty GeoJSON file", out.isFile && out.length() > 0L)
                val json = out.readText(Charsets.UTF_8)
                assertTrue("GeoJSON FeatureCollection expected", json.contains("\"type\":\"FeatureCollection\""))
                assertTrue("export must identify the synthetic session", json.contains("\"sessionId\":$trackId"))
                assertTrue("export must contain all synthetic points", json.contains("\"points\":3"))
                assertTrue("export must carry the synthetic label", json.contains("synthetic-export-ui"))
                assertTrue("export must include a LineString geometry", json.contains("\"type\":\"LineString\""))
            }
        } finally {
            try {
                val loaded = ActivityRepository.load(app)
                loaded.entries.firstOrNull { it.track?.id == trackId }?.let { ActivityRepository.delete(app, it) }
            } catch (_: Exception) { }
            PositionTrackStore(app).use { it.deleteSession(trackId) }
            out.delete()
            FileProviderTestIsolation.resetCacheForTest()
        }
    }

    @Test
    fun exportTrackPickerRunsCatalogOffMainThreadAndDropsStaleResultAfterDestroy() {
        val originalLoader = ExportActivity.trackCatalogLoaderForTest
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
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")
                    assertNotNull(button)
                    assertTrue(button!!.isEnabled)
                    button.performClick()
                }
                assertTrue("catalog loader must start on worker", entered.await(5, TimeUnit.SECONDS))
                val heartbeat = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                assertTrue("main thread must stay responsive while catalog loads", heartbeat.await(1, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")!!
                    assertFalse("button disabled while request runs", button.isEnabled)
                    button.performClick()
                }
                Thread.sleep(100)
                assertEquals("repeated click while loading must not start a second load", 1, calls.get())
                release.countDown()
                val deadline = System.currentTimeMillis() + 5_000L
                var shown = false
                while (System.currentTimeMillis() < deadline && !shown) {
                    scenario.onActivity { activity -> shown = privateField(activity, "trackPickerDialog") != null }
                    if (!shown) Thread.sleep(20)
                }
                assertTrue("dialog must appear after worker result", shown)
                scenario.onActivity { activity ->
                    val dialog = privateField(activity, "trackPickerDialog") as? android.app.Dialog
                    assertNotNull(dialog)
                    dialog!!.dismiss()
                }
                // Re-enable and click again after cancel: a fresh request is allowed.
                scenario.onActivity { activity ->
                    val button = findTag(activity.findViewById(android.R.id.content), "data_track_export")!!
                    assertTrue("button enabled after cancel/result", button.isEnabled)
                    button.performClick()
                }
                val deadline2 = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline2 && calls.get() < 2) Thread.sleep(20)
                assertEquals("second click after cancel must start a new request", 2, calls.get())
            }

            // Lifecycle: destroy the activity while its loader is still blocked; late result must not touch it.
            val entered2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            ExportActivity.trackCatalogLoaderForTest = {
                entered2.countDown()
                release2.await(10, TimeUnit.SECONDS)
                emptyList()
            }
            var oldActivity: ExportActivity? = null
            val scenario2 = ActivityScenario.launch(ExportActivity::class.java)
            scenario2.onActivity { activity ->
                oldActivity = activity
                findTag(activity.findViewById(android.R.id.content), "data_track_export")!!.performClick()
            }
            assertTrue(entered2.await(5, TimeUnit.SECONDS))
            scenario2.close()
            release2.countDown()
            Thread.sleep(400)
            assertNull("stale worker result must not open a dialog after destroy",
                privateField(oldActivity!!, "trackPickerDialog"))
        } finally {
            ExportActivity.trackCatalogLoaderForTest = originalLoader
            release.countDown()
        }
    }

    @Test
    fun pendingAndFailedSourceChecksUseDedicatedStatusStringsAndNeverClaimFresh() {
        val context = isolated()
        try {
            val base = 1_844_000_000_000L
            addBand(context, "review-u1", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 75, "synthetic" to true)))
            updateCalories(context, "review-u1", 250.0)
            val pending = ActivityRepository.load(context)
            assertTrue(pending.sourceCheckPending)
            assertTrue(pending.migration.pending)
            assertFalse(pending.migration.complete)
            assertFalse(pending.sourceCheckFailed)
            assertEquals(120.0, bandCalories(pending, "review-u1"), 0.0)

            val baseContext = ApplicationProvider.getApplicationContext<Context>()
            for (tag in listOf("", "de", "es", "fr")) {
                val config = android.content.res.Configuration(baseContext.resources.configuration)
                config.setLocale(if (tag.isEmpty()) Locale.ENGLISH else Locale.forLanguageTag(tag))
                val localized = baseContext.createConfigurationContext(config)
                val pendingText = localized.getString(R.string.act_source_check_pending)
                val failedText = localized.getString(R.string.act_source_check_failed)
                val migrationText = localized.getString(R.string.act_db_migrating)
                assertTrue(pendingText.isNotBlank() && failedText.isNotBlank())
                assertNotEquals(migrationText, pendingText)
                assertNotEquals(migrationText, failedText)
                assertNotEquals(pendingText, failedText)
                assertFalse("pending status must not claim index build/legacy data: $pendingText",
                    pendingText.contains("index", ignoreCase = true) || pendingText.contains("índice", ignoreCase = true) ||
                        pendingText.contains("legacy", ignoreCase = true) || pendingText.contains("bisherigen", ignoreCase = true))
            }

            val settled = awaitLoadMatches(context, 20_000L, "settle before corrupt source") {
                !it.sourceCheckPending && !it.sourceCheckFailed && bandCalories(it, "review-u1") == 250.0
            }
            assertEquals(250.0, bandCalories(settled, "review-u1"), 0.0)
            checkpointMain(context)
            ActivityMigration.resetCachesForTest()
            val mainFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val original = mainFile.readBytes()
            listOf("-wal", "-shm", "-journal").forEach { File(mainFile.path + it).delete() }
            mainFile.writeBytes("not a sqlite database".toByteArray(Charsets.UTF_8))
            val failed = ActivityRepository.load(context)
            assertTrue("archive remains readable on failed check", failed.fromDatabase)
            assertTrue("failed check must be visible", failed.sourceCheckFailed)
            assertTrue("failed check must not be complete", failed.migration.failed)
            assertFalse(failed.sourceCheckPending)
            assertEquals(250.0, bandCalories(failed, "review-u1"), 0.0)
            assertTrue(context.getString(R.string.act_source_check_failed).isNotBlank())

            mainFile.writeBytes(original)
            ActivityMigration.resetCachesForTest()
            val recovered = awaitLoadMatches(context, 10_000L, "recover after corrupt source") {
                !it.sourceCheckFailed && it.fromDatabase && bandCalories(it, "review-u1") == 250.0
            }
            assertEquals(250.0, bandCalories(recovered, "review-u1"), 0.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

    private fun sourceValue(context: Context, device: String, metric: String): Double? =
        CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery(
                "SELECT value FROM observations WHERE device_id=? AND metric=?", arrayOf(device, metric)
            ).use { c -> if (c.moveToFirst()) c.getDouble(0) else null }
        }

    private fun updateCalories(context: Context, device: String, value: Double) {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL(
                "UPDATE observations SET value=? WHERE device_id=? AND metric='activity_calories'",
                arrayOf<Any>(value, device)
            )
        }
    }
}
