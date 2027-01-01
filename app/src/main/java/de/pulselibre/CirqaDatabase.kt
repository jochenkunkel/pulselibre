package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import de.pulselibre.database.FitLiveMetadataBackfill
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Canonical local SQLite store for CIRQA events.
 * New events are written here directly; obsolete JSONL recordings are no longer imported.
 * UNIQUE SHA-256 of each full line makes repeated imports idempotent.
 */
class CirqaDatabase(
    private val contextRef: Context,
    databaseName: String = DATABASE_NAME,
) :
    SQLiteOpenHelper(contextRef, databaseName, null, 12), FitObservationStore {

    /** Optional instrumentation seam: observe the FIT transaction after its first actual SQLite write. */
    @Volatile internal var fitCommitAfterFirstWriteTestHook: ((SQLiteDatabase) -> Unit)? = null

    data class ArchivedFitReplayResult(
        val candidatesSeen: Int,
        val generationsActivated: Int,
        val filesMaterialized: Int,
        val invalidCandidates: Int,
        val failedCandidates: Int,
        val bytesRead: Long,
        val truncated: Boolean
    )

    init {
        SqliteOpen.skipLocale(this)
        // S10 28.11.2026: the one-time FIT re-decode after an update held write locks; every new helper on the main
        // thread then waited in "PRAGMA journal_mode" (SQLITE_BUSY) until Android reported an ANR. With WAL, opening
        // and reading never wait for a writer; writers still serialize. Backups use VACUUM INTO (consistent snapshot).
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            line_sha256 TEXT NOT NULL UNIQUE,
            received_at_utc TEXT NOT NULL,
            dashboard_time TEXT,
            kind TEXT NOT NULL,
            service INTEGER,
            payload_json TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX events_service_time ON events(service, received_at_utc)")
        createDashboardIndex(db)
        db.execSQL("CREATE INDEX events_kind_time ON events(kind, received_at_utc)")
        createHistoricalSchema(db)
        createGenericObservationProvenanceSchema(db)
        createFitDeviceMetadataSchema(db)
        createRawDeviceMetadataSchema(db)
        createUnmappedFitFieldSchema(db)
        createFitGenerationSchema(db)
        createFitGenerationFieldSchema(db)
        createFitReviewCandidateSchema(db)
        createLiveDeviceMetadataSchema(db)
        createObservationQualitySchema(db)
        DownloadedFileArchive.create(db)
        backfillLiveFromFit(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion in 1..11 && newVersion == 12)
        if (oldVersion < 6) {
          if (oldVersion <= 2) {
            if (oldVersion == 1) {
            db.execSQL("ALTER TABLE events ADD COLUMN dashboard_time TEXT")
            var lastId = 0L
            while (true) {
                val batch = ArrayList<Pair<Long, String>>()
                db.rawQuery("SELECT id, received_at_utc FROM events WHERE id > ? AND kind = 'reading' ORDER BY id LIMIT 512",
                    arrayOf(lastId.toString())).use { rows ->
                    while (rows.moveToNext()) batch.add(rows.getLong(0) to rows.getString(1))
                }
                if (batch.isEmpty()) break
                for ((id, timestamp) in batch) {
                    db.execSQL(
                        "UPDATE events SET dashboard_time = ? WHERE id = ?",
                        arrayOf<Any?>(timeKey(timestamp), id)
                    )
                }
                lastId = batch.last().first
            }
            createDashboardIndex(db)
            }
            createHistoricalSchema(db)
            createFitDeviceMetadataSchema(db)
          } else if (oldVersion == 3) {
              createFitDeviceMetadataSchema(db)
          }
          if (oldVersion < 5) createRawDeviceMetadataSchema(db)
          createUnmappedFitFieldSchema(db)
        }
        if (oldVersion < 7) {
            createFitGenerationSchema(db)
            migrateExistingFitObservationsToGeneration(db)
        }
        createFitReviewCandidateSchema(db)
        if (oldVersion < 12) widenReviewCandidateUniqueKey(db)
        createLiveDeviceMetadataSchema(db)
        backfillLiveFromFit(db)
        if (oldVersion < 9) {
            createObservationQualitySchema(db)
            rebuildObservationQuality(db)
        }
        DownloadedFileArchive.create(db)
        if (hasTable(db, "fit_decoder_generations") &&
            !hasColumn(db, "fit_decoder_generations", "decoded_field_count")) {
            db.execSQL("ALTER TABLE fit_decoder_generations ADD COLUMN decoded_field_count INTEGER NOT NULL DEFAULT 0 CHECK(decoded_field_count >= 0)")
        }
        if (hasTable(db, "fit_decoder_generations")) createFitGenerationFieldSchema(db)
    }

    /** Preserve every received file before any semantic filtering. */
    fun archiveDownloadedFile(bytes: ByteArray, reference: ByteArray, label: String, at: Long): Boolean {
        return synchronized(downloadedFileArchiveLock) {
            val incomingSha = DownloadedFileArchive.sha256(bytes)
            // This private, fsync'd content-addressed copy is a recovery journal for the
            // SQLite archive transaction. Save it before opening SQLite: a corrupt or
            // temporarily unavailable database must not discard the only exact source.
            val pending = CirqaVerifiedRawFileStore(
                java.io.File(contextRef.filesDir, "downloaded_originals_pending")
            ).saveExact(bytes, bytes.size.toLong())
            val db = writableDatabase
            // A user-deleted activity source remains tombstoned so a late download cannot restore its raw original.
            if (ActivityDataDeletion.isDeleted(db, incomingSha)) {
                pending.file.delete()
                return@synchronized true
            }
            var contentAlreadyPresent = false
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
            db.beginTransaction()
            try {
                contentAlreadyPresent = DownloadedFileArchive.store(db, bytes, reference, label, at)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            }
            pending.file.delete()
            contentAlreadyPresent
        }
    }

    /** Offline migration of existing content-addressed originals; never touches the band. */
    fun archiveExistingDownloads(): Int {
        var count = 0
        for ((name, suffix) in listOf(
            "verified_fit" to ".fit",
            "verified_raw" to ".bin",
            "downloaded_originals_pending" to ".bin"
        )) {
            val directory = java.io.File(contextRef.filesDir, name)
            if (!directory.isDirectory || java.nio.file.Files.isSymbolicLink(directory.toPath())) continue
            for (file in directory.listFiles().orEmpty()) {
                if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath()) ||
                    !file.name.matches(Regex("[0-9a-f]{64}" + Regex.escape(suffix))) ||
                    file.length() !in 1..DownloadedFileArchive.MAX_BYTES.toLong()) continue
                val sha = file.name.removeSuffix(suffix)
                val archived = readableDatabase.rawQuery(
                    "SELECT 1 FROM downloaded_files WHERE content_sha256=? AND file_bytes=?",
                    arrayOf(sha, file.length().toString())).use { it.moveToFirst() }
                if (archived) {
                    if (name == "downloaded_originals_pending") file.delete()
                    continue
                }
                val bytes = file.readBytes()
                check(DownloadedFileArchive.sha256(bytes) == sha) { "Local original hash mismatch" }
                archiveDownloadedFile(bytes, byteArrayOf(), name, file.lastModified().coerceAtLeast(0))
                count++
            }
        }
        return count
    }

    /**
     * Passive one-time import of device values already present in stored FIT metadata (#142/#159).
     * Only fields that are actually stored are imported; nothing is derived or invented. The
     * original observation time and FIT provenance are preserved so the UI can mark them stale.
     */
    private fun backfillLiveFromFit(db: SQLiteDatabase) = FitLiveMetadataBackfill.apply(db)

    /**
     * Latest observed device values (#142/#159). Additive key/value table: a band may offer
     * fields we do not know yet, and every observed field must be persisted with its source
     * and observation time. No value is derived from other values here.
     */
    private fun createLiveDeviceMetadataSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS live_device_metadata (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            field_key TEXT NOT NULL CHECK(length(field_key) BETWEEN 1 AND 64),
            value_text TEXT NOT NULL CHECK(length(value_text) BETWEEN 1 AND 256),
            unit TEXT CHECK(unit IS NULL OR length(unit) BETWEEN 1 AND 16),
            source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 32),
            observed_at_ms INTEGER NOT NULL CHECK(observed_at_ms >= 0),
            stored_at_ms INTEGER NOT NULL CHECK(stored_at_ms >= 0),
            UNIQUE(field_key, source, observed_at_ms)
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS live_device_metadata_latest ON live_device_metadata(field_key, observed_at_ms DESC, id DESC)")
    }

    /**
     * #144: quality, mode, status and provenance are first-class dimensions instead of being
     * encoded in the numeric value. Strictly additive; existing tables and values are untouched.
     * Catalogues use FK instead of CHECK enums so a confirmed new mode or status needs no DDL.
     */
    private fun createObservationQualitySchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS quality_status_catalog (
            status_code TEXT PRIMARY KEY NOT NULL,
            description TEXT NOT NULL,
            source_of_semantics TEXT NOT NULL
        )""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS measurement_modes (
            mode_code TEXT PRIMARY KEY NOT NULL,
            description TEXT NOT NULL,
            source_of_semantics TEXT NOT NULL
        )""")
        db.execSQL(
            """INSERT OR IGNORE INTO quality_status_catalog(status_code, description, source_of_semantics)
               VALUES ('UNKNOWN', 'No confirmed quality semantics', 'SCHEMA_v9_FALLBACK'),
                      ('LEGACY_PROFILE_VALID',
                       'Faithful copy of the pre-v9 PROFILE_VALID classification; not a new validation',
                       'MIGRATION_v9_LEGACY_COPY')"""
        )
        db.execSQL(
            """INSERT OR IGNORE INTO measurement_modes(mode_code, description, source_of_semantics)
               VALUES ('UNKNOWN', 'Measurement mode not available in the stored source', 'SCHEMA_v9_FALLBACK')"""
        )
        db.execSQL("""CREATE TABLE IF NOT EXISTS observation_quality (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            sample_id TEXT NOT NULL,
            quality_status TEXT NOT NULL REFERENCES quality_status_catalog(status_code) ON DELETE RESTRICT,
            measurement_mode TEXT NOT NULL REFERENCES measurement_modes(mode_code) ON DELETE RESTRICT,
            sensor_context TEXT NOT NULL DEFAULT 'UNKNOWN',
            confidence INTEGER CHECK(confidence IS NULL OR confidence BETWEEN 0 AND 100),
            raw_status_code INTEGER,
            timestamp_origin TEXT NOT NULL CHECK(timestamp_origin IN
                ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED', 'UNKNOWN')),
            source_kind TEXT NOT NULL,
            source_sha256 TEXT,
            record_ordinal INTEGER,
            global_message_number INTEGER,
            field_number INTEGER,
            decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL,
            stored_at_ms INTEGER NOT NULL CHECK(stored_at_ms >= 0),
            UNIQUE(device_id, metric, measured_at_ms, sample_id),
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE,
            FOREIGN KEY(source_sha256) REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS observation_quality_by_time ON observation_quality(metric, measured_at_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS observation_quality_by_source ON observation_quality(source_sha256, measured_at_ms)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS observation_status_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            idempotency_key TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER CHECK(measured_at_ms IS NULL OR measured_at_ms >= 0),
            timestamp_origin TEXT NOT NULL CHECK(timestamp_origin IN
                ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED', 'UNKNOWN', 'NOT_APPLICABLE')),
            raw_code INTEGER,
            raw_value_text TEXT,
            status_code TEXT NOT NULL REFERENCES quality_status_catalog(status_code) ON DELETE RESTRICT,
            measurement_mode TEXT NOT NULL REFERENCES measurement_modes(mode_code) ON DELETE RESTRICT,
            sensor_context TEXT NOT NULL DEFAULT 'UNKNOWN',
            source_kind TEXT NOT NULL,
            source_sha256 TEXT,
            record_ordinal INTEGER,
            global_message_number INTEGER,
            field_number INTEGER,
            decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL,
            observed_at_ms INTEGER,
            stored_at_ms INTEGER NOT NULL CHECK(stored_at_ms >= 0),
            CHECK ((measured_at_ms IS NOT NULL AND timestamp_origin IN
                        ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED'))
                   OR (measured_at_ms IS NULL AND timestamp_origin IN ('UNKNOWN', 'NOT_APPLICABLE'))),
            FOREIGN KEY(source_sha256) REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS observation_status_events_by_time ON observation_status_events(metric, measured_at_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS observation_status_events_by_status ON observation_status_events(status_code)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS import_runs (
            import_run_id TEXT PRIMARY KEY NOT NULL,
            started_at_ms INTEGER NOT NULL,
            finished_at_ms INTEGER,
            source_sha256 TEXT,
            decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('RUNNING', 'COMPLETED', 'PARTIAL', 'FAILED')),
            observed_count INTEGER NOT NULL DEFAULT 0,
            status_count INTEGER NOT NULL DEFAULT 0,
            error_count INTEGER NOT NULL DEFAULT 0
        )""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS import_errors (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            import_run_id TEXT NOT NULL REFERENCES import_runs(import_run_id) ON DELETE RESTRICT,
            source_sha256 TEXT,
            error_class TEXT NOT NULL,
            redacted_message TEXT NOT NULL,
            occurred_at_ms INTEGER NOT NULL,
            decision TEXT NOT NULL CHECK(decision IN ('FILE_SKIPPED', 'RUN_ABORTED'))
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS import_errors_by_run ON import_errors(import_run_id)")
    }

    /**
     * Deterministic projection of already stored, immutable FIT generations into the new
     * per-metric quality dimension. No numeric value is changed and no semantics are invented:
     * the old classification is copied as LEGACY_PROFILE_VALID, mode/confidence stay unknown.
     * Joins against observations guarantee the foreign key; orphan generation rows are skipped.
     */
    private fun rebuildObservationQuality(db: SQLiteDatabase) {
        if (!hasTable(db, "observation_quality") || !hasTable(db, "fit_generation_observations") ||
            !hasTable(db, "fit_decoder_generations") || !hasTable(db, "observations")
        ) return
        // SQLite validates the composite FK target when the INSERT is prepared, even for zero
        // source rows. Canonical v8+ stores already have the PK; older/legacy fixtures may not.
        // Restore the key additively where possible, otherwise skip the projection rather than
        // aborting the whole upgrade on a schema we did not create.
        if (!ensureObservationQualityKey(db)) return
        db.execSQL(
            """INSERT OR IGNORE INTO observation_quality
               (device_id, metric, measured_at_ms, sample_id, quality_status, measurement_mode,
                sensor_context, confidence, raw_status_code, timestamp_origin, source_kind,
                source_sha256, record_ordinal, global_message_number, field_number,
                decoder_version, profile_version, stored_at_ms)
               SELECT fog.device_id, fog.metric, fog.measured_at_ms, fog.sample_id,
                      'LEGACY_PROFILE_VALID', 'UNKNOWN', 'UNKNOWN', NULL, NULL, fog.timestamp_origin,
                      'FIT', g.source_sha256, fog.record_ordinal, fog.global_message_number,
                      fog.field_number, g.decoder_version, g.profile_version, g.completed_at_ms
               FROM fit_generation_observations fog
               JOIN fit_decoder_generations g ON g.generation_id = fog.generation_id
               JOIN observations o ON o.device_id = fog.device_id AND o.metric = fog.metric
                 AND o.measured_at_ms = fog.measured_at_ms AND o.sample_id = fog.sample_id"""
        )
    }

    /**
     * The composite FK of observation_quality needs a matching PK/UNIQUE key on observations.
     * Add it additively if a legacy schema lacks it and the data has no duplicate keys; if
     * duplicates exist, do not touch the legacy table and skip the derived quality projection.
     */
    private fun ensureObservationQualityKey(db: SQLiteDatabase): Boolean {
        if (!hasTable(db, "observations")) return false
        val target = setOf("device_id", "metric", "measured_at_ms", "sample_id")
        db.rawQuery("PRAGMA index_list(observations)", null).use { indexes ->
            val uniqueColumn = indexes.getColumnIndexOrThrow("unique")
            val originColumn = indexes.getColumnIndexOrThrow("origin")
            val nameColumn = indexes.getColumnIndexOrThrow("name")
            while (indexes.moveToNext()) {
                if (indexes.getInt(uniqueColumn) != 1) continue
                if (indexes.getString(originColumn) !in setOf("pk", "u")) continue
                val indexName = indexes.getString(nameColumn)
                val columns = mutableSetOf<String>()
                db.rawQuery("PRAGMA index_info($indexName)", null).use { info ->
                    val columnName = info.getColumnIndexOrThrow("name")
                    while (info.moveToNext()) columns += info.getString(columnName)
                }
                if (columns == target) return true
            }
        }
        val hasDuplicates = db.rawQuery(
            """SELECT 1 FROM observations
               GROUP BY device_id, metric, measured_at_ms, sample_id
               HAVING COUNT(*) > 1 LIMIT 1""", null
        ).use { it.moveToFirst() }
        if (hasDuplicates) return false
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS observations_by_quality_key ON observations(device_id, metric, measured_at_ms, sample_id)"
        )
        return true
    }

    private fun createFitGenerationSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE fit_decoder_generations (
            generation_id TEXT PRIMARY KEY NOT NULL CHECK(length(generation_id) = 64),
            source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL,
            output_digest TEXT NOT NULL CHECK(length(output_digest) = 64),
            output_count INTEGER NOT NULL CHECK(output_count >= 0),
            decoded_field_count INTEGER NOT NULL DEFAULT 0 CHECK(decoded_field_count >= 0),
            completed_at_ms INTEGER NOT NULL CHECK(completed_at_ms >= 0),
            UNIQUE(source_sha256, decoder_version, profile_version),
            UNIQUE(generation_id, source_sha256)
        )""")
        db.execSQL("""CREATE TABLE fit_generation_observations (
            generation_id TEXT NOT NULL REFERENCES fit_decoder_generations(generation_id) ON DELETE RESTRICT,
            sample_id TEXT NOT NULL,
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            value REAL NOT NULL,
            unit TEXT NOT NULL,
            received_at_ms INTEGER CHECK(received_at_ms IS NULL OR received_at_ms >= 0),
            record_ordinal INTEGER NOT NULL CHECK(record_ordinal >= 0),
            global_message_number INTEGER NOT NULL CHECK(global_message_number >= 0),
            field_number INTEGER NOT NULL CHECK(field_number >= 0),
            quality TEXT NOT NULL CHECK(quality = 'PROFILE_VALID'),
            timestamp_origin TEXT NOT NULL CHECK(timestamp_origin IN
                ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED', 'UNKNOWN')),
            PRIMARY KEY(generation_id, sample_id)
        )""")
        db.execSQL("CREATE INDEX fit_generation_observations_by_time ON fit_generation_observations(measured_at_ms)")
        db.execSQL("""CREATE TABLE fit_active_generations (
            source_sha256 TEXT PRIMARY KEY NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            generation_id TEXT NOT NULL UNIQUE,
            FOREIGN KEY(generation_id, source_sha256)
                REFERENCES fit_decoder_generations(generation_id, source_sha256) ON DELETE RESTRICT
        )""")
    }

    private fun createFitGenerationFieldSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS fit_generation_fields (
            generation_id TEXT NOT NULL REFERENCES fit_decoder_generations(generation_id) ON DELETE RESTRICT,
            record_ordinal INTEGER NOT NULL CHECK(record_ordinal > 0),
            global_message_number INTEGER NOT NULL CHECK(global_message_number >= 0),
            field_kind TEXT NOT NULL CHECK(field_kind IN ('STANDARD', 'DEVELOPER', 'COMPRESSED_TIMESTAMP_HEADER')),
            field_number INTEGER NOT NULL CHECK(field_number >= 0),
            base_type_code INTEGER,
            field_size INTEGER NOT NULL CHECK(field_size > 0),
            developer_data_index INTEGER NOT NULL DEFAULT -1 CHECK(developer_data_index >= -1),
            big_endian INTEGER NOT NULL CHECK(big_endian IN (0, 1)),
            raw_bytes BLOB NOT NULL CHECK(length(raw_bytes) = field_size),
            measured_at_ms INTEGER CHECK(measured_at_ms IS NULL OR measured_at_ms >= 0),
            timestamp_origin TEXT NOT NULL CHECK(timestamp_origin IN
                ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED', 'UNKNOWN')),
            PRIMARY KEY(generation_id, record_ordinal, field_kind, field_number, developer_data_index)
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS fit_generation_fields_by_message ON fit_generation_fields(generation_id, record_ordinal)")
    }

    private fun createFitReviewCandidateSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS fit_review_candidates (
            sample_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER CHECK(measured_at_ms IS NULL OR measured_at_ms >= 0),
            value REAL NOT NULL,
            unit TEXT NOT NULL,
            source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            record_ordinal INTEGER NOT NULL CHECK(record_ordinal > 0),
            global_message_number INTEGER NOT NULL CHECK(global_message_number >= 0),
            field_number INTEGER NOT NULL CHECK(field_number >= 0),
            quality TEXT NOT NULL CHECK(quality = 'UNTRUSTED_PROFILE_CANDIDATE'),
            timestamp_origin TEXT NOT NULL CHECK(timestamp_origin IN
                ('DIRECT', 'RECONSTRUCTED_TS16', 'RECONSTRUCTED_COMPRESSED', 'UNKNOWN')),
            decoder_version TEXT NOT NULL,
            UNIQUE(source_sha256, record_ordinal, global_message_number, field_number, metric)
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS fit_review_candidates_by_time ON fit_review_candidates(metric, measured_at_ms)")
    }

    /**
     * Schema 12 (#637/#628): one FIT field can carry several components – monitoring 55/24 holds activity type and
     * intensity (#708). The old key (source, record, message, field) made SQLite drop the second component silently
     * (INSERT OR IGNORE), the retention check then threw and every monitoring_b file failed as SOURCE_CONFLICT. The
     * metric is part of the key now. Rebuild copies every row unchanged.
     */
    private fun widenReviewCandidateUniqueKey(db: SQLiteDatabase) {
        if (!hasTable(db, "fit_review_candidates")) return
        val hasRows = db.rawQuery("SELECT 1 FROM fit_review_candidates LIMIT 1", null).use { it.moveToFirst() }
        if (!hasRows) {
            // Nothing to keep. Old schemas (v8 test databases) may even lack fit_sources, so an INSERT … SELECT would
            // not compile against the foreign key; recreate the empty table with the new key instead.
            db.execSQL("DROP TABLE fit_review_candidates")
            db.execSQL("DROP INDEX IF EXISTS fit_review_candidates_by_time")
            createFitReviewCandidateSchema(db)
            return
        }
        db.execSQL("ALTER TABLE fit_review_candidates RENAME TO fit_review_candidates_v11")
        db.execSQL("DROP INDEX IF EXISTS fit_review_candidates_by_time")
        createFitReviewCandidateSchema(db)
        db.execSQL(
            """INSERT INTO fit_review_candidates
               (sample_id, device_id, metric, measured_at_ms, value, unit, source_sha256, record_ordinal,
                global_message_number, field_number, quality, timestamp_origin, decoder_version)
               SELECT sample_id, device_id, metric, measured_at_ms, value, unit, source_sha256, record_ordinal,
                      global_message_number, field_number, quality, timestamp_origin, decoder_version
               FROM fit_review_candidates_v11"""
        )
        db.execSQL("DROP TABLE fit_review_candidates_v11")
    }

    /**
     * Preserve the existing FIT rows and create their first immutable generation.
     * Their historical timestamp derivation is unknowable, so origin is UNKNOWN.
     * SQLiteOpenHelper wraps onUpgrade in a transaction; any conflict aborts all DDL/data.
     */
    private fun migrateExistingFitObservationsToGeneration(db: SQLiteDatabase) {
        val hasProfileVersion = hasColumn(db, "fit_sources", "profile_version")
        val hasValidatedAt = hasColumn(db, "fit_sources", "validated_at_ms")
        val profileExpression = if (hasProfileVersion) "profile_version" else "'legacy-profile-unknown-v1'"
        val validatedAtExpression = if (hasValidatedAt) "validated_at_ms" else "0"
        db.rawQuery(
            """SELECT source_sha256, $profileExpression, $validatedAtExpression
               FROM fit_sources
               WHERE NOT EXISTS (
                   SELECT 1 FROM fit_active_generations a
                   WHERE a.source_sha256 = fit_sources.source_sha256
               )
               ORDER BY source_sha256""", null
        ).use { sources ->
            while (sources.moveToNext()) {
                val sourceSha = sources.getString(0)
                val profileVersion = sources.getString(1)
                val completedAt = sources.getLong(2)
                // Historical decoder provenance cannot be inferred after the fact.
                val legacyDecoderVersion = "legacy-unknown-v1"
                val generationId = FitDecoderGeneration.id(
                    sourceSha, legacyDecoderVersion, profileVersion
                )
                val values = mutableListOf<StoredFitGenerationObservation>()
                if (hasTable(db, "fit_observation_provenance") && hasTable(db, "observations")) {
                    db.rawQuery(
                        """SELECT p.sample_id, p.device_id, p.metric, p.measured_at_ms, o.value,
                                  o.unit, o.received_at_ms, p.record_ordinal, p.global_message_number,
                                  p.field_number, p.quality
                           FROM fit_observation_provenance p
                           JOIN observations o ON o.device_id = p.device_id AND o.metric = p.metric
                             AND o.measured_at_ms = p.measured_at_ms AND o.sample_id = p.sample_id
                           WHERE p.source_sha256 = ?
                           ORDER BY p.sample_id""",
                        arrayOf(sourceSha)
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            values += StoredFitGenerationObservation(
                                generationId = generationId,
                                sampleId = cursor.getString(0),
                                deviceId = cursor.getString(1),
                                metric = cursor.getString(2),
                                measuredAtEpochMillis = cursor.getLong(3),
                                value = cursor.getDouble(4),
                                unit = cursor.getString(5),
                                receivedAtEpochMillis = if (cursor.isNull(6)) null else cursor.getLong(6),
                                recordOrdinal = cursor.getInt(7),
                                globalMessageNumber = cursor.getInt(8),
                                fieldNumber = cursor.getInt(9),
                                quality = cursor.getString(10),
                                timestampOrigin = "UNKNOWN"
                            )
                        }
                    }
                }
                db.execSQL(
                    """INSERT INTO fit_decoder_generations
                       (generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, completed_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?)""",
                    arrayOf<Any?>(
                        generationId, sourceSha, legacyDecoderVersion, profileVersion,
                        FitDecoderGeneration.outputDigest(values), values.size, completedAt
                    )
                )
                val insert = db.compileStatement(
                    """INSERT INTO fit_generation_observations
                       (generation_id, sample_id, device_id, metric, measured_at_ms, value, unit,
                        received_at_ms, record_ordinal, global_message_number, field_number, quality,
                        timestamp_origin)
                       VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UNKNOWN')"""
                )
                values.forEach { row ->
                    insert.clearBindings()
                    insert.bindString(1, generationId)
                    insert.bindString(2, row.sampleId)
                    insert.bindString(3, row.deviceId)
                    insert.bindString(4, row.metric)
                    insert.bindLong(5, row.measuredAtEpochMillis)
                    insert.bindDouble(6, row.value)
                    insert.bindString(7, row.unit)
                    if (row.receivedAtEpochMillis == null) insert.bindNull(8)
                    else insert.bindLong(8, row.receivedAtEpochMillis)
                    insert.bindLong(9, row.recordOrdinal.toLong())
                    insert.bindLong(10, row.globalMessageNumber.toLong())
                    insert.bindLong(11, row.fieldNumber.toLong())
                    insert.bindString(12, row.quality)
                    insert.executeInsert()
                }
                db.execSQL(
                    "INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?)",
                    arrayOf(sourceSha, generationId)
                )
            }
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) if (cursor.getString(1) == column) found = true
            found
        }

    private fun hasTable(db: SQLiteDatabase, table: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(table)
        ).use { it.moveToFirst() }

    private fun ensureMissingFitGenerations(db: SQLiteDatabase) {
        // Read paths call ensureHistoricalStoreCopied() on every access. Do not open a write transaction unless a
        // legacy source actually lacks its active generation: an unconditional BEGIN EXCLUSIVE here made every
        // repository read/latest fight the live recorder for the SQLite writer lock.
        if (hasTable(db, "fit_sources") && hasTable(db, "fit_active_generations")) {
            val missingSource = db.rawQuery(
                """SELECT 1 FROM fit_sources s
                   WHERE NOT EXISTS (SELECT 1 FROM fit_active_generations a
                                     WHERE a.source_sha256 = s.source_sha256)
                   LIMIT 1""",
                null
            ).use { it.moveToFirst() }
            if (!missingSource) return
        }
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
        db.beginTransaction()
        try {
            migrateExistingFitObservationsToGeneration(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        }
    }

    private fun createHistoricalSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE storage_migrations (
            migration_key TEXT PRIMARY KEY NOT NULL,
            source_readings INTEGER NOT NULL,
            source_cursors INTEGER NOT NULL,
            source_fit_sources INTEGER NOT NULL,
            source_fit_provenance INTEGER NOT NULL,
            completed_at_ms INTEGER NOT NULL
        )""")
        db.execSQL("""CREATE TABLE observations (
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            value REAL NOT NULL,
            unit TEXT NOT NULL,
            sample_id TEXT NOT NULL DEFAULT '',
            received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id)
        )""")
        db.execSQL("CREATE INDEX observations_by_time ON observations(measured_at_ms)")
        db.execSQL("""CREATE TABLE sync_cursors (
            device_id TEXT PRIMARY KEY NOT NULL,
            last_committed_ms INTEGER NOT NULL CHECK(last_committed_ms >= 0)
        )""")
        db.execSQL("""CREATE TABLE fit_sources (
            source_sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(source_sha256) = 64),
            file_bytes INTEGER NOT NULL CHECK(file_bytes > 0),
            relative_path TEXT NOT NULL,
            validated_at_ms INTEGER NOT NULL CHECK(validated_at_ms >= 0),
            decoder_version TEXT NOT NULL,
            profile_version TEXT NOT NULL
        )""")
        db.execSQL("""CREATE TABLE fit_observation_provenance (
            sample_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            record_ordinal INTEGER NOT NULL CHECK(record_ordinal >= 0),
            global_message_number INTEGER NOT NULL CHECK(global_message_number >= 0),
            field_number INTEGER NOT NULL CHECK(field_number >= 0),
            quality TEXT NOT NULL CHECK(quality = 'PROFILE_VALID'),
            decoder_version TEXT NOT NULL,
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE
        )""")
        db.execSQL("CREATE INDEX fit_provenance_by_source ON fit_observation_provenance(source_sha256, record_ordinal)")
        db.execSQL("CREATE INDEX fit_provenance_by_metric_time ON fit_observation_provenance(metric, measured_at_ms)")
    }

    /** Additive generic (non-FIT) observation provenance; old schema version 12 builds ignore this table. */
    private fun createGenericObservationProvenanceSchema(db: SQLiteDatabase) {
        db.execSQL(GENERIC_PROVENANCE_TABLE_DDL)
        db.execSQL(GENERIC_PROVENANCE_INDEX_DDL)
    }

    private data class GenericProvenanceSchemaSql(val table: String?, val index: String?)

    /** Single read-only sqlite_master query (no per-column PRAGMA loop on every helper open). */
    private fun readGenericProvenanceSchemaSql(db: SQLiteDatabase): GenericProvenanceSchemaSql {
        var table: String? = null
        var index: String? = null
        db.rawQuery(
            """SELECT type, sql FROM sqlite_master
               WHERE type IN ('table', 'index')
                 AND name IN ('generic_observation_provenance', 'generic_provenance_by_vendor_protocol')""",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val sql = cursor.getString(1) ?: continue
                when (cursor.getString(0)) {
                    "table" -> table = sql
                    "index" -> index = sql
                }
            }
        }
        return GenericProvenanceSchemaSql(table, index)
    }

    private fun canonicalSchemaSql(sql: String): String = sql.trim().lowercase()
        .replace(Regex("\\s+"), " ")
        .replace("if not exists ", "")

    private fun isCurrentGenericProvenanceSchema(schema: GenericProvenanceSchemaSql): Boolean =
        schema.table?.let(::canonicalSchemaSql) == canonicalSchemaSql(GENERIC_PROVENANCE_TABLE_DDL) &&
            schema.index?.let(::canonicalSchemaSql) == canonicalSchemaSql(GENERIC_PROVENANCE_INDEX_DDL)

    private fun isKnownWave13cGenericProvenanceSchema(schema: GenericProvenanceSchemaSql): Boolean =
        schema.table?.let(::canonicalSchemaSql) == canonicalSchemaSql(LEGACY_WAVE13C_GENERIC_PROVENANCE_TABLE_DDL) &&
            schema.index?.let(::canonicalSchemaSql) == canonicalSchemaSql(GENERIC_PROVENANCE_INDEX_DDL)

    private fun incompatibleGenericProvenanceSchema(schema: GenericProvenanceSchemaSql): Nothing {
        val tableOk = schema.table?.let(::canonicalSchemaSql) == canonicalSchemaSql(GENERIC_PROVENANCE_TABLE_DDL)
        val indexOk = schema.index?.let(::canonicalSchemaSql) == canonicalSchemaSql(GENERIC_PROVENANCE_INDEX_DDL)
        throw IllegalArgumentException(
            "generic_observation_provenance has an incompatible schema " +
                "(tableValid=$tableOk, indexValid=$indexOk; expected columns/types, primary key, " +
                "foreign key ON DELETE CASCADE, CHECK constraints and index; unknown legacy schemas are not migrated)"
        )
    }

    private data class UnknownGenericProvenanceDependencies(
        val indexes: Int,
        val triggers: Int,
        val views: Int,
        val incomingForeignKeys: Int,
    ) {
        val total: Int get() = indexes + triggers + views + incomingForeignKeys
    }

    /**
     * Fail-closed dependency guard for the A2 table rebuild. SQLite's sqlite_master carries no dependency graph for
     * views or trigger bodies, so they are checked with a SQL identifier tokenizer (quoted identifiers, comments and
     * string literals handled); incoming FKs use real PRAGMA foreign_key_list metadata rather than textual search.
     * The exact legacy table, its explicit index and its PK autoindex are the only allowed objects.
     */
    private fun inspectUnknownGenericProvenanceDependencies(db: SQLiteDatabase): UnknownGenericProvenanceDependencies {
        val target = LEGACY_WAVE13C_TABLE_NAME
        val allowedIndex = GENERIC_PROVENANCE_INDEX_NAME
        val allowedAutoIndex = "sqlite_autoindex_${LEGACY_WAVE13C_TABLE_NAME}_1"
        var indexes = 0
        var triggers = 0
        var views = 0
        var incomingForeignKeys = 0
        db.rawQuery(
            "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE type IN ('index', 'trigger', 'view') ORDER BY type, name",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val type = cursor.getString(0)
                val name = cursor.getString(1)
                val tableName = cursor.getString(2)
                val sql = cursor.getString(3)
                when (type) {
                    "index" -> {
                        val attachedToTarget = tableName.equals(target, ignoreCase = true)
                        if (attachedToTarget && name.equals(allowedIndex, ignoreCase = true)) continue
                        if (attachedToTarget && sql == null && name.equals(allowedAutoIndex, ignoreCase = true)) continue
                        if (attachedToTarget) indexes++
                    }
                    "trigger" -> {
                        if (tableName.equals(target, ignoreCase = true) || sqlReferencesIdentifier(sql, target)) triggers++
                    }
                    "view" -> {
                        if (sqlReferencesIdentifier(sql, target)) views++
                    }
                }
            }
        }
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            null,
        ).use { tables ->
            while (tables.moveToNext()) {
                val table = tables.getString(0)
                if (table.equals(target, ignoreCase = true)) continue
                val quoted = "\"" + table.replace("\"", "\"\"") + "\""
                db.rawQuery("PRAGMA foreign_key_list($quoted)", null).use { fk ->
                    val referencedColumn = fk.getColumnIndexOrThrow("table")
                    while (fk.moveToNext()) {
                        if (fk.getString(referencedColumn).equals(target, ignoreCase = true)) incomingForeignKeys++
                    }
                }
            }
        }
        return UnknownGenericProvenanceDependencies(indexes, triggers, views, incomingForeignKeys)
    }

    /** SQLite identifier-aware reference scan: quoted identifiers, comments and string literals are handled. */
    private fun sqlReferencesIdentifier(sql: String?, identifier: String): Boolean {
        if (sql.isNullOrBlank()) return false
        var index = 0
        while (index < sql.length) {
            val c = sql[index]
            when {
                c.isWhitespace() -> index++
                c == '-' && index + 1 < sql.length && sql[index + 1] == '-' -> {
                    index += 2
                    while (index < sql.length && sql[index] != '\n' && sql[index] != '\r') index++
                }
                c == '/' && index + 1 < sql.length && sql[index + 1] == '*' -> {
                    index += 2
                    while (index + 1 < sql.length && !(sql[index] == '*' && sql[index + 1] == '/')) index++
                    index = if (index + 1 < sql.length) index + 2 else sql.length
                }
                c == '\'' -> {
                    index++
                    while (index < sql.length) {
                        if (sql[index] == '\'') {
                            if (index + 1 < sql.length && sql[index + 1] == '\'') index += 2
                            else { index++; break }
                        } else index++
                    }
                }
                c == '"' || c == '`' || c == '[' -> {
                    val closing = if (c == '[') ']' else c
                    val token = StringBuilder()
                    index++
                    while (index < sql.length) {
                        val ch = sql[index]
                        if (ch == closing) {
                            if (closing != ']' && index + 1 < sql.length && sql[index + 1] == closing) {
                                token.append(closing); index += 2
                            } else { index++; break }
                        } else { token.append(ch); index++ }
                    }
                    if (token.toString().equals(identifier, ignoreCase = true)) return true
                }
                c.isLetterOrDigit() || c == '_' || c == '$' || c.code > 127 -> {
                    val token = StringBuilder()
                    while (index < sql.length) {
                        val ch = sql[index]
                        if (ch.isLetterOrDigit() || ch == '_' || ch == '$' || ch.code > 127) {
                            token.append(ch); index++
                        } else break
                    }
                    if (token.toString().equals(identifier, ignoreCase = true)) return true
                }
                else -> index++
            }
        }
        return false
    }

    private fun rejectUnknownGenericProvenanceDependencies(db: SQLiteDatabase) {
        val unknown = inspectUnknownGenericProvenanceDependencies(db)
        if (unknown.total > 0) {
            throw IllegalArgumentException(
                "generic_observation_provenance has unknown dependent schema objects " +
                    "(indexes=${unknown.indexes}, triggers=${unknown.triggers}, views=${unknown.views}, " +
                    "incomingForeignKeys=${unknown.incomingForeignKeys}); refusing migration without DDL"
            )
        }
    }

    /**
     * Known additive provenance table handling. Current schema: read-only validation, no DDL.
     * Missing table (pre-S2 / schema 12): create additively once under the fair write gate.
     * Known Welle-13C table (exact DDL fingerprint): approved A2 migration under the fair write gate,
     * one atomic SQLite transaction, only empty/whitespace-only provenance texts become NULL, all other
     * columns/rows preserved verbatim; any failure rolls back and keeps the original table.
     * Any other schema/version remains fail-closed.
     */
    private fun ensureGenericObservationProvenanceAvailable(db: SQLiteDatabase) {
        var schema = readGenericProvenanceSchemaSql(db)
        if (schema.table == null) {
            // Read paths call onOpen on every access. DDL only when the additive table is genuinely missing, under
            // the fair write gate and re-checked inside so parallel helper opens cannot race or rewrite rows.
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
                if (readGenericProvenanceSchemaSql(db).table == null) {
                    db.beginTransaction()
                    try {
                        createGenericObservationProvenanceSchema(db)
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
            schema = readGenericProvenanceSchemaSql(db)
        }
        if (isCurrentGenericProvenanceSchema(schema)) return
        if (!isKnownWave13cGenericProvenanceSchema(schema)) incompatibleGenericProvenanceSchema(schema)
        migrateKnownWave13cGenericProvenance(db)
        val migrated = readGenericProvenanceSchemaSql(db)
        if (!isCurrentGenericProvenanceSchema(migrated)) incompatibleGenericProvenanceSchema(migrated)
    }

    private data class Wave13cCopyStats(
        val rowCount: Int,
        val normalized: Map<String, Int>,
    )

    private val legacyWave13cColumns = listOf(
        "device_id", "metric", "measured_at_ms", "sample_id", "vendor", "protocol",
        "decoder_version", "source_kind", "quality_code", "time_basis", "schema_version",
    )

    private fun migrateKnownWave13cGenericProvenance(db: SQLiteDatabase) {
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            // Re-check after taking the gate: another helper may have completed the migration meanwhile.
            var schema = readGenericProvenanceSchemaSql(db)
            if (isCurrentGenericProvenanceSchema(schema)) return@withWrite
            if (!isKnownWave13cGenericProvenanceSchema(schema)) incompatibleGenericProvenanceSchema(schema)
            var stage = "prepare"
            var successCounts: Map<String, Int> = emptyMap()
            var successRows = 0
            try {
                if (hasTable(db, LEGACY_WAVE13C_TEMP_TABLE)) {
                    throw IllegalArgumentException(
                        "generic_observation_provenance migration intermediate table exists; refusing unknown state"
                    )
                }
                // Check under the fair write gate before opening the transaction; re-checked inside the transaction.
                stage = "dependencies"
                rejectUnknownGenericProvenanceDependencies(db)
                db.beginTransaction()
                var migratedHere = false
                try {
                    // The transaction may have waited for another connection; re-check schema and all dependencies.
                    schema = readGenericProvenanceSchemaSql(db)
                    if (isCurrentGenericProvenanceSchema(schema)) {
                        db.setTransactionSuccessful()
                    } else {
                        if (!isKnownWave13cGenericProvenanceSchema(schema)) incompatibleGenericProvenanceSchema(schema)
                        stage = "dependencies"
                        rejectUnknownGenericProvenanceDependencies(db)
                        stage = "rename"
                        db.execSQL("DROP INDEX IF EXISTS generic_provenance_by_vendor_protocol")
                        db.execSQL("ALTER TABLE generic_observation_provenance RENAME TO $LEGACY_WAVE13C_TEMP_TABLE")
                        stage = "create"
                        db.execSQL(GENERIC_PROVENANCE_TABLE_DDL)
                        db.execSQL(GENERIC_PROVENANCE_INDEX_DDL)
                        stage = "copy"
                        migrationBeforeCopyForTest?.invoke(db)
                        val copied = copyWave13cNormalized(db)
                        migrationAfterCopyForTest?.invoke(db)
                        stage = "verify"
                        verifyWave13cMigrationParity(db, copied.rowCount)
                        if (!isCurrentGenericProvenanceSchema(readGenericProvenanceSchemaSql(db))) {
                            throw IllegalStateException("generic_observation_provenance migration schema verification failed")
                        }
                        stage = "foreign_key_check"
                        db.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                            if (cursor.moveToFirst()) throw IllegalStateException("generic_observation_provenance foreign_key_check failed")
                        }
                        stage = "drop_legacy"
                        db.execSQL("DROP TABLE $LEGACY_WAVE13C_TEMP_TABLE")
                        if (hasTable(db, LEGACY_WAVE13C_TEMP_TABLE)) {
                            throw IllegalStateException("generic_observation_provenance legacy table still present")
                        }
                        stage = "commit"
                        migrationBeforeCommitForTest?.invoke(db)
                        db.setTransactionSuccessful()
                        successCounts = copied.normalized
                        successRows = copied.rowCount
                        migratedHere = true
                    }
                } finally {
                    db.endTransaction()
                }
                if (migratedHere) {
                    GenericProvenanceMigrationDiagnostics.recordSuccess(
                        contextRef, System.currentTimeMillis(), successRows, successCounts,
                    )
                }
            } catch (failure: Exception) {
                GenericProvenanceMigrationDiagnostics.recordFailure(
                    contextRef, stage, failure.javaClass.simpleName,
                )
                throw failure
            }
        }
    }

    private fun countRows(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            if (!cursor.moveToFirst()) 0 else cursor.getInt(0)
        }

    /** Kotlin-side copy uses the same Unicode-aware blank definition as GenericObservationProvenance. */
    private fun copyWave13cNormalized(db: SQLiteDatabase): Wave13cCopyStats {
        val normalizedFields = GenericProvenanceMigrationDiagnostics.NORMALIZED_FIELDS.toSet()
        val counts = GenericProvenanceMigrationDiagnostics.NORMALIZED_FIELDS.associateWith { 0 }.toMutableMap()
        val columns = legacyWave13cColumns
        val sql = "INSERT INTO generic_observation_provenance (${columns.joinToString(", ")}) " +
            "VALUES (${columns.joinToString(", ") { "?" }})"
        var rows = 0
        db.compileStatement(sql).use { statement ->
            db.rawQuery(
                "SELECT ${columns.joinToString(", ")} FROM $LEGACY_WAVE13C_TEMP_TABLE " +
                    "ORDER BY device_id, metric, measured_at_ms, sample_id",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    columns.forEachIndexed { index, column ->
                        val bindIndex = index + 1
                        if (cursor.isNull(index)) {
                            statement.bindNull(bindIndex)
                        } else if (column == "measured_at_ms" || column == "schema_version") {
                            statement.bindLong(bindIndex, cursor.getLong(index))
                        } else if (column in normalizedFields) {
                            val raw = cursor.getString(index)
                            val normalized = GenericObservationProvenance.normalizeOptional(raw)
                            if (normalized == null) counts[column] = counts.getValue(column) + 1
                            if (normalized == null) statement.bindNull(bindIndex)
                            else statement.bindString(bindIndex, normalized)
                        } else {
                            statement.bindString(bindIndex, cursor.getString(index))
                        }
                    }
                    statement.executeInsert()
                    rows++
                }
            }
        }
        return Wave13cCopyStats(rows, counts)
    }

    private fun verifyWave13cMigrationParity(db: SQLiteDatabase, expectedRowCount: Int) {
        if (countRows(db, "generic_observation_provenance") != expectedRowCount) {
            throw IllegalStateException("generic_observation_provenance migration row count mismatch")
        }
        val normalizedFields = GenericProvenanceMigrationDiagnostics.NORMALIZED_FIELDS.toSet()
        val columns = legacyWave13cColumns
        val select = "SELECT ${columns.joinToString(", ")} FROM "
        val order = " ORDER BY device_id, metric, measured_at_ms, sample_id"
        fun values(cursor: android.database.Cursor, normalize: Boolean): List<Any?> =
            columns.mapIndexed { index, column ->
                if (cursor.isNull(index)) null
                else if (column == "measured_at_ms" || column == "schema_version") cursor.getLong(index)
                else if (normalize && column in normalizedFields)
                    GenericObservationProvenance.normalizeOptional(cursor.getString(index))
                else cursor.getString(index)
            }
        db.rawQuery(select + LEGACY_WAVE13C_TEMP_TABLE + order, null).use { oldCursor ->
            db.rawQuery(select + "generic_observation_provenance" + order, null).use { newCursor ->
                var compared = 0
                while (true) {
                    val hasOld = oldCursor.moveToNext()
                    val hasNew = newCursor.moveToNext()
                    if (!hasOld && !hasNew) break
                    if (hasOld != hasNew) {
                        throw IllegalStateException("generic_observation_provenance migration row parity mismatch")
                    }
                    val oldValues = values(oldCursor, normalize = true)
                    val newValues = values(newCursor, normalize = false)
                    if (oldValues != newValues) {
                        throw IllegalStateException("generic_observation_provenance migration value parity mismatch")
                    }
                    compared++
                }
                if (compared != expectedRowCount) {
                    throw IllegalStateException("generic_observation_provenance migration parity row count mismatch")
                }
            }
        }
        // New table must contain no remaining blank optional text (CHECK constraints already enforce this).
        GenericProvenanceMigrationDiagnostics.NORMALIZED_FIELDS.forEach { field ->
            val remaining = db.rawQuery(
                "SELECT COUNT(*) FROM generic_observation_provenance WHERE $field IS NOT NULL " +
                    "AND trim($field, ' ' || char(9) || char(10) || char(11) || char(12) || char(13)) = ''",
                null,
            ).use { cursor -> if (!cursor.moveToFirst()) 0 else cursor.getInt(0) }
            if (remaining != 0) {
                throw IllegalStateException("generic_observation_provenance migration blank value remains")
            }
        }
    }

    private fun createFitDeviceMetadataSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE fit_device_metadata (
            source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            record_ordinal INTEGER NOT NULL CHECK(record_ordinal > 0),
            observed_at_ms INTEGER CHECK(observed_at_ms IS NULL OR observed_at_ms >= 0),
            device_type_code INTEGER CHECK(device_type_code IS NULL OR device_type_code BETWEEN 0 AND 254),
            manufacturer_code INTEGER CHECK(manufacturer_code IS NULL OR manufacturer_code BETWEEN 0 AND 65534),
            product_code INTEGER CHECK(product_code IS NULL OR product_code BETWEEN 0 AND 65534),
            software_version REAL CHECK(software_version IS NULL OR software_version BETWEEN 0 AND 655.34),
            battery_voltage_volts REAL CHECK(battery_voltage_volts IS NULL OR battery_voltage_volts BETWEEN 0 AND 20),
            battery_status_code INTEGER CHECK(battery_status_code IS NULL OR battery_status_code BETWEEN 0 AND 254),
            battery_level_percent INTEGER CHECK(battery_level_percent IS NULL OR battery_level_percent BETWEEN 0 AND 100),
            PRIMARY KEY(source_sha256, record_ordinal)
        )""")
        db.execSQL("CREATE INDEX fit_device_metadata_by_time ON fit_device_metadata(observed_at_ms)")
    }

    private fun createRawDeviceMetadataSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE raw_device_metadata (
            source_sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(source_sha256) = 64),
            file_bytes INTEGER NOT NULL CHECK(file_bytes > 0),
            verified_at_ms INTEGER NOT NULL CHECK(verified_at_ms >= 0),
            parser_version TEXT NOT NULL CHECK(length(parser_version) BETWEEN 1 AND 32),
            software_version TEXT CHECK(software_version IS NULL OR length(software_version) BETWEEN 1 AND 128),
            mass_storage_mode INTEGER CHECK(mass_storage_mode IS NULL OR mass_storage_mode IN (0, 1)),
            transfer_direction_count INTEGER NOT NULL CHECK(transfer_direction_count BETWEEN 0 AND 10000)
        )""")
        db.execSQL("CREATE INDEX raw_device_metadata_by_verified_time ON raw_device_metadata(verified_at_ms)")
    }

    private fun createUnmappedFitFieldSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE fit_unmapped_fields (
            source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
            global_message_number INTEGER NOT NULL CHECK(global_message_number BETWEEN 0 AND 65535),
            field_kind TEXT NOT NULL CHECK(field_kind IN ('STANDARD', 'DEVELOPER')),
            field_number INTEGER NOT NULL CHECK(field_number BETWEEN 0 AND 255),
            base_type_code INTEGER NOT NULL CHECK(base_type_code BETWEEN -1 AND 255),
            field_size INTEGER NOT NULL CHECK(field_size BETWEEN 1 AND 255),
            developer_data_index INTEGER NOT NULL CHECK(developer_data_index BETWEEN -1 AND 255),
            classification TEXT NOT NULL CHECK(classification IN (
                'MESSAGE_NOT_DECODED_BY_APP', 'FIELD_NOT_DECODED_BY_APP',
                'KNOWN_MAPPING_INCOMPATIBLE', 'DEVELOPER_FIELD_NOT_DECODED_BY_APP'
            )),
            definition_count INTEGER NOT NULL CHECK(definition_count BETWEEN 0 AND 1000000),
            observed_message_count INTEGER NOT NULL CHECK(observed_message_count BETWEEN 0 AND 1000000),
            valid_element_count INTEGER CHECK(valid_element_count IS NULL OR valid_element_count BETWEEN 0 AND 1000000),
            invalid_element_count INTEGER CHECK(invalid_element_count IS NULL OR invalid_element_count BETWEEN 0 AND 1000000),
            decoder_version TEXT NOT NULL CHECK(length(decoder_version) BETWEEN 1 AND 32),
            profile_version TEXT NOT NULL CHECK(length(profile_version) BETWEEN 1 AND 32),
            review_status TEXT NOT NULL DEFAULT 'UNREVIEWED'
                CHECK(review_status IN ('UNREVIEWED', 'INVESTIGATING', 'SUPPORTED', 'IGNORED')),
            PRIMARY KEY(source_sha256, global_message_number, field_kind, field_number,
                        base_type_code, field_size, developer_data_index, classification)
        )""")
        db.execSQL("CREATE INDEX fit_unmapped_fields_by_status ON fit_unmapped_fields(review_status)")
    }

    private fun createDashboardIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX events_dashboard_time ON events(service, dashboard_time DESC, id ASC) WHERE kind = 'reading'")
    }

    fun latestEventId(): Long = readableDatabase.rawQuery("SELECT COALESCE(MAX(id), 0) FROM events", null).use {
        it.moveToFirst()
        it.getLong(0)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // A device may already carry user_version 8 from another feature branch (#500 or #142/#159).
        // SQLiteOpenHelper will not call onUpgrade then, so add both v8 tables idempotently on open.
        ensureFitReviewCandidateAvailable(db)
        ensureLiveDeviceMetadataAvailable(db)
        ensureObservationQualityAvailable(db)
        ensureGenericObservationProvenanceAvailable(db)
        SleepPhaseRetention.ensureSchema(db)
        ActivityDataDeletion.ensureSchema(db)
        // Explicit user decision: discard the former JSONL night recording.
        // SQLite events are preserved. Retry on a later open if deletion fails.
        // One stat() call when nothing is left; with the shared poll helper this runs once per open, not once per second.
        LegacyNightRecording.remove(contextRef.filesDir)
    }

    private fun ensureFitReviewCandidateAvailable(db: SQLiteDatabase) {
        val required = listOf(
            "sample_id", "device_id", "metric", "measured_at_ms", "value", "unit",
            "source_sha256", "record_ordinal", "global_message_number", "field_number",
            "quality", "timestamp_origin", "decoder_version"
        )
        if (!hasTable(db, "fit_review_candidates")) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                createFitReviewCandidateSchema(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            }
            return
        }
        val missing = required.filterNot { hasColumn(db, "fit_review_candidates", it) }
        require(missing.isEmpty()) {
            "fit_review_candidates has an incompatible schema (missing ${missing.joinToString()})"
        }
    }

    private fun ensureLiveDeviceMetadataAvailable(db: SQLiteDatabase) {
        val required = listOf(
            "id", "field_key", "value_text", "unit", "source", "observed_at_ms", "stored_at_ms"
        )
        if (!hasTable(db, "live_device_metadata")) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                createLiveDeviceMetadataSchema(db)
                backfillLiveFromFit(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            }
            return
        }
        val missing = required.filterNot { hasColumn(db, "live_device_metadata", it) }
        require(missing.isEmpty()) {
            "live_device_metadata has an incompatible schema (missing ${missing.joinToString()})"
        }
    }

    private fun ensureObservationQualityAvailable(db: SQLiteDatabase) {
        val required = listOf(
            "id", "device_id", "metric", "measured_at_ms", "sample_id", "quality_status",
            "measurement_mode", "sensor_context", "confidence", "raw_status_code",
            "timestamp_origin", "source_kind", "source_sha256", "record_ordinal",
            "global_message_number", "field_number", "decoder_version", "profile_version", "stored_at_ms"
        )
        if (!hasTable(db, "observation_quality")) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                createObservationQualitySchema(db)
                rebuildObservationQuality(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            }
            return
        }
        val missing = required.filterNot { hasColumn(db, "observation_quality", it) }
        require(missing.isEmpty()) {
            "observation_quality has an incompatible schema (missing ${missing.joinToString()})"
        }
    }

    /**
     * Idempotently copies legacy historical rows into this canonical store and
     * verifies exact row equality. The source SQLite file remains untouched.
     */
    /**
     * #144 (owner decision 29.11.2026): keep only the ACTIVE decoder generation per FIT source. Superseded generations
     * (older decoder versions) are pure derivations of the kept FIT originals and can be rebuilt from them at any time;
     * they were about two thirds of the database. Active generations, observations, originals and unknown-field
     * inventory are untouched. Returns the number of generations removed.
     */
    @Synchronized fun pruneSupersededFitGenerations(): Int {
        return de.pulselibre.fit.storage.FitGenerationPruner.prune(writableDatabase)
    }

    /** Gives the freed pages back to the file system. Only while nothing else writes (recording stopped). */
    @Synchronized fun compact() { writableDatabase.execSQL("VACUUM") }

    /** Rows and approximate bytes (raw bytes + ~48 B per row) of the decoded FIT raw fields (owner 29.11.2026). */
    @Synchronized fun fitRawFieldSize(): Pair<Long, Long> = readableDatabase.rawQuery(
        "SELECT COUNT(*), COALESCE(SUM(length(raw_bytes)), 0) FROM fit_generation_fields", null
    ).use { it.moveToFirst(); it.getLong(0) to (it.getLong(1) + it.getLong(0) * 48) }

    /**
     * Owner decision 29.11.2026: drops the decoded raw fields of every generation. The measurement values stay; each
     * generation keeps a consistent record (field count 0, digest over its observations only), so backup validation,
     * restore and a later re-import of the same file accept it. Returns the number of removed field rows.
     */
    @Synchronized fun discardFitRawFields(): Long {
        val db = writableDatabase
        val generations = db.rawQuery("SELECT DISTINCT generation_id FROM fit_generation_fields", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        var removed = 0L
        for (generationId in generations) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                val rows = db.rawQuery(
                    """SELECT generation_id, sample_id, device_id, metric, measured_at_ms, value, unit, received_at_ms,
                              record_ordinal, global_message_number, field_number, quality, timestamp_origin
                       FROM fit_generation_observations WHERE generation_id = ?""", arrayOf(generationId)
                ).use { c -> buildList { while (c.moveToNext()) add(StoredFitGenerationObservation(
                    c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getDouble(5), c.getString(6),
                    if (c.isNull(7)) null else c.getLong(7), c.getInt(8), c.getInt(9), c.getInt(10), c.getString(11), c.getString(12))) } }
                removed += db.compileStatement("SELECT COUNT(*) FROM fit_generation_fields WHERE generation_id = ?")
                    .apply { bindString(1, generationId) }.simpleQueryForLong()
                db.execSQL("DELETE FROM fit_generation_fields WHERE generation_id = ?", arrayOf(generationId))
                db.execSQL("UPDATE fit_decoder_generations SET decoded_field_count = 0, output_digest = ?, output_count = ? WHERE generation_id = ?",
                    arrayOf<Any>(FitDecoderGeneration.outputDigest(rows), rows.size, generationId))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            }
        }
        return removed
    }

    /** Files and bytes of the FIT originals: private files plus their archived copies in the database. */
    @Synchronized fun fitOriginalSize(fitRoot: java.io.File): Pair<Int, Long> {
        val files = fitRoot.listFiles { f -> f.isFile && f.name.endsWith(".fit") }.orEmpty()
        val archived = readableDatabase.rawQuery(
            """SELECT COALESCE(SUM(f.file_bytes), 0) FROM downloaded_files f
               WHERE f.content_sha256 IN (SELECT source_sha256 FROM fit_sources)""", null
        ).use { it.moveToFirst(); it.getLong(0) }
        return files.size to (files.sumOf { it.length() } + archived)
    }

    /**
     * Owner decision 29.11.2026: deletes the FIT originals (file and archived copy) of every imported FIT source. A small
     * marker `<sha>.fit.discarded` (holding the size) stays, so the download does not fetch the same file again.
     * Measurement values are not touched; a later re-decode of these files is no longer possible.
     */
    @Synchronized fun discardFitOriginals(fitRoot: java.io.File): Int {
        require(!java.nio.file.Files.isSymbolicLink(fitRoot.toPath()))
        val db = writableDatabase
        val sources = db.rawQuery("SELECT source_sha256, file_bytes FROM fit_sources", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) } }
        var count = 0
        for ((sha, bytes) in sources) {
            if (!sha.matches(Regex("[0-9a-f]{64}"))) continue
            val file = java.io.File(fitRoot, "$sha.fit")
            val marker = java.io.File(fitRoot, "$sha.fit.discarded")
            if (!marker.exists()) { fitRoot.mkdirs(); marker.writeText(bytes.toString()) }
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM downloaded_file_references WHERE content_sha256 = ?", arrayOf(sha))
                db.execSQL("DELETE FROM downloaded_files WHERE content_sha256 = ?", arrayOf(sha))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            }
            if (file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.delete()) count++
        }
        return count
    }

    /**
     * #144 (owner decision 29.11.2026): retire `pulslibre_readings.db` once its rows are verifiably copied – the counts
     * recorded by the verified copy equal the file's current counts. Only from app maintenance, never inside the copy.
     */
    @Synchronized fun retireLegacyStoreIfVerified(): Boolean {
        if (!contextRef.getDatabasePath(LegacyStoreRetirement.NAME).exists()) return false
        ensureHistoricalStoreCopied()
        val recorded = readableDatabase.rawQuery(
            """SELECT source_readings, source_cursors, source_fit_sources, source_fit_provenance
               FROM storage_migrations WHERE migration_key = 'historical-v1-v2-copy'""", null
        ).use { row -> if (!row.moveToFirst()) null else (0..3).map { row.getLong(it) } } ?: return false
        val current = LocalReadingStore(contextRef).use { store ->
            val db = store.readableDatabase
            listOf(rowCount(db, "readings"), rowCount(db, "sync_cursors"), rowCount(db, "fit_sources"), rowCount(db, "fit_observation_provenance"))
        }
        if (current != recorded) return false
        return LegacyStoreRetirement.retire(contextRef)
    }

    @Synchronized fun ensureHistoricalStoreCopied() {
        LocalReadingStore(contextRef).use { sourceStore ->
            val source = sourceStore.readableDatabase
            val destination = writableDatabase
            val sourceCounts = listOf(
                rowCount(source, "readings"),
                rowCount(source, "sync_cursors"),
                rowCount(source, "fit_sources"),
                rowCount(source, "fit_observation_provenance")
            )
            val priorCopy = destination.rawQuery(
                """SELECT source_readings, source_cursors, source_fit_sources, source_fit_provenance
                   FROM storage_migrations WHERE migration_key = 'historical-v1-v2-copy'""", null
            ).use { row ->
                if (!row.moveToFirst()) null else (0..3).map { row.getLong(it) }
            }
            // #144: after retirement a fresh, empty legacy file holds nothing new; the earlier copy stays the reference
            if (priorCopy != null && sourceCounts.all { it == 0L }) {
                ensureMissingFitGenerations(destination)
                return
            }
            if (priorCopy == sourceCounts) {
                ensureMissingFitGenerations(destination)
                return
            }

            source.beginTransactionNonExclusive()
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
                destination.beginTransaction()
                try {
                val deletedSources = ActivityDataDeletion.sources(destination).toSet()
                val sleepCutoff = SleepPhaseRetention.cutoff(destination)
                val omittedSamples = HashSet<String>()
                source.rawQuery("SELECT sample_id,source_sha256,metric,measured_at_ms FROM fit_observation_provenance", null).use { rows ->
                    while (rows.moveToNext()) {
                        if (rows.getString(1) in deletedSources ||
                            (rows.getString(2) == "sleep_level" && rows.getLong(3) < sleepCutoff)) omittedSamples.add(rows.getString(0))
                    }
                }
                val readingInsert = destination.compileStatement(
                    """INSERT OR IGNORE INTO observations
                       (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?)"""
                )
                source.rawQuery(
                    """SELECT device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms
                       FROM readings ORDER BY device_id, metric, measured_at_ms, sample_id""", null
                ).use { rows ->
                    while (rows.moveToNext()) {
                        if (rows.getString(5) in omittedSamples ||
                            (rows.getString(1) == "sleep_level" && rows.getLong(2) < sleepCutoff)) continue
                        readingInsert.clearBindings()
                        readingInsert.bindString(1, rows.getString(0))
                        readingInsert.bindString(2, rows.getString(1))
                        readingInsert.bindLong(3, rows.getLong(2))
                        readingInsert.bindDouble(4, rows.getDouble(3))
                        readingInsert.bindString(5, rows.getString(4))
                        readingInsert.bindString(6, rows.getString(5))
                        if (rows.isNull(6)) readingInsert.bindNull(7) else readingInsert.bindLong(7, rows.getLong(6))
                        readingInsert.executeInsert()
                        destination.rawQuery(
                            """SELECT value, unit, received_at_ms FROM observations
                               WHERE device_id = ? AND metric = ? AND measured_at_ms = ? AND sample_id = ?""",
                            arrayOf(rows.getString(0), rows.getString(1), rows.getLong(2).toString(), rows.getString(5))
                        ).use { copied ->
                            check(copied.moveToFirst() &&
                                copied.getDouble(0).toBits() == rows.getDouble(3).toBits() &&
                                copied.getString(1) == rows.getString(4) &&
                                copied.isNull(2) == rows.isNull(6) &&
                                (rows.isNull(6) || copied.getLong(2) == rows.getLong(6))) {
                                "Historical reading key conflicts with a canonical row"
                            }
                        }
                    }
                }

                val cursorInsert = destination.compileStatement(
                    """INSERT INTO sync_cursors(device_id, last_committed_ms) VALUES(?, ?)
                       ON CONFLICT(device_id) DO UPDATE SET
                       last_committed_ms = MAX(last_committed_ms, excluded.last_committed_ms)"""
                )
                source.rawQuery("SELECT device_id, last_committed_ms FROM sync_cursors ORDER BY device_id", null)
                    .use { rows ->
                        while (rows.moveToNext()) {
                            cursorInsert.clearBindings()
                            cursorInsert.bindString(1, rows.getString(0))
                            cursorInsert.bindLong(2, rows.getLong(1))
                            cursorInsert.executeInsert()
                            destination.rawQuery(
                                "SELECT last_committed_ms FROM sync_cursors WHERE device_id = ?",
                                arrayOf(rows.getString(0))
                            ).use { copied ->
                                check(copied.moveToFirst() && copied.getLong(0) >= rows.getLong(1)) {
                                    "Canonical cursor is behind the historical cursor"
                                }
                            }
                        }
                    }

                val sourceInsert = destination.compileStatement(
                    """INSERT OR IGNORE INTO fit_sources
                       (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                       VALUES(?, ?, ?, ?, ?, ?)"""
                )
                source.rawQuery(
                    """SELECT source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version
                       FROM fit_sources ORDER BY source_sha256""", null
                ).use { rows ->
                    while (rows.moveToNext()) {
                        sourceInsert.clearBindings()
                        sourceInsert.bindString(1, rows.getString(0))
                        sourceInsert.bindLong(2, rows.getLong(1))
                        sourceInsert.bindString(3, rows.getString(2))
                        sourceInsert.bindLong(4, rows.getLong(3))
                        sourceInsert.bindString(5, rows.getString(4))
                        sourceInsert.bindString(6, rows.getString(5))
                        sourceInsert.executeInsert()
                        destination.rawQuery(
                            """SELECT file_bytes, relative_path, validated_at_ms, decoder_version, profile_version
                               FROM fit_sources WHERE source_sha256 = ?""",
                            arrayOf(rows.getString(0))
                        ).use { copied ->
                            check(copied.moveToFirst() &&
                                copied.getLong(0) == rows.getLong(1) &&
                                copied.getString(1) == rows.getString(2) &&
                                copied.getLong(2) == rows.getLong(3) &&
                                copied.getString(3) == rows.getString(4) &&
                                copied.getString(4) == rows.getString(5)) {
                                "Historical FIT source conflicts with a canonical source"
                            }
                        }
                    }
                }

                val provenanceInsert = destination.compileStatement(
                    """INSERT OR IGNORE INTO fit_observation_provenance
                       (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                        global_message_number, field_number, quality, decoder_version)
                       VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                )
                source.rawQuery(
                    """SELECT sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                              global_message_number, field_number, quality, decoder_version
                       FROM fit_observation_provenance ORDER BY sample_id""", null
                ).use { rows ->
                    while (rows.moveToNext()) {
                        if (rows.getString(0) in omittedSamples) continue
                        provenanceInsert.clearBindings()
                        for (index in 0..9) {
                            when (index) {
                                3, 5, 6, 7 -> provenanceInsert.bindLong(index + 1, rows.getLong(index))
                                else -> provenanceInsert.bindString(index + 1, rows.getString(index))
                            }
                        }
                        provenanceInsert.executeInsert()
                        destination.rawQuery(
                            """SELECT device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                                      global_message_number, field_number, quality, decoder_version
                               FROM fit_observation_provenance WHERE sample_id = ?""",
                            arrayOf(rows.getString(0))
                        ).use { copied ->
                            check(copied.moveToFirst() &&
                                (0..8).all { column ->
                                    when (column) {
                                        2, 4, 5, 6 -> copied.getLong(column) == rows.getLong(column + 1)
                                        else -> copied.getString(column) == rows.getString(column + 1)
                                    }
                                }) { "Historical FIT provenance conflicts with a canonical row" }
                        }
                    }
                }

                if (omittedSamples.isEmpty() && sleepCutoff == 0L) checkCountsMatch(source, destination, "readings", "observations")
                checkCountsMatch(source, destination, "sync_cursors", "sync_cursors")
                checkCountsMatch(source, destination, "fit_sources", "fit_sources")
                if (omittedSamples.isEmpty()) checkCountsMatch(
                    source, destination, "fit_observation_provenance", "fit_observation_provenance"
                )
                destination.execSQL(
                    """INSERT OR REPLACE INTO storage_migrations
                       (migration_key, source_readings, source_cursors, source_fit_sources,
                        source_fit_provenance, completed_at_ms)
                       VALUES('historical-v1-v2-copy', ?, ?, ?, ?, ?)""",
                    arrayOf(
                        sourceCounts[0], sourceCounts[1], sourceCounts[2], sourceCounts[3],
                        System.currentTimeMillis()
                    )
                )
                migrateExistingFitObservationsToGeneration(destination)
                destination.setTransactionSuccessful()
                } finally {
                    destination.endTransaction()
                }
                }
                source.setTransactionSuccessful()
            } finally {
                source.endTransaction()
            }
        }
    }

    private fun checkCountsMatch(source: SQLiteDatabase, destination: SQLiteDatabase, sourceTable: String, targetTable: String) {
        val sourceCount = rowCount(source, sourceTable)
        val targetCount = destination.rawQuery("SELECT COUNT(*) FROM $targetTable", null)
            .use { it.moveToFirst(); it.getLong(0) }
        check(sourceCount == targetCount) {
            "Historical migration verification failed for $sourceTable: source=$sourceCount target=$targetCount"
        }
    }

    private fun rowCount(db: SQLiteDatabase, table: String): Long =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getLong(0) }

    override fun commitFitFile(
        sourceSha256: String,
        fileBytes: Long,
        relativePath: String,
        validatedAtEpochMillis: Long,
        decoderVersion: String,
        profileVersion: String,
        observations: List<FitHistoricalObservations.Observation>,
        deviceMetadata: List<FitHistoricalObservations.DeviceMetadata>,
        unmappedFields: List<FitFieldInventoryRecord>,
        deviceKey: String,
        reviewCandidates: List<FitHistoricalObservations.ReviewCandidate>,
        decodedFields: List<FitHistoricalObservations.DecodedField>
    ): Int {
        ensureHistoricalStoreCopied()
        // #859: a global legacy cutoff is not proof that a newly discovered
        // FIT file contributed to those rollups. Preserve delayed imports,
        // activity records and unknown record classes. Only the original
        // source-specific monitoring cutoff can suppress a legacy replay.
        ObservationRollups.ensureSchema(writableDatabase)
        val sourceCutoff = ObservationRollups.sourceCutoff(writableDatabase, sourceSha256)
        val generation = FitDecoderGeneration.id(sourceSha256, decoderVersion, profileVersion)
        val generationExists = writableDatabase.rawQuery("SELECT 1 FROM fit_decoder_generations WHERE generation_id=?",
            arrayOf(generation)).use { it.moveToFirst() }
        val legacyCutoff = if (generationExists) maxOf(sourceCutoff, ObservationRollups.rawCutoff(writableDatabase)) else sourceCutoff
        val existing = if (generationExists && legacyCutoff > 0) writableDatabase.rawQuery(
            "SELECT sample_id FROM fit_generation_observations WHERE generation_id=?", arrayOf(generation)).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        } else emptySet()
        // A tombstone is bound to the exact source and sample digest, not only
        // to a decoder generation; upgrading the decoder must not resurrect
        // previously compacted readings from the same immutable FIT file.
        val replayEntries = FitRetentionLedger.replayEntries(writableDatabase,generation,sourceSha256)
        val unthinned = if (replayEntries.isEmpty()) observations else observations.filterNot { o ->
            val measured = o.timestampEpochMillis ?: return@filterNot false
            FitRetentionLedger.suppressReplay(replayEntries,StoredFitGenerationObservation(generation,
                o.idempotencyKey,deviceKey,o.metric.name.lowercase(),measured,o.value,o.unit,null,o.recordOrdinal,
                o.globalMessageNumber,o.fieldNumber,o.quality.name,o.timestampOrigin.name))
        }
        // Review candidate IDs may change with their schema version; stable FIT source coordinates
        // and the normalized value digest prevent a compacted candidate reappearing as an orphan.
        val compactedReviewFields = FitRetentionLedger.reviewIdentities(replayEntries.values)
        val replaySafeCandidates = if (compactedReviewFields.isEmpty()) reviewCandidates else
            reviewCandidates.filterNot { FitRetentionLedger.suppressReviewCandidate(compactedReviewFields,deviceKey,it) }
        val kept = if (legacyCutoff <= 0) unthinned else unthinned.filterNot {
            val beforeCutoff = it.metric.name.lowercase() in ObservationRollups.KINDS &&
                (it.timestampEpochMillis ?: Long.MAX_VALUE) < legacyCutoff
            // Same immutable generation: reproduce only its already-thinned
            // output, never suppress an existing protected row. New decoder
            // generations may restore protected activity records.
            beforeCutoff && (if (generationExists) it.idempotencyKey !in existing
                else BandRecordKind.of(it.globalMessageNumber) == BandRecordKind.MONITORING)
        }
        val committed = FitObservationCommitter.commit(
            writableDatabase, "observations", sourceSha256, fileBytes, relativePath,
            validatedAtEpochMillis, decoderVersion, profileVersion, kept, deviceMetadata,
            unmappedFields, deviceKey, replaySafeCandidates, decodedFields,
            onAfterFirstWrite = fitCommitAfterFirstWriteTestHook
        )
        // #859: derived replay is scheduled after the sync/import batch on the
        // maintenance worker. Do not extend every FIT commit by a replay of
        // two recent days; the database dirty checkpoint tracks late arrivals.
        return committed
    }

    @Synchronized override fun recordFitFieldInventory(
        sourceSha256: String,
        fileBytes: Long,
        relativePath: String,
        decoderVersion: String,
        profileVersion: String,
        fields: List<FitFieldInventoryRecord>
    ): Boolean {
        ensureHistoricalStoreCopied()
        return FitObservationCommitter.recordInventory(writableDatabase, sourceSha256, fileBytes, relativePath,
            decoderVersion, profileVersion, fields)
    }

    /** Returns raw FIT-derived values separately from trusted historical observations. */
    fun readUntrustedFitCandidates(metric: String? = null): List<StoredFitReviewCandidate> {
        require(metric == null || metric in FIT_REVIEW_CANDIDATE_METRICS)
        val result = mutableListOf<StoredFitReviewCandidate>()
        val sql = """SELECT sample_id, device_id, metric, measured_at_ms, value, unit, source_sha256,
                            record_ordinal, global_message_number, field_number, quality,
                            timestamp_origin, decoder_version
                     FROM fit_review_candidates""" +
            if (metric == null) " ORDER BY measured_at_ms IS NULL, measured_at_ms, sample_id"
            else " WHERE metric = ? ORDER BY measured_at_ms IS NULL, measured_at_ms, sample_id"
        readableDatabase.rawQuery(sql, if (metric == null) null else arrayOf(metric)).use { rows ->
            while (rows.moveToNext()) result += StoredFitReviewCandidate(
                sampleId = rows.getString(0),
                deviceId = rows.getString(1),
                metric = rows.getString(2),
                measuredAtEpochMillis = if (rows.isNull(3)) null else rows.getLong(3),
                value = rows.getDouble(4),
                unit = rows.getString(5),
                sourceSha256 = rows.getString(6),
                recordOrdinal = rows.getInt(7),
                globalMessageNumber = rows.getInt(8),
                fieldNumber = rows.getInt(9),
                quality = rows.getString(10),
                timestampOrigin = rows.getString(11),
                decoderVersion = rows.getString(12)
            )
        }
        return result
    }

    /**
     * Re-decode retained, verified FIT bytes with the current allowlisted
     * decoder and persist a new immutable generation. The original must already
     * be present in the canonical source registry; this never reads files or
     * performs device/BLE I/O.
     */
    fun replayVerifiedFitSource(
        sourceBytes: ByteArray,
        replayedAtEpochMillis: Long,
        deviceKey: String
    ): String {
        require(sourceBytes.isNotEmpty())
        val sourceSha256 = MessageDigest.getInstance("SHA-256").digest(sourceBytes)
            .lowerHex()
        check(FitFileHeader.inspectVerified(sourceBytes) != null) { "FIT replay source failed envelope/CRC validation" }
        val decoded = FitHistoricalObservations.decode(sourceBytes)
            ?: error("FIT replay decoder rejected the verified source")
        return storeFitDecoderReplay(
            sourceSha256 = sourceSha256,
            decoderVersion = FitHistoricalObservations.DECODER_VERSION,
            profileVersion = FitHistoricalObservations.PROFILE_VERSION,
            replayedAtEpochMillis = replayedAtEpochMillis,
            observations = decoded.observations.filter {
                it.quality == FitHistoricalObservations.Quality.PROFILE_VALID &&
                    it.timestampEpochMillis != null
            },
            deviceKey = deviceKey,
            decodedFields = if (storeFitParserFields) decoded.decodedFields else emptyList()
        )
    }

    /** #812: the app sets this from the owner's choice before maintenance imports (default: store, for tools/tests). */
    var storeFitParserFields: Boolean = true

    /**
     * Recovers FITs from immutable `downloaded_files` originals. Stale active
     * generations are re-decoded and activated through the existing generation
     * API; never-imported sources are materialized for the normal backfill.
     * Processing is offline, cancellable, and bounded by the backfill budgets.
     */
    fun recoverArchivedFitSources(
        destination: java.io.File,
        cancelled: () -> Boolean = { false }
    ): ArchivedFitReplayResult {
        val decoderVersion = FitHistoricalObservations.DECODER_VERSION
        val profileVersion = FitHistoricalObservations.PROFILE_VERSION
        val db = writableDatabase
        db.execSQL("CREATE TABLE IF NOT EXISTS unified_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        val cursorKey = "fit_archive_replay_cursor:$decoderVersion:$profileVersion"
        val previousCursor = db.rawQuery(
            "SELECT value FROM unified_state WHERE key = ?",
            arrayOf(cursorKey)
        ).use { if (it.moveToFirst()) it.getString(0) else "" }
        require(destination.isDirectory || destination.mkdirs()) { "Cannot create FIT recovery directory" }
        require(destination.isDirectory && !java.nio.file.Files.isSymbolicLink(destination.toPath())) {
            "Unsafe FIT recovery directory"
        }
        if (cancelled()) return ArchivedFitReplayResult(0, 0, 0, 0, 0, 0, truncated = true)

        data class Candidate(
            val sha: String,
            val size: Int,
            val receivedAt: Long,
            val deviceKey: String,
            val hasActiveGeneration: Boolean
        )
        val candidates = mutableListOf<Candidate>()
        db.rawQuery(
            """SELECT f.content_sha256, f.file_bytes, COALESCE(f.received_at_ms, 0),
                      COALESCE((
                          SELECT o.device_id
                          FROM fit_generation_observations o
                          WHERE o.generation_id = a.generation_id
                          ORDER BY o.device_id LIMIT 1
                      ), 'cirqa-fit'),
                      a.generation_id
               FROM downloaded_files f
               LEFT JOIN fit_active_generations a ON a.source_sha256 = f.content_sha256
               LEFT JOIN fit_decoder_generations g ON g.generation_id = a.generation_id
               WHERE f.content_sha256 > ?
                 AND f.file_bytes BETWEEN 14 AND ?
                 AND substr(f.payload, 9, 4) = X'2E464954'
                 AND NOT (
                     a.generation_id IS NOT NULL
                     AND g.decoder_version = ? AND g.profile_version = ?
                 )
               ORDER BY f.content_sha256
               LIMIT ?""",
            arrayOf(
                previousCursor,
                CirqaFitBackfill.MAX_FIT_FILE_BYTES.toString(),
                decoderVersion,
                profileVersion,
                (CirqaFitBackfill.MAX_FILES + 1).toString()
            )
        ).use { rows ->
            while (rows.moveToNext()) {
                candidates += Candidate(
                    rows.getString(0), rows.getInt(1), rows.getLong(2), rows.getString(3),
                    !rows.isNull(4)
                )
            }
        }
        if (candidates.isEmpty()) {
            db.delete("unified_state", "key = ?", arrayOf(cursorKey))
            return ArchivedFitReplayResult(0, 0, 0, 0, 0, 0, truncated = false)
        }

        var seen = 0
        var activated = 0
        var materialized = 0
        var invalid = 0
        var failed = 0
        var bytesRead = 0L
        var lastProcessed = previousCursor
        var truncated = candidates.size > CirqaFitBackfill.MAX_FILES
        for (candidate in candidates.take(CirqaFitBackfill.MAX_FILES)) {
            if (cancelled()) {
                truncated = true
                break
            }
            if (candidate.size.toLong() > CirqaFitBackfill.MAX_TOTAL_BYTES - bytesRead) {
                truncated = true
                break
            }
            seen++
            val sourceBytes = readArchivedFitBytes(db, candidate.sha, candidate.size, cancelled)
            if (sourceBytes == null) {
                if (cancelled()) {
                    truncated = true
                    break
                }
                invalid++
            } else {
                bytesRead += sourceBytes.size
                try {
                    if (!candidate.hasActiveGeneration) {
                        CirqaVerifiedFitStore(destination).saveVerified(sourceBytes)
                        materialized++
                    } else {
                        val generationId = replayVerifiedFitSource(
                            sourceBytes = sourceBytes,
                            replayedAtEpochMillis = candidate.receivedAt,
                            deviceKey = candidate.deviceKey
                        )
                        activateFitDecoderGeneration(candidate.sha, generationId)
                        activated++
                    }
                } catch (_: Exception) {
                    // Keep the immutable original and move on; later app-entry
                    // passes wrap around and retry sources that remain stale.
                    failed++
                }
            }
            lastProcessed = candidate.sha
            db.execSQL(
                "INSERT OR REPLACE INTO unified_state(key, value) VALUES(?, ?)",
                arrayOf(cursorKey, lastProcessed)
            )
        }
        return ArchivedFitReplayResult(seen, activated, materialized, invalid, failed, bytesRead, truncated)
    }

    private fun readArchivedFitBytes(
        db: SQLiteDatabase,
        sourceSha256: String,
        expectedSize: Int,
        cancelled: () -> Boolean
    ): ByteArray? {
        val bytes = ByteArray(expectedSize)
        var offset = 0
        while (offset < expectedSize) {
            if (cancelled()) return null
            val requested = minOf(DownloadedFileArchive.CHUNK_BYTES, expectedSize - offset)
            val chunk = db.rawQuery(
                """SELECT substr(payload, ?, ?)
                   FROM downloaded_files WHERE content_sha256 = ? AND file_bytes = ?""",
                arrayOf((offset + 1).toString(), requested.toString(), sourceSha256, expectedSize.toString())
            ).use { rows ->
                if (!rows.moveToFirst() || rows.isNull(0)) return null
                rows.getBlob(0)
            }
            if (chunk.size != requested) return null
            chunk.copyInto(bytes, offset)
            offset += chunk.size
        }
        if (DownloadedFileArchive.sha256(bytes) != sourceSha256 ||
            FitFileHeader.inspectVerified(bytes) == null
        ) return null
        return bytes
    }

    /**
     * Store already-decoded output for a specific decoder/profile identity.
     * This never changes fit_sources, legacy readings, or an existing active
     * pointer; the first normal import must establish that pointer.
     */
    internal fun storeFitDecoderReplay(
        sourceSha256: String,
        decoderVersion: String,
        profileVersion: String,
        replayedAtEpochMillis: Long,
        observations: List<FitHistoricalObservations.Observation>,
        deviceKey: String,
        decodedFields: List<FitHistoricalObservations.DecodedField> = emptyList()
    ): String {
        require(sourceSha256.matches(Regex("[0-9a-f]{64}")))
        require(decoderVersion.isNotBlank() && profileVersion.isNotBlank())
        require(replayedAtEpochMillis >= 0L && deviceKey.isNotBlank())
        require(observations.all {
                it.sourceFileSha256 == sourceSha256 &&
                it.quality == FitHistoricalObservations.Quality.PROFILE_VALID &&
                it.timestampEpochMillis != null && it.timestampEpochMillis >= 0L && it.metric.unit == it.unit &&
                it.value.isFinite() && it.idempotencyKey.isNotBlank() &&
                it.recordOrdinal >= 0 && it.globalMessageNumber >= 0 && it.fieldNumber >= 0
        }) { "FIT replay output does not match the validated source" }
        require(observations.map { it.idempotencyKey }.distinct().size == observations.size) {
            "Duplicate FIT idempotency key in replay output"
        }
        ensureHistoricalStoreCopied()
        val db = writableDatabase
        // Replay has a separate writer from normal imports. Reject it until it can
        // preserve deletion boundaries for every output field and generation.
        check(!ActivityDataDeletion.isDeleted(db, sourceSha256)) { "Deleted activity source cannot be replayed" }
        val sleepCutoff = SleepPhaseRetention.cutoff(db)
        check(observations.none { it.metric == FitHistoricalObservations.Metric.SLEEP_LEVEL &&
            (it.timestampEpochMillis ?: Long.MAX_VALUE) < sleepCutoff } &&
            decodedFields.none { it.globalMessageNumber == 275 && it.fieldKind == "STANDARD" && it.fieldNumber == 0 &&
                (it.timestampEpochMillis ?: Long.MAX_VALUE) < sleepCutoff }) {
            "Replay includes sleep data outside its retention boundary"
        }
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
        db.beginTransaction()
        try {
            check(db.rawQuery(
                "SELECT 1 FROM fit_sources WHERE source_sha256 = ?",
                arrayOf(sourceSha256)
            ).use { it.moveToFirst() }) { "FIT replay source is not committed in the canonical store" }
            check(db.rawQuery(
                "SELECT 1 FROM fit_active_generations WHERE source_sha256 = ?",
                arrayOf(sourceSha256)
            ).use { it.moveToFirst() }) {
                "FIT replay requires an existing active generation; use the normal import path for first import"
            }
            val sourceDevices = mutableSetOf<String>()
            db.rawQuery(
                """SELECT DISTINCT g.device_id
                   FROM fit_generation_observations g
                   JOIN fit_active_generations a ON a.generation_id = g.generation_id
                   WHERE a.source_sha256 = ?""",
                arrayOf(sourceSha256)
            ).use { rows -> while (rows.moveToNext()) sourceDevices += rows.getString(0) }
            check(sourceDevices.isEmpty() || sourceDevices == setOf(deviceKey)) {
                "FIT replay device mapping differs from the active source generation"
            }
            val records = observations.map {
                RawExportRecord(
                    deviceId = deviceKey,
                    metric = it.metric.name.lowercase(),
                    measuredAtEpochMillis = requireNotNull(it.timestampEpochMillis),
                    value = it.value,
                    unit = it.unit,
                    sampleId = it.idempotencyKey,
                    receivedAtEpochMillis = replayedAtEpochMillis
                )
            }
            val generationId = FitDecoderGeneration.id(sourceSha256, decoderVersion, profileVersion)
            FitObservationCommitter.persistDecoderGeneration(
                db = db,
                sourceSha256 = sourceSha256,
                decoderVersion = decoderVersion,
                profileVersion = profileVersion,
                completedAtEpochMillis = replayedAtEpochMillis,
                observations = observations,
                records = records,
                decodedFields = decodedFields
            )
            check(db.rawQuery(
                "SELECT 1 FROM fit_decoder_generations WHERE generation_id = ?",
                arrayOf(generationId)
            ).use { it.moveToFirst() }) { "FIT replay generation was not persisted" }
            db.setTransactionSuccessful()
            return generationId
        } finally {
            db.endTransaction()
        }
        }
    }

    /** Explicitly switch the History projection after validating the full immutable generation. */
    fun activateFitDecoderGeneration(sourceSha256: String, generationId: String) {
        require(sourceSha256.matches(Regex("[0-9a-f]{64}")))
        require(generationId.matches(Regex("[0-9a-f]{64}")))
        ensureHistoricalStoreCopied()
        val db = writableDatabase
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
        db.beginTransaction()
        try {
            check(!ActivityDataDeletion.isDeleted(db, sourceSha256)) { "Deleted activity source cannot be activated" }
            val sleepCutoff = SleepPhaseRetention.cutoff(db)
            check(!db.rawQuery("""SELECT 1 FROM fit_generation_observations
                WHERE generation_id=? AND metric='sleep_level' AND measured_at_ms<? LIMIT 1""",
                arrayOf(generationId, sleepCutoff.toString())).use { it.moveToFirst() }) {
                "Generation includes sleep data outside its retention boundary"
            }
            val header = db.rawQuery(
                """SELECT source_sha256, decoder_version, profile_version, output_digest, output_count,
                          decoded_field_count
                   FROM fit_decoder_generations WHERE generation_id = ?""",
                arrayOf(generationId)
            ).use { row ->
                check(row.moveToFirst() && row.getString(0) == sourceSha256) {
                    "FIT generation is missing or belongs to another source"
                }
                check(generationId == FitDecoderGeneration.id(sourceSha256, row.getString(1), row.getString(2))) {
                    "FIT generation identity does not match its source and decoder"
                }
                listOf(row.getString(3), row.getLong(4).toString(), row.getLong(5).toString())
            }
            val generationRows = mutableListOf<StoredFitGenerationObservation>()
            db.rawQuery(
                """SELECT generation_id, sample_id, device_id, metric, measured_at_ms, value,
                          unit, received_at_ms, record_ordinal, global_message_number,
                          field_number, quality, timestamp_origin
                   FROM fit_generation_observations WHERE generation_id = ? ORDER BY sample_id""",
                arrayOf(generationId)
            ).use { rows ->
                while (rows.moveToNext()) generationRows += StoredFitGenerationObservation(
                    generationId = rows.getString(0),
                    sampleId = rows.getString(1),
                    deviceId = rows.getString(2),
                    metric = rows.getString(3),
                    measuredAtEpochMillis = rows.getLong(4),
                    value = rows.getDouble(5),
                    unit = rows.getString(6),
                    receivedAtEpochMillis = if (rows.isNull(7)) null else rows.getLong(7),
                    recordOrdinal = rows.getInt(8),
                    globalMessageNumber = rows.getInt(9),
                    fieldNumber = rows.getInt(10),
                    quality = rows.getString(11),
                    timestampOrigin = rows.getString(12)
                )
            }
            val fieldRows = mutableListOf<StoredFitGenerationField>()
            db.rawQuery(
                """SELECT generation_id, record_ordinal, global_message_number, field_kind,
                          field_number, base_type_code, field_size, developer_data_index,
                          big_endian, raw_bytes, measured_at_ms, timestamp_origin
                   FROM fit_generation_fields WHERE generation_id = ?
                   ORDER BY record_ordinal, field_kind, field_number, developer_data_index""",
                arrayOf(generationId)
            ).use { rows ->
                while (rows.moveToNext()) fieldRows += StoredFitGenerationField(
                    generationId = rows.getString(0),
                    recordOrdinal = rows.getInt(1),
                    globalMessageNumber = rows.getInt(2),
                    fieldKind = rows.getString(3),
                    fieldNumber = rows.getInt(4),
                    baseTypeCode = if (rows.isNull(5)) null else rows.getInt(5),
                    fieldSize = rows.getInt(6),
                    developerDataIndex = rows.getInt(7).takeIf { it >= 0 },
                    bigEndian = rows.getInt(8) != 0,
                    rawBytes = rows.getBlob(9),
                    measuredAtEpochMillis = if (rows.isNull(10)) null else rows.getLong(10),
                    timestampOrigin = rows.getString(11)
                )
            }
            check(generationRows.size.toLong() == header[1].toLong() &&
                fieldRows.size.toLong() == header[2].toLong() &&
                FitDecoderGeneration.outputDigest(generationRows, fieldRows) == header[0]) {
                "FIT generation is incomplete or its immutable output digest is invalid"
            }
            db.execSQL(
                """INSERT INTO fit_active_generations(source_sha256, generation_id)
                   VALUES(?, ?)
                   ON CONFLICT(source_sha256) DO UPDATE SET generation_id = excluded.generation_id""",
                arrayOf(sourceSha256, generationId)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        }
        TrendCache.invalidate()
        SleepStageInvalidation.invalidate()
        DashboardTileStatisticsCache.invalidate()
    }

    /** #875: sources that already have a decoder generation for exactly this decoder and profile version. */
    fun fitSourcesWithGeneration(decoderVersion: String, profileVersion: String): Set<String> =
        readableDatabase.rawQuery(
            "SELECT source_sha256 FROM fit_decoder_generations WHERE decoder_version = ? AND profile_version = ?",
            arrayOf(decoderVersion, profileVersion)
        ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }

    /** Generation of this source for the exact decoder/profile target, or null when it was never persisted. */
    internal fun fitDecoderGenerationId(sourceSha256: String, decoderVersion: String, profileVersion: String): String? =
        readableDatabase.rawQuery(
            """SELECT generation_id FROM fit_decoder_generations
               WHERE source_sha256 = ? AND decoder_version = ? AND profile_version = ?""",
            arrayOf(sourceSha256, decoderVersion, profileVersion)
        ).use { rows -> if (rows.moveToFirst()) rows.getString(0) else null }

    /** Sources whose active generation matches the requested decoder and profile. */
    fun fitSourcesWithActiveGeneration(decoderVersion: String, profileVersion: String): Set<String> =
        activeFitSources(readableDatabase, decoderVersion, profileVersion)

    internal fun activeFitSources(db: SQLiteDatabase, decoderVersion: String, profileVersion: String): Set<String> =
        db.rawQuery(
            """SELECT a.source_sha256 FROM fit_active_generations a
               JOIN fit_decoder_generations g ON g.generation_id = a.generation_id
               AND g.source_sha256 = a.source_sha256
               WHERE g.decoder_version = ? AND g.profile_version = ?""",
            arrayOf(decoderVersion, profileVersion)
        ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }


    /** Source identities used to report whether a FIT-original export omitted registered files. */
    fun fitSourceSha256s(): Set<String> = readableDatabase.rawQuery(
        "SELECT source_sha256 FROM fit_sources", null
    ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }

    /**
     * #875 (S25 10.12.2026): the inventory is upserted per source and never pruned, so fields that a newer decoder
     * generation reads stayed listed under their old decoder version and the count did not drop (950 after
     * generation 11). Only the rows of each source's newest decoder generation are current; older rows stay stored
     * (nothing is deleted) but are not shown. A source without a generation keeps all its rows.
     */
    fun storedFitUnmappedFields(): List<StoredFitUnmappedField> =
        readableDatabase.rawQuery(
            """SELECT source_sha256, global_message_number, field_kind, field_number,
                      base_type_code, field_size, developer_data_index, classification,
                      definition_count, observed_message_count, valid_element_count,
                      invalid_element_count, decoder_version, profile_version, review_status
               FROM fit_unmapped_fields f
               WHERE f.decoder_version = COALESCE((
                   SELECT g.decoder_version FROM fit_decoder_generations g
                   WHERE g.source_sha256 = f.source_sha256
                   ORDER BY CAST(g.decoder_version AS INTEGER) DESC LIMIT 1), f.decoder_version)
               ORDER BY source_sha256, global_message_number, field_kind, field_number""",
            null
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(StoredFitUnmappedField(
                    sourceSha256 = rows.getString(0),
                    globalMessageNumber = rows.getInt(1),
                    kind = StoredFitFieldKind.valueOf(rows.getString(2)),
                    fieldNumber = rows.getInt(3),
                    baseTypeCode = rows.getInt(4).takeUnless { it == -1 },
                    fieldSize = rows.getInt(5),
                    developerDataIndex = rows.getInt(6).takeUnless { it == -1 },
                    classification = rows.getString(7),
                    definitionCount = rows.getLong(8),
                    observedMessageCount = rows.getLong(9),
                    validElementCount = if (rows.isNull(10)) null else rows.getLong(10),
                    invalidElementCount = if (rows.isNull(11)) null else rows.getLong(11),
                    decoderVersion = rows.getString(12),
                    profileVersion = rows.getString(13),
                    status = FitFieldInventoryStatus.valueOf(rows.getString(14))
                ))
            }
        }

    /** Idempotent; repeated observations with the same key/source/time are ignored. */
    @Synchronized internal fun storeLiveDeviceMetadata(
        values: Collection<LiveDeviceMetadata>,
        storedAtMs: Long = System.currentTimeMillis()
    ) {
        require(values.all {
            it.fieldKey.length in 1..64 && it.valueText.length in 1..256 &&
                (it.unit?.length?.let { len -> len in 1..16 } ?: true) && it.source.length in 1..32 &&
                it.observedAtMs >= 0 && storedAtMs >= 0
        }) { "Ungültiger Live-Gerätemetadatenwert" }
        if (values.isEmpty()) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        writableDatabase.beginTransaction()
        try {
            val insert = writableDatabase.compileStatement(
                """INSERT OR IGNORE INTO live_device_metadata
                   (field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?)"""
            )
            values.forEach { value ->
                insert.clearBindings()
                insert.bindString(1, value.fieldKey)
                insert.bindString(2, value.valueText)
                if (value.unit == null) insert.bindNull(3) else insert.bindString(3, value.unit)
                insert.bindString(4, value.source)
                insert.bindLong(5, value.observedAtMs)
                insert.bindLong(6, storedAtMs)
                insert.executeInsert()
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        }
    }

    /** Newest value per field, newest first. Call on a worker thread. */
    /**
     * Newest software version the band reported in a FIT `device_info` message, or null. Live metadata got these values
     * only once (migration backfill); later FIT imports write them to `fit_device_metadata` only, so the Gerät page
     * read "Firmware: nicht verfügbar" although every FIT file carries the version (owner report 26.11.2026).
     */
    internal fun latestFitSoftwareVersion(): LiveDeviceMetadata? =
        readableDatabase.rawQuery(
            """SELECT CAST(software_version AS TEXT), observed_at_ms FROM fit_device_metadata
               WHERE software_version IS NOT NULL AND observed_at_ms IS NOT NULL
                 -- Only the band itself (it carries a product code). Sub-devices in the same files (device type 10, no
                 -- manufacturer/product) report software "1"; the newest row must not turn the Firmware row into "1".
                 AND product_code IS NOT NULL
               ORDER BY observed_at_ms DESC, source_sha256 DESC, record_ordinal DESC LIMIT 1""", null
        ).use { rows ->
            if (!rows.moveToFirst()) null
            else LiveDeviceMetadata(DeviceMetadataFields.SOFTWARE_VERSION, rows.getString(0), null,
                DeviceMetadataSources.FIT_DEVICE_INFO, rows.getLong(1))
        }

    internal fun latestLiveDeviceMetadata(): List<LiveDeviceMetadata> =
        readableDatabase.rawQuery(
            """SELECT field_key, value_text, unit, source, observed_at_ms
               FROM live_device_metadata AS l
               WHERE l.id = (
                   SELECT x.id FROM live_device_metadata AS x
                   WHERE x.field_key = l.field_key
                   ORDER BY x.observed_at_ms DESC, x.id DESC LIMIT 1
               )
               ORDER BY l.observed_at_ms DESC, l.field_key""", null
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(LiveDeviceMetadata(
                    fieldKey = rows.getString(0),
                    valueText = rows.getString(1),
                    unit = if (rows.isNull(2)) null else rows.getString(2),
                    source = rows.getString(3),
                    observedAtMs = rows.getLong(4)
                ))
            }
        }

    internal fun latestDeviceStatusReceivedAtMs(): Long? =
        readableDatabase.rawQuery(
            """SELECT MAX(stored_at_ms) FROM live_device_metadata
               WHERE field_key IN (?, ?) AND stored_at_ms > 0""",
            arrayOf(DeviceMetadataFields.BATTERY_LEVEL, DeviceMetadataFields.BATTERY_STATUS)
        ).use { rows ->
            if (!rows.moveToFirst() || rows.isNull(0)) null else rows.getLong(0)
        }

    @Synchronized fun updateFitUnmappedFieldStatus(
        field: StoredFitUnmappedField,
        status: FitFieldInventoryStatus
    ) {
        val changed = writableDatabase.update(
            "fit_unmapped_fields",
            ContentValues().apply { put("review_status", status.name) },
            """source_sha256 = ? AND global_message_number = ? AND field_kind = ?
               AND field_number = ? AND base_type_code = ? AND field_size = ?
               AND developer_data_index = ? AND classification = ?""",
            arrayOf(
                field.sourceSha256, field.globalMessageNumber.toString(), field.kind.name,
                field.fieldNumber.toString(), (field.baseTypeCode ?: -1).toString(),
                field.fieldSize.toString(), (field.developerDataIndex ?: -1).toString(),
                field.classification
            )
        )
        check(changed == 1) { "FIT field signature not found" }
    }

    fun fitDeviceMetadata(): List<FitHistoricalObservations.DeviceMetadata> =
        readableDatabase.rawQuery(
            """SELECT source_sha256, record_ordinal, observed_at_ms, device_type_code,
                      manufacturer_code, product_code, software_version, battery_voltage_volts,
                      battery_status_code, battery_level_percent
               FROM fit_device_metadata ORDER BY observed_at_ms, source_sha256, record_ordinal""",
            null
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(FitHistoricalObservations.DeviceMetadata(
                    sourceFileSha256 = rows.getString(0),
                    recordOrdinal = rows.getInt(1),
                    timestampEpochMillis = if (rows.isNull(2)) null else rows.getLong(2),
                    deviceTypeCode = if (rows.isNull(3)) null else rows.getInt(3),
                    manufacturerCode = if (rows.isNull(4)) null else rows.getInt(4),
                    productCode = if (rows.isNull(5)) null else rows.getInt(5),
                    softwareVersion = if (rows.isNull(6)) null else rows.getDouble(6),
                    batteryVoltageVolts = if (rows.isNull(7)) null else rows.getDouble(7),
                    batteryStatusCode = if (rows.isNull(8)) null else rows.getInt(8),
                    batteryLevelPercent = if (rows.isNull(9)) null else rows.getInt(9)
                ))
            }
        }

    /** Persist metadata from verified Device XML only; filenames, paths and XML identifiers are excluded. */
    @Synchronized fun storeRawDeviceMetadata(record: RawDeviceMetadataRecord) {
        require(isValidRawDeviceMetadata(record)) { "Invalid whitelisted raw device metadata" }
        val db = writableDatabase
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        db.beginTransaction()
        try {
            db.execSQL(
                """INSERT OR IGNORE INTO raw_device_metadata
                   (source_sha256, file_bytes, verified_at_ms, parser_version, software_version,
                    mass_storage_mode, transfer_direction_count)
                   VALUES (?, ?, ?, ?, ?, ?, ?)""",
                arrayOf<Any?>(
                    record.sourceSha256, record.fileBytes, record.verifiedAtEpochMillis, record.parserVersion,
                    record.softwareVersion, record.massStorageMode?.let { if (it) 1 else 0 },
                    record.transferDirectionElementCount
                )
            )
            db.rawQuery(
                """SELECT file_bytes, parser_version, software_version, mass_storage_mode,
                          transfer_direction_count
                   FROM raw_device_metadata WHERE source_sha256 = ?""",
                arrayOf(record.sourceSha256)
            ).use { row ->
                check(row.moveToFirst() && row.getLong(0) == record.fileBytes &&
                    row.getString(1) == record.parserVersion &&
                    nullableStringMatches(row, 2, record.softwareVersion) &&
                    nullableBooleanMatches(row, 3, record.massStorageMode) &&
                    row.getInt(4) == record.transferDirectionElementCount) {
                    "Raw metadata conflicts with previously indexed content hash"
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        }
    }

    fun rawDeviceMetadata(): List<RawDeviceMetadataRecord> =
        readableDatabase.rawQuery(
            """SELECT source_sha256, file_bytes, verified_at_ms, parser_version, software_version,
                      mass_storage_mode, transfer_direction_count
               FROM raw_device_metadata ORDER BY verified_at_ms, source_sha256""",
            null
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(RawDeviceMetadataRecord(
                    sourceSha256 = rows.getString(0),
                    fileBytes = rows.getLong(1),
                    verifiedAtEpochMillis = rows.getLong(2),
                    parserVersion = rows.getString(3),
                    softwareVersion = if (rows.isNull(4)) null else rows.getString(4),
                    massStorageMode = if (rows.isNull(5)) null else rows.getInt(5) == 1,
                    transferDirectionElementCount = rows.getInt(6)
                ))
            }
        }

    /** Store a single locally generated JSONL event immediately, without a second BLE path. */
    fun insertLine(line: String): Boolean = insertLineWithPhaseObserver(line, null, CoordinatedWriteKind.OTHER)

    /** Recorder-specific insertion with payload-free lock/SQLite phase timing. */
    internal fun insertRecorderLine(line: String, phases: RecorderWritePhaseTracker): Boolean =
        insertLineWithPhaseObserver(line, phases, CoordinatedWriteKind.RECORDER_EVENT)

    private fun insertLineWithPhaseObserver(
        line: String,
        phases: RecorderWritePhaseTracker?,
        operation: CoordinatedWriteKind,
    ): Boolean {
        phases?.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        return withCoordinatedSqliteWrite(operation) {
            phases?.enter(RecorderWritePhase.DATABASE_HELPER_MONITOR_WAIT)
            val inserted = synchronized(this) {
                phases?.enter(RecorderWritePhase.DATABASE_CONNECTION)
                val database = writableDatabase
                // SQLiteOpenHelper's insertWithOnConflict uses a single autocommit. Android does not expose
                // separate begin/commit boundaries here, so this phase deliberately includes both.
                phases?.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
                insertLine(database, line)
            }
            if (inserted) DashboardTileStatisticsCache.invalidate()
            inserted
        }
    }

    /** Raw measured readings in chronological order, not inferred values. */
    fun readingLines(): List<String> {
        val result = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT payload_json FROM events WHERE kind = ? ORDER BY received_at_utc, id",
            arrayOf("reading")
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0))
        }
        return result
    }

    fun historicalObservationWindow(window: ExportWindow): List<RawExportRecord> =
        readableDatabase.rawQuery(
            """SELECT device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms
               FROM observations WHERE measured_at_ms >= ? AND measured_at_ms < ?
               ORDER BY measured_at_ms, device_id, metric, sample_id""",
            arrayOf(window.startInclusiveEpochMillis.toString(), window.endExclusiveEpochMillis.toString())
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(RawExportRecord(
                    deviceId = rows.getString(0),
                    metric = rows.getString(1),
                    measuredAtEpochMillis = rows.getLong(2),
                    value = rows.getDouble(3),
                    unit = rows.getString(4),
                    sampleId = rows.getString(5).ifEmpty { null },
                    receivedAtEpochMillis = if (rows.isNull(6)) null else rows.getLong(6)
                ))
            }
        }

    /**
     * One-time, idempotent import of the former generic readings database.
     * The old file is retained as a safety backup, never used for new writes.
     */
    @Synchronized fun importLegacyReadings(): Int {
        val legacy = contextRef.getDatabasePath("pulslibre_readings.db")
        if (!legacy.exists()) return 0
        var imported = 0
        val old = LocalReadingStore(contextRef)
        try {
            old.readWindow(ExportWindow(0, Long.MAX_VALUE)).forEach { record ->
                val line = JSONObject()
                    .put("schema", 1)
                    .put("type", "legacy_record")
                    .put("received_at_utc", java.time.Instant.ofEpochMilli(
                        record.receivedAtEpochMillis ?: record.measuredAtEpochMillis).toString())
                    .put("device_id", record.deviceId)
                    .put("metric", record.metric)
                    .put("measured_at_ms", record.measuredAtEpochMillis)
                    .put("value", record.value)
                    .put("unit", record.unit)
                    .put("sample_id", record.sampleId ?: "")
                    .put("received_at_ms", record.receivedAtEpochMillis ?: JSONObject.NULL)
                    .toString()
                if (insertLine(line)) imported++
            }
        } finally { old.close() }
        return imported
    }

    fun legacyLines(): List<String> {
        val result = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT payload_json FROM events WHERE kind = ? ORDER BY received_at_utc, id",
            arrayOf("legacy_record")
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0))
        }
        return result
    }

    fun allLines(): List<String> {
        val result = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT payload_json FROM events ORDER BY received_at_utc, id", null
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0))
        }
        return result
    }

    fun eventBytes(): Long = readableDatabase.rawQuery(
        "SELECT COALESCE(SUM(LENGTH(CAST(payload_json AS BLOB)) + 1), 0) FROM events", null
    ).use { cursor ->
        cursor.moveToFirst()
        cursor.getLong(0)
    }

    fun eventCount(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM events", null).use {
        it.moveToFirst()
        it.getLong(0)
    }

    /**
     * Run a callback against a consistent read snapshot of both local SQLite stores.
     *
     * On Android 11+ (SQLite ≥ 3.28) the stores are first copied with `VACUUM INTO` – a read-only operation of a few
     * seconds – and [block] runs on the copies. Before (25.11.2026) the whole backup export ran inside an exclusive
     * transaction on the live database for minutes; the recorder, which logs readings on the main thread, waited for
     * the lock and the app showed "PulseLibre reagiert nicht" (S10, build 2232). Older Android keeps the previous path.
     */
    @Synchronized internal fun <T> readStoredSnapshot(block: (SQLiteDatabase) -> T): T =
        if (android.os.Build.VERSION.SDK_INT >= 30) readFromSnapshotCopy(block) else readInLiveTransaction(block)

    private fun <T> readFromSnapshotCopy(block: (SQLiteDatabase) -> T): T {
        val directory = java.io.File(contextRef.cacheDir, "db-snapshot-${java.util.UUID.randomUUID()}")
        require(directory.mkdirs()) { "Temporärer Snapshot-Bereich kann nicht erstellt werden" }
        try {
            val mainCopy = java.io.File(directory, "main.db")
            val legacyCopy = java.io.File(directory, "legacy.db")
            // #792 follow-up: wait briefly when the live recorder holds a lock instead of failing the backup
            CirqaSqliteBusyRetry.runPatiently { mainCopy.delete(); writableDatabase.execSQL("VACUUM main INTO ?", arrayOf(mainCopy.absolutePath)) }
            CirqaSqliteBusyRetry.runPatiently {
                legacyCopy.delete()
                LocalReadingStore(contextRef).use { it.writableDatabase.execSQL("VACUUM main INTO ?", arrayOf(legacyCopy.absolutePath)) }
            }
            val copy = SQLiteDatabase.openDatabase(mainCopy.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                copy.execSQL("ATTACH DATABASE ? AS legacy", arrayOf(legacyCopy.absolutePath))
                return block(copy)
            } finally {
                copy.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun <T> readInLiveTransaction(block: (SQLiteDatabase) -> T): T =
        withLegacyDatabase { db ->
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
            db.beginTransaction()
            try {
                val result = block(db)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
            }
        }

    /** Replace both local stores in a single attached-database transaction. */
    @Synchronized internal fun replaceAllStoredRows(
        events: Sequence<String>,
        readings: Sequence<RawExportRecord>,
        cursors: Sequence<LocalSyncCursor>,
        fitSources: Sequence<StoredFitSource> = emptySequence(),
        fitProvenance: Sequence<StoredFitProvenance> = emptySequence(),
        legacyFitReviewCandidates: Sequence<StoredFitReviewCandidate> = emptySequence(),
        canonicalObservations: Sequence<RawExportRecord> = emptySequence(),
        canonicalCursors: Sequence<LocalSyncCursor> = emptySequence(),
        canonicalFitSources: Sequence<StoredFitSource> = emptySequence(),
        canonicalFitProvenance: Sequence<StoredFitProvenance> = emptySequence(),
        canonicalDeviceMetadata: Sequence<FitHistoricalObservations.DeviceMetadata> = emptySequence(),
        canonicalRawDeviceMetadata: Sequence<RawDeviceMetadataRecord> = emptySequence(),
        canonicalUnmappedFitFields: Sequence<StoredFitUnmappedField> = emptySequence(),
        canonicalFitGenerations: Sequence<StoredFitDecoderGeneration> = emptySequence(),
        canonicalFitGenerationObservations: Sequence<StoredFitGenerationObservation> = emptySequence(),
        canonicalFitGenerationFields: Sequence<StoredFitGenerationField> = emptySequence(),
        canonicalActiveFitGenerations: Sequence<StoredActiveFitGeneration> = emptySequence(),
        canonicalFitReviewCandidates: Sequence<StoredFitReviewCandidate> = emptySequence(),
        liveDeviceMetadata: Sequence<LiveDeviceMetadata> = emptySequence(),
        generationSnapshotProvided: Boolean = false,
        markHistoricalCopyComplete: Boolean = false,
        downloadedFiles: Sequence<DownloadedFileArchive.Row> = emptySequence(),
        auditImportRuns: Sequence<String> = emptySequence(),
        auditImportErrors: Sequence<String> = emptySequence(),
        auditStatusEvents: Sequence<String> = emptySequence(),
        replacementRollups: Sequence<RollupBackup.Line>? = null,
        genericProvenance: Sequence<StoredGenericObservationProvenance> = emptySequence(),
    ) = withLegacyDatabase { db ->
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.BACKUP) {
        db.beginTransaction()
        try {
            // These rows retain source/run references and must be removed before the rows they reference.
            db.execSQL("DELETE FROM main.observation_status_events")
            db.execSQL("DELETE FROM main.import_errors")
            db.execSQL("DELETE FROM main.import_runs")
            db.execSQL("DELETE FROM main.downloaded_file_references")
            db.execSQL("DELETE FROM main.downloaded_files")
            db.execSQL("DELETE FROM main.events")
            SleepPhaseRetention.ensureSchema(db)
            db.execSQL("DELETE FROM main.sleep_phase_retention_state")
            ActivityDataDeletion.clear(db)
            db.execSQL("DELETE FROM main.fit_active_generations")
            db.execSQL("DELETE FROM main.fit_review_candidates")
            db.execSQL("DELETE FROM main.fit_generation_observations")
            db.execSQL("DELETE FROM main.fit_generation_fields")
            db.execSQL("DELETE FROM main.fit_decoder_generations")
            db.execSQL("DELETE FROM main.fit_observation_provenance")
            db.execSQL("DELETE FROM main.generic_observation_provenance")
            db.execSQL("DELETE FROM main.fit_unmapped_fields")
            db.execSQL("DELETE FROM main.fit_device_metadata")
            db.execSQL("DELETE FROM main.raw_device_metadata")
            db.execSQL("DELETE FROM main.live_device_metadata")
            db.execSQL("DELETE FROM main.observations")
            db.execSQL("DELETE FROM main.fit_sources")
            db.execSQL("DELETE FROM main.sync_cursors")
            db.execSQL("DELETE FROM main.storage_migrations")
            db.execSQL("DELETE FROM legacy.fit_observation_provenance")
            db.execSQL("DELETE FROM legacy.fit_review_candidates")
            db.execSQL("DELETE FROM legacy.readings")
            db.execSQL("DELETE FROM legacy.fit_sources")
            db.execSQL("DELETE FROM legacy.sync_cursors")
            // Derived read model of the Verlauf (owner report 26.11.2026): its live rows are only ever appended from a
            // cursor, so after a reset/restore they stayed visible. Emptying it lets the next refresh rebuild it from
            // the replaced source rows.
            UnifiedMeasurements.clearDerived(db, "main")

            val eventInsert = db.compileStatement(
                "INSERT INTO main.events(line_sha256, received_at_utc, kind, service, payload_json, dashboard_time) VALUES(?, ?, ?, ?, ?, ?)"
            )
            events.forEach { line ->
                require(isValidStoredLine(line)) { "Ungültiger Ereigniseintrag im Backup" }
                val item = JSONObject(line)
                eventInsert.clearBindings()
                eventInsert.bindString(1, lineSha256(line))
                eventInsert.bindString(2, item.getString("received_at_utc"))
                eventInsert.bindString(3, item.getString("type"))
                if (item.has("service") && !item.isNull("service")) eventInsert.bindLong(4, item.getLong("service"))
                else eventInsert.bindNull(4)
                eventInsert.bindString(5, line)
                val key = if (item.getString("type") == "reading") timeKey(item.getString("received_at_utc")) else null
                if (key == null) eventInsert.bindNull(6) else eventInsert.bindString(6, key)
                eventInsert.executeInsert()
            }

            val readingInsert = db.compileStatement(
                """INSERT INTO legacy.readings
                   (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES(?, ?, ?, ?, ?, ?, ?)"""
            )
            readings.forEach { record ->
                require(isValidStoredReading(record)) { "Ungültiger Messwert im Backup" }
                readingInsert.clearBindings()
                readingInsert.bindString(1, record.deviceId)
                readingInsert.bindString(2, record.metric)
                readingInsert.bindLong(3, record.measuredAtEpochMillis)
                readingInsert.bindDouble(4, record.value)
                readingInsert.bindString(5, record.unit)
                readingInsert.bindString(6, record.sampleId ?: "")
                if (record.receivedAtEpochMillis == null) readingInsert.bindNull(7)
                else readingInsert.bindLong(7, record.receivedAtEpochMillis)
                readingInsert.executeInsert()
            }

            val sourceInsert = db.compileStatement(
                """INSERT INTO legacy.fit_sources
                   (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                   VALUES(?, ?, ?, ?, ?, ?)"""
            )
            fitSources.forEach { source ->
                require(source.sha256.matches(Regex("[0-9a-f]{64}")) && source.fileBytes > 0 &&
                    source.validatedAtEpochMillis >= 0 &&
                    source.relativePath == "verified_fit/${source.sha256}.fit" &&
                    source.decoderVersion.isNotBlank() && source.profileVersion.isNotBlank()) {
                    "Ungültige FIT-Quellmetadaten im Backup"
                }
                sourceInsert.clearBindings()
                sourceInsert.bindString(1, source.sha256)
                sourceInsert.bindLong(2, source.fileBytes)
                sourceInsert.bindString(3, source.relativePath)
                sourceInsert.bindLong(4, source.validatedAtEpochMillis)
                sourceInsert.bindString(5, source.decoderVersion)
                sourceInsert.bindString(6, source.profileVersion)
                sourceInsert.executeInsert()
            }
            insertFitReviewCandidates(db, "legacy.fit_review_candidates", legacyFitReviewCandidates)

            val provenanceInsert = db.compileStatement(
                """INSERT INTO legacy.fit_observation_provenance
                   (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                    global_message_number, field_number, quality, decoder_version)
                   VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            fitProvenance.forEach { item ->
                require(item.sampleId.isNotBlank() && item.deviceId.isNotBlank() && item.metric.isNotBlank() &&
                    item.measuredAtEpochMillis >= 0 && item.sourceSha256.matches(Regex("[0-9a-f]{64}")) &&
                    item.recordOrdinal >= 0 && item.globalMessageNumber >= 0 && item.fieldNumber >= 0 &&
                    item.quality == "PROFILE_VALID" && item.decoderVersion.isNotBlank()) {
                    "Ungültige FIT-Feldherkunft im Backup"
                }
                provenanceInsert.clearBindings()
                provenanceInsert.bindString(1, item.sampleId)
                provenanceInsert.bindString(2, item.deviceId)
                provenanceInsert.bindString(3, item.metric)
                provenanceInsert.bindLong(4, item.measuredAtEpochMillis)
                provenanceInsert.bindString(5, item.sourceSha256)
                provenanceInsert.bindLong(6, item.recordOrdinal.toLong())
                provenanceInsert.bindLong(7, item.globalMessageNumber.toLong())
                provenanceInsert.bindLong(8, item.fieldNumber.toLong())
                provenanceInsert.bindString(9, item.quality)
                provenanceInsert.bindString(10, item.decoderVersion)
                provenanceInsert.executeInsert()
            }

            val cursorInsert = db.compileStatement(
                "INSERT INTO legacy.sync_cursors(device_id, last_committed_ms) VALUES(?, ?)"
            )
            cursors.forEach { value ->
                require(value.deviceId.isNotBlank() && value.lastCommittedEpochMillis >= 0) {
                    "Ungültiger Synchronisationsstand im Backup"
                }
                cursorInsert.clearBindings()
                cursorInsert.bindString(1, value.deviceId)
                cursorInsert.bindLong(2, value.lastCommittedEpochMillis)
                cursorInsert.executeInsert()
            }

            val canonicalReadingInsert = db.compileStatement(
                """INSERT INTO main.observations
                   (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES(?, ?, ?, ?, ?, ?, ?)"""
            )
            canonicalObservations.forEach { record ->
                require(isValidStoredReading(record)) { "Ungültiger kanonischer Messwert im Backup" }
                canonicalReadingInsert.clearBindings()
                canonicalReadingInsert.bindString(1, record.deviceId)
                canonicalReadingInsert.bindString(2, record.metric)
                canonicalReadingInsert.bindLong(3, record.measuredAtEpochMillis)
                canonicalReadingInsert.bindDouble(4, record.value)
                canonicalReadingInsert.bindString(5, record.unit)
                canonicalReadingInsert.bindString(6, record.sampleId ?: "")
                if (record.receivedAtEpochMillis == null) canonicalReadingInsert.bindNull(7)
                else canonicalReadingInsert.bindLong(7, record.receivedAtEpochMillis)
                canonicalReadingInsert.executeInsert()
            }

            val genericProvenanceInsert = db.compileStatement(
                """INSERT INTO main.generic_observation_provenance
                   (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                    source_kind, quality_code, time_basis, schema_version)
                   VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            genericProvenance.forEach { item ->
                require(item.isValid() && item.provenance.schemaVersion >= 1) {
                    "Ungültige generische Provenienz im Backup"
                }
                genericProvenanceInsert.clearBindings()
                genericProvenanceInsert.bindString(1, item.deviceId)
                genericProvenanceInsert.bindString(2, item.metric)
                genericProvenanceInsert.bindLong(3, item.measuredAtEpochMillis)
                genericProvenanceInsert.bindString(4, item.sampleId)
                val provenance = item.provenance
                if (provenance.vendor == null) genericProvenanceInsert.bindNull(5)
                else genericProvenanceInsert.bindString(5, provenance.vendor)
                if (provenance.protocol == null) genericProvenanceInsert.bindNull(6)
                else genericProvenanceInsert.bindString(6, provenance.protocol)
                if (provenance.decoderVersion == null) genericProvenanceInsert.bindNull(7)
                else genericProvenanceInsert.bindString(7, provenance.decoderVersion)
                genericProvenanceInsert.bindString(8, provenance.sourceKind.name)
                if (provenance.qualityCode == null) genericProvenanceInsert.bindNull(9)
                else genericProvenanceInsert.bindString(9, provenance.qualityCode)
                if (provenance.timeBasis == null) genericProvenanceInsert.bindNull(10)
                else genericProvenanceInsert.bindString(10, provenance.timeBasis)
                genericProvenanceInsert.bindLong(11, provenance.schemaVersion.toLong())
                genericProvenanceInsert.executeInsert()
            }

            val canonicalCursorInsert = db.compileStatement(
                "INSERT INTO main.sync_cursors(device_id, last_committed_ms) VALUES(?, ?)"
            )
            canonicalCursors.forEach { value ->
                require(value.deviceId.isNotBlank() && value.lastCommittedEpochMillis >= 0) {
                    "Ungültiger kanonischer Synchronisationsstand im Backup"
                }
                canonicalCursorInsert.clearBindings()
                canonicalCursorInsert.bindString(1, value.deviceId)
                canonicalCursorInsert.bindLong(2, value.lastCommittedEpochMillis)
                canonicalCursorInsert.executeInsert()
            }

            val canonicalSourceInsert = db.compileStatement(
                """INSERT INTO main.fit_sources
                   (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                   VALUES(?, ?, ?, ?, ?, ?)"""
            )
            canonicalFitSources.forEach { source ->
                require(source.sha256.matches(Regex("[0-9a-f]{64}")) && source.fileBytes > 0 &&
                    source.validatedAtEpochMillis >= 0 &&
                    source.relativePath == "verified_fit/${source.sha256}.fit" &&
                    source.decoderVersion.isNotBlank() && source.profileVersion.isNotBlank()) {
                    "Ungültige kanonische FIT-Quellmetadaten im Backup"
                }
                canonicalSourceInsert.clearBindings()
                canonicalSourceInsert.bindString(1, source.sha256)
                canonicalSourceInsert.bindLong(2, source.fileBytes)
                canonicalSourceInsert.bindString(3, source.relativePath)
                canonicalSourceInsert.bindLong(4, source.validatedAtEpochMillis)
                canonicalSourceInsert.bindString(5, source.decoderVersion)
                canonicalSourceInsert.bindString(6, source.profileVersion)
                canonicalSourceInsert.executeInsert()
            }

            val deviceMetadataInsert = db.compileStatement(
                """INSERT INTO main.fit_device_metadata
                   (source_sha256, record_ordinal, observed_at_ms, device_type_code,
                    manufacturer_code, product_code, software_version, battery_voltage_volts,
                    battery_status_code, battery_level_percent)
                   VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            canonicalDeviceMetadata.forEach { item ->
                require(isValidDeviceMetadata(item)) { "Ungültige FIT-Gerätemetadaten im Backup" }
                deviceMetadataInsert.clearBindings()
                deviceMetadataInsert.bindString(1, item.sourceFileSha256)
                deviceMetadataInsert.bindLong(2, item.recordOrdinal.toLong())
                if (item.timestampEpochMillis == null) deviceMetadataInsert.bindNull(3)
                else deviceMetadataInsert.bindLong(3, item.timestampEpochMillis)
                if (item.deviceTypeCode == null) deviceMetadataInsert.bindNull(4)
                else deviceMetadataInsert.bindLong(4, item.deviceTypeCode.toLong())
                if (item.manufacturerCode == null) deviceMetadataInsert.bindNull(5)
                else deviceMetadataInsert.bindLong(5, item.manufacturerCode.toLong())
                if (item.productCode == null) deviceMetadataInsert.bindNull(6)
                else deviceMetadataInsert.bindLong(6, item.productCode.toLong())
                if (item.softwareVersion == null) deviceMetadataInsert.bindNull(7)
                else deviceMetadataInsert.bindDouble(7, item.softwareVersion)
                if (item.batteryVoltageVolts == null) deviceMetadataInsert.bindNull(8)
                else deviceMetadataInsert.bindDouble(8, item.batteryVoltageVolts)
                if (item.batteryStatusCode == null) deviceMetadataInsert.bindNull(9)
                else deviceMetadataInsert.bindLong(9, item.batteryStatusCode.toLong())
                if (item.batteryLevelPercent == null) deviceMetadataInsert.bindNull(10)
                else deviceMetadataInsert.bindLong(10, item.batteryLevelPercent.toLong())
                deviceMetadataInsert.executeInsert()
            }

            val rawDeviceMetadataInsert = db.compileStatement(
                """INSERT INTO main.raw_device_metadata
                   (source_sha256, file_bytes, verified_at_ms, parser_version, software_version,
                    mass_storage_mode, transfer_direction_count)
                   VALUES(?, ?, ?, ?, ?, ?, ?)"""
            )
            canonicalRawDeviceMetadata.forEach { item ->
                require(isValidRawDeviceMetadata(item)) { "Ungültige Raw-Gerätemetadaten im Backup" }
                rawDeviceMetadataInsert.clearBindings()
                rawDeviceMetadataInsert.bindString(1, item.sourceSha256)
                rawDeviceMetadataInsert.bindLong(2, item.fileBytes)
                rawDeviceMetadataInsert.bindLong(3, item.verifiedAtEpochMillis)
                rawDeviceMetadataInsert.bindString(4, item.parserVersion)
                if (item.softwareVersion == null) rawDeviceMetadataInsert.bindNull(5)
                else rawDeviceMetadataInsert.bindString(5, item.softwareVersion)
                if (item.massStorageMode == null) rawDeviceMetadataInsert.bindNull(6)
                else rawDeviceMetadataInsert.bindLong(6, if (item.massStorageMode) 1 else 0)
                rawDeviceMetadataInsert.bindLong(7, item.transferDirectionElementCount.toLong())
                rawDeviceMetadataInsert.executeInsert()
            }
            val unmappedFitFieldInsert = db.compileStatement(
                """INSERT INTO main.fit_unmapped_fields
                   (source_sha256, global_message_number, field_kind, field_number, base_type_code,
                    field_size, developer_data_index, classification, definition_count,
                    observed_message_count, valid_element_count, invalid_element_count,
                    decoder_version, profile_version, review_status)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            canonicalUnmappedFitFields.forEach { item ->
                require(item.sourceSha256.matches(Regex("[0-9a-f]{64}")) &&
                    item.globalMessageNumber in 0..65535 && item.fieldNumber in 0..255 &&
                    item.fieldSize in 1..255 && item.definitionCount in 0..1_000_000 &&
                    item.observedMessageCount in 0..1_000_000) {
                    "Ungültige FIT-Feldinventur im Backup"
                }
                unmappedFitFieldInsert.clearBindings()
                unmappedFitFieldInsert.bindString(1, item.sourceSha256)
                unmappedFitFieldInsert.bindLong(2, item.globalMessageNumber.toLong())
                unmappedFitFieldInsert.bindString(3, item.kind.name)
                unmappedFitFieldInsert.bindLong(4, item.fieldNumber.toLong())
                unmappedFitFieldInsert.bindLong(5, (item.baseTypeCode ?: -1).toLong())
                unmappedFitFieldInsert.bindLong(6, item.fieldSize.toLong())
                unmappedFitFieldInsert.bindLong(7, (item.developerDataIndex ?: -1).toLong())
                unmappedFitFieldInsert.bindString(8, item.classification)
                unmappedFitFieldInsert.bindLong(9, item.definitionCount)
                unmappedFitFieldInsert.bindLong(10, item.observedMessageCount)
                if (item.validElementCount == null) unmappedFitFieldInsert.bindNull(11)
                else unmappedFitFieldInsert.bindLong(11, item.validElementCount)
                if (item.invalidElementCount == null) unmappedFitFieldInsert.bindNull(12)
                else unmappedFitFieldInsert.bindLong(12, item.invalidElementCount)
                unmappedFitFieldInsert.bindString(13, item.decoderVersion)
                unmappedFitFieldInsert.bindString(14, item.profileVersion)
                unmappedFitFieldInsert.bindString(15, item.status.name)
                unmappedFitFieldInsert.executeInsert()
            }

            val canonicalProvenanceInsert = db.compileStatement(
                """INSERT INTO main.fit_observation_provenance
                   (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                    global_message_number, field_number, quality, decoder_version)
                   VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            canonicalFitProvenance.forEach { item ->
                require(item.sampleId.isNotBlank() && item.deviceId.isNotBlank() && item.metric.isNotBlank() &&
                    item.measuredAtEpochMillis >= 0 && item.sourceSha256.matches(Regex("[0-9a-f]{64}")) &&
                    item.recordOrdinal >= 0 && item.globalMessageNumber >= 0 && item.fieldNumber >= 0 &&
                    item.quality == "PROFILE_VALID" && item.decoderVersion.isNotBlank()) {
                    "Ungültige kanonische FIT-Feldherkunft im Backup"
                }
                canonicalProvenanceInsert.clearBindings()
                canonicalProvenanceInsert.bindString(1, item.sampleId)
                canonicalProvenanceInsert.bindString(2, item.deviceId)
                canonicalProvenanceInsert.bindString(3, item.metric)
                canonicalProvenanceInsert.bindLong(4, item.measuredAtEpochMillis)
                canonicalProvenanceInsert.bindString(5, item.sourceSha256)
                canonicalProvenanceInsert.bindLong(6, item.recordOrdinal.toLong())
                canonicalProvenanceInsert.bindLong(7, item.globalMessageNumber.toLong())
                canonicalProvenanceInsert.bindLong(8, item.fieldNumber.toLong())
                canonicalProvenanceInsert.bindString(9, item.quality)
                canonicalProvenanceInsert.bindString(10, item.decoderVersion)
                canonicalProvenanceInsert.executeInsert()
            }
            val generations = canonicalFitGenerations.toList()
            val generationObservations = canonicalFitGenerationObservations.toList()
            val generationFields = canonicalFitGenerationFields.toList()
            val activeGenerations = canonicalActiveFitGenerations.toList()
            val reviewCandidates = canonicalFitReviewCandidates.toList()
            if (generationSnapshotProvided) {
                require(generations.map { it.generationId }.distinct().size == generations.size)
                val observationsByGeneration = generationObservations.groupBy { it.generationId }
                val fieldsByGeneration = generationFields.groupBy { it.generationId }
                require(
                    observationsByGeneration.keys.all { id -> generations.any { it.generationId == id } } &&
                        fieldsByGeneration.keys.all { id -> generations.any { it.generationId == id } } &&
                        generations.all { generation ->
                            val rows = observationsByGeneration[generation.generationId].orEmpty()
                            val fields = fieldsByGeneration[generation.generationId].orEmpty()
                            rows.size.toLong() == generation.outputCount &&
                                fields.size.toLong() == generation.decodedFieldCount &&
                                FitDecoderGeneration.outputDigest(rows, fields) == generation.outputDigest
                        }
                ) { "FIT-Decodergenerationen im Backup sind unvollständig oder inkonsistent" }
                require(generations.all { generation ->
                    generation.sourceSha256.matches(Regex("[0-9a-f]{64}")) &&
                        generation.generationId == FitDecoderGeneration.id(
                            generation.sourceSha256, generation.decoderVersion, generation.profileVersion
                        ) && generation.outputDigest.matches(Regex("[0-9a-f]{64}")) &&
                        generation.outputCount >= 0 && generation.decodedFieldCount >= 0 &&
                        generation.completedAtEpochMillis >= 0
                }) { "Ungültige FIT-Decodergeneration im Backup" }
                require(activeGenerations.map { it.sourceSha256 }.distinct().size == activeGenerations.size &&
                    activeGenerations.all { active ->
                        generations.any {
                            it.generationId == active.generationId &&
                                it.sourceSha256 == active.sourceSha256
                        }
                    }) { "Aktive FIT-Generation fehlt oder ist mehrdeutig" }

                val generationInsert = db.compileStatement(
                    """INSERT INTO main.fit_decoder_generations
                       (generation_id, source_sha256, decoder_version, profile_version,
                         output_digest, output_count, decoded_field_count, completed_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?, ?)"""
                )
                generations.forEach { item ->
                    generationInsert.clearBindings()
                    generationInsert.bindString(1, item.generationId)
                    generationInsert.bindString(2, item.sourceSha256)
                    generationInsert.bindString(3, item.decoderVersion)
                    generationInsert.bindString(4, item.profileVersion)
                    generationInsert.bindString(5, item.outputDigest)
                    generationInsert.bindLong(6, item.outputCount)
                    generationInsert.bindLong(7, item.decodedFieldCount)
                    generationInsert.bindLong(8, item.completedAtEpochMillis)
                    generationInsert.executeInsert()
                }
                val generationObservationInsert = db.compileStatement(
                    """INSERT INTO main.fit_generation_observations
                       (generation_id, sample_id, device_id, metric, measured_at_ms, value, unit,
                        received_at_ms, record_ordinal, global_message_number, field_number, quality,
                        timestamp_origin) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                )
                generationObservations.forEach { item ->
                    require(item.sampleId.isNotBlank() && item.deviceId.isNotBlank() &&
                        item.metric.isNotBlank() && item.measuredAtEpochMillis >= 0 &&
                        item.value.isFinite() && item.unit.isNotBlank() &&
                        (item.receivedAtEpochMillis == null || item.receivedAtEpochMillis >= 0) &&
                        item.recordOrdinal >= 0 && item.globalMessageNumber >= 0 && item.fieldNumber >= 0 &&
                        item.quality == "PROFILE_VALID" &&
                        item.timestampOrigin in setOf(
                            "DIRECT", "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED", "UNKNOWN"
                        )) {
                        "Ungültige FIT-Beobachtung in einer Decodergeneration"
                    }
                    generationObservationInsert.clearBindings()
                    generationObservationInsert.bindString(1, item.generationId)
                    generationObservationInsert.bindString(2, item.sampleId)
                    generationObservationInsert.bindString(3, item.deviceId)
                    generationObservationInsert.bindString(4, item.metric)
                    generationObservationInsert.bindLong(5, item.measuredAtEpochMillis)
                    generationObservationInsert.bindDouble(6, item.value)
                    generationObservationInsert.bindString(7, item.unit)
                    if (item.receivedAtEpochMillis == null) generationObservationInsert.bindNull(8)
                    else generationObservationInsert.bindLong(8, item.receivedAtEpochMillis)
                    generationObservationInsert.bindLong(9, item.recordOrdinal.toLong())
                    generationObservationInsert.bindLong(10, item.globalMessageNumber.toLong())
                    generationObservationInsert.bindLong(11, item.fieldNumber.toLong())
                    generationObservationInsert.bindString(12, item.quality)
                    generationObservationInsert.bindString(13, item.timestampOrigin)
                    generationObservationInsert.executeInsert()
                }
                val generationFieldInsert = db.compileStatement(
                    """INSERT INTO main.fit_generation_fields
                       (generation_id, record_ordinal, global_message_number, field_kind, field_number,
                        base_type_code, field_size, developer_data_index, big_endian, raw_bytes,
                        measured_at_ms, timestamp_origin) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                )
                generationFields.forEach { item ->
                    require(item.generationId.isNotBlank() && item.recordOrdinal > 0 &&
                        item.globalMessageNumber in 0..65535 &&
                        item.fieldKind in setOf("STANDARD", "DEVELOPER", "COMPRESSED_TIMESTAMP_HEADER") &&
                        item.fieldNumber in 0..255 && item.fieldSize in 1..255 &&
                        item.rawBytes.size == item.fieldSize &&
                        (item.baseTypeCode == null || item.baseTypeCode in 0..255) &&
                        (item.developerDataIndex == null || item.developerDataIndex in 0..255) &&
                        (item.measuredAtEpochMillis == null || item.measuredAtEpochMillis >= 0) &&
                        item.timestampOrigin in setOf("DIRECT", "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED", "UNKNOWN")) {
                        "Ungültiges FIT-Rohfeld in einer Decodergeneration"
                    }
                    generationFieldInsert.clearBindings()
                    generationFieldInsert.bindString(1, item.generationId)
                    generationFieldInsert.bindLong(2, item.recordOrdinal.toLong())
                    generationFieldInsert.bindLong(3, item.globalMessageNumber.toLong())
                    generationFieldInsert.bindString(4, item.fieldKind)
                    generationFieldInsert.bindLong(5, item.fieldNumber.toLong())
                    if (item.baseTypeCode == null) generationFieldInsert.bindNull(6) else generationFieldInsert.bindLong(6, item.baseTypeCode.toLong())
                    generationFieldInsert.bindLong(7, item.fieldSize.toLong())
                    generationFieldInsert.bindLong(8, (item.developerDataIndex ?: -1).toLong())
                    generationFieldInsert.bindLong(9, if (item.bigEndian) 1 else 0)
                    generationFieldInsert.bindBlob(10, item.rawBytes)
                    if (item.measuredAtEpochMillis == null) generationFieldInsert.bindNull(11) else generationFieldInsert.bindLong(11, item.measuredAtEpochMillis)
                    generationFieldInsert.bindString(12, item.timestampOrigin)
                    generationFieldInsert.executeInsert()
                }
                val activeGenerationInsert = db.compileStatement(
                    "INSERT INTO main.fit_active_generations(source_sha256, generation_id) VALUES(?, ?)"
                )
                activeGenerations.forEach { item ->
                    activeGenerationInsert.clearBindings()
                    activeGenerationInsert.bindString(1, item.sourceSha256)
                    activeGenerationInsert.bindString(2, item.generationId)
                    activeGenerationInsert.executeInsert()
                }
                db.rawQuery(
                    """SELECT COUNT(*) FROM main.fit_sources s
                       LEFT JOIN main.fit_active_generations a ON a.source_sha256 = s.source_sha256
                       WHERE a.source_sha256 IS NULL""", null
                ).use { missing ->
                    check(missing.moveToFirst() && missing.getLong(0) == 0L) {
                        "Mindestens eine FIT-Quelle hat keine aktive Decodergeneration"
                    }
                }
            } else {
                migrateExistingFitObservationsToGeneration(db)
            }
            insertFitReviewCandidates(db, "main.fit_review_candidates", reviewCandidates.asSequence())

            val liveMetadataInsert = db.compileStatement(
                """INSERT INTO main.live_device_metadata
                   (field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                   VALUES(?, ?, ?, ?, ?, ?)"""
            )
            liveDeviceMetadata.forEach { item ->
                require(item.fieldKey.length in 1..64 && item.valueText.length in 1..256 &&
                    (item.unit?.length?.let { len -> len in 1..16 } ?: true) &&
                    item.source.length in 1..32 && item.observedAtMs >= 0) {
                    "Ungültiger Live-Gerätemetadatenwert im Backup"
                }
                liveMetadataInsert.clearBindings()
                liveMetadataInsert.bindString(1, item.fieldKey)
                liveMetadataInsert.bindString(2, item.valueText)
                if (item.unit == null) liveMetadataInsert.bindNull(3)
                else liveMetadataInsert.bindString(3, item.unit)
                liveMetadataInsert.bindString(4, item.source)
                liveMetadataInsert.bindLong(5, item.observedAtMs)
                liveMetadataInsert.bindLong(6, item.observedAtMs)
                liveMetadataInsert.executeInsert()
            }

            if (markHistoricalCopyComplete) {
                val historicalCounts = listOf(
                    "readings", "sync_cursors", "fit_sources", "fit_observation_provenance"
                ).map { table ->
                    db.rawQuery("SELECT COUNT(*) FROM legacy.$table", null).use {
                        it.moveToFirst()
                        it.getLong(0)
                    }
                }
                db.execSQL(
                    """INSERT OR REPLACE INTO main.storage_migrations
                       (migration_key, source_readings, source_cursors, source_fit_sources,
                        source_fit_provenance, completed_at_ms)
                       VALUES('historical-v1-v2-copy', ?, ?, ?, ?, ?)""",
                    arrayOf(
                        historicalCounts[0], historicalCounts[1], historicalCounts[2],
                        historicalCounts[3], System.currentTimeMillis()
                    )
                )
            }
            // #144: quality is a deterministic projection of the restored generations.
            // Rebuilding inside the same transaction keeps the v8 backup format lossless.
            rebuildObservationQuality(db)
            DownloadedFileArchive.consume(downloadedFiles, db)
            insertAuditReplacement(db, "import_runs", auditImportRuns)
            insertAuditReplacement(db, "import_errors", auditImportErrors)
            insertAuditReplacement(db, "observation_status_events", auditStatusEvents)
            replacementRollups?.let { RollupBackup.replaceWithinTransaction(db, it) }
            db.rawQuery(
                """SELECT 1 FROM main.generic_observation_provenance g
                   JOIN main.fit_observation_provenance f ON f.sample_id = g.sample_id LIMIT 1""",
                null
            ).use { conflict ->
                require(!conflict.moveToFirst()) {
                    "Generische Provenienz überschneidet sich mit FIT-Provenienz"
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        }
    }

    private fun insertAuditReplacement(db: SQLiteDatabase, table: String, rows: Sequence<String>) {
        val allowedColumns = when (table) {
            "import_runs" -> setOf(
                "import_run_id", "started_at_ms", "finished_at_ms", "source_sha256", "decoder_version",
                "profile_version", "status", "observed_count", "status_count", "error_count"
            )
            "import_errors" -> setOf(
                "id", "import_run_id", "source_sha256", "error_class", "redacted_message", "occurred_at_ms", "decision"
            )
            "observation_status_events" -> setOf(
                "id", "idempotency_key", "device_id", "metric", "measured_at_ms", "timestamp_origin", "raw_code",
                "raw_value_text", "status_code", "measurement_mode", "sensor_context", "source_kind", "source_sha256",
                "record_ordinal", "global_message_number", "field_number", "decoder_version", "profile_version",
                "observed_at_ms", "stored_at_ms"
            )
            else -> error("Unbekannte Audit-Tabelle")
        }
        rows.forEach { line ->
            val json = JSONObject(line)
            val columns = json.keys().asSequence().toSet()
            require(columns == allowedColumns) { "Unvollständiger oder unbekannter Audit-Datensatz in $table" }
            val values = ContentValues(columns.size)
            columns.forEach { key ->
                val value = json.get(key)
                when {
                    value == JSONObject.NULL -> values.putNull(key)
                    value is Byte || value is Short || value is Int || value is Long ->
                        values.put(key, (value as Number).toLong())
                    value is Float || value is Double -> values.put(key, (value as Number).toDouble())
                    value is Boolean -> values.put(key, if (value) 1 else 0)
                    value is String -> values.put(key, value)
                    else -> error("Ungültiger Audit-Wert in $table")
                }
            }
            check(db.insertOrThrow("main.$table", null, values) >= 0) {
                "Audit-Datensatz konnte nicht in $table eingefügt werden"
            }
        }
    }

    private fun insertFitReviewCandidates(
        db: SQLiteDatabase,
        table: String,
        candidates: Sequence<StoredFitReviewCandidate>
    ) {
        require(table == "main.fit_review_candidates" || table == "legacy.fit_review_candidates")
        val insert = db.compileStatement(
            """INSERT INTO $table
               (sample_id, device_id, metric, measured_at_ms, value, unit, source_sha256,
                record_ordinal, global_message_number, field_number, quality, timestamp_origin,
                decoder_version) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
        )
        candidates.forEach { item ->
            require(item.sampleId.isNotBlank() && item.deviceId.isNotBlank() &&
                item.metric in FIT_REVIEW_CANDIDATE_METRICS &&
                (item.measuredAtEpochMillis == null || item.measuredAtEpochMillis >= 0) &&
                item.value.isFinite() && item.unit.isNotBlank() &&
                item.sourceSha256.matches(Regex("[0-9a-f]{64}")) && item.recordOrdinal > 0 &&
                item.globalMessageNumber >= 0 && item.fieldNumber >= 0 &&
                item.quality == "UNTRUSTED_PROFILE_CANDIDATE" &&
                item.timestampOrigin in setOf(
                    "DIRECT", "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED", "UNKNOWN"
                ) && item.decoderVersion.isNotBlank()) {
                "Ungültiger untrusted FIT-Kandidat im Backup"
            }
            insert.clearBindings()
            insert.bindString(1, item.sampleId)
            insert.bindString(2, item.deviceId)
            insert.bindString(3, item.metric)
            if (item.measuredAtEpochMillis == null) insert.bindNull(4)
            else insert.bindLong(4, item.measuredAtEpochMillis)
            insert.bindDouble(5, item.value)
            insert.bindString(6, item.unit)
            insert.bindString(7, item.sourceSha256)
            insert.bindLong(8, item.recordOrdinal.toLong())
            insert.bindLong(9, item.globalMessageNumber.toLong())
            insert.bindLong(10, item.fieldNumber.toLong())
            insert.bindString(11, item.quality)
            insert.bindString(12, item.timestampOrigin)
            insert.bindString(13, item.decoderVersion)
            insert.executeInsert()
        }
    }

    private fun insertLine(db: SQLiteDatabase, line: String): Boolean {
        val item = try { JSONObject(line) } catch (_: Exception) { return false }
        val kind = item.optString("type")
        if (item.optInt("schema") != 1 || kind.isBlank()) return false
        val values = ContentValues().apply {
            put("line_sha256", lineSha256(line))
            put("received_at_utc", item.optString("received_at_utc"))
            if (kind == "reading") put("dashboard_time", timeKey(item.optString("received_at_utc")))
            put("kind", kind)
            if (item.has("service") && !item.isNull("service")) put("service", item.optInt("service"))
            put("payload_json", line)
        }
        return db.insertWithOnConflict("events", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    private inline fun <T> withLegacyDatabase(block: (SQLiteDatabase) -> T): T {
        LocalReadingStore(contextRef).use { it.writableDatabase }
        val db = writableDatabase
        db.execSQL("ATTACH DATABASE ? AS legacy", arrayOf(contextRef.getDatabasePath("pulslibre_readings.db").absolutePath))
        return try { block(db) }
        finally {
            try {
                db.execSQL("DETACH DATABASE legacy")
            } catch (_: Exception) {
                // Best-effort cleanup: preserve the original block result/failure.
            }
        }
    }

    companion object {
        const val DATABASE_NAME = "cirqa_measurements.db"

        private const val LEGACY_WAVE13C_TABLE_NAME = "generic_observation_provenance"
        private const val GENERIC_PROVENANCE_INDEX_NAME = "generic_provenance_by_vendor_protocol"
        private const val LEGACY_WAVE13C_TEMP_TABLE = "generic_observation_provenance__wave13c_legacy"

        /** Exact table fingerprint from the real Welle-13C APK (commit 79045c88, classes14.dex). */
        private const val LEGACY_WAVE13C_GENERIC_PROVENANCE_TABLE_DDL = """CREATE TABLE IF NOT EXISTS generic_observation_provenance (
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            sample_id TEXT NOT NULL DEFAULT '',
            vendor TEXT,
            protocol TEXT NOT NULL CHECK(length(protocol) > 0),
            decoder_version TEXT,
            source_kind TEXT NOT NULL CHECK(source_kind IN ('LIVE', 'HISTORY')),
            quality_code TEXT,
            time_basis TEXT,
            schema_version INTEGER NOT NULL DEFAULT 1 CHECK(schema_version >= 1),
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE
        )"""

        /** Test-only failure injection at the approved migration transaction boundaries. */
        @Volatile internal var migrationBeforeCopyForTest: ((SQLiteDatabase) -> Unit)? = null
        @Volatile internal var migrationAfterCopyForTest: ((SQLiteDatabase) -> Unit)? = null
        @Volatile internal var migrationBeforeCommitForTest: ((SQLiteDatabase) -> Unit)? = null

        private const val GENERIC_PROVENANCE_TABLE_DDL = """CREATE TABLE IF NOT EXISTS generic_observation_provenance (
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            sample_id TEXT NOT NULL DEFAULT '',
            vendor TEXT CHECK(vendor IS NULL OR length(trim(vendor)) > 0),
            protocol TEXT CHECK(protocol IS NULL OR length(trim(protocol)) > 0),
            decoder_version TEXT CHECK(decoder_version IS NULL OR length(trim(decoder_version)) > 0),
            source_kind TEXT NOT NULL CHECK(source_kind IN ('LIVE', 'HISTORY')),
            quality_code TEXT CHECK(quality_code IS NULL OR length(trim(quality_code)) > 0),
            time_basis TEXT CHECK(time_basis IS NULL OR length(trim(time_basis)) > 0),
            schema_version INTEGER NOT NULL DEFAULT 1 CHECK(schema_version >= 1),
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE
        )"""

        private const val GENERIC_PROVENANCE_INDEX_DDL = """CREATE INDEX IF NOT EXISTS generic_provenance_by_vendor_protocol
            ON generic_observation_provenance(vendor, protocol, measured_at_ms)"""

        /**
         * SQLiteOpenHelper synchronizes only per helper instance. A history pull can
         * complete several files on different callback threads, each constructing a
         * helper for the same database. Serializing this open+transaction boundary
         * prevents concurrent helpers from racing while Android applies journal mode.
         */
        private val downloadedFileArchiveLock = Any()

        /** Serialize helper creation through close, not only the inner archive transaction. */
        fun archiveDownloadedOriginal(
            context: Context,
            bytes: ByteArray,
            reference: ByteArray,
            label: String,
            at: Long
        ): Boolean = synchronized(downloadedFileArchiveLock) {
            CirqaDatabase(context).use { it.archiveDownloadedFile(bytes, reference, label, at) }
        }

        /**
         * Every metric the FIT import stores as an untrusted review candidate ([FitObservationCommitter]). Reading,
         * restoring and validating a backup must accept exactly this set: until 25.11.2026 the restore checks only knew
         * spo2/stress/respiration, so every backup with sleep_level etc. candidates was rejected as "invalid".
         */
        val FIT_REVIEW_CANDIDATE_METRICS: Set<String> = setOf(
            "spo2", "spo2_confidence", "spo2_measurement_mode", "stress", "respiration",
            "sleep_level", "monitoring_cycles", "monitoring_activity_type",
            "skin_temperature_deviation", "skin_temperature_7_day_deviation",
            "monitoring_current_activity_type", "monitoring_intensity_code" // #707: 55/24 components
        ) + FitHistoricalObservations.PROFILE_SCALAR_METRIC_KEYS // #150: HRV, resting HR, activity counters
        private val keyFormat = java.time.format.DateTimeFormatterBuilder().appendInstant(9).toFormatter()
        internal fun timeKey(time: java.time.Instant): String = keyFormat.format(time)
        private fun timeKey(timestamp: String): String? = try { timeKey(java.time.Instant.parse(timestamp)) }
            catch (_: java.time.format.DateTimeParseException) { null }

        fun isValidStoredLine(line: String): Boolean = try {
            val item = JSONObject(line)
            item.optInt("schema") == 1 && item.optString("type").isNotBlank() &&
                item.optString("received_at_utc").isNotBlank()
        } catch (_: Exception) { false }

        fun isValidStoredReading(record: RawExportRecord): Boolean = record.deviceId.isNotBlank() &&
            record.metric.isNotBlank() && record.unit.isNotBlank() && record.measuredAtEpochMillis >= 0 &&
            record.value.isFinite() && (record.receivedAtEpochMillis == null || record.receivedAtEpochMillis >= 0)

        internal fun isValidDeviceMetadata(item: FitHistoricalObservations.DeviceMetadata): Boolean =
            item.sourceFileSha256.matches(Regex("[0-9a-f]{64}")) && item.recordOrdinal > 0 &&
                (item.timestampEpochMillis == null || item.timestampEpochMillis >= 0) &&
                (item.deviceTypeCode == null || item.deviceTypeCode in 0..254) &&
                (item.manufacturerCode == null || item.manufacturerCode in 0..65534) &&
                (item.productCode == null || item.productCode in 0..65534) &&
                (item.softwareVersion == null || item.softwareVersion.isFinite() && item.softwareVersion in 0.0..655.34) &&
                (item.batteryVoltageVolts == null || item.batteryVoltageVolts.isFinite() && item.batteryVoltageVolts in 0.0..20.0) &&
                (item.batteryStatusCode == null || item.batteryStatusCode in 0..254) &&
                (item.batteryLevelPercent == null || item.batteryLevelPercent in 0..100)

        internal fun isValidRawDeviceMetadata(item: RawDeviceMetadataRecord): Boolean =
            item.sourceSha256.matches(Regex("[0-9a-f]{64}")) && item.fileBytes > 0 &&
                item.verifiedAtEpochMillis >= 0 &&
                item.parserVersion.matches(Regex("[A-Za-z0-9._+-]{1,32}")) &&
                (item.softwareVersion == null ||
                    item.softwareVersion.matches(Regex("[A-Za-z0-9._+-]{1,128}"))) &&
                item.transferDirectionElementCount in 0..10_000

        private fun nullableStringMatches(cursor: android.database.Cursor, column: Int, value: String?): Boolean =
            if (value == null) cursor.isNull(column)
            else !cursor.isNull(column) && cursor.getString(column) == value

        private fun nullableBooleanMatches(cursor: android.database.Cursor, column: Int, value: Boolean?): Boolean =
            if (value == null) cursor.isNull(column)
            else !cursor.isNull(column) && (cursor.getInt(column) == 1) == value

        private fun lineSha256(line: String): String = MessageDigest.getInstance("SHA-256")
            .digest(line.toByteArray(Charsets.UTF_8))
            .lowerHex()
    }
}

data class LocalSyncCursor(val deviceId: String, val lastCommittedEpochMillis: Long)
