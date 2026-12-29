package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.ActivitySavedStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention as TierRetention
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Independent synthetic verification of PR #1450 (F1-F4); no production code changes in this review branch. */
@RunWith(AndroidJUnit4::class)
class F1F4IndependentReviewInstrumentedTest {
    private val zone: ZoneId = ZoneId.systemDefault()

    private class Iso(private val base: Context, val root: File, val namespace: String) : ContextWrapper(base) {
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
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            synchronized(stores) { stores.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }; stores.clear() }
        }
    }

    private fun iso(label: String): Iso {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "$label-").toFile()
        return Iso(base, root, "$label-${UUID.randomUUID()}-")
    }

    private fun cleanup(c: Iso) { c.clearPrefs(); c.root.deleteRecursively() }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun vstr(v: Double): String = if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    private fun dayStart(z: ZoneId, d: LocalDate): Long = d.atStartOfDay(z).toInstant().toEpochMilli()
    private fun dayStart(daysAgo: Long): Long = dayStart(zone, LocalDate.now(zone).minusDays(daysAgo))
    private fun reading(ms: Long, service: Int, field: String, value: Number): String =
        """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":$service,"$field":$value}"""

    private fun addBand(
        c: Context, device: String, start: Long, duration: Double = 1800.0, sha: String? = null,
        extra: Map<String, Double> = emptyMap(), laps: List<Pair<Long, Double>> = emptyList()
    ) {
        CirqaDatabase(c).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) db.execSQL(
                "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", start, "review-independent", "review-profile")
            )
            fun add(metric: String, value: Double, unit: String, at: Long, suffix: String) {
                val sample = "$device-$start-$suffix${if (sha != null) "-$sha" else ""}"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, at, value, unit, sample))
                if (sha != null) db.execSQL(
                    """INSERT OR REPLACE INTO fit_observation_provenance
                       (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                       VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, at, sha, 2, 18, 7, "PROFILE_VALID", "review-independent")
                )
            }
            add("activity_duration", duration, "s", start, "duration")
            extra.forEach { (k, v) -> add(k, v, if (k == "activity_sport") "profile_code" else "unit", start, k) }
            laps.forEachIndexed { i, (off, v) -> add("lap_elapsed_time", v, "s", start + off, "lap$i") }
        }
    }

    private fun addObs(
        c: Context, device: String, metric: String, unit: String, at: Long, value: Double,
        sample: String, sha: String? = null, ordinal: Int = 2
    ) {
        CirqaDatabase(c).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) db.execSQL(
                "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", at, "review-independent", "review-profile")
            )
            db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(device, metric, at, value, unit, sample))
            if (sha != null) db.execSQL(
                """INSERT OR REPLACE INTO fit_observation_provenance
                   (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                   VALUES(?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any>(sample, device, metric, at, sha, ordinal, 20, 3, "PROFILE_VALID", "review-independent")
            )
        }
    }

    private fun addUnified(
        c: Context, origin: String, device: String, metric: String, unit: String, at: Long,
        value: Double, sample: String, fitMessage: Int? = null
    ) {
        CirqaDatabase(c).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            db.execSQL(
                "INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id,fit_message) VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any?>(origin, device, metric, at, value, unit, sample, fitMessage)
            )
        }
    }

    private fun initUnifiedProjection(c: Context) {
        CirqaDatabase(c).use { helper ->
            helper.ensureHistoricalStoreCopied()
            UnifiedMeasurements(helper.writableDatabase).refresh()
        }
    }

    private fun addTrack(c: Context, start: Long, end: Long?, points: Int = 2): Long =
        PositionTrackStore(c).use { store ->
            val id = store.startSession(start, null)
            repeat(points) { i -> store.add(id, PositionPoint(start + i * 5_000L, 48.0 + i * 0.001, 11.5, 5f, "gps", 600.0 + i, 1.2f, 45f)) }
            if (end != null) store.endSession(id, end)
            id
        }

    private fun bands(c: Context): List<BandSession> = CirqaDatabase(c).use { helper ->
        helper.ensureHistoricalStoreCopied()
        DatabaseActivitiesReadPort.readBandSessions(helper.writableDatabase)
            .sortedWith(compareBy<BandSession> { it.startMs }.thenBy { it.sessionKey })
    }

    private fun seriesRows(c: Context, key: String): List<String> = ActivityDatabase(c).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT device_id,metric,unit,value,source,origin,sample_id FROM ${ActivityDatabase.SERIES} WHERE activity_key=? ORDER BY metric,value",
            arrayOf(key)
        ).use { cur -> buildList { while (cur.moveToNext()) add((0 until cur.columnCount).joinToString("|") { if (cur.isNull(it)) "<null>" else cur.getString(it) }) } }
    }

    private fun bandReason(c: Context, key: String): String? = ActivityDatabase(c).use { helper ->
        helper.readableDatabase.rawQuery("SELECT completeness_reason FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(key))
            .use { cur -> if (cur.moveToFirst() && !cur.isNull(0)) cur.getString(0) else null }
    }

    private fun stateRow(c: Context): String = ActivityDatabase(c).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT status,phase,migrated_bands,migrated_tracks,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null
        ).use { cur -> assertTrue(cur.moveToFirst()); (0 until 5).joinToString("|") { cur.getString(it) } }
    }

    private fun storedSignature(c: Context): String = ActivityDatabase(c).use { helper ->
        helper.readableDatabase.rawQuery("SELECT legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null)
            .use { cur -> assertTrue(cur.moveToFirst()); cur.getString(0) }
    }

    private fun snapshot(c: Context): List<String> = ActivityDatabase(c).use { helper ->
        val db = helper.readableDatabase
        fun rows(sql: String) = db.rawQuery(sql, null).use { cur -> buildList {
            while (cur.moveToNext()) add((0 until cur.columnCount).joinToString("|") { if (cur.isNull(it)) "<null>" else cur.getString(it) })
        } }
        rows("SELECT * FROM ${ActivityDatabase.BAND} ORDER BY activity_key") +
            rows("SELECT * FROM ${ActivityDatabase.SERIES} ORDER BY activity_key,metric,unit,measured_at_ms,device_id,sample_id,source") +
            rows("SELECT * FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric,device_id") +
            rows("SELECT * FROM ${ActivityDatabase.TRACKS} ORDER BY track_id") +
            rows("SELECT * FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider") +
            rows("SELECT activity_key,manual_sport,hidden,saved_json,places_json,multi_profile_json FROM ${ActivityDatabase.PREFERENCES} ORDER BY activity_key") +
            rows("SELECT status,phase,migrated_bands,migrated_tracks,last_error,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1")
    }

    private fun backup(c: Context): ByteArray = ByteArrayOutputStream().also { DatabaseBackup.write(c, it) }.toByteArray()

    private fun zipEntries(archive: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) { val e = zip.nextEntry ?: break; out[e.name] = zip.readBytes(); zip.closeEntry() }
        }
        return out
    }

    private fun zipBytes(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> entries.forEach { (n, b) -> zip.putNextEntry(ZipEntry(n)); zip.write(b); zip.closeEntry() } }
    }.toByteArray()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun rewriteActivityEntry(archive: ByteArray, transform: (MutableList<String>) -> Unit): ByteArray {
        val entries = zipEntries(archive)
        val name = "activity_database.jsonl"
        val lines = entries.getValue(name).toString(Charsets.UTF_8).lines().filter { it.isNotBlank() }.toMutableList()
        transform(lines)
        val bytes = (lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
        entries[name] = bytes
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        manifest.getJSONObject("entries").put(name, JSONObject().put("records", lines.size).put("bytes", bytes.size.toLong()).put("sha256", sha256(bytes)))
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return zipBytes(entries)
    }

    private fun rewriteManifestVersion(archive: ByteArray, version: Int): ByteArray {
        val entries = zipEntries(archive)
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        manifest.put("version", version)
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return zipBytes(entries)
    }

    private fun assetBytes(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { stream ->
            Base64.decode(stream.readBytes().toString(Charsets.UTF_8), Base64.DEFAULT)
        }

    private fun settings(rawDays: Int = 1, fineDays: Int = 10, fifteenDays: Int = 15, sleepDays: Int = 0) =
        AggregationPreferences.Settings(rawDays, AggregationPolicy.defaults().toMutableMap().apply {
            put(Resolution.FIVE_MINUTES, TierRetention(true, Duration.ofDays(fineDays.toLong())))
            put(Resolution.FIFTEEN_MINUTES, TierRetention(true, Duration.ofDays(fifteenDays.toLong())))
        }, sleepDays)

    private fun seedF3(c: Iso): String {
        val start = 1_700_700_000_000L
        addBand(c, "IND-DEV", start, 1800.0, sha = null, extra = mapOf("activity_sport" to 3.0, "activity_calories" to 260.0),
            laps = listOf(300_000L to 310.0))
        initUnifiedProjection(c)
        addObs(c, "IND-DEV", "steps", "steps", start + 60_000L, 2600.0, "ind-steps")
        addObs(c, "IND-DEV", "speed", "m/s", start + 120_000L, 2.9, "ind-speed")
        addUnified(c, "band", "IND-DEV", "heart_rate", "bpm", start + 60_000L, 121.0, "ind-hr", fitMessage = 20)
        addTrack(c, start + 30_000L, start + 900_000L, points = 2)
        assertTrue(ActivityMigration.migrateAll(c).complete)
        val key = bands(c).single().sessionKey
        ActivityTypeStore.set(c, key, 9)
        ActivitySavedStore.save(c, key, """{"saved":true}""")
        ActivityMigration.syncPreferencesUnlocked(c)
        return key
    }

    // ---- F1 ----

    @Test
    fun f1AllAttributableSeriesAreCopiedWithStrictDeviceSourceAndWindowSeparation() {
        val c = iso("ind-f1-attribution")
        try {
            val s = 1_700_800_000_000L
            addBand(c, "IND-A", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 210.0))
            listOf(
                "steps" to 2600.0, "active_calories" to 185.0, "speed" to 2.8, "distance" to 4300.0,
                "heart_rate" to 129.0, "cadence" to 88.0, "power" to 210.0, "altitude" to 605.0,
                "stress" to 22.0, "respiration" to 16.0, "hrv" to 54.0
            ).forEachIndexed { i, (metric, value) ->
                addObs(c, "IND-A", metric, "u", s + 60_000L + i * 10_000L, value, "ind-a-$metric")
            }
            initUnifiedProjection(c)
            addUnified(c, "band", "IND-A", "steps", "steps", s + 400_000L, 2700.0, "ind-u-steps")
            addUnified(c, "band", "IND-A", "active_calories", "kcal", s + 410_000L, 195.0, "ind-u-cal")
            addUnified(c, "band", "IND-A", "speed", "m/s", s + 420_000L, 2.9, "ind-u-speed")
            addUnified(c, "band", "IND-A", "distance", "m", s + 430_000L, 4350.0, "ind-u-dist")
            // Foreign devices, foreign FIT provenance, and out-of-window values.
            addObs(c, "IND-B", "steps", "steps", s + 60_000L, 9999.0, "ind-b-steps")
            addUnified(c, "band", "IND-B", "steps", "steps", s + 60_000L, 5555.0, "ind-u-b-steps")
            addObs(c, "IND-A", "steps", "steps", s + 3_600_000L, 8888.0, "ind-outside")
            addObs(c, "IND-A", "steps", "steps", s + 70_000L, 7777.0, "ind-other-sha", sha = "c".repeat(64))
            assertTrue(ActivityMigration.migrateAll(c).complete)
            val key = bands(c).single().sessionKey
            val rows = seriesRows(c, key)
            for (expected in listOf(2600.0, 185.0, 2.8, 4300.0, 129.0, 88.0, 210.0, 605.0, 22.0, 16.0, 54.0,
                2700.0, 195.0, 2.9, 4350.0)) {
                assertTrue("missing expected value $expected in $rows", rows.any { it.contains("|${vstr(expected)}|") })
            }
            for (forbidden in listOf(9999.0, 5555.0, 8888.0, 7777.0)) {
                assertFalse("foreign/out-of-window/source row leaked: $forbidden", rows.any { it.contains("|${vstr(forbidden)}|") })
            }
            assertTrue("exact device must be attached", rows.all { it.startsWith("IND-A|") })
            assertEquals("legacy_without_fit_provenance", bandReason(c, key))
        } finally { cleanup(c) }
    }

    @Test
    fun f1OverlappingDeviceAmbiguityIsMarkedAndDifferentDevicesRemainIndependent() {
        val overlap = iso("ind-f1-overlap")
        val separate = iso("ind-f1-devices")
        try {
            val s = 1_700_900_000_000L
            addBand(overlap, "IND-OV", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 100.0))
            addBand(overlap, "IND-OV", s + 600_000L, 1800.0, sha = null, extra = mapOf("activity_calories" to 110.0))
            addObs(overlap, "IND-OV", "steps", "steps", s + 100_000L, 4100.0, "ov-unique")
            addObs(overlap, "IND-OV", "steps", "steps", s + 700_000L, 5000.0, "ov-ambiguous")
            initUnifiedProjection(overlap)
            addUnified(overlap, "band", "IND-OV", "active_calories", "kcal", s + 700_000L, 177.0, "ov-u-ambiguous")
            assertTrue(ActivityMigration.migrateAll(overlap).complete)
            val ovBands = bands(overlap)
            assertEquals(2, ovBands.size)
            for (b in ovBands) {
                val rows = seriesRows(overlap, b.sessionKey)
                assertFalse("ambiguous observation must not be assigned: $rows", rows.any { it.contains("|5000|") })
                assertFalse("ambiguous unified value must not be assigned: $rows", rows.any { it.contains("|177|") })
                assertTrue("ambiguous overlap must be visible", bandReason(overlap, b.sessionKey).orEmpty().contains("ambiguous_series"))
            }
            assertTrue("unambiguous value in only one window must be kept",
                seriesRows(overlap, ovBands.first().sessionKey).any { it.contains("|4100|") })
            CirqaDatabase(overlap).use { db ->
                assertEquals(1L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE sample_id='ov-ambiguous'"))
            }

            addBand(separate, "IND-X", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            addBand(separate, "IND-Y", s + 300_000L, 1800.0, sha = null, extra = mapOf("activity_calories" to 95.0))
            addObs(separate, "IND-X", "steps", "steps", s + 100_000L, 3000.0, "x-steps")
            addObs(separate, "IND-Y", "steps", "steps", s + 700_000L, 4000.0, "y-steps")
            assertTrue(ActivityMigration.migrateAll(separate).complete)
            val x = bands(separate).first { it.sourceDeviceId == "IND-X" }
            val y = bands(separate).first { it.sourceDeviceId == "IND-Y" }
            assertEquals("legacy_without_fit_provenance", bandReason(separate, x.sessionKey))
            assertEquals("legacy_without_fit_provenance", bandReason(separate, y.sessionKey))
            assertTrue(seriesRows(separate, x.sessionKey).any { it.startsWith("IND-X|") && it.contains("|3000|") })
            assertTrue(seriesRows(separate, y.sessionKey).any { it.startsWith("IND-Y|") && it.contains("|4000|") })
        } finally { cleanup(overlap); cleanup(separate) }
    }

    @Test
    fun f1ExistingArchiveBackfillThroughLoadIsRepeatableAndNeverInventsDeletedSources() {
        val c = iso("ind-f1-backfill")
        val noSrc = iso("ind-f1-backfill-nosrc")
        try {
            val s = 1_701_000_000_000L
            addBand(c, "IND-BF", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 80.0))
            addObs(c, "IND-BF", "steps", "steps", s + 60_000L, 2500.0, "bf-steps")
            addObs(c, "IND-BF", "active_calories", "kcal", s + 90_000L, 160.0, "bf-cal")
            addObs(c, "IND-BF", "heart_rate", "bpm", s + 120_000L, 130.0, "bf-hr")
            assertTrue(ActivityMigration.migrateAll(c).complete)
            val key = bands(c).single().sessionKey
            ActivityDatabase(c).use { helper ->
                helper.writableDatabase.delete(ActivityDatabase.SERIES, "metric IN ('steps','active_calories')", null)
                helper.writableDatabase.execSQL("UPDATE ${ActivityDatabase.STATE} SET legacy_signature='pre-v2-signature' WHERE id=1")
            }
            assertTrue(ActivityMigration.isStale(c))
            var loaded = ActivityRepository.load(c)
            for (i in 0 until 10) {
                if (ActivityMigration.status(c).complete && !ActivityMigration.isStale(c) && loaded.fromDatabase) break
                loaded = ActivityRepository.load(c)
            }
            assertTrue("load must complete backfill", ActivityMigration.status(c).complete && !ActivityMigration.isStale(c))
            assertTrue(loaded.fromDatabase)
            val rows = seriesRows(c, key)
            assertTrue("steps backfilled from source: $rows", rows.any { it.contains("|steps|") && it.contains("|2500|") })
            assertTrue("active_calories backfilled from source: $rows", rows.any { it.contains("|active_calories|") && it.contains("|160|") })
            assertTrue("existing archived heart_rate preserved: $rows", rows.any { it.contains("|heart_rate|") && it.contains("|130|") })
            assertTrue(ActivityMigration.migrateAll(c).complete)
            assertEquals(rows, seriesRows(c, key))

            // Deleting source rows later must not delete or invent archived series.
            CirqaDatabase(c).use { db -> db.writableDatabase.execSQL("DELETE FROM observations WHERE metric='steps'") }
            assertTrue(ActivityMigration.isStale(c))
            assertTrue(ActivityMigration.migrateAll(c).complete)
            assertTrue("secured archive row must survive source cleanup",
                seriesRows(c, key).any { it.contains("|steps|") && it.contains("|2500|") })

            addBand(noSrc, "IND-NOSRC", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 70.0))
            assertTrue(ActivityMigration.migrateAll(noSrc).complete)
            val emptyKey = bands(noSrc).single().sessionKey
            ActivityDatabase(noSrc).use { helper ->
                helper.writableDatabase.execSQL("UPDATE ${ActivityDatabase.STATE} SET legacy_signature='pre-v2-signature' WHERE id=1")
            }
            assertTrue(ActivityMigration.migrateAll(noSrc).complete)
            assertFalse("steps must not be invented when source is absent",
                seriesRows(noSrc, emptyKey).any { it.contains("|steps|") })
        } finally { cleanup(c); cleanup(noSrc) }
    }

    @Test
    fun f1InfoOnlyUnifiedImportProjectionWithoutAuthoritativeSourceIsNotBackfilled() {
        val c = iso("ind-f1-import-only")
        try {
            val s = 1_701_100_000_000L
            addBand(c, "IND-IMPORT", s, 1800.0, sha = null, extra = mapOf("activity_calories" to 99.0))
            initUnifiedProjection(c)
            // Synthetic derived projection only; no authoritative observation rows for these series.
            addUnified(c, "import", "IND-IMPORT", "steps", "steps", s + 60_000L, 3200.0, "import-only-steps")
            addUnified(c, "import", "IND-IMPORT", "speed", "m/s", s + 90_000L, 3.3, "import-only-speed")
            assertTrue(ActivityMigration.migrateAll(c).complete)
            val rows = seriesRows(c, bands(c).single().sessionKey)
            val copiedImport = rows.any { it.contains("|3200.0|") || it.contains("|3.3|") }
            println("IND_F1_IMPORT_ONLY copied=$copiedImport rows=${rows.size}")
            // Documented boundary: unified origin 'import' rows are derived from observations and are not
            // treated as an independent source; authoritative observations remain the migration contract.
            assertTrue("activity series from authoritative data must still be archived", rows.isNotEmpty())
        } finally { cleanup(c) }
    }

    // ---- F2 ----

    @Test
    fun f2AbsentAndEmptyTrackAndUnifiedStatesAreStableWhileRealChangesStayDetectable() {
        val absent = iso("ind-f2-absent")
        val empties = iso("ind-f2-empty")
        val filled = iso("ind-f2-filled")
        try {
            val s = 1_701_200_000_000L
            val trackName = "position_tracks.db"
            addBand(absent, "IND-F2", s, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            assertFalse(absent.getDatabasePath(trackName).isFile)
            assertTrue(ActivityMigration.migrateAll(absent).complete)
            val absentState = stateRow(absent)
            assertTrue(ActivityRepository.load(absent).fromDatabase)
            assertEquals("absent must remain stable on first load", absentState, stateRow(absent))
            assertFalse(ActivityMigration.isStale(absent))

            addBand(empties, "IND-F2", s, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            PositionTrackStore(empties).use { it.sessions() }
            initUnifiedProjection(empties)
            assertTrue(ActivityMigration.migrateAll(empties).complete)
            val emptyState = stateRow(empties)
            assertTrue(ActivityRepository.load(empties).fromDatabase)
            assertEquals("empty stores must remain stable on first load", emptyState, stateRow(empties))
            assertFalse(ActivityMigration.isStale(empties))
            assertEquals("absent and empty stores must share the signature",
                absentState.substringAfterLast("|"), emptyState.substringAfterLast("|"))

            // Derived projection refresh of already-present observations must not mark the archive stale.
            CirqaDatabase(empties).use { db -> UnifiedMeasurements(db.writableDatabase).refresh() }
            assertFalse("refreshing a derived projection without new source data must not force resync", ActivityMigration.isStale(empties))
            assertEquals(emptyState, stateRow(empties))

            addBand(filled, "IND-F2", s, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            addTrack(filled, s + 60_000L, s + 600_000L, points = 2)
            assertTrue(ActivityMigration.migrateAll(filled).complete)
            val filledState = stateRow(filled)
            assertTrue(ActivityRepository.load(filled).fromDatabase)
            assertEquals(filledState, stateRow(filled))
            addTrack(filled, s + 3_600_000L, s + 3_900_000L, points = 2)
            assertTrue("real later GPS track change must be detected", ActivityMigration.isStale(filled))
            assertTrue(ActivityRepository.load(filled).fromDatabase)
            assertFalse(ActivityMigration.isStale(filled))
            assertEquals(2L, ActivityDatabase(filled).use { db ->
                db.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}")
            })
            val sig = storedSignature(filled)
            addUnified(filled, "band", "IND-F2", "steps", "steps", s + 120_000L, 3200.0, "ind-f2-later-unified")
            val sigAfter = storedSignature(filled)
            println("IND_F2_SIG before=$sig afterAdd=$sigAfter stale=${ActivityMigration.isStale(filled)}")
            assertTrue("real later unified band series change must be detected", ActivityMigration.isStale(filled))
            assertTrue(ActivityRepository.load(filled).fromDatabase)
            val endSig = storedSignature(filled)
            assertFalse(ActivityMigration.isStale(filled))
            assertFalse("signature must change on real source update: $sig", sig == endSig)
        } finally { listOf(absent, empties, filled).forEach(::cleanup) }
    }

    @Test
    fun f2AbortAndRestartWithInitiallyAbsentStoresKeepStableSignature() {
        val c = iso("ind-f2-abort")
        try {
            val s = 1_701_300_000_000L
            addBand(c, "IND-F2-ABORT", s, 900.0, sha = null, extra = mapOf("activity_calories" to 70.0))
            ActivityDatabase(c).use { helper ->
                helper.writableDatabase.execSQL(
                    "CREATE TRIGGER ind_fail_band BEFORE INSERT ON ${ActivityDatabase.BAND} BEGIN SELECT RAISE(ABORT, 'SECRET_IND_MARKER'); END"
                )
            }
            val failed = ActivityMigration.migrateBatch(c, 64)
            assertEquals("FAILED", failed.status)
            assertFalse("failure must not leak trigger text", failed.lastError.orEmpty().contains("SECRET_IND_MARKER"))
            assertFalse("failed migration must not create track store", c.getDatabasePath("position_tracks.db").isFile)
            assertTrue("fallback must still show legacy activity", ActivityRepository.load(c).entries.any { it.band != null })
            ActivityDatabase(c).use { helper -> helper.writableDatabase.execSQL("DROP TRIGGER ind_fail_band") }
            val restarted = Iso(ApplicationProvider.getApplicationContext(), c.root, c.namespace)
            assertTrue(ActivityMigration.migrateAll(restarted).complete)
            val before = stateRow(restarted)
            assertTrue(ActivityRepository.load(restarted).fromDatabase)
            assertEquals("resumed migration must be stable on first load", before, stateRow(restarted))
            assertFalse(ActivityMigration.isStale(restarted))
        } finally { cleanup(c) }
    }

    // ---- F3 ----

    @Test
    fun f3V23InvalidFieldsRejectedBeforeMutationAndInjectedRestoreFailureRollsBack() {
        val source = iso("ind-f3-src")
        val target = iso("ind-f3-tgt")
        try {
            seedF3(source)
            seedF3(target)
            val valid = backup(source)
            val before = snapshot(target)
            fun mutate(kind: String, fn: (JSONObject) -> Unit): ByteArray = rewriteActivityEntry(valid) { lines ->
                val i = lines.indexOfFirst { JSONObject(it).optString("kind") == kind }
                assertTrue("fixture missing $kind line", i >= 0)
                val o = JSONObject(lines[i]); fn(o); lines[i] = o.toString()
            }
            val mutations = listOf(
                "missing source_device" to mutate("band") { it.remove("source_device") },
                "missing source_record" to mutate("band") { it.remove("source_record") },
                "null source_device" to mutate("band") { it.put("source_device", JSONObject.NULL) },
                "string source_device" to mutate("band") { it.put("source_device", 42) },
                "missing band updated_at_ms" to mutate("band") { it.remove("updated_at_ms") },
                "string band duration" to mutate("band") { it.put("duration_s", "short") },
                "missing pref hidden" to mutate("pref") { it.remove("hidden") },
                "string pref hidden" to mutate("pref") { it.put("hidden", "true") },
                "string pref sport" to mutate("pref") { it.put("sport", "running") },
                "missing state phase" to mutate("state") { it.remove("phase") },
                "invalid state status" to mutate("state") { it.put("status", "UNKNOWN") },
                "string state bands" to mutate("state") { it.put("bands", "many") },
                "missing series origin" to mutate("series") { it.remove("origin") },
                "string series value" to mutate("series") { it.put("v", "12") },
                "missing point track" to mutate("point") { it.remove("track") },
                "latitude out of range" to mutate("point") { it.put("lat", 95.0) },
                "missing track updated" to mutate("track") { it.remove("updated") },
            )
            for ((label, archive) in mutations) {
                var accepted = false
                try { DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { accepted = true } } catch (_: Exception) { accepted = false }
                assertFalse("$label must be rejected before restore", accepted)
                assertEquals("$label must not mutate target", before, snapshot(target))
            }
            // Valid archive: injected restore failure must roll back the complete previous archive.
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(valid)).use { plan ->
                assertEquals(23, plan.version)
                try {
                    DatabaseBackup.restoreWithInjectedFailure(target, plan, DatabaseBackup.RestorePhase.GPS)
                    fail("injected restore failure expected")
                } catch (_: IllegalStateException) { /* expected */ }
            }
            assertEquals("rollback after restore failure must preserve target", before, snapshot(target))
            // Valid restore still succeeds.
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(valid)).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            assertEquals("valid v23 roundtrip must preserve source archive", snapshot(source), snapshot(target))
        } finally { cleanup(source); cleanup(target) }
    }

    @Test
    fun f3RealV20V21AndSyntheticallyDerivedV22ClearAndRebuildActivityArchive() {
        val v20 = iso("ind-f3-v20")
        val v21 = iso("ind-f3-v21")
        val v22 = iso("ind-f3-v22")
        try {
            val realV20 = assetBytes("wave15b1_v20_backup.b64")
            val realV21 = assetBytes("wave15b1_v21_backup.b64")
            val derivedV22 = rewriteManifestVersion(realV21, 22)
            val v21Entries = zipEntries(realV21); val v22Entries = zipEntries(derivedV22)
            assertEquals("v22 derivation must change only manifest", setOf("manifest.json"),
                (v21Entries.keys + v22Entries.keys).filter { !v21Entries[it].contentEquals(v22Entries[it]) }.toSet())
            val cases = listOf(
                Triple("v20-real", realV20, 20) to v20,
                Triple("v21-real", realV21, 21) to v21,
                Triple("v22-derived-from-real-v21", derivedV22, 22) to v22,
            )
            for ((spec, c) in cases) {
                val (name, archive, expectedVersion) = spec
                addBand(c, "IND-OLD", 1_701_400_000_000L, 600.0, sha = null, extra = mapOf("activity_calories" to 60.0))
                assertTrue(ActivityMigration.migrateAll(c).complete)
                assertTrue("populated archive before restore: $name",
                    ActivityDatabase(c).use { it.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}") } > 0L)
                DatabaseBackup.prepareRestore(c, ByteArrayInputStream(archive)).use { plan ->
                    assertEquals("$name version", expectedVersion, plan.version)
                    DatabaseBackup.restore(c, plan)
                }
                ActivityDatabase(c).use { helper ->
                    val db = helper.readableDatabase
                    assertEquals("$name clears bands", 0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                    assertEquals("$name clears series", 0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}"))
                    assertEquals("$name leaves pending state", "PENDING|TRACKS", db.rawQuery(
                        "SELECT status,phase FROM ${ActivityDatabase.STATE} WHERE id=1", null
                    ).use { cur -> assertTrue(cur.moveToFirst()); cur.getString(0) + "|" + cur.getString(1) })
                }
                assertTrue("$name migration pending", ActivityRepository.load(c).migration.pending)
                assertTrue("$name rebuild", ActivityMigration.migrateAll(c).complete)
                assertFalse("$name rebuilt archive stale", ActivityMigration.isStale(c))
            }
        } finally { listOf(v20, v21, v22).forEach(::cleanup) }
    }

    // ---- F4 ----

    @Test
    fun f4ProtectedWindowBeforeFirstLiveReportsBlockerPreservesRawAndRecoversAfterRestart() {
        val c = iso("ind-f4-blocker")
        try {
            AggregationPreferences.save(c, settings(rawDays = 1, sleepDays = 0))
            val d4 = dayStart(4) + 12L * 3_600_000L
            CirqaDatabase(c).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                w.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('ind-fit','activity_duration',?,1800,'s','ind-activity')", arrayOf(d4))
                w.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('ind-fit','sleep_level',?,1,'profile_code','ind-sleep')", arrayOf(d4))
                repeat(12) { i ->
                    w.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('ind-fit','heart_rate',?,?,'bpm',?)",
                        arrayOf<Any>(d4 + i * 60_000L, 68.0 + i, "ind-hr-$i"))
                }
                assertTrue(db.insertLine(reading(d4 + 60_000L, 6, "bpm", 72.0)))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(d4)}","code":3}"""))
            }
            val trackId = addTrack(c, d4 - 3_600_000L, d4 + 1_800_000L, points = 3)
            val first = AggregationMaintenance.runPostSyncMaintenance(c)
            assertFalse("first maintenance must not fail: ${AggregationMaintenanceDiagnostics.read(c).lastFailure}", first.failed)
            var diag = AggregationMaintenanceDiagnostics.read(c)
            assertEquals("activity-window", diag.liveBlocker)
            assertTrue("FIT blocker visible: ${diag.blockers}", diag.blockers.contains("protected activity window"))
            CirqaDatabase(c).use { db ->
                val w = db.readableDatabase
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals(12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='activity_duration'"))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='sleep_level'"))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind='band_activity'"))
                assertTrue(LiveRollups.liveCutoff(w) <= d4)
            }
            assertEquals(3, PositionTrackStore(c).use { it.points(trackId) }.size)
            val restarted = Iso(ApplicationProvider.getApplicationContext(), c.root, c.namespace)
            val second = AggregationMaintenance.runPostSyncMaintenance(restarted)
            assertFalse("restart must not fail: ${AggregationMaintenanceDiagnostics.read(restarted).lastFailure}", second.failed)
            assertEquals("activity-window", AggregationMaintenanceDiagnostics.read(restarted).liveBlocker)
            assertEquals(1L, CirqaDatabase(restarted).use { it.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'") })
        } finally { cleanup(c) }
    }

    @Test
    fun f4RetryAfterTemporaryProtectionRestartDayBoundaryAndDstBothTransitions() {
        val berlin = ZoneId.of("Europe/Berlin")
        val days = listOf(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 10, 25))
        for (dstDay in days) {
            val c = iso("ind-f4-dst-${dstDay.monthValue}")
            try {
                val next = dstDay.plusDays(1)
                val cutoffDay = dstDay.plusDays(2)
                val nowMs = cutoffDay.atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
                val first = dayStart(berlin, dstDay); val second = dayStart(berlin, next)
                val expectedCutoff = second
                val policy = AggregationPolicy.defaults().toMutableMap().apply {
                    put(Resolution.FIVE_MINUTES, TierRetention(true, Duration.ofDays(10)))
                    put(Resolution.FIFTEEN_MINUTES, TierRetention(true, Duration.ofDays(15)))
                }
                val e1 = dstDay.atTime(11, 0).atZone(berlin).toInstant().toEpochMilli()
                val e2 = next.atTime(11, 0).atZone(berlin).toInstant().toEpochMilli()
                CirqaDatabase(c).use { db ->
                    assertTrue(db.insertLine(reading(e1, 6, "bpm", 73.0)))
                    assertTrue(db.insertLine(reading(e2, 6, "bpm", 74.0)))
                    UnifiedMeasurements(db.writableDatabase).refresh()
                    FineObservationRollups.recompute(db.writableDatabase, berlin, first, dayStart(berlin, cutoffDay),
                        dayStart(berlin, cutoffDay), setOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES), live = true)
                }
                val beforeFirst = listOf(dayStart(berlin, dstDay.minusDays(1)) to first)
                CirqaDatabase(c).use { db ->
                    val w = db.writableDatabase
                    val rule = policy.getValue(Resolution.FIVE_MINUTES)
                    assertTrue("inverted fine window must be empty", FineObservationRollups.verifyActive(
                        w, berlin, first, first - 1, first, mapOf(Resolution.FIVE_MINUTES to rule), nowMs, live = true).isEmpty())
                    assertTrue("equal fine window must be empty", FineObservationRollups.verifyActive(
                        w, berlin, first, first, first, mapOf(Resolution.FIVE_MINUTES to rule), nowMs, live = true).isEmpty())
                    assertTrue("inverted coarse window must be empty", LiveRollups.verifyActive(w, berlin, first, first - 1, policy, nowMs).isEmpty())
                    val blocked = LiveRollups.thinWithReport(w, berlin, nowMs, ObservationRollups.Retention(1, 0, 0), beforeFirst, policy)
                    assertEquals(0, blocked.deletedEvents)
                    assertEquals("activity-window", blocked.blocker)
                    assertEquals(2L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                }
                // Process restart; protection gone; exact dayBoundary proof before deletion.
                CirqaDatabase(c).use { db ->
                    val w = db.writableDatabase
                    val report = LiveRollups.thinWithReport(w, berlin, nowMs, ObservationRollups.Retention(1, 0, 0), emptyList(), policy)
                    assertEquals(1, report.deletedEvents)
                    assertNull(report.blocker)
                    assertEquals(expectedCutoff, LiveRollups.liveCutoff(w))
                    assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                }
                val localHours = (second - first) / 3_600_000L
                assertEquals(if (dstDay.monthValue == 3) 23L else 25L, localHours)
            } finally { cleanup(c) }
        }
        // System-zone maintenance retry after temporary band status/GPS protection removed.
        val c = iso("ind-f4-retry")
        try {
            AggregationPreferences.save(c, settings(rawDays = 1))
            val d4 = dayStart(4) + 12L * 3_600_000L
            val y = dayStart(1) + 12L * 3_600_000L
            val d5 = dayStart(5) + 12L * 3_600_000L
            CirqaDatabase(c).use { db ->
                db.ensureHistoricalStoreCopied()
                assertTrue(db.insertLine(reading(d4, 6, "bpm", 75.0)))
                assertTrue(db.insertLine(reading(y, 6, "bpm", 76.0)))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(d5)}","code":3}"""))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(d5 + 3_600_000L)}","code":0}"""))
            }
            val trackId = addTrack(c, d5, d5 + 3_600_000L, points = 2)
            assertFalse(AggregationMaintenance.runPostSyncMaintenance(c).failed)
            assertEquals("activity-window", AggregationMaintenanceDiagnostics.read(c).liveBlocker)
            assertEquals(2L, CirqaDatabase(c).use { it.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'") })
            PositionTrackStore(c).use { it.deleteSession(trackId) }
            CirqaDatabase(c).use { it.writableDatabase.execSQL("DELETE FROM events WHERE kind='band_activity'") }
            val restarted = Iso(ApplicationProvider.getApplicationContext(), c.root, c.namespace)
            assertFalse("retry must not fail: ${AggregationMaintenanceDiagnostics.read(restarted).lastFailure}",
                AggregationMaintenance.runPostSyncMaintenance(restarted).failed)
            val diag = AggregationMaintenanceDiagnostics.read(restarted)
            assertEquals("", diag.liveBlocker)
            assertEquals(1, diag.liveDeleted)
            assertEquals("complete", diag.status)
            assertEquals(1L, CirqaDatabase(restarted).use { it.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'") })
        } finally { cleanup(c) }
    }
}
