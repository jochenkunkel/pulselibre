package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CirqaStorageMigrationTest {
    @Test fun version10SchemaUpgradesTo11WithImmutableRawFieldTable() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-schema-v10-v11-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.writableDatabase }
            SQLiteDatabase.openDatabase(
                context.getDatabasePath("cirqa_measurements.db").path, null, SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
                db.execSQL("DROP TABLE fit_generation_fields")
                db.execSQL("ALTER TABLE fit_decoder_generations DROP COLUMN decoded_field_count")
                db.version = 10
            }
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals(12, db.version)
                assertTrue("additive generic provenance table is created during upgrade/open", db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'",
                    null
                ).use { it.moveToFirst() })
                assertTrue(db.rawQuery(
                    "SELECT 1 FROM pragma_table_info('fit_decoder_generations') WHERE name='decoded_field_count'",
                    null
                ).use { it.moveToFirst() })
                assertTrue(db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='fit_generation_fields'",
                    null
                ).use { it.moveToFirst() })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** #144: the legacy store is renamed only after a verified copy; data stays readable from the canonical store. */
    @Test fun legacyStoreIsRetiredOnlyAfterVerifiedCopy() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-legacy-retire-").toFile()
        val context = isolatedContext(base, root)
        try {
            LocalReadingStore(context).use { it.commitBatch("device", listOf(RawExportRecord("device", "heart_rate", 5_000, 65.0, "bpm", "r1"))) }
            CirqaDatabase(context).use { database ->
                assertTrue(database.retireLegacyStoreIfVerified())
                assertTrue(!context.getDatabasePath(LegacyStoreRetirement.NAME).exists())
                assertTrue(root.walkTopDown().any { LegacyStoreRetirement.retiredAt(it.name) != null })
                assertEquals(1L, database.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getLong(0) })
                // a fresh empty legacy file afterwards neither fails the copy check nor gets retired again
                database.ensureHistoricalStoreCopied()
                assertTrue(!database.retireLegacyStoreIfVerified())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalSchemaV8DowngradeThenUpgradeKeepsCandidateTableAndRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-schema-v8-reupgrade-").toFile()
        val context = isolatedContext(base, root)
        val sourceSha = "b".repeat(64)
        val sampleId = "retry-safe-review-candidate"
        try {
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                db.execSQL(
                    """INSERT INTO fit_sources
                       (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                       VALUES(?, 12, 'synthetic/retry.fit', 1000, '1', 'test')""",
                    arrayOf(sourceSha)
                )
                db.execSQL(
                    """INSERT INTO fit_review_candidates
                       (sample_id, device_id, metric, measured_at_ms, value, unit, source_sha256,
                        record_ordinal, global_message_number, field_number, quality, timestamp_origin,
                        decoder_version)
                       VALUES(?, 'synthetic', 'spo2', NULL, 97, 'percent', ?, 1, 269, 0,
                              'UNTRUSTED_PROFILE_CANDIDATE', 'UNKNOWN', '1')""",
                    arrayOf(sampleId, sourceSha)
                )
                db.version = 7
            }

            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals(12, db.version)
                assertEquals(13, db.rawQuery("PRAGMA table_info(fit_review_candidates)", null).use { rows ->
                    var count = 0
                    while (rows.moveToNext()) count++
                    count
                })
                db.rawQuery(
                    """SELECT measured_at_ms, value, quality, source_sha256
                       FROM fit_review_candidates WHERE sample_id = ?""",
                    arrayOf(sampleId)
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertTrue(rows.isNull(0))
                    assertEquals(97.0, rows.getDouble(1), 0.0)
                    assertEquals("UNTRUSTED_PROFILE_CANDIDATE", rows.getString(2))
                    assertEquals(sourceSha, rows.getString(3))
                    assertTrue(!rows.moveToNext())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalSchemaV7UpgradePreservesGenerationTablesAndAddsReviewCandidates() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-schema-v7-upgrade-").toFile()
        val context = isolatedContext(base, root)
        val event = """{"schema":1,"type":"reading","received_at_utc":"2026-11-22T08:00:00Z","service":6,"bpm":72}"""
        try {
            CirqaDatabase(context).use { database ->
                assertTrue(database.insertLine(event))
                val db = database.writableDatabase
                val generationTablesBefore = db.rawQuery(
                    """SELECT COUNT(*) FROM sqlite_master WHERE type = 'table'
                       AND name IN ('fit_decoder_generations', 'fit_generation_observations',
                                    'fit_active_generations')""",
                    null
                ).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(3, generationTablesBefore)
                db.execSQL("DROP TABLE fit_review_candidates")
                db.version = 7
            }

            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals(12, db.version)
                assertEquals(listOf(event), database.allLines())
                assertEquals(3, db.rawQuery(
                    """SELECT COUNT(*) FROM sqlite_master WHERE type = 'table'
                       AND name IN ('fit_decoder_generations', 'fit_generation_observations',
                                    'fit_active_generations')""",
                    null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'fit_review_candidates'",
                    null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalSchemaV3UpgradeAddsMetadataWithoutChangingExistingFitSources() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-metadata-upgrade-").toFile()
        val context = isolatedContext(base, root)
        val sha = "a".repeat(64)
        try {
            SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("cirqa_measurements.db"), null).use { db ->
                db.execSQL("CREATE TABLE fit_sources(source_sha256 TEXT PRIMARY KEY NOT NULL)")
                db.execSQL("INSERT INTO fit_sources(source_sha256) VALUES(?)", arrayOf(sha))
                db.version = 3
            }
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM fit_sources WHERE source_sha256 = ?", arrayOf(sha))
                    .use { it.moveToFirst(); it.getInt(0) })
                db.execSQL(
                    """INSERT INTO fit_device_metadata
                       (source_sha256, record_ordinal, observed_at_ms, software_version)
                       VALUES(?, 1, 1234, 12.34)""",
                    arrayOf(sha)
                )
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM fit_device_metadata", null)
                    .use { it.moveToFirst(); it.getInt(0) })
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

    @Test fun canonicalSchemaV4UpgradeAddsRawMetadataIndexWithoutChangingExistingRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-schema-v5-upgrade-").toFile()
        val context = isolatedContext(base, root)
        val event = """{"schema":1,"type":"reading","received_at_utc":"2026-11-18T08:00:00Z","service":6,"bpm":70}"""
        try {
            CirqaDatabase(context).use { database ->
                assertTrue(database.insertLine(event))
                val db = database.writableDatabase
                db.execSQL("DROP TABLE raw_device_metadata")
                db.execSQL("DROP TABLE fit_unmapped_fields")
                db.execSQL("DROP TABLE fit_active_generations")
                db.execSQL("DROP TABLE fit_generation_observations")
                db.execSQL("DROP TABLE fit_decoder_generations")
                db.version = 4
            }
            CirqaDatabase(context).use { database ->
                assertEquals(listOf(event), database.allLines())
                assertTrue(database.rawDeviceMetadata().isEmpty())
                assertEquals(12, database.writableDatabase.version)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalSchemaV2UpgradePreservesEventsAndAddsNormalizedTables() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-schema-upgrade-").toFile()
        val context = isolatedContext(base, root)
        val event = """{"schema":1,"type":"reading","received_at_utc":"2026-11-17T08:00:00Z","service":6,"bpm":71}"""
        try {
            val path = context.getDatabasePath("cirqa_measurements.db")
            SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
                db.execSQL("""CREATE TABLE events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, line_sha256 TEXT NOT NULL UNIQUE,
                    received_at_utc TEXT NOT NULL, dashboard_time TEXT, kind TEXT NOT NULL,
                    service INTEGER, payload_json TEXT NOT NULL
                )""")
                db.execSQL("CREATE INDEX events_service_time ON events(service, received_at_utc)")
                db.execSQL("CREATE INDEX events_dashboard_time ON events(service, dashboard_time DESC, id ASC) WHERE kind = 'reading'")
                db.execSQL("CREATE INDEX events_kind_time ON events(kind, received_at_utc)")
                db.execSQL(
                    "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES('hash', '2026-11-17T08:00:00Z', '2026-11-17T08:00:00Z', 'reading', 6, ?)",
                    arrayOf(event)
                )
                db.version = 2
            }
            CirqaDatabase(context).use { database ->
                assertEquals(listOf(event), database.readingLines())
                assertEquals(0, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(0, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM storage_migrations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun conflictingCanonicalKeyRollsBackAndKeepsHistoricalSource() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-storage-conflict-").toFile()
        val context = isolatedContext(base, root)
        val sourceRow = RawExportRecord("device", "heart_rate", 5_000, 65.0, "bpm", "same-key")
        val conflictingRow = sourceRow.copy(value = 66.0)
        try {
            LocalReadingStore(context).use { it.commitBatch("device", listOf(sourceRow)) }
            CirqaDatabase(context).use { database ->
                database.writableDatabase.execSQL(
                    """INSERT INTO observations
                       (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?)""",
                    arrayOf<Any?>(
                        conflictingRow.deviceId, conflictingRow.metric, conflictingRow.measuredAtEpochMillis,
                        conflictingRow.value, conflictingRow.unit, conflictingRow.sampleId,
                        conflictingRow.receivedAtEpochMillis
                    )
                )
                try {
                    database.ensureHistoricalStoreCopied()
                    throw AssertionError("Expected conflicting row to fail closed")
                } catch (_: IllegalStateException) { }
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE sample_id = 'same-key'", null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(66.0, database.readableDatabase.rawQuery(
                    "SELECT value FROM observations WHERE sample_id = 'same-key'", null
                ).use { it.moveToFirst(); it.getDouble(0) }, 0.0)
            }
            LocalReadingStore(context).use {
                assertEquals(listOf(sourceRow), it.readWindow(ExportWindow(0, 10_000)))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun historicalStoreIsCopiedAndVerifiedWithoutDeletingSourceRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "cirqa-storage-migration-").toFile()
        val context = isolatedContext(base, root)
        val sha = "d".repeat(64)
        val reading = RawExportRecord(
            deviceId = "cirqa-fit",
            metric = "heart_rate",
            measuredAtEpochMillis = 8_000,
            value = 68.0,
            unit = "bpm",
            sampleId = "migration-sample",
            receivedAtEpochMillis = 9_000
        )
        try {
            LocalReadingStore(context).use { store ->
                store.commitBatch("cirqa-fit", listOf(reading))
                store.writableDatabase.execSQL(
                    """INSERT INTO fit_sources
                       (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                       VALUES(?, 128, ?, 9000, '1', '21.222.0')""",
                    arrayOf(sha, "verified_fit/$sha.fit")
                )
                store.writableDatabase.execSQL(
                    """INSERT INTO fit_observation_provenance
                       (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                        global_message_number, field_number, quality, decoder_version)
                       VALUES('migration-sample', 'cirqa-fit', 'heart_rate', 8000, ?, 1, 20, 3,
                              'PROFILE_VALID', '1')""",
                    arrayOf(sha)
                )
            }

            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.readableDatabase
                assertEquals(1, db.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE device_id = 'cirqa-fit' AND sample_id = 'migration-sample'",
                    null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery(
                    "SELECT COUNT(*) FROM fit_sources WHERE source_sha256 = ?", arrayOf(sha)
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery(
                    "SELECT COUNT(*) FROM fit_observation_provenance WHERE sample_id = 'migration-sample'", null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(0, db.rawQuery("PRAGMA foreign_key_check", null).use {
                    var violations = 0
                    while (it.moveToNext()) violations++
                    violations
                })
            }

            // Reopening retries the copy and must not duplicate or mutate rows.
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
            val laterReading = reading.copy(
                metric = "spo2",
                measuredAtEpochMillis = 8_500,
                value = 97.0,
                unit = "%",
                sampleId = "later-sample"
            )
            LocalReadingStore(context).use { it.commitBatch("cirqa-fit", listOf(laterReading)) }
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                assertEquals(2, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
            LocalReadingStore(context).use { store ->
                assertEquals(listOf(reading, laterReading), store.readWindow(ExportWindow(0, 10_000)))
                assertEquals(1, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM fit_sources", null).use {
                    it.moveToFirst(); it.getInt(0)
                })
            }
            assertTrue(context.getDatabasePath("pulslibre_readings.db").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun isolatedContext(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getFilesDir(): File = File(root, "files").also { it.mkdirs() }
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?
        ): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
