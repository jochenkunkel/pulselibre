package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityKeys
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.ActivitySavedStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

/**
 * Independent review tests for #1439/#1440/#1441 (test-only branch).
 * Uses isolated synthetic databases and emits non-sensitive timing lines (REVIEW_T6 ...).
 */
@RunWith(AndroidJUnit4::class)
class ActivityRetentionReviewInstrumentedTest {
    private val zone: ZoneId = ZoneId.systemDefault()

    private class ReviewContext(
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

    private fun isolated(label: String = "activity-review"): ReviewContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "$label-").toFile()
        return ReviewContext(base, root, "$label-${UUID.randomUUID()}-")
    }

    private fun cleanup(context: ReviewContext) {
        context.clearPreferences()
        context.root.deleteRecursively()
    }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun dayStart(daysAgo: Long): Long =
        LocalDate.now(zone).minusDays(daysAgo).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun reading(ms: Long, service: Int, field: String, value: Number): String =
        """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":$service,"$field":$value}"""

    // ---- synthetic fixture helpers ----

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
                    arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", start, "review-decoder", "review-profile")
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
                        arrayOf<Any>(sample, device, metric, at, sha, ord, 18, 7, "PROFILE_VALID", "review-decoder")
                    )
                }
            }
            add("activity_duration", duration, "s", start, "duration")
            extra.forEach { (k, v) -> add(k, v, if (k == "activity_sport") "profile_code" else "unit", start, k) }
            laps.forEachIndexed { i, (offset, value) -> add("lap_elapsed_time", value, "s", start + offset, "lap$i", ordinal + 1) }
        }
    }

    private fun addSeriesObservation(
        context: Context,
        device: String,
        metric: String,
        unit: String,
        at: Long,
        value: Double,
        sample: String,
        sha: String? = null,
        ordinal: Int = 2,
        globalMessage: Int = 18,
        fieldNumber: Int = 7,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            if (sha != null) {
                db.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", at, "review-decoder", "review-profile")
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
                    arrayOf<Any>(sample, device, metric, at, sha, ordinal, globalMessage, fieldNumber, "PROFILE_VALID", "review-decoder")
                )
            }
        }
    }

    private fun addProfile(
        context: Context,
        device: String,
        heart: List<Pair<Long, Double>>,
        oxygen: List<Pair<Long, Double>> = emptyList(),
        sha: String? = null,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            fun add(metric: String, unit: String, t: Long, v: Double, message: Int, suffix: String) {
                db.execSQL(
                    "INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band',?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, t, v, unit, message)
                )
                val sample = "$device-$t-$suffix${if (sha != null) "-$sha" else ""}"
                db.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, t, v, unit, sample)
                )
                if (sha != null) {
                    db.execSQL(
                        """INSERT OR REPLACE INTO fit_observation_provenance
                           (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                           VALUES(?,?,?,?,?,?,?,?,?,?)""",
                        arrayOf<Any>(sample, device, metric, t, sha, 2, message, 3, "PROFILE_VALID", "review-decoder")
                    )
                }
            }
            heart.forEach { (t, v) -> add("heart_rate", "bpm", t, v, 20, "heart") }
            oxygen.forEach { (t, v) -> add("spo2_percent", "percent", t, v, 269, "spo2") }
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

    private fun bandSessions(context: Context): List<BandSession> =
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            DatabaseActivitiesReadPort.readBandSessions(helper.writableDatabase)
        }

    private data class RichFixture(
        val start: Long,
        val legacyStart: Long,
        val sha: String,
        val keyA: String,
        val keyB: String,
        val trackId: Long,
    )

    private fun createRichFixture(context: ReviewContext): RichFixture {
        val start = 1_700_000_000_000L
        val legacyStart = start + 3_600_000L
        val sha = "a".repeat(64)
        addBand(
            context, "CIRQA-REVIEW-A", start, 1800.0, sha = sha,
            extra = mapOf(
                "activity_sport" to 1.0,
                "activity_calories" to 320.0,
                "activity_distance" to 4200.0,
                "activity_timer_time" to 1700.0,
                "activity_moving_time" to 1600.0
            ),
            laps = listOf(300_000L to 300.0, 600_000L to 610.0)
        )
        addProfile(
            context, "CIRQA-REVIEW-A",
            heart = listOf(start + 60_000L to 120.0, start + 120_000L to 150.0),
            oxygen = listOf(start + 60_000L to 97.0),
            sha = sha
        )
        addSeriesObservation(
            context, "CIRQA-REVIEW-A", "steps", "steps", start + 30_000L, 2500.0,
            "steps-a", sha = sha, globalMessage = 20, fieldNumber = 3
        )
        val trackId = addTrack(context, start + 30_000L, start + 900_000L, points = 4)
        addBand(
            context, "CIRQA-REVIEW-B", legacyStart, 900.0, sha = null,
            extra = mapOf("activity_sport" to 2.0, "activity_calories" to 120.0)
        )
        addProfile(
            context, "CIRQA-REVIEW-B",
            heart = listOf(legacyStart + 60_000L to 110.0),
            sha = null
        )
        val bands = bandSessions(context)
        val a = bands.first { it.sourceDeviceId == "CIRQA-REVIEW-A" }
        val b = bands.first { it.sourceDeviceId == "CIRQA-REVIEW-B" }
        ActivityTypeStore.set(context, a.sessionKey, 17)
        ActivitySavedStore.save(context, a.sessionKey, """{"saved":true,"synthetic":1}""")
        context.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_PLACES, Context.MODE_PRIVATE).edit()
            .putString(a.sessionKey, """{"area":"Synthetic Park","from":"","to":""}""").commit()
        context.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_MULTI_PROFILE, Context.MODE_PRIVATE).edit()
            .putStringSet(a.sessionKey, setOf("heart_rate", "speed")).commit()
        ActivityTypeStore.set(context, b.sessionKey, 2)
        return RichFixture(start, legacyStart, sha, a.sessionKey, b.sessionKey, trackId)
    }

    private fun legacyView(context: Context): List<BandSession> {
        val snapshot = DatabaseActivitiesReadPort(context, refreshProjection = {}).read { false }
        return snapshot.sessions.sortedByDescending { it.startMs }
    }

    // ---- archive snapshots / zip helpers ----

    private data class ArchiveSnapshot(
        val bands: List<String>, val series: List<String>, val laps: List<String>,
        val tracks: List<String>, val points: List<String>, val prefs: List<String>, val state: List<String>,
    )

    private fun snapshot(context: Context, includeUnifiedBand: Boolean = true): ArchiveSnapshot =
        ActivityDatabase(context).use { helper ->
            val db = helper.readableDatabase
            fun rows(sql: String): List<String> = db.rawQuery(sql, null).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add((0 until c.columnCount).joinToString("|") { i ->
                            if (c.isNull(i)) "<null>" else c.getString(i)
                        })
                    }
                }
            }
            val seriesFilter = if (includeUnifiedBand) "" else "WHERE origin<>'unified_band' "
            ArchiveSnapshot(
                rows("SELECT activity_key,legacy_key,start_ms,duration_s,end_ms,avg_hr,max_hr,calories,sport,distance_m,timer_s,avg_speed_mps,training_effect,moving_s,extras_json,source_device,source_record,source_sha256,completeness,completeness_reason FROM ${ActivityDatabase.BAND} ORDER BY activity_key"),
                rows("SELECT activity_key,metric,unit,measured_at_ms,value,source,quality,device_id,sample_id,source_sha256,origin FROM ${ActivityDatabase.SERIES} $seriesFilter ORDER BY activity_key,metric,unit,measured_at_ms,device_id,sample_id,source"),
                rows("SELECT activity_key,at_ms,metric,value,device_id,source_sha256 FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric,device_id"),
                rows("SELECT track_id,track_key,start_ms,end_ms,label FROM ${ActivityDatabase.TRACKS} ORDER BY track_id"),
                rows("SELECT track_id,time_ms,provider,lat,lon,accuracy_m,altitude_m,speed_mps,bearing_deg FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider"),
                rows("SELECT activity_key,manual_sport,hidden,saved_json,places_json,multi_profile_json FROM ${ActivityDatabase.PREFERENCES} ORDER BY activity_key"),
                rows("SELECT status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,band_cursor_key,migrated_bands,migrated_tracks,last_error,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1")
            )
        }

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

    private fun legacyArchive(archive: ByteArray, version: Int): ByteArray {
        val entries = zipEntries(archive)
        entries.remove("activity_database.jsonl")
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        manifest.getJSONObject("entries").remove("activity_database.jsonl")
        manifest.put("version", version)
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return zipBytes(entries)
    }

    private fun backup(context: Context): ByteArray =
        ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

    // ---- trigger helpers ----

    private fun createTrigger(context: Context, name: String, table: String, event: String, whenClause: String, marker: String) {
        ActivityDatabase(context).use { helper ->
            val condition = if (whenClause.isBlank()) "" else "WHEN $whenClause "
            helper.writableDatabase.execSQL(
                "CREATE TRIGGER $name BEFORE $event ON $table ${condition}BEGIN SELECT RAISE(ABORT, '$marker'); END"
            )
        }
    }

    private fun dropTrigger(context: Context, name: String) {
        ActivityDatabase(context).use { helper ->
            helper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $name")
        }
    }

    private fun settings(rawDays: Int = 1, fineDays: Int = 10, fifteenDays: Int = 15, sleepDays: Int = 0) =
        AggregationPreferences.Settings(rawDays, AggregationPolicy.defaults().toMutableMap().apply {
            put(Resolution.FIVE_MINUTES, de.pulselibre.datenaggregation.Retention(true, Duration.ofDays(fineDays.toLong())))
            put(Resolution.FIFTEEN_MINUTES, de.pulselibre.datenaggregation.Retention(true, Duration.ofDays(fifteenDays.toLong())))
        }, sleepDays)

    private fun commitFitDays(context: ReviewContext, sha: String, daysAgo: List<Long>, samplesPerDay: Int) {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        var ordinal = 1
        for (day in daysAgo) {
            val start = dayStart(day) + 12L * 3_600_000L
            repeat(samplesPerDay) { i ->
                observations += FitHistoricalObservations.Observation(
                    metric = FitHistoricalObservations.Metric.HEART_RATE,
                    timestampEpochMillis = start + i * 5L * 60_000L,
                    value = 60.0 + (ordinal % 20),
                    unit = "bpm",
                    sourceFileSha256 = sha,
                    recordOrdinal = ordinal,
                    globalMessageNumber = 55,
                    fieldNumber = 27,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "$sha-$ordinal",
                    duplicateFingerprint = "$sha-fp-$ordinal",
                )
                ordinal++
            }
        }
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val written = db.commitFitFile(
                sourceSha256 = sha, fileBytes = 4096, relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = System.currentTimeMillis(),
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                reviewCandidates = emptyList(),
                decodedFields = listOf(
                    FitHistoricalObservations.DecodedField(
                        sourceFileSha256 = sha, recordOrdinal = 1, globalMessageNumber = 0, fieldNumber = 0,
                        fieldKind = "STANDARD", baseTypeCode = 0, fieldSize = 1, developerDataIndex = null,
                        bigEndian = false, rawBytes = byteArrayOf(32), timestampEpochMillis = null,
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN,
                    )
                ),
            )
            assertTrue("synthetic FIT data must commit", written > 0)
        }
    }

    // ---- T1: migration parity and completeness ----

    @Test
    fun t1MigrationParityKeepsIdentityFieldsSeriesLapsGpsProfilesAndPreferences() {
        val context = isolated("t1-parity")
        try {
            val fixture = createRichFixture(context)
            val legacyBands = legacyView(context)
            assertEquals(2, legacyBands.size)
            val legacyProfiles = DatabaseActivitiesReadPort(context, refreshProjection = {}).read { false }.profilesBySessionKey
            val legacyPoints = PositionTrackStore(context).use { it.points(fixture.trackId) }

            val fallback = ActivityRepository.load(context)
            assertFalse("before migration the legacy fallback must be used", fallback.fromDatabase)
            assertTrue("pending migration must be visible", fallback.migration.pending)

            val migrated = ActivityMigration.migrateAll(context)
            assertTrue("migration failed: ${migrated.lastError}", migrated.complete)
            assertEquals(2, migrated.migratedBands)
            assertEquals(1, migrated.migratedTracks)
            val loaded = ActivityRepository.load(context)
            assertTrue("completed migration must serve the archive", loaded.fromDatabase)

            val loadedBands = loaded.entries.mapNotNull { it.band }.associateBy { it.sessionKey }
            assertEquals(setOf(fixture.keyA, fixture.keyB), loadedBands.keys)
            val a = loadedBands.getValue(fixture.keyA)
            val b = loadedBands.getValue(fixture.keyB)
            assertEquals("CIRQA-REVIEW-A", a.sourceDeviceId)
            assertEquals("${fixture.sha}:2", a.sourceRecordId)
            assertEquals(fixture.start, a.startMs)
            assertEquals(1800.0, a.durationSeconds, 0.0)
            assertEquals(fixture.start + 1_800_000L, a.endMs)
            assertEquals(1, a.sport)
            assertEquals(320.0, a.calories ?: -1.0, 0.0)
            assertEquals(4200.0, a.distanceMeters ?: -1.0, 0.0)
            assertEquals(1700.0, a.timerSeconds ?: -1.0, 0.0)
            assertEquals(1600.0, a.movingSeconds ?: -1.0, 0.0)
            assertEquals(listOf(300_000L to 300.0, 600_000L to 610.0), a.laps.map { it.atMs - fixture.start to it.values.getValue("lap_elapsed_time") })
            assertEquals("CIRQA-REVIEW-B", b.sourceDeviceId)
            assertEquals("legacy:${fixture.legacyStart}", b.sourceRecordId)
            assertEquals(900.0, b.durationSeconds, 0.0)
            assertEquals(2, b.sport)
            assertEquals(120.0, b.calories ?: -1.0, 0.0)

            assertTrue("FIT source has verified identity -> complete", fixture.keyA !in loaded.incompleteKeys)
            assertTrue("legacy data without provenance must be marked incomplete", fixture.keyB in loaded.incompleteKeys)
            ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                assertEquals("COMPLETE", db.rawQuery("SELECT completeness FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(fixture.keyA)).use { it.moveToFirst(); it.getString(0) })
                assertEquals("PARTIAL", db.rawQuery("SELECT completeness FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(fixture.keyB)).use { it.moveToFirst(); it.getString(0) })
                assertEquals("legacy_without_fit_provenance", db.rawQuery("SELECT completeness_reason FROM ${ActivityDatabase.BAND} WHERE activity_key=?", arrayOf(fixture.keyB)).use { it.moveToFirst(); it.getString(0) })
                val metricsA = db.rawQuery("SELECT DISTINCT metric FROM ${ActivityDatabase.SERIES} WHERE activity_key=?", arrayOf(fixture.keyA)).use { c ->
                    buildSet { while (c.moveToNext()) add(c.getString(0)) }
                }
                assertTrue("FIT-attributed steps series must be archived", "steps" in metricsA)
                assertTrue("activity summaries must be archived", "activity_duration" in metricsA && "activity_calories" in metricsA)
                assertTrue("heart rate series must be archived", "heart_rate" in metricsA)
                assertEquals(2L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.LAPS} WHERE activity_key=?", arrayOf(fixture.keyA)))
                assertEquals(4L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.POINTS} WHERE track_id=?", arrayOf(fixture.trackId.toString())))
                assertEquals(1L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND manual_sport=17 AND saved_json IS NOT NULL AND places_json IS NOT NULL AND multi_profile_json IS NOT NULL", arrayOf(fixture.keyA)))
                assertEquals(1L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES} WHERE activity_key=? AND manual_sport=2", arrayOf(fixture.keyB)))
            }

            val entryA = loaded.entries.first { it.band?.sessionKey == fixture.keyA }
            val entryB = loaded.entries.first { it.band?.sessionKey == fixture.keyB }
            assertNotNull("overlapping GPS track must be attached to activity A", entryA.track)
            assertEquals(fixture.trackId, entryA.track?.id)
            assertTrue("activity B has no GPS track", entryB.track == null)
            assertEquals(4, loaded.pointsByKey.getValue(entryA.key).size)
            loaded.pointsByKey.getValue(entryA.key).zip(legacyPoints).forEach { (stored, legacy) ->
                assertEquals(legacy.timeMs, stored.timeMs)
                assertEquals(legacy.latitude, stored.latitude, 0.000001)
                assertEquals(legacy.longitude, stored.longitude, 0.000001)
                assertEquals(legacy.accuracyMeters ?: -1f, stored.accuracyMeters ?: -1f, 0.0001f)
                assertEquals(legacy.altitudeMeters ?: -1.0, stored.altitudeMeters ?: -1.0, 0.0001)
                assertEquals(legacy.speedMps ?: -1f, stored.speedMps ?: -1f, 0.0001f)
                assertEquals(legacy.bearingDeg ?: -1f, stored.bearingDeg ?: -1f, 0.0001f)
            }
            assertEquals(legacyProfiles.getValue(fixture.keyA).heart.map { it.minute to it.value }, loaded.profilesByKey.getValue(fixture.keyA).heart.map { it.minute to it.value })
            assertEquals(legacyProfiles.getValue(fixture.keyA).oxygen.map { it.minute to it.value }, loaded.profilesByKey.getValue(fixture.keyA).oxygen.map { it.minute to it.value })
            assertEquals(legacyProfiles.getValue(fixture.keyB).heart.map { it.minute to it.value }, loaded.profilesByKey.getValue(fixture.keyB).heart.map { it.minute to it.value })
            assertEquals(
                "repository entries must cover the same activities as the legacy merged catalog",
                ActivityCatalog.merge(legacyBands, PositionTrackStore(context).use { it.sessions() }, System.currentTimeMillis()).map { it.key }.toSet(),
                loaded.entries.map { it.key }.toSet()
            )
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun t1FindingLegacyActivityDropsAvailableStepsAndOtherAttributableSeries() {
        val context = isolated("t1-steps")
        try {
            val start = 1_700_100_000_000L
            addBand(context, "CIRQA-REVIEW-LEGACY", start, 1800.0, sha = null,
                extra = mapOf("activity_calories" to 210.0))
            // Available, device/window-attributable series without FIT provenance.
            val samples = listOf(
                Triple("steps", 2500.0, "steps"),
                Triple("active_calories", 180.0, "kcal"),
                Triple("speed", 2.6, "m/s"),
                Triple("heart_rate", 128.0, "bpm")
            )
            samples.forEachIndexed { i, (metric, value, unit) ->
                addSeriesObservation(context, "CIRQA-REVIEW-LEGACY", metric, unit, start + 60_000L + i * 10_000L,
                    value, "legacy-series-$i")
            }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val key = bandSessions(context).single().sessionKey
            val actual = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery("SELECT DISTINCT metric FROM ${ActivityDatabase.SERIES} WHERE activity_key=? ORDER BY metric", arrayOf(key))
                    .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            }
            assertTrue("step series present in legacy data must be archived; actual=$actual", "steps" in actual)
            assertTrue("active_calories series present in legacy data must be archived; actual=$actual", "active_calories" in actual)
            assertTrue("speed series present in legacy data must be archived; actual=$actual", "speed" in actual)
        } finally {
            cleanup(context)
        }
    }

    // ---- T2: abort and resume ----

    private fun seedAbortFixture(context: ReviewContext): Triple<String, String, RichFixture> {
        val fixture = createRichFixture(context)
        addTrack(context, fixture.start + 3_000_000L, fixture.start + 3_600_000L, points = 2)
        return Triple(fixture.keyA, fixture.keyB, fixture)
    }

    @Test
    fun t2InterruptedMigrationResumesAcrossPhasesWithoutLossDuplicatesOrSensitiveErrors() {
        // Reference fixture for exact content comparison.
        val reference = isolated("t2-ref")
        val r1 = isolated("t2-tracks")
        val r2 = isolated("t2-bands")
        val r3 = isolated("t2-prefs")
        try {
            seedAbortFixture(reference)
            assertTrue(ActivityMigration.migrateAll(reference).complete)
            val expected = snapshot(reference, includeUnifiedBand = false)
            val expectedEntries = legacyView(reference).map { it.sessionKey }.toSet()

            // (a) failure before any track write
            seedAbortFixture(r1)
            val marker = "SECRET_TRIGGER_MARKER_TRACKS"
            createTrigger(r1, "fail_tracks", ActivityDatabase.TRACKS, "INSERT", "", marker)
            val tracksFailed = ActivityMigration.migrateBatch(r1, 64)
            assertEquals("FAILED", tracksFailed.status)
            val tracksError = requireNotNull(tracksFailed.lastError)
            assertTrue(tracksError.startsWith("SQLite"))
            assertFalse("error must not expose trigger message", tracksError.contains(marker))
            assertFalse("error must not expose device identifiers", tracksError.contains("CIRQA-REVIEW"))
            ActivityDatabase(r1).use { helper ->
                val db = helper.readableDatabase
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.POINTS}"))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
            }
            val fallback1 = ActivityRepository.load(r1)
            assertFalse("failed/partial migration must use legacy fallback", fallback1.fromDatabase)
            assertEquals(expectedEntries, fallback1.entries.mapNotNull { it.band?.sessionKey }.toSet())
            assertTrue("fallback must expose failed migration status", fallback1.migration.failed)
            dropTrigger(r1, "fail_tracks")
            val restarted1 = ReviewContext(ApplicationProvider.getApplicationContext(), r1.root, r1.namespace)
            var info1 = ActivityMigration.status(restarted1)
            var rounds = 0
            while (!info1.complete && rounds < 50) {
                info1 = ActivityMigration.migrateBatch(restarted1, 1)
                rounds++
            }
            assertTrue("track failure did not resume to completion: ${info1.lastError}", info1.complete)
            assertEquals("resumed archive must match reference exactly", expected, snapshot(r1, includeUnifiedBand = false))

            // (b) failure during band/series write after a committed partial batch
            seedAbortFixture(r2)
            val partial = ActivityMigration.migrateBatch(r2, 2)
            assertEquals("RUNNING", partial.status)
            assertEquals(2, partial.migratedTracks)
            assertEquals(0, partial.migratedBands)
            val marker2 = "SECRET_TRIGGER_MARKER_BANDS"
            createTrigger(r2, "fail_series", ActivityDatabase.SERIES, "INSERT", "NEW.metric='heart_rate'", marker2)
            val bandFailed = ActivityMigration.migrateBatch(r2, 1)
            assertEquals("FAILED", bandFailed.status)
            val bandError = requireNotNull(bandFailed.lastError)
            assertFalse("error must not expose trigger message", bandError.contains(marker2))
            // entire failing band transaction rolled back, committed track phase preserved
            ActivityDatabase(r2).use { helper ->
                val db = helper.readableDatabase
                assertEquals(2L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.LAPS}"))
                val state = db.rawQuery("SELECT status,phase,migrated_bands,migrated_tracks FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { c ->
                    assertTrue(c.moveToFirst())
                    listOf(c.getString(0), c.getString(1), c.getInt(2).toString(), c.getInt(3).toString())
                }
                assertEquals(listOf("FAILED", "BANDS", "0", "2"), state)
            }
            val fallback2 = ActivityRepository.load(r2)
            assertFalse(fallback2.fromDatabase)
            assertEquals(expectedEntries, fallback2.entries.mapNotNull { it.band?.sessionKey }.toSet())
            dropTrigger(r2, "fail_series")
            val restarted2 = ReviewContext(ApplicationProvider.getApplicationContext(), r2.root, r2.namespace)
            val resumed2 = ActivityMigration.migrateAll(restarted2)
            assertTrue("band failure did not resume to completion: ${resumed2.lastError}", resumed2.complete)
            assertEquals("resumed archive must match reference exactly", expected, snapshot(r2, includeUnifiedBand = false))

            // (c) failure in preferences phase after bands/tracks are durably committed
            seedAbortFixture(r3)
            val marker3 = "SECRET_TRIGGER_MARKER_PREFS"
            createTrigger(r3, "fail_prefs", ActivityDatabase.PREFERENCES, "INSERT", "", marker3)
            val prefsFailed = ActivityMigration.migrateBatch(r3, 100)
            assertEquals("FAILED", prefsFailed.status)
            val prefsError = requireNotNull(prefsFailed.lastError)
            assertFalse(prefsError.contains(marker3))
            ActivityDatabase(r3).use { helper ->
                val db = helper.readableDatabase
                assertEquals(2L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"))
                assertEquals(2L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.PREFERENCES}"))
                val phase = db.rawQuery("SELECT phase FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { it.moveToFirst(); it.getString(0) }
                assertEquals("PREFS", phase)
            }
            val fallback3 = ActivityRepository.load(r3)
            assertFalse("failed prefs phase must still fall back safely", fallback3.fromDatabase)
            assertEquals(expectedEntries, fallback3.entries.mapNotNull { it.band?.sessionKey }.toSet())
            dropTrigger(r3, "fail_prefs")
            val restarted3 = ReviewContext(ApplicationProvider.getApplicationContext(), r3.root, r3.namespace)
            val resumed3 = ActivityMigration.migrateAll(restarted3)
            assertTrue("prefs failure did not resume to completion: ${resumed3.lastError}", resumed3.complete)
            assertEquals("resumed archive must match reference exactly", expected, snapshot(r3, includeUnifiedBand = false))
        } finally {
            listOf(reference, r1, r2, r3).forEach { cleanup(it) }
        }
    }

    @Test
    fun t2FindingFirstLoadAfterMigrationResyncsWhenNoTrackStoreExistedBefore() {
        val context = isolated("t2-stale-track")
        try {
            addBand(context, "CIRQA-REVIEW-NO-TRACK", 1_700_050_000_000L, 900.0, sha = null,
                extra = mapOf("activity_calories" to 90.0))
            assertTrue(ActivityMigration.migrateAll(context).complete)
            fun stateRow(): String = ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery("SELECT status,phase,migrated_bands,migrated_tracks,legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null)
                    .use { c -> assertTrue(c.moveToFirst()); "${c.getString(0)}|${c.getString(1)}|${c.getInt(2)}|${c.getInt(3)}|${c.getString(4)}" }
            }
            val before = stateRow()
            val loaded = ActivityRepository.load(context)
            assertTrue(loaded.fromDatabase)
            val after = stateRow()
            assertEquals("first load after completed migration must not reset or re-run the archive",
                before.substringBeforeLast("|").split("|").take(4), after.substringBeforeLast("|").split("|").take(4))
            assertEquals("first load must keep the same legacy signature", before.substringAfterLast("|"), after.substringAfterLast("|"))
        } finally {
            cleanup(context)
        }
    }

    // ---- T3: backup / restore ----

    @Test
    fun t3V23RoundTripAndV21V22RebuildPreserveActivityDataAndSettings() {
        val source = isolated("t3-source")
        val v23Target = isolated("t3-v23")
        val v22Target = isolated("t3-v22")
        val v21Target = isolated("t3-v21")
        try {
            val fixture = createRichFixture(source)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            val sourceSnapshot = snapshot(source)
            val sourceLoad = ActivityRepository.load(source)
            val archive = backup(source)

            // v23 full restore into a fresh isolated store
            DatabaseBackup.prepareRestore(v23Target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                assertEquals(23, plan.version)
                DatabaseBackup.restore(v23Target, plan)
            }
            assertEquals("v23 restore must preserve archive tables exactly", sourceSnapshot, snapshot(v23Target))
            val restored20 = ActivityRepository.load(v23Target)
            assertTrue(restored20.fromDatabase)
            assertEquals(sourceLoad.entries.map { it.key }, restored20.entries.map { it.key })
            assertEquals(sourceLoad.incompleteKeys, restored20.incompleteKeys)
            assertEquals(sourceLoad.pointsByKey, restored20.pointsByKey)
            assertEquals(sourceLoad.profilesByKey, restored20.profilesByKey)
            assertEquals(17, ActivityTypeStore.get(v23Target, fixture.keyA, ActivityKeys.legacyBandKey(fixture.start)))
            assertTrue(ActivitySavedStore.isSaved(v23Target, fixture.keyA))
            assertEquals("Synthetic Park", JSONObject(v23Target.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_PLACES, Context.MODE_PRIVATE)
                .getString(fixture.keyA, "{}")!!).getString("area"))
            assertEquals(setOf("heart_rate", "speed"), v23Target.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_MULTI_PROFILE, Context.MODE_PRIVATE)
                .getStringSet(fixture.keyA, emptySet()))

            // v22 and v21: no activity archive entry -> clear, then rebuild from restored legacy rows
            for ((version, target) in listOf(22 to v22Target, 21 to v21Target)) {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                    DatabaseBackup.restore(target, plan)
                }
                // restore left a populated archive; then downgrade-restore over it to verify clear+rebuild semantics
                assertTrue(ActivityMigration.status(target).complete)
                val oldArchive = legacyArchive(archive, version)
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(oldArchive)).use { plan ->
                    assertEquals(version, plan.version)
                    DatabaseBackup.restore(target, plan)
                }
                ActivityDatabase(target).use { helper ->
                    val db = helper.readableDatabase
                    assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"))
                    assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}"))
                    assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.LAPS}"))
                    assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"))
                    assertEquals(0L, db.count("SELECT COUNT(*) FROM ${ActivityDatabase.POINTS}"))
                    val state = db.rawQuery("SELECT status,phase FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { c ->
                        assertTrue(c.moveToFirst()); c.getString(0) to c.getString(1)
                    }
                    assertEquals("PENDING" to "TRACKS", state)
                }
                val fallback = ActivityRepository.load(target)
                assertFalse("restored old backup must not pretend the archive is ready", fallback.fromDatabase)
                assertTrue(fallback.migration.pending)
                assertEquals("fallback must expose restored legacy activities",
                    setOf(fixture.keyA, fixture.keyB), fallback.entries.mapNotNull { it.band?.sessionKey }.toSet())
                assertTrue("re-migration after v$version restore failed", ActivityMigration.migrateAll(target).complete)
                val rebuilt = snapshot(target, includeUnifiedBand = false)
                val expected = snapshot(source, includeUnifiedBand = false)
                assertEquals("v$version rebuilt bands differ", expected.bands, rebuilt.bands)
                assertEquals("v$version rebuilt series differ", expected.series, rebuilt.series)
                assertEquals("v$version rebuilt laps differ", expected.laps, rebuilt.laps)
                assertEquals("v$version rebuilt tracks differ", expected.tracks, rebuilt.tracks)
                assertEquals("v$version rebuilt points differ", expected.points, rebuilt.points)
                assertEquals("v$version rebuilt preferences differ", expected.prefs, rebuilt.prefs)
                val rebuiltLoad = ActivityRepository.load(target)
                assertTrue(rebuiltLoad.fromDatabase)
                assertEquals(sourceLoad.entries.map { it.key }, rebuiltLoad.entries.map { it.key })
                assertEquals(sourceLoad.profilesByKey, rebuiltLoad.profilesByKey)
                assertEquals(sourceLoad.pointsByKey, rebuiltLoad.pointsByKey)
            }
        } finally {
            listOf(source, v23Target, v22Target, v21Target).forEach { cleanup(it) }
        }
    }

    @Test
    fun t3FindingMalformedV23MissingRequiredBandFieldIsAcceptedByPrepareRestore() {
        val source = isolated("t3-malformed-src")
        val target = isolated("t3-malformed-tgt")
        try {
            createRichFixture(source)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            createRichFixture(target)
            assertTrue(ActivityMigration.migrateAll(target).complete)
            val valid = backup(source)
            val malformed = rewriteActivityEntry(valid) { lines ->
                val index = lines.indexOfFirst { JSONObject(it).getString("kind") == "band" }
                assertTrue(index >= 0)
                val band = JSONObject(lines[index])
                band.remove("source_device")
                band.remove("source_record")
                lines[index] = band.toString()
            }
            val beforeTarget = snapshot(target)
            var accepted = false
            try {
                val plan = DatabaseBackup.prepareRestore(target, ByteArrayInputStream(malformed))
                plan.close()
                accepted = true
            } catch (_: IllegalArgumentException) {
                accepted = false
            } catch (_: Exception) {
                accepted = false
            }
            assertFalse("malformed v23 band missing required fields must be rejected before restore", accepted)
            assertEquals("rejected backup must not mutate the target", beforeTarget, snapshot(target))
        } finally {
            cleanup(source); cleanup(target)
        }
    }

    @Test
    fun t3MalformedV23InvalidReferencesRejectedAndRestoreFailureRollsBackPreviousState() {
        val source = isolated("t3-rollback-src")
        val target = isolated("t3-rollback-tgt")
        try {
            createRichFixture(source)
            assertTrue(ActivityMigration.migrateAll(source).complete)
            val otherStart = 1_710_000_000_000L
            addBand(target, "CIRQA-REVIEW-TARGET", otherStart, 600.0, sha = null,
                extra = mapOf("activity_sport" to 3.0, "activity_calories" to 77.0))
            PositionTrackStore(target).use { }
            assertTrue(ActivityMigration.migrateAll(target).complete)
            val targetBefore = snapshot(target)
            val targetEntriesBefore = ActivityRepository.load(target).entries.map { it.key to it.band?.calories }

            val valid = backup(source)
            val orphanPoint = rewriteActivityEntry(valid) { lines ->
                val index = lines.indexOfFirst { JSONObject(it).getString("kind") == "point" }
                assertTrue(index >= 0)
                val point = JSONObject(lines[index])
                point.put("track", 999_999L)
                lines[index] = point.toString()
            }
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(orphanPoint)).use { fail("orphan point must be rejected") }
            } catch (_: IllegalArgumentException) {
                // expected validation rejection
            }
            assertEquals("rejected orphan-point backup must preserve target", targetBefore, snapshot(target))

            // Missing fields are currently accepted by prepare; if restore is invoked it must fail and roll back.
            val missingFields = rewriteActivityEntry(valid) { lines ->
                val index = lines.indexOfFirst { JSONObject(it).getString("kind") == "band" }
                val band = JSONObject(lines[index])
                band.remove("source_device")
                band.remove("source_record")
                lines[index] = band.toString()
            }
            var restoreFailed = false
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(missingFields)).use { plan ->
                    try { DatabaseBackup.restore(target, plan) } catch (_: Exception) { restoreFailed = true }
                }
            } catch (_: Exception) {
                restoreFailed = true
            }
            assertTrue("malformed v23 restore must fail", restoreFailed)
            assertEquals("failed restore must roll back activity archive", targetBefore, snapshot(target))
            assertEquals("failed restore must roll back visible activities", targetEntriesBefore,
                ActivityRepository.load(target).entries.map { it.key to it.band?.calories })
        } finally {
            cleanup(source); cleanup(target)
        }
    }

    // ---- T4: four days without historical download, stale aggregate blocker ----

    @Test
    fun t4FourDayLiveAndLateFitImportBuildAllTiersBeforeAnyRawDeletion() {
        val context = isolated("t4-fourday")
        try {
            val cfg = settings(rawDays = 1)
            AggregationPreferences.save(context, cfg)
            val sha = "4".repeat(64)
            val days = listOf(4L, 3L, 2L, 1L)
            val liveValues = HashMap<Pair<Long, Int>, Double>()
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                for (day in days) {
                    val noon = dayStart(day) + 12L * 3_600_000L
                    repeat(12) { i ->
                        val ts = noon + i * 5L * 60_000L
                        val bpm = 70.0 + day.toInt() + i
                        val steps = 1000.0 + day.toInt() * 100 + i
                        liveValues[day to i] = bpm
                        assertTrue(db.insertLine(reading(ts, 6, "bpm", bpm)))
                        assertTrue(db.insertLine(reading(ts, 7, "steps", steps)))
                    }
                }
                assertEquals(96L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
            }
            // No FIT download during the four days: only live data exists right now.
            assertTrue(ActivityMigration.status(context).pending)
            commitFitDays(context, sha, days, samplesPerDay = 12)
            assertEquals("late historical FIT import adds raw observations",
                48L, CirqaDatabase(context).use { it.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'") })

            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse("maintenance must not fail in the four-day scenario", outcome.failed)
            assertFalse("four-day local backfill must finish in the bounded pass", outcome.pendingBackfill)
            CirqaDatabase(context).use { helper ->
                val w = helper.readableDatabase
                val cutoff = dayStart(1)
                // FIT raw rows before boundary compacted, yesterday kept raw
                assertEquals(0L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < $cutoff"))
                assertEquals(12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= $cutoff"))
                assertEquals(36L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                // Live raw events before boundary removed only with aggregates exists; yesterday raw remains
                val liveDiag = AggregationMaintenanceDiagnostics.read(context)
                assertEquals("live blocker=${liveDiag.liveBlocker} fit blockers=${liveDiag.blockers}",
                    0L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading' AND dashboard_time < '${CirqaDatabase.timeKey(Instant.ofEpochMilli(cutoff))}'"))
                assertEquals(24L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                for (day in days) {
                    val start = dayStart(day)
                    val end = dayStart(day - 1)
                    assertTrue("FIT 5m missing day -$day", w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("FIT 15m missing day -$day", w.count("SELECT COUNT(*) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("FIT day missing day -$day", w.count("SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                    assertTrue("live 5m bpm missing day -$day", w.count("SELECT COUNT(*) FROM ${FineObservationRollups.LIVE_TABLE} WHERE metric='bpm' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("live 15m bpm missing day -$day", w.count("SELECT COUNT(*) FROM ${FineObservationRollups.LIVE_TABLE} WHERE metric='bpm' AND tier_minutes=15 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("live 5m steps missing day -$day", w.count("SELECT COUNT(*) FROM ${FineObservationRollups.LIVE_TABLE} WHERE metric='steps' AND tier_minutes=5 AND bucket_start_ms>=$start AND bucket_start_ms<$end") > 0)
                    assertTrue("live day bpm missing day -$day", w.count("SELECT COUNT(*) FROM ${LiveRollups.TABLE} WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                    assertTrue("live day steps missing day -$day", w.count("SELECT COUNT(*) FROM ${LiveRollups.TABLE} WHERE metric='steps' AND tier_hours=24 AND bucket_start_ms=$start") > 0)
                }
                // Correctness of a retained live day bucket and step counter semantics (last value, not sum)
                val day4Noon = dayStart(4) + 12L * 3_600_000L
                w.rawQuery("SELECT value_count,value_min,value_max,last_value FROM ${LiveRollups.TABLE} WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=${dayStart(4)}", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(12L, c.getLong(0))
                    assertEquals(74.0, c.getDouble(1), 0.0) // day=4, i=0 -> 74
                    assertEquals(85.0, c.getDouble(2), 0.0) // day=4, i=11 -> 85
                    assertEquals(85.0, c.getDouble(3), 0.0)
                }
                w.rawQuery("SELECT value_count,last_value FROM ${LiveRollups.TABLE} WHERE metric='steps' AND tier_hours=24 AND bucket_start_ms=${dayStart(4)}", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(12L, c.getLong(0))
                    assertEquals(1411.0, c.getDouble(1), 0.0) // 1000 + 400 + 11
                }
                // Yesterday raw remains visible; no invented aggregate for today or an absent day.
                assertTrue("today must not get invented fine aggregate",
                    w.count("SELECT COUNT(*) FROM ${FineObservationRollups.LIVE_TABLE} WHERE metric IN ('bpm','steps') AND bucket_start_ms >= ${dayStart(0)}") == 0L)
                assertTrue("today must not get invented day aggregate",
                    w.count("SELECT COUNT(*) FROM ${LiveRollups.TABLE} WHERE tier_hours=24 AND bucket_start_ms=${ObservationRollups.bucketStart(System.currentTimeMillis(),24,zone)}") == 0L)
            }
            val diag = AggregationMaintenanceDiagnostics.read(context)
            assertEquals("complete", diag.status)
            assertEquals(72, diag.liveDeleted)
            assertEquals("", diag.liveBlocker)
            assertFalse(diag.backfillPending)
        } finally {
            cleanup(context)
        }
    }

    @Test
    fun t4StaleAggregateBlocksLiveDeletionVisiblyAndLaterRetryCompletes() {
        val context = isolated("t4-stale")
        try {
            val cfg = settings(rawDays = 1)
            AggregationPreferences.save(context, cfg)
            val now = System.currentTimeMillis()
            val day = dayStart(4) + 12L * 3_600_000L
            val dayEnd = dayStart(3)
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                (0 until 12).forEach { i ->
                    assertTrue(db.insertLine(reading(day + i * 5L * 60_000L, 6, "bpm", 60.0 + i)))
                }
                UnifiedMeasurements(w).refresh()
                FineObservationRollups.recompute(w, zone, dayStart(4), dayEnd, dayEnd,
                    setOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES), live = true)
                LiveRollups.update(w, zone, now, cfg.enabledCoarseHours(), cfg.coarseKeepMs())
                // Make the stored coarse day aggregate stale; normal update is not forced to recompute it.
                w.execSQL("UPDATE ${LiveRollups.TABLE} SET value_sum=value_sum+99 WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=${dayStart(4)}")
            }
            val first = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse(first.failed)
            var diag = AggregationMaintenanceDiagnostics.read(context)
            assertEquals("rollup-verification", diag.liveBlocker)
            assertEquals("partial", diag.status)
            assertTrue("stale aggregate must be visible in diagnostics", diag.lastFailure.isEmpty())
            CirqaDatabase(context).use { db ->
                assertEquals("raw events must remain on failed proof",
                    12L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals("cutoff must not advance", 0L, LiveRollups.liveCutoff(db.readableDatabase))
            }
            // Remove corrupt row to let update rebuild it, then retry (same process restart not needed).
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("DELETE FROM ${LiveRollups.TABLE} WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=${dayStart(4)}")
            }
            val second = AggregationMaintenance.runPostSyncMaintenance(context)
            assertFalse(second.failed)
            diag = AggregationMaintenanceDiagnostics.read(context)
            assertEquals("complete", diag.status)
            assertEquals("", diag.liveBlocker)
            assertEquals(12, diag.liveDeleted)
            CirqaDatabase(context).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertTrue(LiveRollups.liveCutoff(db.readableDatabase) >= dayStart(1))
            }
        } finally {
            cleanup(context)
        }
    }

    // ---- T5: failures before/during aggregation and cleanup, protected intervals ----

    @Test
    fun t5AggregationAndCleanupFailuresRetainRawAndResumeAfterRestart() {
        val aggregationContext = isolated("t5-agg")
        val cleanupContext = isolated("t5-cleanup")
        try {
            // (a) failure during fine aggregation; drop trigger, restart, retry succeeds
            AggregationPreferences.save(aggregationContext, settings(rawDays = 1))
            commitFitDays(aggregationContext, "5".repeat(64), listOf(4), samplesPerDay = 12)
            CirqaDatabase(aggregationContext).use { db ->
                FineObservationRollups.ensureSchema(db.writableDatabase)
                db.writableDatabase.execSQL("""CREATE TRIGGER fail_fine BEFORE INSERT ON ${FineObservationRollups.TABLE}
                    BEGIN SELECT RAISE(ABORT, 'SECRET_AGGREGATION_MARKER'); END""")
            }
            val failedAgg = AggregationMaintenance.runPostSyncMaintenance(aggregationContext)
            assertTrue(failedAgg.failed)
            var diag = AggregationMaintenanceDiagnostics.read(aggregationContext)
            assertTrue(diag.failures >= 1)
            assertFalse("failure diagnostics must not contain exception message", diag.lastFailure.contains("SECRET_AGGREGATION_MARKER"))
            CirqaDatabase(aggregationContext).use { db ->
                assertEquals(12L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
            CirqaDatabase(aggregationContext).use { db ->
                db.writableDatabase.execSQL("DROP TRIGGER fail_fine")
            }
            val restartedAgg = ReviewContext(ApplicationProvider.getApplicationContext(), aggregationContext.root, aggregationContext.namespace)
            val retriedAgg = AggregationMaintenance.runPostSyncMaintenance(restartedAgg)
            assertFalse(retriedAgg.failed)
            diag = AggregationMaintenanceDiagnostics.read(restartedAgg)
            assertEquals("complete", diag.status)
            CirqaDatabase(aggregationContext).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms >= ${dayStart(1)}"))
                assertEquals(12L, db.readableDatabase.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }

            // (b) failure during raw deletion: whole day transaction rolls back, raw + ledger stay consistent
            AggregationPreferences.save(cleanupContext, settings(rawDays = 1))
            commitFitDays(cleanupContext, "6".repeat(64), listOf(4), samplesPerDay = 12)
            CirqaDatabase(cleanupContext).use { db ->
                db.writableDatabase.execSQL("""CREATE TRIGGER fail_delete BEFORE DELETE ON observations
                    WHEN OLD.metric='heart_rate'
                    BEGIN SELECT RAISE(ABORT, 'SECRET_CLEANUP_MARKER'); END""")
            }
            val failedCleanup = AggregationMaintenance.runPostSyncMaintenance(cleanupContext)
            assertTrue(failedCleanup.failed)
            diag = AggregationMaintenanceDiagnostics.read(cleanupContext)
            assertTrue(diag.failures >= 1)
            assertFalse("failure diagnostics must not contain exception message", diag.lastFailure.contains("SECRET_CLEANUP_MARKER"))
            CirqaDatabase(cleanupContext).use { db ->
                val w = db.readableDatabase
                assertEquals("failed cleanup transaction must retain all raw rows",
                    12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals("failed cleanup transaction must not leave ledger rows",
                    0L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("aggregates built before failure remain durable",
                    12L, w.count("SELECT SUM(value_count) FROM ${FineObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_minutes=5 AND bucket_start_ms>=${dayStart(4)} AND bucket_start_ms<${dayStart(3)}"))
            }
            CirqaDatabase(cleanupContext).use { db ->
                db.writableDatabase.execSQL("DROP TRIGGER fail_delete")
            }
            val restartedCleanup = ReviewContext(ApplicationProvider.getApplicationContext(), cleanupContext.root, cleanupContext.namespace)
            val retriedCleanup = AggregationMaintenance.runPostSyncMaintenance(restartedCleanup)
            assertFalse(retriedCleanup.failed)
            assertEquals("complete", AggregationMaintenanceDiagnostics.read(restartedCleanup).status)
            CirqaDatabase(cleanupContext).use { db ->
                assertEquals(0L, db.readableDatabase.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ${dayStart(1)}"))
                assertEquals(12L, db.readableDatabase.count("SELECT COUNT(*) FROM fit_retention_ledger"))
            }
        } finally {
            cleanup(aggregationContext); cleanup(cleanupContext)
        }
    }

    @Test
    fun t5ProtectedActivityGpsSleepAndStatusIntervalsSurviveRetention() {
        val context = isolated("t5-protected")
        try {
            val cfg = settings(rawDays = 1, sleepDays = 0)
            AggregationPreferences.save(context, cfg)
            val sha = "7".repeat(64)
            // FIT heart-rate history overlapping an activity interval -> activity-overlap must block compaction.
            commitFitDays(context, sha, listOf(4), samplesPerDay = 12)
            val day4Noon = dayStart(4) + 12L * 3_600_000L
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val w = db.writableDatabase
                w.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','activity_duration',?,1800,'s','protected-activity')",
                    arrayOf(day4Noon)
                )
                w.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('cirqa-fit','sleep_level',?,1,'profile_code','protected-sleep')",
                    arrayOf(day4Noon)
                )
                assertTrue(db.insertLine(reading(day4Noon + 60_000L, 6, "bpm", 71.0)))
                // Open band activity status protects live raw data from this point on.
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(day4Noon)}","code":3}"""))
            }
            val trackId = addTrack(context, day4Noon - 3_600_000L, day4Noon + 1_800_000L, points = 3)
            val trackPoints = PositionTrackStore(context).use { it.points(trackId) }

            val outcome = AggregationMaintenance.runPostSyncMaintenance(context)
            val protectedDiag = AggregationMaintenanceDiagnostics.read(context)
            assertFalse("maintenance failed: ${protectedDiag.lastFailure} blocker=${protectedDiag.liveBlocker}", outcome.failed)
            CirqaDatabase(context).use { db ->
                val w = db.readableDatabase
                assertEquals("FIT activity day must remain raw", 12L, w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate'"))
                assertEquals("protected activity_duration remains", 1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='activity_duration'"))
                assertEquals("unlimited sleep retention keeps sleep rows", 1L, w.count("SELECT COUNT(*) FROM observations WHERE metric='sleep_level'"))
                assertEquals("0 fit ledger rows while activity-overlap blocks", 0L, w.count("SELECT COUNT(*) FROM fit_retention_ledger"))
                assertEquals("live event inside protected activity interval stays raw", 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals("band activity status event itself is preserved", 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='band_activity'"))
                assertTrue("live cutoff must stop before the protected day", LiveRollups.liveCutoff(w) <= day4Noon)
            }
            assertEquals(3L, PositionTrackStore(context).use { it.points(trackId) }.size)
            assertEquals(trackPoints, PositionTrackStore(context).use { it.points(trackId) })
            val diag = AggregationMaintenanceDiagnostics.read(context)
            assertTrue("FIT blocker must be visible: ${diag.blockers}", diag.blockers.contains("protected activity window"))
            assertEquals("activity-window", diag.liveBlocker)
        } finally {
            cleanup(context)
        }
    }

    // ---- T6: performance and progress ----

    @Test
    fun t6PerformanceAndProgressAreMeasuredOnIdenticalSyntheticData() {
        val context = isolated("t6-perf")
        try {
            val base = 1_700_200_000_000L
            val bandCount = 40
            val trackCount = 20
            val pointsPerTrack = 25
            for (i in 0 until bandCount) {
                val start = base + i * 7_200_000L
                val sha = "%064x".format(i + 1)
                addBand(context, "CIRQA-REVIEW-$i", start, 1800.0, sha = sha,
                    extra = mapOf("activity_sport" to (i % 5 + 1).toDouble(), "activity_calories" to 100.0 + i, "activity_distance" to 3000.0 + i * 10),
                    laps = listOf(300_000L to 300.0))
                addProfile(context, "CIRQA-REVIEW-$i", listOf(start + 60_000L to (100.0 + i % 40)), emptyList(), sha = sha)
            }
            for (j in 0 until trackCount) {
                addTrack(context, base + j * 7_200_000L + 3_600_000L, base + j * 7_200_000L + 4_200_000L, points = pointsPerTrack)
            }
            val expectedEntries = bandCount + trackCount
            val legacyBands = legacyView(context)
            assertEquals(bandCount, legacyBands.size)
            val migrationStarted = System.nanoTime()
            // First bounded batch must report pending; complete only after all batches.
            var info = ActivityMigration.migrateBatch(context, 8)
            val partialStatus = ActivityMigration.status(context)
            assertTrue("partial migration must not report COMPLETE", partialStatus.pending && !partialStatus.complete)
            var batches = 1
            while (!info.complete && !info.failed && batches < 200) {
                info = ActivityMigration.migrateBatch(context, 64)
                batches++
            }
            val migrationMs = (System.nanoTime() - migrationStarted) / 1_000_000.0
            assertTrue("migration failed: ${info.lastError}", info.complete)
            val archive = ActivityRepository.load(context)
            assertTrue(archive.fromDatabase)
            assertTrue(archive.migration.complete)
            assertEquals(expectedEntries, archive.entries.size)

            // Legacy list read equivalent to the pre-#1439 ActivitiesView load.
            val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
            fun legacyList(): Pair<List<de.pulselibre.activities.ActivityEntry>, Long> {
                val started = System.nanoTime()
                val snapshot = legacyPort.read { false }
                PositionTrackStore(context).use { store ->
                    val entries = ActivityCatalog.merge(snapshot.sessions, store.sessions(), System.currentTimeMillis())
                    for (entry in entries) entry.track?.let { store.points(it.id) }
                    return entries to System.nanoTime() - started
                }
            }
            fun archiveList(): Pair<List<de.pulselibre.activities.ActivityEntry>, Long> {
                val started = System.nanoTime()
                val result = ActivityRepository.load(context)
                return result.entries to System.nanoTime() - started
            }
            // warmup
            assertEquals(expectedEntries, legacyList().first.size)
            assertEquals(expectedEntries, archiveList().first.size)
            val legacyListTimes = ArrayList<Long>()
            val archiveListTimes = ArrayList<Long>()
            repeat(5) {
                legacyListTimes += legacyList().second
                archiveListTimes += archiveList().second
            }
            val legacyListMedian = legacyListTimes.sorted()[2] / 1_000_000.0
            val archiveListMedian = archiveListTimes.sorted()[2] / 1_000_000.0

            // GPS point read / detail map data
            val trackId = archive.entries.first { it.track != null }.track!!.id
            fun legacyPoints(): Pair<List<PositionPoint>, Long> {
                val started = System.nanoTime()
                val points = PositionTrackStore(context).use { it.points(trackId) }
                return points to System.nanoTime() - started
            }
            fun archivePoints(): Pair<List<PositionPoint>, Long> {
                val started = System.nanoTime()
                val points = ActivityRepository.points(context, trackId)
                return points to System.nanoTime() - started
            }
            assertEquals(pointsPerTrack, legacyPoints().first.size)
            assertEquals(pointsPerTrack, archivePoints().first.size)
            val legacyPointTimes = ArrayList<Long>()
            val archivePointTimes = ArrayList<Long>()
            repeat(10) {
                legacyPointTimes += legacyPoints().second
                archivePointTimes += archivePoints().second
            }
            val legacyPointMedian = legacyPointTimes.sorted()[5] / 1_000_000.0
            val archivePointMedian = archivePointTimes.sorted()[5] / 1_000_000.0
            assertEquals("GPS points must match legacy", legacyPoints().first, archivePoints().first)

            // Opening detail/diagrams uses the already loaded archive result; measure a direct profile query comparison.
            val sampleKey = archive.entries.first { it.band != null }.key
            val profileCount = archive.profilesByKey[sampleKey]?.heart?.size ?: 0
            assertTrue("profile data for detail/diagram must be loaded", profileCount > 0)
            val dbCounts = ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                listOf(
                    "bands" to db.count("SELECT COUNT(*) FROM ${ActivityDatabase.BAND}"),
                    "series" to db.count("SELECT COUNT(*) FROM ${ActivityDatabase.SERIES}"),
                    "laps" to db.count("SELECT COUNT(*) FROM ${ActivityDatabase.LAPS}"),
                    "tracks" to db.count("SELECT COUNT(*) FROM ${ActivityDatabase.TRACKS}"),
                    "points" to db.count("SELECT COUNT(*) FROM ${ActivityDatabase.POINTS}")
                ).joinToString(",") { "${it.first}=${it.second}" }
            }
            println("REVIEW_T6 bands=$bandCount tracks=$trackCount pointsPerTrack=$pointsPerTrack " +
                "expectedEntries=$expectedEntries dbCounts=[$dbCounts] batches=$batches migrationMs=${"%.3f".format(java.util.Locale.ROOT, migrationMs)} " +
                "listLegacyMedianMs=${"%.3f".format(java.util.Locale.ROOT, legacyListMedian)} " +
                "listArchiveMedianMs=${"%.3f".format(java.util.Locale.ROOT, archiveListMedian)} " +
                "pointsLegacyMedianMs=${"%.3f".format(java.util.Locale.ROOT, legacyPointMedian)} " +
                "pointsArchiveMedianMs=${"%.3f".format(java.util.Locale.ROOT, archivePointMedian)} " +
                "profilePoints=$profileCount reps=list:5,points:10")
            assertTrue("archive list must not be dramatically slower than legacy fallback",
                archiveListMedian <= legacyListMedian * 1.5 + 2.0)
            assertTrue("archive GPS read must not be dramatically slower than legacy store",
                archivePointMedian <= maxOf(legacyPointMedian * 3.0, 5.0))
        } finally {
            cleanup(context)
        }
    }

}
