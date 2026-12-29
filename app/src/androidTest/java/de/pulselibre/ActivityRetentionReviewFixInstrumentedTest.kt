package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention as TierRetention
import de.pulselibre.positiontracking.DatabasePositionTrackHealthReadPort
import de.pulselibre.positiontracking.PositionGeoJson
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackHealthProjector
import de.pulselibre.positiontracking.PositionTrackHealthReadRequest
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/** Regression tests for the independent review findings F1-F4 (#1439/#1440/#1441). Synthetic data only. */
@RunWith(AndroidJUnit4::class)
class ActivityRetentionReviewFixInstrumentedTest {
    private val zone: ZoneId = ZoneId.systemDefault()

    private class Isolated(
        private val base: Context,
        val root: File,
        val namespace: String,
    ) : ContextWrapper(base) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$namespace$name"
            synchronized(stores) { stores += isolated }
            return base.getSharedPreferences(isolated, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun clearPreferences() {
            synchronized(stores) {
                stores.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
                stores.clear()
            }
        }
    }

    private fun isolated(label: String): Isolated {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "$label-").toFile()
        return Isolated(base, root, "$label-${UUID.randomUUID()}-")
    }

    private fun cleanup(context: Isolated) {
        context.clearPreferences()
        context.root.deleteRecursively()
    }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun dayStart(zone: ZoneId, date: LocalDate): Long =
        date.atStartOfDay(zone).toInstant().toEpochMilli()

    private fun dayStart(daysAgo: Long): Long = dayStart(zone, LocalDate.now(zone).minusDays(daysAgo))

    private fun reading(ms: Long, service: Int, field: String, value: Number): String =
        """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":$service,"$field":$value}"""

    private fun addBand(
        context: Context,
        device: String,
        start: Long,
        duration: Double = 1800.0,
        sha: String? = null,
        extra: Map<String, Double> = emptyMap(),
        laps: List<Pair<Long, Double>> = emptyList(),
        ordinal: Int = 2,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) {
                db.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", start, "review-fixer", "review-profile")
                )
            }
            fun add(metric: String, value: Double, unit: String, at: Long, suffix: String, ord: Int = ordinal) {
                val sample = "$device-$start-$suffix${if (sha != null) "-$sha" else ""}"
                db.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, at, value, unit, sample)
                )
                if (sha != null) {
                    db.execSQL(
                        """INSERT OR REPLACE INTO fit_observation_provenance
                           (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                           VALUES(?,?,?,?,?,?,?,?,?,?)""",
                        arrayOf<Any>(sample, device, metric, at, sha, ord, 18, 7, "PROFILE_VALID", "review-fixer")
                    )
                }
            }
            add("activity_duration", duration, "s", start, "duration")
            extra.forEach { (k, v) -> add(k, v, if (k == "activity_sport") "profile_code" else "unit", start, k) }
            laps.forEachIndexed { i, (offset, value) -> add("lap_elapsed_time", value, "s", start + offset, "lap$i", ordinal + 1) }
        }
    }

    private fun addObservation(
        context: Context,
        device: String,
        metric: String,
        unit: String,
        at: Long,
        value: Double,
        sample: String,
        sha: String? = null,
        ordinal: Int = 2,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) {
                db.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", at, "review-fixer", "review-profile")
                )
            }
            db.execSQL(
                "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(device, metric, at, value, unit, sample)
            )
            if (sha != null) {
                db.execSQL(
                    """INSERT OR REPLACE INTO fit_observation_provenance
                       (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                       VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, at, sha, ordinal, 20, 3, "PROFILE_VALID", "review-fixer")
                )
            }
        }
    }

    private fun addUnifiedBand(
        context: Context,
        device: String,
        metric: String,
        unit: String,
        at: Long,
        value: Double,
        sample: String,
        fitMessage: Int? = null,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            db.execSQL(
                "INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,sample_id,fit_message) VALUES('band',?,?,?,?,?,?,?)",
                arrayOf<Any?>(device, metric, at, value, unit, sample, fitMessage)
            )
        }
    }

    private fun addTrack(context: Context, start: Long, end: Long?, points: Int = 3): Long =
        PositionTrackStore(context).use { store ->
            val id = store.startSession(start, null)
            repeat(points) { i ->
                store.add(
                    id,
                    PositionPoint(
                        start + i * 5_000L, 48.0 + i * 0.001, 11.5 + i * 0.001,
                        5f, "gps", 600.0 + i, 1.25f, (40 + i).toFloat()
                    )
                )
            }
            if (end != null) store.endSession(id, end)
            id
        }

    private fun bands(context: Context): List<BandSession> =
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            DatabaseActivitiesReadPort.readBandSessions(helper.writableDatabase)
                .sortedWith(compareBy<BandSession> { it.startMs }.thenBy { it.sessionKey })
        }

    private fun settings(rawDays: Int = 1, fineDays: Int = 10, fifteenDays: Int = 15, sleepDays: Int = 0) =
        AggregationPreferences.Settings(rawDays, AggregationPolicy.defaults().toMutableMap().apply {
            put(Resolution.FIVE_MINUTES, TierRetention(true, Duration.ofDays(fineDays.toLong())))
            put(Resolution.FIFTEEN_MINUTES, TierRetention(true, Duration.ofDays(fifteenDays.toLong())))
        }, sleepDays)

    private fun archiveSnapshot(context: Context): List<String> =
        ActivityDatabase(context).use { helper ->
            val db = helper.readableDatabase
            fun rows(sql: String): List<String> = db.rawQuery(sql, null).use { c ->
                buildList {
                    while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { i ->
                        if (c.isNull(i)) "<null>" else c.getString(i)
                    })
                }
            }
            rows("SELECT activity_key,legacy_key,start_ms,duration_s,end_ms,avg_hr,max_hr,calories,sport,distance_m,timer_s,avg_speed_mps,training_effect,moving_s,extras_json,source_device,source_record,source_sha256,completeness,completeness_reason,updated_at_ms FROM ${ActivityDatabase.BAND} ORDER BY activity_key") +
                rows("SELECT activity_key,metric,unit,measured_at_ms,value,source,quality,device_id,sample_id,source_sha256,origin FROM ${ActivityDatabase.SERIES} ORDER BY activity_key,metric,unit,measured_at_ms,device_id,sample_id,source") +
                rows("SELECT activity_key,at_ms,metric,value,device_id,source_sha256 FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric,device_id") +
                rows("SELECT track_id,track_key,start_ms,end_ms,label FROM ${ActivityDatabase.TRACKS} ORDER BY track_id") +
                rows("SELECT track_id,time_ms,provider,lat,lon,accuracy_m,altitude_m,speed_mps,bearing_deg FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider") +
                rows("SELECT activity_key,manual_sport,hidden,saved_json,places_json,multi_profile_json FROM ${ActivityDatabase.PREFERENCES} ORDER BY activity_key") +
                rows("SELECT status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,band_cursor_key,migrated_bands,migrated_tracks,last_error,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1")
        }

    private fun stateRow(context: Context): String = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT status,phase,migrated_bands,migrated_tracks,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null
        ).use { c -> assertTrue(c.moveToFirst()); (0 until 5).joinToString("|") { if (c.isNull(it)) "<null>" else c.getString(it) } }
    }

    private fun backup(context: Context): ByteArray =
        ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

    private fun zipEntries(archive: ByteArray): LinkedHashMap<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun zipBytes(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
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
        manifest.getJSONObject("entries").put(
            name,
            JSONObject().put("records", lines.size).put("bytes", bytes.size.toLong()).put("sha256", sha256(bytes))
        )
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

    // ---- F1 ----

    @Test
    fun f1AttributableLegacyAndUnifiedSeriesAreMigratedWithoutDeviceSourceOrActivityMixing() {
        val context = isolated("fix-f1-series")
        try {
            val start = 1_700_000_000_000L
            addBand(context, "CIRQA-FIX-A", start, 1800.0, sha = null, extra = mapOf("activity_calories" to 210.0))
            addObservation(context, "CIRQA-FIX-A", "steps", "steps", start + 60_000L, 2500.0, "legacy-steps")
            addObservation(context, "CIRQA-FIX-A", "active_calories", "kcal", start + 80_000L, 180.0, "legacy-active-calories")
            addObservation(context, "CIRQA-FIX-A", "speed", "m/s", start + 100_000L, 2.6, "legacy-speed")
            addObservation(context, "CIRQA-FIX-A", "distance", "m", start + 120_000L, 4200.0, "legacy-distance")
            addObservation(context, "CIRQA-FIX-A", "heart_rate", "bpm", start + 140_000L, 128.0, "legacy-heart")
            // Exclusions: other device, outside window, and provenance of another FIT source.
            addObservation(context, "CIRQA-FIX-B", "steps", "steps", start + 60_000L, 9999.0, "other-device")
            addObservation(context, "CIRQA-FIX-A", "steps", "steps", start + 3_600_000L, 8888.0, "outside-window")
            addObservation(context, "CIRQA-FIX-A", "steps", "steps", start + 70_000L, 7777.0, "other-sha", sha = "b".repeat(64))
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                UnifiedMeasurements(helper.writableDatabase).ensureSchema()
                UnifiedMeasurements(helper.writableDatabase).refresh()
            }
            // Unified band projection rows for the same device/window.
            addUnifiedBand(context, "CIRQA-FIX-A", "steps", "steps", start + 160_000L, 2600.0, "unified-steps")
            addUnifiedBand(context, "CIRQA-FIX-A", "active_calories", "kcal", start + 180_000L, 190.0, "unified-active-calories")
            addUnifiedBand(context, "CIRQA-FIX-A", "speed", "m/s", start + 200_000L, 2.7, "unified-speed")
            addUnifiedBand(context, "CIRQA-FIX-A", "distance", "m", start + 220_000L, 4250.0, "unified-distance")
            addUnifiedBand(context, "CIRQA-FIX-B", "steps", "steps", start + 60_000L, 5555.0, "other-unified-device")

            assertTrue(ActivityMigration.migrateAll(context).complete)
            val key = bands(context).single().sessionKey
            val rows = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT device_id,metric,value,source,origin,sample_id FROM ${ActivityDatabase.SERIES} WHERE activity_key=? ORDER BY metric,value",
                    arrayOf(key)
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) add(
                            "${c.getString(0)}|${c.getString(1)}|${c.getDouble(2)}|${c.getString(3)}|${c.getString(4)}|${c.getString(5)}"
                        )
                    }
                }
            }
            for (expected in listOf(
                "CIRQA-FIX-A|steps|2500.0|OBSERVATION|observation|legacy-steps",
                "CIRQA-FIX-A|active_calories|180.0|OBSERVATION|observation|legacy-active-calories",
                "CIRQA-FIX-A|speed|2.6|OBSERVATION|observation|legacy-speed",
                "CIRQA-FIX-A|distance|4200.0|OBSERVATION|observation|legacy-distance",
                "CIRQA-FIX-A|heart_rate|128.0|OBSERVATION|observation|legacy-heart",
                "CIRQA-FIX-A|steps|2600.0|BAND|unified_band|unified-steps",
                "CIRQA-FIX-A|active_calories|190.0|BAND|unified_band|unified-active-calories",
                "CIRQA-FIX-A|speed|2.7|BAND|unified_band|unified-speed",
                "CIRQA-FIX-A|distance|4250.0|BAND|unified_band|unified-distance",
            )) assertTrue("missing migrated series row $expected in $rows", expected in rows)
            for (forbidden in listOf("9999.0", "8888.0", "7777.0", "5555.0")) {
                assertFalse("foreign or ambiguous row leaked: $forbidden", rows.any { it.contains("|$forbidden|") })
            }
            ActivityDatabase(context).use { helper ->
                assertEquals("legacy_without_fit_provenance", helper.readableDatabase.rawQuery(
                    "SELECT completeness_reason FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(key)
                ).use { it.moveToFirst(); it.getString(0) })
            }
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun f1AmbiguousOverlapIsNotAssignedAndMarkedTransparently() {
        val context = isolated("fix-f1-ambiguous")
        try {
            val first = 1_700_100_000_000L
            addBand(context, "CIRQA-FIX-OVERLAP", first, 1800.0, sha = null, extra = mapOf("activity_calories" to 100.0))
            addBand(context, "CIRQA-FIX-OVERLAP", first + 600_000L, 1800.0, sha = null, extra = mapOf("activity_calories" to 110.0))
            addObservation(context, "CIRQA-FIX-OVERLAP", "steps", "steps", first + 100_000L, 4100.0, "unique-to-first")
            addObservation(context, "CIRQA-FIX-OVERLAP", "steps", "steps", first + 700_000L, 5000.0, "in-overlap")
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val sessions = bands(context)
            assertEquals(2, sessions.size)
            ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                for (session in sessions) {
                    val values = db.rawQuery(
                        "SELECT value FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'",
                        arrayOf(session.sessionKey)
                    ).use { c -> buildList { while (c.moveToNext()) add(c.getDouble(0)) } }
                    assertFalse("ambiguous overlap value must not be assigned: $values", 5000.0 in values)
                    val reason = db.rawQuery(
                        "SELECT completeness_reason FROM ${ActivityDatabase.BAND} WHERE activity_key=?",
                        arrayOf(session.sessionKey)
                    ).use { it.moveToFirst(); it.getString(0) }
                    assertTrue("ambiguous session must be marked: $reason", reason.contains("ambiguous_series"))
                }
                val firstKey = sessions.first().sessionKey
                val firstValues = db.rawQuery(
                    "SELECT value FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'",
                    arrayOf(firstKey)
                ).use { c -> buildList { while (c.moveToNext()) add(c.getDouble(0)) } }
                assertTrue("unambiguous sample inside only one window must be archived", 4100.0 in firstValues)
            }
            CirqaDatabase(context).use { db ->
                assertEquals("ambiguous source row must remain in source", 1L, db.readableDatabase.count(
                    "SELECT COUNT(*) FROM observations WHERE sample_id='in-overlap' AND metric='steps'"
                ))
            }
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun f1ExistingArchiveBackfillIsRepeatableAndDoesNotInventDeletedSourceData() {
        val context = isolated("fix-f1-backfill")
        val empty = isolated("fix-f1-no-source")
        try {
            val start = 1_700_200_000_000L
            addBand(context, "CIRQA-FIX-BACKFILL", start, 1800.0, sha = null, extra = mapOf("activity_calories" to 80.0))
            addObservation(context, "CIRQA-FIX-BACKFILL", "steps", "steps", start + 60_000L, 2500.0, "backfill-steps")
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val key = bands(context).single().sessionKey
            // Simulate an archive produced by the old code: missing attributable series and old signature format.
            ActivityDatabase(context).use { helper ->
                helper.writableDatabase.delete(ActivityDatabase.SERIES, "metric='steps'", null)
                helper.writableDatabase.execSQL(
                    "UPDATE ${ActivityDatabase.STATE} SET legacy_signature='old-format-signature' WHERE id=1"
                )
            }
            assertTrue("old archive signature must trigger backfill", ActivityMigration.isStale(context))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val afterBackfill = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT COUNT(*),MAX(value) FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'",
                    arrayOf(key)
                ).use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }
            }
            assertEquals(1L, afterBackfill.first)
            assertEquals(2500.0, afterBackfill.second, 0.0)
            assertTrue("repeatable backfill must be idempotent", ActivityMigration.migrateAll(context).complete)
            assertEquals(afterBackfill, ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT COUNT(*),MAX(value) FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'",
                    arrayOf(key)
                ).use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }
            })
            // Later source cleanup must not delete the already secured archive row.
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("DELETE FROM observations WHERE metric='steps'")
            }
            assertTrue("source cleanup must mark archive stale", ActivityMigration.isStale(context))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertEquals("secured archive row must survive source cleanup", 1L, ActivityDatabase(context).use { helper ->
                helper.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'", arrayOf(key))
            })

            // If source rows are already gone before backfill, nothing may be invented.
            addBand(empty, "CIRQA-FIX-NOSRC", start, 1800.0, sha = null, extra = mapOf("activity_calories" to 70.0))
            assertTrue(ActivityMigration.migrateAll(empty).complete)
            val emptyKey = bands(empty).single().sessionKey
            ActivityDatabase(empty).use { helper ->
                helper.writableDatabase.execSQL("UPDATE ${ActivityDatabase.STATE} SET legacy_signature='old-format-signature' WHERE id=1")
            }
            assertTrue(ActivityMigration.migrateAll(empty).complete)
            assertEquals("no source data must produce no invented steps", 0L, ActivityDatabase(empty).use { helper ->
                helper.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES} WHERE activity_key=? AND metric='steps'", arrayOf(emptyKey))
            })
        } finally {
            cleanup(context); cleanup(empty)
        }
    }

    @Test
    fun f1ListDetailDiagramsAndExportMatchBeforeAndAfterMigration() {
        val context = isolated("fix-f1-read-paths")
        try {
            val start = 1_700_300_000_000L
            addBand(context, "CIRQA-FIX-READ", start, 1800.0, sha = null,
                extra = mapOf("activity_sport" to 1.0, "activity_calories" to 240.0, "activity_distance" to 4200.0))
            addObservation(context, "CIRQA-FIX-READ", "heart_rate", "bpm", start + 60_000L, 122.0, "read-heart")
            addObservation(context, "CIRQA-FIX-READ", "spo2", "percent", start + 90_000L, 97.0, "read-spo2")
            addObservation(context, "CIRQA-FIX-READ", "steps", "steps", start + 120_000L, 3300.0, "read-steps")
            addObservation(context, "CIRQA-FIX-READ", "speed", "m/s", start + 150_000L, 3.1, "read-speed")
            addObservation(context, "CIRQA-FIX-READ", "distance", "m", start + 180_000L, 500.0, "read-distance")
            addObservation(context, "CIRQA-FIX-READ", "active_calories", "kcal", start + 210_000L, 150.0, "read-active-calories")
            CirqaDatabase(context).use { helper ->
                helper.ensureHistoricalStoreCopied()
                UnifiedMeasurements(helper.writableDatabase).ensureSchema()
                UnifiedMeasurements(helper.writableDatabase).refresh()
            }
            addUnifiedBand(context, "CIRQA-FIX-READ", "heart_rate", "bpm", start + 60_000L, 122.0, "read-unified-heart", fitMessage = 20)
            addUnifiedBand(context, "CIRQA-FIX-READ", "spo2_percent", "percent", start + 90_000L, 97.0, "read-unified-spo2", fitMessage = 269)
            val trackId = addTrack(context, start + 30_000L, start + 900_000L, points = 4)

            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            val legacySnapshot = legacyPort.read { false }
            val legacySessions = legacySnapshot.sessions
            val legacyKey = legacySessions.single().sessionKey
            val legacyProfiles = legacySnapshot.profilesBySessionKey
            val legacyTracks = PositionTrackStore(context).use { it.sessions() }
            val legacyPoints = PositionTrackStore(context).use { it.points(trackId) }
            val legacyListKeys = ActivityCatalog.merge(legacySessions, legacyTracks, System.currentTimeMillis()).map { it.key }
            val track = legacyTracks.single { it.id == trackId }
            val request = PositionTrackHealthReadRequest(track.startMs - 60_000L, (track.endMs ?: System.currentTimeMillis()) + 60_000L)
            val legacyProjected = PositionTrackHealthProjector.project(DatabasePositionTrackHealthReadPort(context).read(request))
            assertTrue("legacy heart-rate export fixture must be visible", legacyProjected["heartRateBpm"].orEmpty().isNotEmpty())
            assertTrue("legacy SpO2 export fixture must be visible", legacyProjected["spo2Percent"].orEmpty().isNotEmpty())
            val legacyGeoJson = PositionGeoJson.export(track, legacyPoints, legacyProjected)

            assertTrue(ActivityMigration.migrateAll(context).complete)
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            assertEquals("list entries must match before/after", legacyListKeys, loaded.entries.map { it.key })
            assertEquals("detail/diagram heart and oxygen profiles must match before/after",
                legacyProfiles[legacyKey], loaded.profilesByKey[legacyKey])
            assertEquals("GPS points must match before/after", legacyPoints, loaded.pointsByKey.getValue(loaded.entries.single { it.band != null }.key))
            val afterBand = loaded.entries.single { it.band != null }.band!!
            assertEquals(240.0, afterBand.calories ?: -1.0, 0.0)
            assertEquals(4200.0, afterBand.distanceMeters ?: -1.0, 0.0)
            assertEquals(1, afterBand.sport)
            val afterTracks = ActivityRepository.positionTracks(context)
            assertEquals(legacyTracks.map { it.id to it.startMs }, afterTracks.map { it.id to it.startMs })
            val afterPoints = ActivityRepository.points(context, trackId)
            assertEquals(legacyPoints, afterPoints)
            val afterProjected = PositionTrackHealthProjector.project(ActivityRepository.health(context, request))
            assertEquals("health export data must match before/after", legacyProjected, afterProjected)
            val afterGeoJson = PositionGeoJson.export(afterTracks.single { it.id == trackId }, afterPoints, afterProjected)
            assertEquals("track export must match before/after", legacyGeoJson, afterGeoJson)
            val metrics = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT DISTINCT metric FROM ${ActivityDatabase.SERIES} WHERE activity_key=? ORDER BY metric",
                    arrayOf(legacyKey)
                ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
            }
            assertTrue("steps must be archived: $metrics", "steps" in metrics)
            assertTrue("active_calories must be archived: $metrics", "active_calories" in metrics)
            assertTrue("speed must be archived: $metrics", "speed" in metrics)
            assertTrue("distance must be archived: $metrics", "distance" in metrics)
            assertTrue("heart_rate must be archived: $metrics", "heart_rate" in metrics)
        } finally {
            cleanup(context)
        }
    }

    // ---- F2 ----

    @Test
    fun f2SignatureStaysStableForAbsentAndEmptyTrackStoreAndDetectsLaterChangesAndAbortResume() {
        val absent = isolated("fix-f2-absent")
        val empty = isolated("fix-f2-empty")
        val filled = isolated("fix-f2-filled")
        val aborted = isolated("fix-f2-aborted")
        try {
            val start = 1_700_400_000_000L
            val trackFile = "position_tracks.db"

            // absent store: migration must neither create the store nor cause a second migration on first load.
            addBand(absent, "CIRQA-FIX-F2", start, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            assertFalse(absent.getDatabasePath(trackFile).isFile)
            assertTrue(ActivityMigration.migrateAll(absent).complete)
            assertFalse("migration must not create an absent track store", absent.getDatabasePath(trackFile).isFile)
            val absentBefore = stateRow(absent)
            val absentLoaded = ActivityRepository.load(absent)
            assertTrue(absentLoaded.fromDatabase)
            assertEquals("first load after absent-track migration must keep state/signature", absentBefore, stateRow(absent))
            assertFalse(ActivityMigration.isStale(absent))

            // empty store: same source state as absent for the track signature.
            addBand(empty, "CIRQA-FIX-F2", start, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            PositionTrackStore(empty).use { it.sessions() }
            assertTrue(empty.getDatabasePath(trackFile).isFile)
            assertTrue(ActivityMigration.migrateAll(empty).complete)
            val emptyBefore = stateRow(empty)
            val emptyLoaded = ActivityRepository.load(empty)
            assertTrue(emptyLoaded.fromDatabase)
            assertEquals("first load after empty-track migration must keep state/signature", emptyBefore, stateRow(empty))
            assertFalse(ActivityMigration.isStale(empty))
            assertEquals("absent and empty track stores must have identical signatures",
                absentBefore.substringAfterLast("|"), emptyBefore.substringAfterLast("|"))

            // filled store and real later change: first load stable, later new track is detected and resynced.
            addBand(filled, "CIRQA-FIX-F2", start, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            addTrack(filled, start + 60_000L, start + 600_000L, points = 2)
            assertTrue(ActivityMigration.migrateAll(filled).complete)
            val filledBefore = stateRow(filled)
            assertTrue(ActivityRepository.load(filled).fromDatabase)
            assertEquals("first load after filled-track migration must keep state/signature", filledBefore, stateRow(filled))
            addTrack(filled, start + 3_600_000L, start + 3_900_000L, points = 2)
            assertTrue("real later track change must be detected", ActivityMigration.isStale(filled))
            val resynced = ActivityRepository.load(filled)
            assertTrue(resynced.fromDatabase)
            assertEquals(2, resynced.entries.count { it.track != null })
            assertFalse(ActivityMigration.isStale(filled))
            assertEquals(2L, ActivityDatabase(filled).use { helper ->
                helper.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}")
            })

            // abort before bands, restart: no empty track store is created and resume keeps the same stable signature.
            addBand(aborted, "CIRQA-FIX-F2", start, 900.0, sha = null, extra = mapOf("activity_calories" to 90.0))
            ActivityDatabase(aborted).use { helper ->
                helper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_band BEFORE INSERT ON ${ActivityDatabase.BAND} BEGIN SELECT RAISE(ABORT, 'SECRET_F2_MARKER'); END"
                )
            }
            val failed = ActivityMigration.migrateBatch(aborted, 64)
            assertEquals("FAILED", failed.status)
            assertFalse("failure must not expose marker", failed.lastError.orEmpty().contains("SECRET_F2_MARKER"))
            assertFalse("aborted migration must not create track store", aborted.getDatabasePath(trackFile).isFile)
            val fallback = ActivityRepository.load(aborted)
            assertFalse(fallback.fromDatabase)
            assertEquals(1, fallback.entries.count { it.band != null })
            ActivityDatabase(aborted).use { helper ->
                helper.writableDatabase.execSQL("DROP TRIGGER fail_band")
            }
            val restarted = Isolated(ApplicationProvider.getApplicationContext(), aborted.root, aborted.namespace)
            assertTrue(ActivityMigration.migrateAll(restarted).complete)
            val abortedBefore = stateRow(restarted)
            assertTrue(ActivityRepository.load(restarted).fromDatabase)
            assertEquals("resumed migration must keep state/signature on first load", abortedBefore, stateRow(restarted))
            assertFalse(ActivityMigration.isStale(restarted))
        } finally {
            listOf(absent, empty, filled, aborted).forEach(::cleanup)
        }
    }

    // ---- F3 ----

    private fun seedForMalformedBackup(context: Isolated): String {
        val start = 1_700_500_000_000L
        addBand(context, "CIRQA-FIX-B3", start, 1800.0, sha = null,
            extra = mapOf("activity_sport" to 2.0, "activity_calories" to 180.0))
        addObservation(context, "CIRQA-FIX-B3", "steps", "steps", start + 60_000L, 2500.0, "b3-steps")
        addTrack(context, start + 30_000L, start + 900_000L, points = 2)
        assertTrue(ActivityMigration.migrateAll(context).complete)
        return bands(context).single().sessionKey
    }

    @Test
    fun f3V23MalformedRequiredFieldsAreRejectedBeforeRestoreAndTargetStaysUntouched() {
        val source = isolated("fix-f3-src")
        val target = isolated("fix-f3-tgt")
        try {
            val sourceKey = seedForMalformedBackup(source)
            ActivityDatabase(source).use { helper ->
                helper.writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO ${ActivityDatabase.PREFERENCES}(activity_key,manual_sport,hidden,saved_json,places_json,multi_profile_json,updated_at_ms) VALUES(?,17,0,?,?,NULL,1)",
                    arrayOf<Any>(sourceKey, """{"saved":true}""", """{"area":"Synthetic"}""")
                )
            }
            seedForMalformedBackup(target)
            val valid = backup(source)
            val targetBefore = archiveSnapshot(target)
            assertTrue("target fixture must contain archive rows", targetBefore.isNotEmpty())

            fun bandMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "band" }
                assertTrue("band row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }
            fun seriesMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "series" }
                assertTrue("series row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }
            fun prefMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "pref" }
                assertTrue("pref row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }
            fun stateMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "state" }
                assertTrue("state row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }
            fun pointMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "point" }
                assertTrue("point row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }
            fun trackMutation(label: String, transform: (JSONObject) -> Unit): Pair<String, (MutableList<String>) -> Unit> = label to { lines ->
                val index = lines.indexOfFirst { JSONObject(it).optString("kind") == "track" }
                assertTrue("track row required for $label", index >= 0)
                val o = JSONObject(lines[index]); transform(o); lines[index] = o.toString()
            }

            val mutations = listOf(
                bandMutation("band missing source_device") { it.remove("source_device") },
                bandMutation("band missing source_record") { it.remove("source_record") },
                bandMutation("band wrong type source_device") { it.put("source_device", 7) },
                bandMutation("band null source_record") { it.put("source_record", JSONObject.NULL) },
                bandMutation("band missing updated_at_ms") { it.remove("updated_at_ms") },
                bandMutation("band wrong type duration_s") { it.put("duration_s", "long") },
                bandMutation("band end before start") { it.put("end_ms", 1L) },
                seriesMutation("series missing unit") { it.remove("unit") },
                seriesMutation("series wrong type v") { it.put("v", "2.6") },
                seriesMutation("series missing origin") { it.remove("origin") },
                trackMutation("track missing updated") { it.remove("updated") },
                trackMutation("track missing key") { it.remove("key") },
                pointMutation("point missing track") { it.remove("track") },
                pointMutation("point latitude out of range") { it.put("lat", 91.0) },
                prefMutation("pref missing hidden") { it.remove("hidden") },
                prefMutation("pref wrong type hidden") { it.put("hidden", "yes") },
                prefMutation("pref wrong type sport") { it.put("sport", "runner") },
                stateMutation("state missing phase") { it.remove("phase") },
                stateMutation("state invalid status") { it.put("status", "DONE") },
                stateMutation("state wrong type bands") { it.put("bands", "many") },
                stateMutation("state missing updated") { it.remove("updated") },
            )
            for ((label, transform) in mutations) {
                val malformed = rewriteActivityEntry(valid, transform)
                var accepted = false
                try {
                    DatabaseBackup.prepareRestore(target, ByteArrayInputStream(malformed)).use { accepted = true }
                } catch (_: Exception) {
                    accepted = false
                }
                assertFalse("$label must be rejected before restore", accepted)
                assertEquals("$label must not mutate target", targetBefore, archiveSnapshot(target))
            }
            // The valid archive itself still passes preparation unchanged.
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(valid)).use { plan ->
                assertEquals(23, plan.version)
            }
        } finally {
            cleanup(source); cleanup(target)
        }
    }

    @Test
    fun f3V23RoundTripAndRealV21V22FixturesRebuildAfterRestore() {
        val source = isolated("fix-f3-roundtrip-src")
        val v23 = isolated("fix-f3-roundtrip-v23")
        val v21 = isolated("fix-f3-real-v21")
        val v22 = isolated("fix-f3-derived-v22")
        val v20 = isolated("fix-f3-real-v20")
        try {
            val key = seedForMalformedBackup(source)
            val sourceSnapshot = archiveSnapshot(source)
            val sourceEntries = ActivityRepository.load(source).entries.map { it.key }
            val archive = backup(source)
            DatabaseBackup.prepareRestore(v23, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(23, plan.version)
                DatabaseBackup.restore(v23, plan)
            }
            assertEquals("v23 roundtrip must preserve archive exactly", sourceSnapshot, archiveSnapshot(v23))
            assertEquals(sourceEntries, ActivityRepository.load(v23).entries.map { it.key })

            // Real old-build fixture (wave15b1 v21) and a v22 variant derived synthetically by changing only the manifest version.
            val realV21 = assetBytes("wave15b1_v21_backup.b64")
            val derivedV22 = rewriteManifestVersion(realV21, 22)
            val realV20 = assetBytes("wave15b1_v20_backup.b64")
            val oldBackups = listOf(
                Triple("v21", realV21, 21) to v21,
                Triple("v22-derived", derivedV22, 22) to v22,
                Triple("v20", realV20, 20) to v20,
            )
            for ((spec, target) in oldBackups) {
                val (label, bytes, version) = spec
                // Start with a populated archive to prove old backups clear it and rebuild from restored legacy rows.
                addBand(target, "CIRQA-FIX-OLD", 1_700_600_000_000L, 600.0, sha = null, extra = mapOf("activity_calories" to 50.0))
                assertTrue(ActivityMigration.migrateAll(target).complete)
                assertTrue(ActivityDatabase(target).use { it.readableDatabase.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}") } > 0L)
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(bytes)).use { plan ->
                    assertEquals("$label plan version", version, plan.version)
                    DatabaseBackup.restore(target, plan)
                }
                ActivityDatabase(target).use { helper ->
                    val db = helper.readableDatabase
                    assertEquals("$label must clear archived bands", 0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                    assertEquals("$label must clear archived series", 0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}"))
                    val state = db.rawQuery("SELECT status,phase FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { c ->
                        assertTrue(c.moveToFirst()); c.getString(0) to c.getString(1)
                    }
                    assertEquals("$label must leave migration pending", "PENDING" to "TRACKS", state)
                }
                val fallback = ActivityRepository.load(target)
                assertFalse("$label restore must not pretend archive is ready", fallback.fromDatabase)
                assertTrue("$label must expose pending migration", fallback.migration.pending)
                val migrated = ActivityMigration.migrateAll(target)
                assertTrue("$label activity rebuild failed: ${migrated.lastError}", migrated.complete)
                assertFalse("$label rebuilt archive must be current", ActivityMigration.isStale(target))
                assertTrue("$label rebuilt archive must be served", ActivityRepository.load(target).fromDatabase)
            }
        } finally {
            listOf(source, v23, v21, v22, v20).forEach(::cleanup)
        }
    }

    // ---- F4 ----

    @Test
    fun f4ProtectedWindowBeforeFirstLiveDayKeepsAllProtectedRawDataAndReportsVisibleBlockerAfterRestart() {
        val context = isolated("fix-f4-protected")
        try {
            AggregationPreferences.save(context, settings(rawDays = 1, sleepDays = 0))
            val day4Noon = dayStart(4) + 12L * 3_600_000L
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                w.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','activity_duration',?,1800,'s','f4-activity')",
                    arrayOf(day4Noon)
                )
                w.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','sleep_level',?,1,'profile_code','f4-sleep')",
                    arrayOf(day4Noon)
                )
                repeat(12) { i ->
                    w.execSQL(
                        "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','heart_rate',?,?, 'bpm',?)",
                        arrayOf<Any>(day4Noon + i * 60_000L, 70.0 + i, "f4-heart-$i")
                    )
                }
                assertTrue(db.insertLine(reading(day4Noon + 60_000L, 6, "bpm", 71.0)))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(day4Noon)}","code":3}"""))
            }
            val trackId = addTrack(context, day4Noon - 3_600_000L, day4Noon + 1_800_000L, points = 3)
            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("maintenance must report blocker instead of failing: ${AggregationMaintenanceDiagnostics.read(context).lastFailure}", outcome.failed)
            var diag = AggregationMaintenanceDiagnostics.read(context)
            assertTrue("FIT blocker must be visible: ${diag.blockers}", diag.blockers.contains("protected activity window"))
            assertEquals("activity-window", diag.liveBlocker)
            assertTrue("protected window count must be visible", diag.liveProtectedWindows > 0)
            CirqaDatabase(context).use { db ->
                val w = db.readableDatabase
                assertEquals("live raw event must remain", 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals("FIT heart-rate raw rows must remain", 12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals("protected activity must remain", 1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='activity_duration'"))
                assertEquals("sleep row must remain", 1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='sleep_level'"))
                assertEquals("band status event must remain", 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='band_activity'"))
                assertTrue("live cutoff must stop before protected day", LiveRollups.liveCutoff(w) <= day4Noon)
            }
            assertEquals(3, PositionTrackStore(context).use { it.points(trackId) }.size)
            // Process restart: same safe blocker, no exception, no data loss.
            val restarted = Isolated(ApplicationProvider.getApplicationContext(), context.root, context.namespace)
            val second = AggregationMaintenance.runPostSyncMaintenance(restarted)
            assertFalse("restart must not fail: ${AggregationMaintenanceDiagnostics.read(restarted).lastFailure}", second.failed)
            diag = AggregationMaintenanceDiagnostics.read(restarted)
            assertEquals("activity-window", diag.liveBlocker)
            CirqaDatabase(restarted).use { db ->
                assertEquals(1L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals(1L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='band_activity'"))
            }
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun f4LaterSuccessfulRetryDeletesOnlyAfterProofAndKeepsYesterdayRawAfterRestart() {
        val context = isolated("fix-f4-retry")
        try {
            AggregationPreferences.save(context, settings(rawDays = 1))
            val day4Noon = dayStart(4) + 12L * 3_600_000L
            val yesterdayNoon = dayStart(1) + 12L * 3_600_000L
            val day5Noon = dayStart(5) + 12L * 3_600_000L
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                assertTrue(db.insertLine(reading(day4Noon, 6, "bpm", 72.0)))
                assertTrue(db.insertLine(reading(day4Noon + 60_000L, 6, "bpm", 73.0)))
                assertTrue(db.insertLine(reading(yesterdayNoon, 6, "bpm", 74.0)))
                // Closed band status and GPS track on day 5 protect a day before the first live day, then are removed.
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(day5Noon)}","code":3}"""))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(day5Noon + 3_600_000L)}","code":0}"""))
            }
            val trackId = addTrack(context, day5Noon, day5Noon + 3_600_000L, points = 2)
            val first = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("first pass must not fail: ${AggregationMaintenanceDiagnostics.read(context).lastFailure}", first.failed)
            var diag = AggregationMaintenanceDiagnostics.read(context)
            assertEquals("activity-window", diag.liveBlocker)
            assertEquals(0, diag.liveDeleted)
            CirqaDatabase(context).use { db ->
                assertEquals(3L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertTrue(LiveRollups.liveCutoff(db.readableDatabase) <= day5Noon)
            }
            // Remove the temporary protection (user deletes track/status events) and restart the process.
            PositionTrackStore(context).use { it.deleteSession(trackId) }
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("DELETE FROM events WHERE kind='band_activity'")
            }
            val restarted = Isolated(ApplicationProvider.getApplicationContext(), context.root, context.namespace)
            val second = AggregationMaintenance.runPostSyncMaintenance(restarted)
            assertFalse("retry must not fail: ${AggregationMaintenanceDiagnostics.read(restarted).lastFailure}", second.failed)
            diag = AggregationMaintenanceDiagnostics.read(restarted)
            assertEquals("", diag.liveBlocker)
            assertEquals(2, diag.liveDeleted)
            CirqaDatabase(restarted).use { db ->
                val w = db.readableDatabase
                assertEquals("only yesterday's raw reading may remain", 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertTrue("day-4 raw readings must be gone after proof", w.count("SELECT COUNT(*) FROM events WHERE kind='reading' AND dashboard_time < '${CirqaDatabase.timeKey(Instant.ofEpochMilli(dayStart(1)))}'") == 0L)
                assertTrue(LiveRollups.liveCutoff(w) >= dayStart(1))
            }
            assertEquals("complete", diag.status)
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun f4EmptyWindowsDayBoundariesAndDstAreHandledOnProtectedThenSuccessfulRetention() {
        val berlin = ZoneId.of("Europe/Berlin")
        val scenarios = listOf(
            "spring-forward" to LocalDate.of(2026, 3, 29),
            "fall-back" to LocalDate.of(2026, 10, 25),
        )
        for ((label, dstDay) in scenarios) {
            val context = isolated("fix-f4-dst-$label")
            try {
                val nextDay = dstDay.plusDays(1)
                val cutoffDay = dstDay.plusDays(2)
                val nowMs = cutoffDay.atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
                val policy = AggregationPolicy.defaults().toMutableMap().apply {
                    put(Resolution.FIVE_MINUTES, TierRetention(true, Duration.ofDays(10)))
                    put(Resolution.FIFTEEN_MINUTES, TierRetention(true, Duration.ofDays(15)))
                }
                val firstDayStart = dayStart(berlin, dstDay)
                val secondDayStart = dayStart(berlin, nextDay)
                val rangeEnd = dayStart(berlin, cutoffDay)
                val retentionCutoff = secondDayStart
                val dstHours = (secondDayStart - firstDayStart) / 3_600_000L
                assertEquals("$label local day length", if (label == "spring-forward") 23L else 25L, dstHours)
                val e1 = dstDay.atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()
                val e2 = nextDay.atTime(12, 0).atZone(berlin).toInstant().toEpochMilli()

                CirqaDatabase(context).use { db ->
                    db.ensureHistoricalStoreCopied()
                    assertTrue(db.insertLine(reading(e1, 6, "bpm", 70.0)))
                    assertTrue(db.insertLine(reading(e2, 6, "bpm", 71.0)))
                    UnifiedMeasurements(db.writableDatabase).refresh()
                    FineObservationRollups.recompute(
                        db.writableDatabase, berlin, firstDayStart, rangeEnd, rangeEnd,
                        setOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES), live = true
                    )
                }
                // Protected safe cutoff before the first live day: empty verification range, no exception, blocker visible.
                val protectedBeforeFirst = listOf(dayStart(berlin, dstDay.minusDays(1)) to firstDayStart)
                CirqaDatabase(context).use { db ->
                    val report = LiveRollups.thinWithReport(
                        db.writableDatabase, berlin, nowMs, ObservationRollups.Retention(1, 0, 0),
                        protectedBeforeFirst, policy
                    )
                    assertEquals("$label protected deleted", 0, report.deletedEvents)
                    assertEquals("$label protected blocker", "activity-window", report.blocker)
                    assertTrue("$label protected windows", report.protectedWindows >= 1)
                    assertEquals("$label cutoff stops before live start", dayStart(berlin, dstDay.minusDays(1)), LiveRollups.liveCutoff(db.readableDatabase))
                    assertEquals("$label raw kept", 2L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                    val rule = policy.getValue(Resolution.FIVE_MINUTES)
                    assertTrue("$label inverted fine window must be empty",
                        FineObservationRollups.verifyActive(
                            db.readableDatabase, berlin, firstDayStart, firstDayStart - 1, firstDayStart,
                            mapOf(Resolution.FIVE_MINUTES to rule), nowMs, live = true
                        ).isEmpty())
                    assertTrue("$label equal fine window must be empty",
                        FineObservationRollups.verifyActive(
                            db.readableDatabase, berlin, firstDayStart, firstDayStart, firstDayStart,
                            mapOf(Resolution.FIVE_MINUTES to rule), nowMs, live = true
                        ).isEmpty())
                    assertTrue("$label inverted coarse window must be empty",
                        LiveRollups.verifyActive(
                            db.readableDatabase, berlin, firstDayStart, firstDayStart - 1, policy, nowMs
                        ).isEmpty())
                }
                // Process restart: protection gone, rollups proven across DST boundaries, raw deletion succeeds.
                CirqaDatabase(context).use { db ->
                    val report = LiveRollups.thinWithReport(
                        db.writableDatabase, berlin, nowMs, ObservationRollups.Retention(1, 0, 0),
                        emptyList(), policy
                    )
                    assertEquals("$label retry deleted", 1, report.deletedEvents)
                    assertNull("$label retry blocker: ${report.blocker}", report.blocker)
                    assertEquals("$label retry cutoff", retentionCutoff, LiveRollups.liveCutoff(db.readableDatabase))
                    assertEquals("$label retry raw kept for yesterday", 1L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                }
            } finally {
                cleanup(context)
            }
        }
    }
}
