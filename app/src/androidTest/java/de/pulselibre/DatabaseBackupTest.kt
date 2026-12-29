package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import de.pulselibre.positiontracking.PositionTracking

@RunWith(AndroidJUnit4::class)
class DatabaseBackupTest {
    @Test fun schemaSixUpgradeCreatesImmutableUnknownTimestampGenerationWithoutChangingLegacyRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-generation-migration-").toFile()
        val context = isolatedContext(base, root)
        val sourceSha = "f".repeat(64)
        val observation = FitHistoricalObservations.Observation(
            metric = FitHistoricalObservations.Metric.HEART_RATE,
            timestampEpochMillis = 123_456,
            value = 71.0,
            unit = "bpm",
            sourceFileSha256 = sourceSha,
            recordOrdinal = 7,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID,
            idempotencyKey = "generation-migration-sample",
            duplicateFingerprint = "migration-fingerprint"
        )
        try {
            CirqaDatabase(context).use { database ->
                database.commitFitFile(
                    sourceSha256 = sourceSha,
                    fileBytes = 100,
                    relativePath = "verified_fit/$sourceSha.fit",
                    validatedAtEpochMillis = 987,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(observation)
                )
                val db = database.writableDatabase
                db.execSQL("DROP TABLE fit_active_generations")
                db.execSQL("DROP TABLE fit_generation_observations")
                db.execSQL("DROP TABLE fit_decoder_generations")
                db.version = 6
            }

            CirqaDatabase(context).use { database ->
                val db = database.readableDatabase
                assertEquals(12, db.version)
                db.rawQuery(
                    """SELECT g.source_sha256, g.decoder_version, g.profile_version,
                              g.output_count, a.generation_id
                       FROM fit_decoder_generations g
                       JOIN fit_active_generations a ON a.generation_id = g.generation_id
                       WHERE g.source_sha256 = ?""",
                    arrayOf(sourceSha)
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(sourceSha, rows.getString(0))
                    assertEquals("legacy-unknown-v1", rows.getString(1))
                    assertEquals(FitHistoricalObservations.PROFILE_VERSION, rows.getString(2))
                    assertEquals(1, rows.getInt(3))
                    assertEquals(64, rows.getString(4).length)
                    assertFalse(rows.moveToNext())
                }
                db.rawQuery(
                    """SELECT sample_id, value, record_ordinal, timestamp_origin
                       FROM fit_generation_observations WHERE generation_id =
                         (SELECT generation_id FROM fit_active_generations WHERE source_sha256 = ?)""",
                    arrayOf(sourceSha)
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("generation-migration-sample", rows.getString(0))
                    assertEquals(71.0, rows.getDouble(1), 0.0)
                    assertEquals(7, rows.getInt(2))
                    assertEquals("UNKNOWN", rows.getString(3))
                    assertFalse(rows.moveToNext())
                }
                db.rawQuery(
                    "SELECT value FROM observations WHERE sample_id = ?",
                    arrayOf("generation-migration-sample")
                ).use { rows ->
                    assertTrue("Original row remains unchanged", rows.moveToFirst())
                    assertEquals(71.0, rows.getDouble(0), 0.0)
                }
            }
            val activePage = HistoricalObservationRepository(context).read(
                HistoricalObservationQuery(
                    startInclusive = Instant.EPOCH,
                    endExclusive = Instant.ofEpochMilli(Long.MAX_VALUE),
                    limit = 20
                )
            )
            assertEquals(1, activePage.observations.size)
            assertEquals("UNKNOWN", activePage.observations.single().provenance?.timestampOrigin)

            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(context, archive)
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive.toByteArray()))
            plan.use {
                assertEquals(1L, it.canonicalFitGenerations)
                assertEquals(1L, it.canonicalFitGenerationObservations)
                assertEquals(1L, it.canonicalActiveFitGenerations)
                DatabaseBackup.restore(context, plan)
            }
            CirqaDatabase(context).use { database ->
                val restoredCount = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_generation_observations WHERE timestamp_origin = 'UNKNOWN'",
                    null
                ).use { it.moveToFirst(); it.getLong(0) }
                assertEquals(1L, restoredCount)
            }
            val restoredPage = HistoricalObservationRepository(context).read(
                HistoricalObservationQuery(
                    startInclusive = Instant.EPOCH,
                    endExclusive = Instant.ofEpochMilli(Long.MAX_VALUE),
                    limit = 20
                )
            )
            assertEquals(1, restoredPage.observations.size)
            assertEquals("UNKNOWN", restoredPage.observations.single().provenance?.timestampOrigin)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun schemaFiveUpgradeAddsInventoryWithoutChangingExistingFitSources() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-inventory-migration-").toFile()
        val context = isolatedContext(base, root)
        try {
            val legacy = SQLiteDatabase.openOrCreateDatabase(
                context.getDatabasePath("cirqa_measurements.db"), null
            )
            legacy.execSQL(
                """CREATE TABLE fit_sources (
                    source_sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(source_sha256) = 64),
                    file_bytes INTEGER NOT NULL, relative_path TEXT NOT NULL,
                    validated_at_ms INTEGER NOT NULL, decoder_version TEXT NOT NULL,
                    profile_version TEXT NOT NULL
                )"""
            )
            legacy.execSQL(
                """INSERT INTO fit_sources VALUES (?, 100, ?, 10, '1', '21.222.0')""",
                arrayOf("e".repeat(64), "verified_fit/${"e".repeat(64)}.fit")
            )
            legacy.execSQL(
                """CREATE TABLE observations (
                    device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
                    value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL,
                    received_at_ms INTEGER
                )"""
            )
            legacy.execSQL(
                """CREATE TABLE fit_observation_provenance (
                    sample_id TEXT NOT NULL, device_id TEXT NOT NULL, metric TEXT NOT NULL,
                    measured_at_ms INTEGER NOT NULL, source_sha256 TEXT NOT NULL,
                    record_ordinal INTEGER NOT NULL, global_message_number INTEGER NOT NULL,
                    field_number INTEGER NOT NULL, quality TEXT NOT NULL, decoder_version TEXT NOT NULL
                )"""
            )
            legacy.version = 5
            legacy.close()

            CirqaDatabase(context).use { database ->
                assertEquals(12, database.readableDatabase.version)
                val sourceCount = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_sources", null
                ).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(1, sourceCount)
                val inventoryTableExists = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'fit_unmapped_fields'",
                    null
                ).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(1, inventoryTableExists)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fitFieldInventoryReplayPreservesReviewStatusAndBackupRestore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-inventory-db-test-").toFile()
        val context = isolatedContext(base, root)
        val sourceSha = "d".repeat(64)
        val field = FitFieldInventoryRecord(
            sourceSha256 = sourceSha,
            globalMessageNumber = 20,
            kind = StoredFitFieldKind.STANDARD,
            fieldNumber = 85,
            baseTypeCode = 2,
            fieldSize = 1,
            developerDataIndex = null,
            classification = "FIELD_NOT_DECODED_BY_APP",
            definitionCount = 1,
            observedMessageCount = 3,
            validElementCount = 2,
            invalidElementCount = 1,
            decoderVersion = FitHistoricalObservations.DECODER_VERSION,
            profileVersion = FitHistoricalObservations.PROFILE_VERSION
        )
        try {
            CirqaDatabase(context).use { database ->
                database.commitFitFile(
                    sourceSha256 = sourceSha,
                    fileBytes = 100,
                    relativePath = "verified_fit/$sourceSha.fit",
                    validatedAtEpochMillis = 10,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = emptyList(),
                    unmappedFields = listOf(field)
                )
                val initial = database.storedFitUnmappedFields().single()
                assertEquals(FitFieldInventoryStatus.UNREVIEWED, initial.status)
                database.updateFitUnmappedFieldStatus(
                    initial, FitFieldInventoryStatus.INVESTIGATING
                )
                database.commitFitFile(
                    sourceSha256 = sourceSha,
                    fileBytes = 100,
                    relativePath = "verified_fit/$sourceSha.fit",
                    validatedAtEpochMillis = 20,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = emptyList(),
                    unmappedFields = listOf(field.copy(observedMessageCount = 4, validElementCount = 3))
                )
                val replay = database.storedFitUnmappedFields().single()
                assertEquals(4L, replay.observedMessageCount)
                assertEquals(3L, replay.validElementCount)
                assertEquals(FitFieldInventoryStatus.INVESTIGATING, replay.status)
            }

            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(context, archive)
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive.toByteArray()))
            plan.use {
                DatabaseBackup.restore(context, plan)
            }
            CirqaDatabase(context).use { database ->
                val restored = database.storedFitUnmappedFields().single()
                assertEquals(4L, restored.observedMessageCount)
                assertEquals(FitFieldInventoryStatus.INVESTIGATING, restored.status)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun backupResetAndRestoreRoundTripBothLocalStoresAndCursor() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-test-").toFile()
        val context = isolatedContext(base, root)
        try {
            val event = """{"schema":1,"type":"reading","received_at_utc":"2026-11-17T08:00:00Z","service":6,"bpm":71}"""
            CirqaDatabase(context).use { assertTrue(it.insertLine(event)) }
            val historical = RawExportRecord("test-device", "spo2", 2_000, 97.0, "%", "sample", 3_000)
            val sourceSha = "a".repeat(64)
            val fitObservation = FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = 4_000,
                value = 65.0,
                unit = "bpm",
                sourceFileSha256 = sourceSha,
                recordOrdinal = 1,
                globalMessageNumber = 20,
                fieldNumber = 3,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                idempotencyKey = "fit-sample",
                duplicateFingerprint = "semantic-fingerprint"
            )
            val legacyUntrustedSpo2 = FitHistoricalObservations.ReviewCandidate(
                profileFieldName = "reading_spo2",
                value = 98.0,
                unit = "percent",
                timestampEpochMillis = null,
                sourceFileSha256 = sourceSha,
                recordOrdinal = 2,
                globalMessageNumber = 269,
                fieldNumber = 0,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
            )
            LocalReadingStore(context).use {
                it.commitBatch("test-device", listOf(historical))
                it.commitFitFile(
                    sourceSha256 = sourceSha,
                    fileBytes = 100,
                    relativePath = "verified_fit/$sourceSha.fit",
                    validatedAtEpochMillis = 5_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(fitObservation),
                    reviewCandidates = listOf(legacyUntrustedSpo2)
                )
            }
            val canonicalSha = "b".repeat(64)
            val canonicalObservation = fitObservation.copy(
                timestampEpochMillis = 6_000,
                value = 67.0,
                sourceFileSha256 = canonicalSha,
                recordOrdinal = 2,
                globalMessageNumber = 21,
                idempotencyKey = "canonical-only-sample",
                duplicateFingerprint = "canonical-only-fingerprint"
            )
            val untrustedStress = FitHistoricalObservations.ReviewCandidate(
                profileFieldName = "stress_level_value",
                value = 42.0,
                unit = "profile_raw",
                timestampEpochMillis = null,
                sourceFileSha256 = canonicalSha,
                recordOrdinal = 3,
                globalMessageNumber = 227,
                fieldNumber = 0,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
            )
            val canonicalMetadata = FitHistoricalObservations.DeviceMetadata(
                sourceFileSha256 = canonicalSha,
                recordOrdinal = 1,
                timestampEpochMillis = 6_000,
                deviceTypeCode = 4,
                manufacturerCode = 1,
                productCode = 2,
                softwareVersion = 12.34,
                batteryVoltageVolts = null,
                batteryStatusCode = null,
                batteryLevelPercent = null
            )
            val rawMetadata = RawDeviceMetadataRecord(
                sourceSha256 = "c".repeat(64),
                fileBytes = 20_000,
                verifiedAtEpochMillis = 8_000,
                parserVersion = CirqaRawDeviceMetadataParser.VERSION,
                softwareVersion = "1.2.3",
                massStorageMode = false,
                transferDirectionElementCount = 51
            )
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                database.commitFitFile(
                    sourceSha256 = canonicalSha,
                    fileBytes = 101,
                    relativePath = "verified_fit/$canonicalSha.fit",
                    validatedAtEpochMillis = 7_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(canonicalObservation),
                    deviceMetadata = listOf(canonicalMetadata),
                    reviewCandidates = listOf(untrustedStress),
                    decodedFields = listOf(FitHistoricalObservations.DecodedField(
                        sourceFileSha256 = canonicalSha, recordOrdinal = 1,
                        globalMessageNumber = 20, fieldNumber = 99, fieldKind = "STANDARD",
                        baseTypeCode = 2, fieldSize = 1, developerDataIndex = null,
                        bigEndian = false, rawBytes = byteArrayOf(0xa5.toByte()),
                        timestampEpochMillis = 6_000,
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
                    ))
                )
                database.storeRawDeviceMetadata(rawMetadata)
                database.storeRawDeviceMetadata(rawMetadata.copy(verifiedAtEpochMillis = 9_000))
            }

            val bytes = ByteArrayOutputStream()
            val report = DatabaseBackup.write(context, bytes)
            assertEquals(1L, report.events)
            assertEquals(2L, report.legacyReadings)
            assertEquals(2L, report.syncCursors)
            assertEquals(1L, report.fitSources)
            assertEquals(1L, report.fitProvenance)
            assertEquals(3L, report.canonicalReadings)
            assertEquals(2L, report.canonicalFitSources)
            assertEquals(2L, report.canonicalFitProvenance)
            assertEquals(1L, report.canonicalDeviceMetadata)
            assertEquals(1L, report.rawDeviceMetadata)
            assertEquals(2L, report.canonicalFitGenerations)
            assertEquals(2L, report.canonicalFitGenerationObservations)
            assertEquals(1L, report.canonicalFitGenerationFields)
            assertEquals(2L, report.canonicalActiveFitGenerations)
            assertEquals(1L, report.canonicalFitReviewCandidates)
            assertEquals(1L, report.legacyFitReviewCandidates)

            DatabaseBackup.reset(context)
            CirqaDatabase(context).use { assertEquals(0L, it.eventCount()) }
            LocalReadingStore(context).use {
                assertTrue(it.readWindow(ExportWindow(0, Long.MAX_VALUE)).isEmpty())
                assertNull(it.cursorFor("test-device").lastCommittedEpochMillis)
            }

            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(bytes.toByteArray()))
            try {
                assertEquals(BACKUP_VERSION, plan.version)
                assertEquals(3L, plan.canonicalReadings)
                assertEquals(1L, plan.canonicalDeviceMetadata)
                assertEquals(1L, plan.rawDeviceMetadata)
                assertEquals(1L, plan.canonicalFitReviewCandidates)
                assertEquals(1L, plan.canonicalFitGenerationFields)
                assertEquals(1L, plan.legacyFitReviewCandidates)
                DatabaseBackup.restore(context, plan)
            } finally { plan.close() }

            CirqaDatabase(context).use { db ->
                assertArrayEquals(byteArrayOf(0xa5.toByte()), db.readableDatabase.rawQuery(
                    "SELECT raw_bytes FROM fit_generation_fields WHERE field_number = 99", null
                ).use { assertTrue(it.moveToFirst()); it.getBlob(0) })
                assertEquals(1L, db.eventCount())
                assertEquals(listOf(event), db.allLines())
                val restored = db.readUntrustedFitCandidates().single()
                assertEquals("stress", restored.metric)
                assertEquals(42.0, restored.value, 0.0)
                assertNull(restored.measuredAtEpochMillis)
                assertEquals("UNTRUSTED_PROFILE_CANDIDATE", restored.quality)
                assertEquals("UNKNOWN", restored.timestampOrigin)
            }
            LocalReadingStore(context).use {
                val restored = it.readWindow(ExportWindow(0, Long.MAX_VALUE))
                assertEquals(2, restored.size)
                assertTrue(restored.contains(historical))
                assertTrue(restored.any { row -> row.deviceId == "cirqa-fit" && row.value == 65.0 })
                assertEquals(2_000L, it.cursorFor("test-device").lastCommittedEpochMillis)
                assertEquals(4_000L, it.cursorFor("cirqa-fit").lastCommittedEpochMillis)
                val db = it.readableDatabase
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM fit_sources WHERE source_sha256 = ?", arrayOf(sourceSha)).use {
                    it.moveToFirst(); it.getInt(0)
                })
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id = 'fit-sample'", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
                db.rawQuery(
                    """SELECT metric, measured_at_ms, value, unit, quality, timestamp_origin,
                              source_sha256, record_ordinal, global_message_number, field_number,
                              decoder_version
                       FROM fit_review_candidates WHERE sample_id = ?""",
                    arrayOf(legacyUntrustedSpo2.idempotencyKey)
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("spo2", rows.getString(0))
                    assertTrue(rows.isNull(1))
                    assertEquals(98.0, rows.getDouble(2), 0.0)
                    assertEquals("percent", rows.getString(3))
                    assertEquals("UNTRUSTED_PROFILE_CANDIDATE", rows.getString(4))
                    assertEquals("UNKNOWN", rows.getString(5))
                    assertEquals(sourceSha, rows.getString(6))
                    assertEquals(2, rows.getInt(7))
                    assertEquals(269, rows.getInt(8))
                    assertEquals(0, rows.getInt(9))
                    // Review candidates carry their own decoder version (it no longer equals the observation decoder, #696).
                    assertEquals(FitHistoricalObservations.REVIEW_CANDIDATE_DECODER_VERSION, rows.getString(10))
                    assertFalse(rows.moveToNext())
                }
                assertEquals(0, db.rawQuery("PRAGMA foreign_key_check", null).use {
                    var violations = 0
                    while (it.moveToNext()) violations++
                    violations
                })
            }
            CirqaDatabase(context).use { database ->
                val db = database.readableDatabase
                assertEquals(3, db.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
                assertEquals(2, db.rawQuery("SELECT COUNT(*) FROM fit_sources", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
                assertEquals(2, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
                assertEquals(1, db.rawQuery(
                    "SELECT COUNT(*) FROM fit_device_metadata WHERE source_sha256 = ? AND software_version = 12.34",
                    arrayOf(canonicalSha)
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(listOf(canonicalMetadata), database.fitDeviceMetadata())
                assertEquals(listOf(rawMetadata), database.rawDeviceMetadata())
                assertTrue(db.rawQuery(
                    "SELECT value FROM observations WHERE sample_id = 'canonical-only-sample'", null
                ).use { it.moveToFirst() && it.getDouble(0) == 67.0 })
                assertEquals(0, db.rawQuery("PRAGMA foreign_key_check", null).use {
                    var violations = 0
                    while (it.moveToNext()) violations++
                    violations
                })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun version1BackupRemainsRestorableAfterProvenanceSchemaUpgrade() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-v1-test-").toFile()
        val context = isolatedContext(base, root)
        try {
            val sha = "b".repeat(64)
            LocalReadingStore(context).use {
                it.commitFitFile(
                    sourceSha256 = sha,
                    fileBytes = 80,
                    relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 6_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(FitHistoricalObservations.Observation(
                        metric = FitHistoricalObservations.Metric.HEART_RATE,
                        timestampEpochMillis = 7_000,
                        value = 70.0,
                        unit = "bpm",
                        sourceFileSha256 = sha,
                        recordOrdinal = 1,
                        globalMessageNumber = 20,
                        fieldNumber = 3,
                        quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                        idempotencyKey = "old-fit-sample",
                        duplicateFingerprint = "old-fingerprint"
                    ))
                )
            }

            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersion1Backup()))
            try {
                assertEquals(1, plan.version)
                assertEquals(0L, plan.fitSources)
                DatabaseBackup.restore(context, plan)
            } finally { plan.close() }

            LocalReadingStore(context).use {
                assertTrue(it.readWindow(ExportWindow(0, Long.MAX_VALUE)).isEmpty())
                assertEquals(0, it.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_sources", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
                assertEquals(0, it.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_observation_provenance", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun orphanedFitProvenanceIsRejectedBeforeRestoreConfirmation() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-fk-test-").toFile()
        val context = isolatedContext(base, root)
        val original = RawExportRecord("keep-device", "heart_rate", 123, 70.0, "bpm", "keep")
        try {
            LocalReadingStore(context).use { it.commitBatch("keep-device", listOf(original)) }
            try {
                DatabaseBackup.prepareRestore(context, ByteArrayInputStream(version2ArchiveWithOrphan()))
                fail("Expected orphaned source reference to be rejected")
            } catch (_: Exception) { }
            LocalReadingStore(context).use {
                assertEquals(listOf(original), it.readWindow(ExportWindow(0, 1000)))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun version2BackupRemainsRestorableAfterCanonicalWriteCutover() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-v2-test-").toFile()
        val context = isolatedContext(base, root)
        try {
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersion2Backup()))
            try {
                assertEquals(2, plan.version)
                assertEquals(0L, plan.canonicalReadings)
                DatabaseBackup.restore(context, plan)
            } finally { plan.close() }

            CirqaDatabase(context).use { database ->
                assertEquals(0, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun version3BackupRemainsRestorableAfterMetadataSchemaUpgrade() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-v3-test-").toFile()
        val context = isolatedContext(base, root)
        try {
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersion2Backup(version = 3)))
            try {
                assertEquals(3, plan.version)
                assertEquals(0L, plan.canonicalDeviceMetadata)
                DatabaseBackup.restore(context, plan)
            } finally { plan.close() }

            CirqaDatabase(context).use { database ->
                assertEquals(0, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_device_metadata", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun orphanedDeviceMetadataIsRejectedBeforeRestoreConfirmation() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-metadata-fk-test-").toFile()
        val context = isolatedContext(base, root)
        val sentinel = """{"schema":1,"type":"attempt","received_at_utc":"2026-11-18T00:00:00Z"}"""
        try {
            CirqaDatabase(context).use { assertTrue(it.insertLine(sentinel)) }
            try {
                DatabaseBackup.prepareRestore(
                    context,
                    ByteArrayInputStream(version4ArchiveWithOrphanedDeviceMetadata())
                )
                fail("Expected orphaned FIT device metadata to be rejected")
            } catch (_: Exception) { }
            CirqaDatabase(context).use { assertEquals(listOf(sentinel), it.allLines()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun version4BackupRestoresWithoutRawMetadataEntryAfterSchemaV5Upgrade() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-v4-restore-test-").toFile()
        val context = isolatedContext(base, root)
        val sentinel = """{"schema":1,"type":"attempt","received_at_utc":"2026-11-18T00:00:00Z"}"""
        try {
            CirqaDatabase(context).use { assertTrue(it.insertLine(sentinel)) }
            val plan = DatabaseBackup.prepareRestore(
                context,
                ByteArrayInputStream(version4ArchiveWithoutRawMetadata())
            )
            try {
                assertEquals(4, plan.version)
                assertEquals(0L, plan.rawDeviceMetadata)
                DatabaseBackup.restore(context, plan)
            } finally {
                plan.close()
            }
            CirqaDatabase(context).use { database ->
                assertTrue(database.allLines().isEmpty())
                assertTrue(database.rawDeviceMetadata().isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun emptyVersion1Backup(): ByteArray {
        val dataEntries = listOf("cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl")
        val emptySha = MessageDigest.getInstance("SHA-256").digest(byteArrayOf())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val entries = JSONObject()
        dataEntries.forEach { name ->
            entries.put(name, JSONObject().put("records", 0).put("bytes", 0).put("sha256", emptySha))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", 1)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", entries)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                (dataEntries + "manifest.json").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    if (name == "manifest.json") zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun emptyVersionTenBackup(): ByteArray {
        val dataEntries = listOf(
            "cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl", "fit_sources.jsonl",
            "fit_observation_provenance.jsonl", "canonical_observations.jsonl", "canonical_sync_cursors.jsonl",
            "canonical_fit_sources.jsonl", "canonical_fit_observation_provenance.jsonl",
            "canonical_fit_device_metadata.jsonl", "raw_device_metadata.jsonl", "canonical_fit_unmapped_fields.jsonl",
            "canonical_fit_decoder_generations.jsonl", "canonical_fit_generation_observations.jsonl",
            "canonical_fit_active_generations.jsonl", "canonical_fit_review_candidates.jsonl",
            "legacy_fit_review_candidates.jsonl", "live_device_metadata.jsonl", "downloaded_file_archive.jsonl",
            "canonical_fit_generation_fields.jsonl"
        )
        val emptySha = MessageDigest.getInstance("SHA-256").digest(byteArrayOf())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val entries = JSONObject()
        dataEntries.forEach { name ->
            entries.put(name, JSONObject().put("records", 0).put("bytes", 0).put("sha256", emptySha))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", 10)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", entries)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                (dataEntries + "manifest.json").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    if (name == "manifest.json") zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun emptyVersion2Backup(version: Int = 2): ByteArray {
        val dataEntries = if (version == 2) listOf(
            "cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl",
            "fit_sources.jsonl", "fit_observation_provenance.jsonl"
        ) else listOf(
            "cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl",
            "fit_sources.jsonl", "fit_observation_provenance.jsonl",
            "canonical_observations.jsonl", "canonical_sync_cursors.jsonl",
            "canonical_fit_sources.jsonl", "canonical_fit_observation_provenance.jsonl"
        )
        val emptySha = MessageDigest.getInstance("SHA-256").digest(byteArrayOf())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val entries = JSONObject()
        dataEntries.forEach { name ->
            entries.put(name, JSONObject().put("records", 0).put("bytes", 0).put("sha256", emptySha))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", version)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", entries)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                (dataEntries + "manifest.json").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    if (name == "manifest.json") zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun version2ArchiveWithOrphan(): ByteArray {
        val payloads = linkedMapOf(
            "cirqa_events.jsonl" to "",
            "legacy_readings.jsonl" to "",
            "sync_cursors.jsonl" to "",
            "fit_sources.jsonl" to "",
            "fit_observation_provenance.jsonl" to
                """{"sample_id":"orphan","device_id":"cirqa-fit","metric":"heart_rate","measured_at_ms":5000,"source_sha256":"${"c".repeat(64)}","record_ordinal":1,"global_message_number":20,"field_number":3,"quality":"PROFILE_VALID","decoder_version":"1"}""" + "\n"
        )
        val metadata = JSONObject()
        payloads.forEach { (name, value) ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            metadata.put(name, JSONObject()
                .put("records", if (value.isEmpty()) 0 else 1)
                .put("bytes", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", 2)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", metadata)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                payloads.forEach { (name, value) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    private fun version4ArchiveWithOrphanedDeviceMetadata(): ByteArray =
        version4Archive(includeOrphanedFitMetadata = true)

    private fun version4ArchiveWithoutRawMetadata(): ByteArray =
        version4Archive(includeOrphanedFitMetadata = false)

    private fun version4Archive(includeOrphanedFitMetadata: Boolean): ByteArray {
        val payloads = linkedMapOf(
            "cirqa_events.jsonl" to "",
            "legacy_readings.jsonl" to "",
            "sync_cursors.jsonl" to "",
            "fit_sources.jsonl" to "",
            "fit_observation_provenance.jsonl" to "",
            "canonical_observations.jsonl" to "",
            "canonical_sync_cursors.jsonl" to "",
            "canonical_fit_sources.jsonl" to "",
            "canonical_fit_observation_provenance.jsonl" to "",
            "canonical_fit_device_metadata.jsonl" to if (includeOrphanedFitMetadata)
                """{"source_sha256":"${"c".repeat(64)}","record_ordinal":1,"observed_at_ms":null,"device_type_code":null,"manufacturer_code":null,"product_code":null,"software_version":null,"battery_voltage_volts":null,"battery_status_code":null,"battery_level_percent":null}""" + "\n"
            else ""
        )
        val metadata = JSONObject()
        payloads.forEach { (name, value) ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            metadata.put(name, JSONObject()
                .put("records", if (value.isEmpty()) 0 else 1)
                .put("bytes", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", 4)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", metadata)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                payloads.forEach { (name, value) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    @Test fun version22BackupClearsActivityDatabaseAndLeavesMigrationPending() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "backup-v22-activity-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            de.pulselibre.activities.ActivityDatabase(context).use { helper ->
                helper.writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO ${de.pulselibre.activities.ActivityDatabase.BAND}" +
                        "(activity_key,start_ms,duration_s,end_ms,extras_json,source_device,source_record,completeness,updated_at_ms) " +
                        "VALUES('band:1000',1000,10.0,11000,'{}','','','PARTIAL',1)"
                )
            }
            val current = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val entries = linkedMapOf<String, ByteArray>()
            java.util.zip.ZipInputStream(ByteArrayInputStream(current)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes()
                    zip.closeEntry()
                }
            }
            val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            manifest.put("version", 22)
            manifest.getJSONObject("entries").remove("activity_database.jsonl")
            entries.remove("activity_database.jsonl")
            entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
            val v22 = ByteArrayOutputStream().also { output ->
                ZipOutputStream(output).use { zip ->
                    entries.forEach { (name, bytes) ->
                        zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                    }
                }
            }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(v22)).use { plan ->
                assertEquals(22, plan.version)
                DatabaseBackup.restore(context, plan)
            }
            de.pulselibre.activities.ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                val bands = db.rawQuery("SELECT COUNT(*) FROM ${de.pulselibre.activities.ActivityDatabase.BAND}", null)
                    .use { it.moveToFirst(); it.getLong(0) }
                assertEquals(0L, bands)
                db.rawQuery("SELECT status,phase FROM ${de.pulselibre.activities.ActivityDatabase.STATE} WHERE id=1", null)
                    .use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals("PENDING", c.getString(0))
                        assertEquals("TRACKS", c.getString(1))
                    }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun version7BackupRemainsRestorableAfterLiveMetadataSchemaUpgrade() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "backup-v7-compat-").toFile()
        val context = isolatedContext(base, root)
        try {
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersionedBackup(7)))
            plan.use {
                assertEquals(7, it.version)
                assertEquals(0L, it.liveDeviceMetadata)
                DatabaseBackup.restore(context, it)
            }
            CirqaDatabase(context).use { db ->
                assertEquals(12, db.readableDatabase.version)
                assertTrue(db.latestLiveDeviceMetadata().isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun liveDeviceMetadataSurvivesBackupRoundTrip() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "backup-v8-live-metadata-").toFile()
        val context = isolatedContext(base, root)
        val observed = 1_800_000_000_000L
        try {
            CirqaDatabase(context).use { db ->
                db.storeLiveDeviceMetadata(listOf(
                    LiveDeviceMetadata(
                        DeviceMetadataFields.BATTERY_LEVEL, "37", "%",
                        DeviceMetadataSources.GARMIN_GDI_STATUS, observed
                    ),
                    LiveDeviceMetadata(
                        DeviceMetadataFields.FIRMWARE_VERSION, "1.2.3", null,
                        DeviceMetadataSources.GATT_DEVICE_INFO, observed
                    )
                ), storedAtMs = observed + 1)
            }
            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(context, archive)
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive.toByteArray()))
            plan.use {
                assertEquals(BACKUP_VERSION, it.version)
                assertEquals(2L, it.liveDeviceMetadata)
                // Restore into a fresh store to prove the entry is actually replayed.
                val freshRoot = Files.createTempDirectory(base.cacheDir.toPath(), "backup-v8-restore-").toFile()
                try {
                    val freshContext = isolatedContext(base, freshRoot)
                    DatabaseBackup.restore(freshContext, it)
                    CirqaDatabase(freshContext).use { db ->
                        val values = db.latestLiveDeviceMetadata()
                        assertEquals(2, values.size)
                        assertTrue(values.any { v ->
                            v.fieldKey == DeviceMetadataFields.BATTERY_LEVEL && v.valueText == "37" &&
                                v.unit == "%" && v.source == DeviceMetadataSources.GARMIN_GDI_STATUS &&
                                v.observedAtMs == observed
                        })
                        assertTrue(values.any { v ->
                            v.fieldKey == DeviceMetadataFields.FIRMWARE_VERSION && v.valueText == "1.2.3"
                        })
                    }
                } finally {
                    freshRoot.deleteRecursively()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun avatarSurvivesVersion20BackupRestoreAndEmptyMarkerRemovesIt() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "backup-avatar-roundtrip-").toFile()
        val context = isolatedContext(base, root)
        try {
            val bitmap = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.MAGENTA) }
            assertTrue(de.pulselibre.avatar.AvatarStore.save(context, bitmap))
            bitmap.recycle()
            val original = File(context.filesDir, "profile_avatar.webp").readBytes()

            val archive = ByteArrayOutputStream()
            val report = DatabaseBackup.write(context, archive)
            assertEquals(original.size.toLong(), report.avatarBytes)

            assertTrue(de.pulselibre.avatar.AvatarStore.remove(context))
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive.toByteArray()))
            plan.use {
                assertTrue(it.containsAvatar)
                assertEquals(original.size.toLong(), it.avatarBytes)
                DatabaseBackup.restore(context, it, includeData = false, includeSettings = true)
            }
            assertArrayEquals(original, File(context.filesDir, "profile_avatar.webp").readBytes())

            val replacement = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.YELLOW) }
            assertTrue(de.pulselibre.avatar.AvatarStore.save(context, replacement))
            replacement.recycle()
            val current = File(context.filesDir, "profile_avatar.webp").readBytes()
            val rollbackPlan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive.toByteArray()))
            rollbackPlan.use {
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, it, DatabaseBackup.RestorePhase.SETTINGS,
                        includeData = false)
                    fail("injected avatar restore failure must roll back")
                } catch (_: IllegalStateException) { }
            }
            assertArrayEquals(current, File(context.filesDir, "profile_avatar.webp").readBytes())

            assertTrue(de.pulselibre.avatar.AvatarStore.remove(context))
            val empty = ByteArrayOutputStream()
            DatabaseBackup.write(context, empty)
            val emptyPlan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(empty.toByteArray()))
            emptyPlan.use { DatabaseBackup.restore(context, it, includeData = false, includeSettings = true) }
            assertFalse(File(context.filesDir, "profile_avatar.webp").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun version19BackupHasNoAvatarAndLeavesCurrentAvatarUntouched() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "backup-avatar-v19-").toFile()
        val context = isolatedContext(base, root)
        try {
            val bitmap = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.CYAN) }
            assertTrue(de.pulselibre.avatar.AvatarStore.save(context, bitmap))
            bitmap.recycle()
            val original = File(context.filesDir, "profile_avatar.webp").readBytes()
            val currentArchive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val archive = downgradeV20ArchiveToV19(currentArchive)
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive))
            plan.use {
                assertFalse(it.containsAvatar)
                DatabaseBackup.restore(context, it, includeData = false, includeSettings = true)
            }
            assertArrayEquals(original, File(context.filesDir, "profile_avatar.webp").readBytes())
        } finally { root.deleteRecursively() }
    }

    /** Empty archive of a given legacy version; v7 deliberately has no live metadata entry. */
    private fun emptyVersionedBackup(version: Int): ByteArray {
        val dataEntries = mutableListOf(
            "cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl",
            "fit_sources.jsonl", "fit_observation_provenance.jsonl",
            "canonical_observations.jsonl", "canonical_sync_cursors.jsonl",
            "canonical_fit_sources.jsonl", "canonical_fit_observation_provenance.jsonl",
            "canonical_fit_device_metadata.jsonl", "raw_device_metadata.jsonl",
            "canonical_fit_unmapped_fields.jsonl", "canonical_fit_decoder_generations.jsonl",
            "canonical_fit_generation_observations.jsonl", "canonical_fit_active_generations.jsonl"
        )
        if (version >= 8) dataEntries += listOf(
            "canonical_fit_review_candidates.jsonl",
            "legacy_fit_review_candidates.jsonl",
            "live_device_metadata.jsonl"
        )
        if (version >= 9) dataEntries += "downloaded_file_archive.jsonl"
        if (version >= 10) dataEntries += "canonical_fit_generation_fields.jsonl"
        if (version >= 11) dataEntries += listOf(
            "import_runs.jsonl", "import_errors.jsonl", "observation_status_events.jsonl"
        )
        if (version >= 12) dataEntries += "app_settings.jsonl"
        if (version >= 13) dataEntries += "position_tracks.jsonl"
        if (version >= 14) dataEntries += "observation_rollups.jsonl"
        if (version >= 19) dataEntries += "sport_model.jsonl"
        if (version >= 20) {
            dataEntries += AvatarBackup.ENTRY
        }
        if (version >= 21) {
            dataEntries += "canonical_generic_observation_provenance.jsonl"
        }
        if (version >= 23) {
            dataEntries += "activity_database.jsonl"
        }
        val emptySha = MessageDigest.getInstance("SHA-256").digest(byteArrayOf())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val entries = JSONObject()
        dataEntries.forEach { name ->
            entries.put(name, JSONObject().put("records", 0).put("bytes", 0).put("sha256", emptySha))
        }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", version)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", entries)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                (dataEntries + "manifest.json").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    if (name == "manifest.json") zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun downgradeV20ArchiveToV19(archive: ByteArray): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val metadata = manifest.getJSONObject("entries")
        metadata.remove(AvatarBackup.ENTRY)
        metadata.remove("canonical_generic_observation_provenance.jsonl")
        metadata.remove("activity_database.jsonl")
        manifest.put("version", 19).put("entries", metadata)
        entries.remove(AvatarBackup.ENTRY)
        entries.remove("canonical_generic_observation_provenance.jsonl")
        entries.remove("activity_database.jsonl")
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    @Test fun invalidArchiveIsRejectedBeforeAnyStoredDataChanges() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-backup-invalid-test-").toFile()
        val context = isolatedContext(base, root)
        try {
            val event = """{"schema":1,"type":"attempt","received_at_utc":"2026-11-17T08:00:00Z"}"""
            CirqaDatabase(context).use { assertTrue(it.insertLine(event)) }
            assertThrows(IllegalArgumentException::class.java) {
                DatabaseBackup.prepareRestore(context, ByteArrayInputStream("not a zip".toByteArray()))
            }
            CirqaDatabase(context).use { assertEquals(listOf(event), it.allLines()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun everyReviewCandidateMetricSurvivesBackupValidationAndRestore() {
        // 25.11.2026 (S10): the restore check rejected backups with sleep_level candidates ("Backup ungültig").
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "candidate-backup-").toFile()
        val context = isolatedContext(base, root)
        try {
            val sha = "d".repeat(64)
            // Profile field -> stored metric, as written by FitObservationCommitter. ReviewCandidateMetricsTest (JVM) checks
            // that CirqaDatabase.FIT_REVIEW_CANDIDATE_METRICS covers the importer; here every one must survive the round trip.
            val written = mapOf("reading_spo2" to "spo2", "reading_confidence" to "spo2_confidence",
                "spo2_measurement_mode" to "spo2_measurement_mode", "stress_level_value" to "stress",
                "respiration_rate" to "respiration", "sleep_level" to "sleep_level", "monitoring_cycles" to "monitoring_cycles",
                "monitoring_activity_type" to "monitoring_activity_type", "average_deviation" to "skin_temperature_deviation",
                "average_7_day_deviation" to "skin_temperature_7_day_deviation",
                MonitoringActivityIntensity.ACTIVITY_TYPE to "monitoring_current_activity_type", // #707: 55/24
                MonitoringActivityIntensity.INTENSITY to "monitoring_intensity_code") +
                FitHistoricalObservations.PROFILE_SCALAR_CANDIDATES // #150: HRV, resting HR, activity counters
            val fields = written.keys.toList()
            val candidates = fields.mapIndexed { i, name ->
                FitHistoricalObservations.ReviewCandidate(
                    profileFieldName = name, value = 1.0 + i, unit = "profile_raw", timestampEpochMillis = 10_000L + i,
                    sourceFileSha256 = sha, recordOrdinal = i + 1, globalMessageNumber = 200 + i, fieldNumber = 0,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
                )
            }
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                database.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 7_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION, observations = emptyList(),
                    deviceMetadata = emptyList(), reviewCandidates = candidates
                )
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup))
            assertEquals(fields.size.toLong(), plan.canonicalFitReviewCandidates)
            DatabaseBackup.reset(context)
            plan.use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { store ->
                val metrics = store.readableDatabase.rawQuery("SELECT metric FROM fit_review_candidates ORDER BY metric", null)
                    .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                assertEquals(written.values.sorted(), metrics)
                assertEquals(CirqaDatabase.FIT_REVIEW_CANDIDATE_METRICS, written.values.toSet())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun bothComponentsOfOneMonitoringFieldAreStored() {
        // 27.11.2026 (S10): both monitoring_b files failed with IllegalStateException. 55/24 yields activity type AND
        // intensity for the same record/field; the old UNIQUE key dropped the second and the retention check threw.
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "component-").toFile()
        val context = isolatedContext(base, root)
        try {
            val sha = "e".repeat(64)
            val candidates = listOf(MonitoringActivityIntensity.ACTIVITY_TYPE, MonitoringActivityIntensity.INTENSITY).mapIndexed { i, name ->
                FitHistoricalObservations.ReviewCandidate(
                    profileFieldName = name, value = 1.0 + i, unit = "profile_code", timestampEpochMillis = 20_000L,
                    sourceFileSha256 = sha, recordOrdinal = 7, globalMessageNumber = 55, fieldNumber = 24,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "k$i".padEnd(64, '0')
                )
            }
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                database.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 7_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION, observations = emptyList(),
                    deviceMetadata = emptyList(), reviewCandidates = candidates
                )
                val metrics = database.readableDatabase.rawQuery(
                    "SELECT metric FROM fit_review_candidates WHERE record_ordinal = 7 ORDER BY metric", null
                ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                assertEquals(listOf("monitoring_current_activity_type", "monitoring_intensity_code"), metrics)
            }
            // 29.11.2026 (S10 backup -> S25): the restore check used the old key without the metric and refused the backup
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                assertEquals(2L, plan.canonicalFitReviewCandidates)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun schema11ReviewCandidatesSurviveTheUniqueKeyMigration() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "migrate12-").toFile()
        val context = isolatedContext(base, root)
        try {
            val sha = "f".repeat(64)
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                database.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 7_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION, observations = emptyList(),
                    deviceMetadata = emptyList(), reviewCandidates = listOf(FitHistoricalObservations.ReviewCandidate(
                        profileFieldName = "stress_level_value", value = 5.0, unit = "device_scale",
                        timestampEpochMillis = 1_000L, sourceFileSha256 = sha, recordOrdinal = 1,
                        globalMessageNumber = 227, fieldNumber = 0,
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT))
                )
            }
            val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                // Put the table back to its schema-11 key, keep the row, lower user_version.
                db.execSQL("ALTER TABLE fit_review_candidates RENAME TO tmp_candidates")
                db.execSQL("DROP INDEX IF EXISTS fit_review_candidates_by_time")
                db.execSQL("""CREATE TABLE fit_review_candidates (sample_id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL,
                    metric TEXT NOT NULL, measured_at_ms INTEGER, value REAL NOT NULL, unit TEXT NOT NULL,
                    source_sha256 TEXT NOT NULL REFERENCES fit_sources(source_sha256) ON DELETE RESTRICT,
                    record_ordinal INTEGER NOT NULL, global_message_number INTEGER NOT NULL,
                    field_number INTEGER NOT NULL, quality TEXT NOT NULL, timestamp_origin TEXT NOT NULL,
                    decoder_version TEXT NOT NULL, UNIQUE(source_sha256, record_ordinal, global_message_number, field_number))""")
                db.execSQL("INSERT INTO fit_review_candidates SELECT * FROM tmp_candidates")
                db.execSQL("DROP TABLE tmp_candidates")
                db.version = 11
            }
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals(12, db.version)
                db.rawQuery("SELECT metric, value FROM fit_review_candidates", null).use {
                    assertTrue(it.moveToFirst()); assertEquals("stress", it.getString(0)); assertEquals(5.0, it.getDouble(1), 0.0)
                    assertFalse(it.moveToNext())
                }
                val ddl = db.rawQuery("SELECT sql FROM sqlite_master WHERE name = 'fit_review_candidates'", null)
                    .use { it.moveToFirst(); it.getString(0) }
                assertTrue(ddl, ddl.contains("field_number, metric)"))
                assertFalse(db.rawQuery("SELECT 1 FROM sqlite_master WHERE name = 'fit_review_candidates_v11'", null).use { it.moveToFirst() })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun recorderCanWriteWhileABackupReadsItsSnapshot() {
        // 25.11.2026 (S10, build 2232): the backup held an exclusive transaction for minutes; the recorder's write on
        // the main thread waited for it and the app showed "reagiert nicht". The snapshot must not block writers.
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "snapshot-writer-").toFile()
        val context = isolatedContext(base, root)
        try {
            val event = """{"schema":1,"type":"reading","received_at_utc":"2026-11-25T19:00:00Z","service":6,"bpm":70}"""
            CirqaDatabase(context).use { assertTrue(it.insertLine(event)) }
            CirqaDatabase(context).use { reader ->
                reader.ensureHistoricalStoreCopied()
                reader.readStoredSnapshot { snapshot ->
                    val before = snapshot.rawQuery("SELECT COUNT(*) FROM main.events", null).use { it.moveToFirst(); it.getLong(0) }
                    val t0 = System.nanoTime()
                    val written = CirqaDatabase(context).use { writer ->
                        writer.insertLine(event.replace("19:00:00Z", "19:00:01Z").replace("70", "71"))
                    }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    assertTrue("live write during snapshot", written)
                    assertTrue("live write waited $ms ms", ms < 2_000)
                    // The snapshot is unaffected by the concurrent write.
                    assertEquals(before, snapshot.rawQuery("SELECT COUNT(*) FROM main.events", null).use { it.moveToFirst(); it.getLong(0) })
                }
            }
            CirqaDatabase(context).use { assertEquals(2L, it.eventCount()) }
        } finally { root.deleteRecursively() }
    }

    @Test fun auditTablesSurviveBackupRoundTrip() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "audit-backup-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { store ->
                val db = store.writableDatabase
                assertTrue(ImportAuditRecorder.recordRun(
                    db, "run-audit", 1_000L, 2_000L, null, "decoder-v2", "21.222.0", "PARTIAL", 3, 1, 1
                ))
                assertTrue(ImportAuditRecorder.recordFileError(db, "run-audit", null, "READ", 1_500L))
                assertTrue(ImportAuditRecorder.recordStatusEvent(
                    db, "run-audit:file-1:READ", "cirqa-fit", "unknown", "READ", 1_500L, "decoder-v2", "21.222.0"
                ))
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup))
            assertEquals(BACKUP_VERSION, plan.version)
            DatabaseBackup.reset(context)
            plan.use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { store ->
                val db = store.readableDatabase
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM import_runs", null).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM import_errors", null).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM observation_status_events", null).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun backupWithoutGpsEntryLeavesExistingGpsActivitiesUntouched() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "gps-not-in-backup-").toFile()
        val prefsPrefix = "gps-not-in-backup-${root.name}-"
        val context = withPrefPrefix(isolatedContext(base, root), base, prefsPrefix)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val id = seedGpsTrack(context)
            PositionTracking.setActive(context, id)

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersionTenBackup())).use {
                DatabaseBackup.restore(context, it)
            }

            PositionTrackStore(context).use { store ->
                assertEquals(listOf(id), store.sessions().map { it.id })
                assertEquals(1, store.pointCount(id))
            }
            assertEquals(id, PositionTracking.activeSession(context))
        } finally {
            base.deleteSharedPreferences(prefsPrefix + "position_tracking")
            root.deleteRecursively()
        }
    }

    @Test fun restoreKeepsLocalOriginalFilesThatAreNotInTheDatabaseBackup() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "restore-originals-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val fit = File(context.filesDir, "verified_fit").apply { mkdirs() }
            val raw = File(context.filesDir, "verified_raw").apply { mkdirs() }
            val existingFit = File(fit, "local-fit-original.fit").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val existingRaw = File(raw, "local-raw-original.bin").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }

            assertArrayEquals(byteArrayOf(1, 2, 3), existingFit.readBytes())
            assertArrayEquals(byteArrayOf(4, 5, 6), existingRaw.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun restoreRebuildsHistoricalProjectionOnlyFromRestoredActiveGenerations() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "projection-restore-").toFile()
        val context = isolatedContext(base, root)
        fun commit(source: String, sample: String, value: Double, at: Long) {
            val observation = FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = at,
                value = value,
                unit = "bpm",
                sourceFileSha256 = source,
                recordOrdinal = 1,
                globalMessageNumber = 20,
                fieldNumber = 3,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                idempotencyKey = sample,
                duplicateFingerprint = "restore-$sample"
            )
            CirqaDatabase(context).use { database ->
                database.commitFitFile(
                    sourceSha256 = source,
                    fileBytes = 100,
                    relativePath = "verified_fit/$source.fit",
                    validatedAtEpochMillis = at,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(observation)
                )
            }
        }
        val sourceA = "a".repeat(64)
        val sourceB = "b".repeat(64)
        try {
            commit(sourceA, "projection-restore-a", 61.0, 1_000L)
            CirqaDatabase(context).use { database ->
                UnifiedMeasurements(database.writableDatabase).refresh()
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

            // This later source must disappear on restore; an existing projection or queue hint is never authority.
            commit(sourceB, "projection-restore-b", 72.0, 2_000L)
            CirqaDatabase(context).use { database ->
                UnifiedMeasurements(database.writableDatabase).refresh()
                assertEquals(listOf(61.0, 72.0), UnifiedMeasurements(database.readableDatabase)
                    .points(MeasurementOrigin.BAND, "heart_rate", 0, 10_000).map { it.value })
            }

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                DatabaseBackup.restore(context, plan)
            }

            CirqaDatabase(context).use { database ->
                val unified = UnifiedMeasurements(database.writableDatabase)
                unified.refreshForRead()
                assertEquals(listOf(61.0), unified.points(MeasurementOrigin.BAND, "heart_rate", 0, 10_000).map { it.value })
                assertEquals(1L, database.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_active_generations", null)
                    .use { it.moveToFirst(); it.getLong(0) })
                assertEquals(0L, database.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256=?", arrayOf(sourceB))
                    .use { it.moveToFirst(); it.getLong(0) })
            }

            val restored = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(0),
                endExclusive = Instant.ofEpochMilli(10_000),
                metric = "heart_rate"
            )).observations
            assertEquals(listOf("projection-restore-a"), restored.map { it.sampleId })
            assertEquals(sourceA, restored.single().sourceId)
            assertEquals(HistoricalObservationSource.FIT, restored.single().source)
            assertEquals(HistoricalObservationQuality.PROFILE_VALID, restored.single().qualityKind)
            assertEquals(HistoricalObservationValueKind.GAUGE, restored.single().valueKind)
            assertEquals("projection-restore-a", HistoricalObservationRepository(context).latest(
                LatestHistoricalObservationQuery(metric = "heart_rate", source = HistoricalObservationSource.FIT)
            )?.sampleId)
        } finally { root.deleteRecursively() }
    }

    @Test fun resetThrowsPartialResultWhenAnOriginalCannotBeDeleted() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "reset-original-failure-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val directory = File(context.filesDir, "verified_fit").apply { mkdirs() }
            val blocked = File(directory, "blocked-original.fit").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val operations = object : OriginalFileOperations {
                override fun exists(file: File) = file.exists()
                override fun isDirectory(file: File) = file.isDirectory
                override fun isSymbolicLink(file: File) = Files.isSymbolicLink(file.toPath())
                override fun listFiles(directory: File) = directory.listFiles()
                override fun delete(file: File) = if (file == blocked) false else file.delete()
            }

            try {
                DatabaseBackup.reset(context, operations)
                fail("reset reported full success while an original remained")
            } catch (failure: OriginalFileDeletionException) {
                assertEquals(1, failure.report.failedFiles)
                assertEquals(1, failure.report.failedDirectories)
                assertFalse(failure.report.complete)
                assertTrue(blocked.exists())
                assertFalse(failure.message.orEmpty().contains(blocked.name))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun explicitlyEmptyGpsEntryClearsExistingActivitiesOnRestore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "gps-empty-backup-").toFile()
        val prefsPrefix = "gps-empty-backup-${root.name}-"
        val context = withPrefPrefix(isolatedContext(base, root), base, prefsPrefix)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val id = seedGpsTrack(context)
            PositionTracking.setActive(context, id)

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use {
                DatabaseBackup.restore(context, it)
            }

            PositionTrackStore(context).use { assertTrue(it.sessions().isEmpty()) }
            assertNull(PositionTracking.activeSession(context))
        } finally {
            base.deleteSharedPreferences(prefsPrefix + "position_tracking")
            root.deleteRecursively()
        }
    }

    private fun seedGpsTrack(context: Context): Long = PositionTrackStore(context).use { store ->
        store.startSession(1_000, "test").also { id ->
            assertTrue(store.add(id, PositionPoint(1_100, 51.5, -0.1, null, "gps", null, null, null)))
        }
    }

    private fun withPrefPrefix(context: Context, base: Context, prefix: String): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(prefix + name, mode)
    }

    @Test fun restoreReplacesAuditRowsBeforeDeletingReferencedFitSources() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "audit-replace-").toFile()
        val context = isolatedContext(base, root)
        val oldSourceSha = "a".repeat(64)
        try {
            CirqaDatabase(context).use { store ->
                val db = store.writableDatabase
                assertTrue(ImportAuditRecorder.recordRun(
                    db, "backup-run", 1_000L, 2_000L, null, "decoder-v2", "21.222.0", "COMPLETED", 2, 0, 0
                ))
                assertTrue(ImportAuditRecorder.recordFileError(db, "backup-run", null, "READ", 1_500L))
                assertTrue(ImportAuditRecorder.recordStatusEvent(
                    db, "backup-status", "cirqa-fit", "unknown", "READ", 1_500L, "decoder-v2", "21.222.0"
                ))
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup))
            try {
                CirqaDatabase(context).use { store ->
                    val db = store.writableDatabase
                    db.execSQL(
                        """INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version)
                           VALUES(?,1,?,1,'decoder-old','profile-old')""",
                        arrayOf(oldSourceSha, "verified_fit/$oldSourceSha.fit")
                    )
                    assertTrue(ImportAuditRecorder.recordRun(
                        db, "old-run", 3_000L, 4_000L, oldSourceSha, "decoder-old", "profile-old", "PARTIAL", 1, 0, 1
                    ))
                    assertTrue(ImportAuditRecorder.recordFileError(db, "old-run", oldSourceSha, "READ", 3_500L))
                    assertTrue(ImportAuditRecorder.recordStatusEvent(
                        db, "old-status", "cirqa-fit", "unknown", "READ", 3_500L, "decoder-old", "profile-old"
                    ))
                    db.execSQL(
                        "UPDATE observation_status_events SET source_sha256=? WHERE idempotency_key='old-status'",
                        arrayOf(oldSourceSha)
                    )
                }

                DatabaseBackup.restore(context, plan)
                CirqaDatabase(context).use { store ->
                    val db = store.readableDatabase
                    assertEquals(listOf("backup-run"), db.rawQuery(
                        "SELECT import_run_id FROM import_runs ORDER BY import_run_id", null
                    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } })
                    assertEquals(listOf("backup-run"), db.rawQuery(
                        "SELECT import_run_id FROM import_errors ORDER BY import_run_id", null
                    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } })
                    assertEquals(listOf("backup-status"), db.rawQuery(
                        "SELECT idempotency_key FROM observation_status_events ORDER BY idempotency_key", null
                    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } })
                    assertEquals(0, db.rawQuery(
                        "SELECT COUNT(*) FROM fit_sources WHERE source_sha256=?", arrayOf(oldSourceSha)
                    ).use { it.moveToFirst(); it.getInt(0) })
                    assertEquals(0, db.rawQuery("PRAGMA main.foreign_key_check", null).use {
                        var count = 0
                        while (it.moveToNext()) count++
                        count
                    })
                }
            } finally { plan.close() }
        } finally { root.deleteRecursively() }
    }

    @Test fun resetClearsAuditRowsBeforeDeletingReferencedFitSources() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "audit-reset-").toFile()
        val context = isolatedContext(base, root)
        val sourceSha = "b".repeat(64)
        try {
            CirqaDatabase(context).use { store ->
                val db = store.writableDatabase
                db.execSQL(
                    """INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version)
                       VALUES(?,1,?,1,'decoder','profile')""",
                    arrayOf(sourceSha, "verified_fit/$sourceSha.fit")
                )
                assertTrue(ImportAuditRecorder.recordRun(
                    db, "reset-run", 1_000L, 2_000L, sourceSha, "decoder", "profile", "FAILED", 0, 0, 1
                ))
                assertTrue(ImportAuditRecorder.recordFileError(db, "reset-run", sourceSha, "READ", 1_500L))
                assertTrue(ImportAuditRecorder.recordStatusEvent(
                    db, "reset-status", "cirqa-fit", "unknown", "READ", 1_500L, "decoder", "profile"
                ))
                db.execSQL(
                    "UPDATE observation_status_events SET source_sha256=? WHERE idempotency_key='reset-status'",
                    arrayOf(sourceSha)
                )
            }
            DatabaseBackup.reset(context)
            CirqaDatabase(context).use { store ->
                val db = store.readableDatabase
                listOf("import_runs", "import_errors", "observation_status_events", "fit_sources").forEach { table ->
                    assertEquals("$table is empty after reset", 0, db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
                        it.moveToFirst(); it.getInt(0)
                    })
                }
                assertEquals(0, db.rawQuery("PRAGMA main.foreign_key_check", null).use {
                    var count = 0
                    while (it.moveToNext()) count++
                    count
                })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun restoringVersionTenBackupTreatsMissingAuditEntriesAsEmpty() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "audit-v10-restore-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { store ->
                val db = store.writableDatabase
                assertTrue(ImportAuditRecorder.recordRun(
                    db, "current-run", 1_000L, 2_000L, null, "decoder-v2", "21.222.0", "FAILED", 0, 0, 1
                ))
                assertTrue(ImportAuditRecorder.recordFileError(db, "current-run", null, "READ", 1_500L))
                assertTrue(ImportAuditRecorder.recordStatusEvent(
                    db, "current-status", "cirqa-fit", "unknown", "READ", 1_500L, "decoder-v2", "21.222.0"
                ))
            }
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersionTenBackup()))
            try {
                assertEquals(10, plan.version)
                DatabaseBackup.restore(context, plan)
            } finally { plan.close() }
            CirqaDatabase(context).use { store ->
                val db = store.readableDatabase
                listOf("import_runs", "import_errors", "observation_status_events").forEach { table ->
                    assertEquals("$table is absent in v10", 0, db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
                        it.moveToFirst(); it.getInt(0)
                    })
                }
            }
        } finally { root.deleteRecursively() }
    }

    private fun isolatedContext(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int,
            factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int,
            factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
