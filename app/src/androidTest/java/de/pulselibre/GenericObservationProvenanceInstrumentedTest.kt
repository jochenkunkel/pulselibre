package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportRecognition.Feature
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** S2 integration: additive generic provenance schema/migration, cascade/retention/reset and old/new backups. */
@RunWith(AndroidJUnit4::class)
class GenericObservationProvenanceInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String = "s2-${System.nanoTime()}",
    ) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val names = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "${prefix}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private fun provenance(
        sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.HISTORY,
        quality: String? = "UNATTESTED",
    ) = GenericObservationProvenance(
        vendor = "acme-test",
        protocol = "acme-protocol-v2",
        decoderVersion = "decoder-9",
        sourceKind = sourceKind,
        qualityCode = quality,
        timeBasis = "DEVICE_CLOCK",
        schemaVersion = 1,
    )

    private fun record(
        sample: String,
        at: Long,
        device: String = "s2-device",
        metric: String = "heart_rate",
        value: Double = 72.0,
        unit: String = "bpm",
        prov: GenericObservationProvenance? = provenance(),
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sample, at + 100L, prov)

    private fun withContext(block: (Context, IsolatedContext) -> Unit) {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "s2-generic-prov-").toFile()
        val context = IsolatedContext(base, root)
        try { block(base, context) } finally {
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    private fun count(context: Context, table: String): Int =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }
        }

    private fun orphanProvenanceCount(context: Context): Int =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT COUNT(*) FROM generic_observation_provenance g
                   LEFT JOIN observations o ON o.device_id = g.device_id AND o.metric = g.metric
                     AND o.measured_at_ms = g.measured_at_ms AND o.sample_id = g.sample_id
                   WHERE o.device_id IS NULL""", null
            ).use { it.moveToFirst(); it.getInt(0) }
        }

    @Test fun additiveSchemaMigrationCreatesTableIdempotentlyWithoutBackfillOrVersionChange() = withContext { _, context ->
        val fitSha = "a".repeat(64)
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val db = database.writableDatabase
            // Simulate an old schema-12 state with existing canonical + FIT rows and no generic table.
            db.execSQL("""INSERT INTO fit_sources
                (source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                VALUES(?, 10, ?, 500, 'dec-1', 'profile-1')""", arrayOf(fitSha, "verified_fit/$fitSha.fit"))
            db.execSQL("""INSERT INTO observations
                (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                VALUES('legacy-device', 'heart_rate', 1000, 70.0, 'bpm', 'fit-sample', 1100)""")
            db.execSQL("""INSERT INTO fit_observation_provenance
                (sample_id, device_id, metric, measured_at_ms, source_sha256, record_ordinal,
                 global_message_number, field_number, quality, decoder_version)
                VALUES('fit-sample', 'legacy-device', 'heart_rate', 1000, ?, 1, 20, 3, 'PROFILE_VALID', 'dec-1')""",
                arrayOf(fitSha))
            db.execSQL("DROP TABLE generic_observation_provenance")
            assertEquals(12, db.version)
        }
        repeat(2) {
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                assertEquals("additive table keeps schema version 12 for old-build compatibility", 12, db.version)
                val exists = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                ).use { it.moveToFirst() }
                assertTrue("onOpen migration restores additive generic provenance table", exists)
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) })
                assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM fit_observation_provenance", null).use { it.moveToFirst(); it.getInt(0) })
                assertEquals("no provenance is backfilled/invented for existing rows", 0,
                    db.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null).use { it.moveToFirst(); it.getInt(0) })
                assertTrue(db.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
            }
        }
        val report = DatabaseCanonicalObservationStore(context).appendAtomic(
            listOf(record("new-s2", 2_000L, device = "legacy-device"))
        )
        assertTrue(report.committed && report.persistedCount == 1)
        assertEquals(1, count(context, "generic_observation_provenance"))
    }

    @Test fun foreignKeyCascadeSleepRetentionRollupAndResetLeaveNoOrphanProvenance() = withContext { _, context ->
        val zone = ZoneOffset.UTC
        val oldDay = Instant.parse("2026-12-20T08:00:00Z").toEpochMilli()
        val now = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
        val store = DatabaseCanonicalObservationStore(context)
        val oldHeart = record("old-heart", oldDay, value = 71.0)
        val oldSleep = record("old-sleep", oldDay, metric = "sleep_level", value = 2.0, unit = "profile_code")
        val step = record("step-record", now - 60_000L, metric = "steps", value = 120.0, unit = "count")
        assertTrue(store.appendAtomic(listOf(oldHeart, oldSleep, step)).committed)
        assertEquals(3, count(context, "generic_observation_provenance"))

        CirqaDatabase(context).use { database ->
            val db = database.writableDatabase
            assertEquals(1, db.delete("observations", "device_id=? AND metric=? AND measured_at_ms=? AND sample_id=?",
                arrayOf("s2-device", "heart_rate", oldDay.toString(), "old-heart")))
            assertEquals("FK cascade removes provenance with deleted observation", 2,
                db.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null).use { it.moveToFirst(); it.getInt(0) })

            // Rollups/aggregation create aggregate rows without raw provenance rows and keep raw provenance untouched.
            assertTrue(store.appendAtomic(listOf(oldHeart)).committed)
            assertEquals("direct SQL rollup update", 1, ObservationRollups.update(db, zone, now))
            val rollupCount = db.rawQuery("SELECT COUNT(*) FROM observation_rollups", null).use { it.moveToFirst(); it.getInt(0) }
            assertTrue("rollup rows exist", rollupCount > 0)
            assertEquals("aggregate creation does not invent provenance rows", 1,
                db.rawQuery("""SELECT COUNT(*) FROM generic_observation_provenance
                    WHERE sample_id = 'old-heart'""", null).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(3, db.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null).use { it.moveToFirst(); it.getInt(0) })

            // Sleep-phase retention deletes the old sleep observation; provenance follows by FK cascade.
            assertTrue(SleepPhaseRetention.apply(db, zone, now, days = 1) >= 1L)
            assertEquals("sleep retention cascades provenance", 2,
                db.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(0, db.rawQuery("""SELECT COUNT(*) FROM generic_observation_provenance
                WHERE sample_id = 'old-sleep'""", null).use { it.moveToFirst(); it.getInt(0) })
        }
        assertEquals(0, orphanProvenanceCount(context))

        DatabaseBackup.reset(context)
        assertEquals(0, count(context, "observations"))
        assertEquals(0, count(context, "generic_observation_provenance"))
        assertEquals(0, orphanProvenanceCount(context))
    }

    private fun seedModel(context: Context) {
        val learner = SportRecognition.Learner()
        for (i in 0 until 3) {
            val vector = SportRecognition.Vector()
                .put(Feature.LOG_DURATION, 4.0)
                .put(Feature.STEP_RATE, 100.0 + i * 0.6)
                .put(Feature.SPEED_MEDIAN, 1.3 + i * 0.03)
                .put(Feature.HR_ABOVE_REST, 30.0)
                .put(Feature.MOVING_FRACTION, 0.9)
            learner.confirm("s2-held-$i", 2, vector)
        }
        val model = File(context.noBackupFilesDir, "sport_model_v5.bin")
        SportRecognition.save(model.toPath(), learner)
    }

    private fun downgradeToVersion20(archive: ByteArray): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val metadata = manifest.getJSONObject("entries")
        val removed = "canonical_generic_observation_provenance.jsonl"
        metadata.remove(removed)
        manifest.put("version", 20).put("entries", metadata)
        entries.remove(removed)
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    @Test fun backupRestorePreservesGenericProvenanceAndVersion20BackupRestoresUnattributed() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s2-backup-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s2-backup-tgt-").toFile()
        val oldTargetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s2-backup-old-").toFile()
        val source = IsolatedContext(base, sourceRoot)
        val target = IsolatedContext(base, targetRoot)
        val oldTarget = IsolatedContext(base, oldTargetRoot)
        try {
            // Clear the process-global cached sport learner so this isolated context's model file is authoritative
            // during backup, independent of instrumentation test order.
            SportRecognizer.restoreModelBytes(source, null)
            assertTrue(source.getSharedPreferences("local_personal_profile", Context.MODE_PRIVATE).edit()
                .putString("display_name", "S2 Provenance Profil").commit())
            seedModel(source)
            val modelBytes = File(source.noBackupFilesDir, "sport_model_v5.bin").readBytes()
            val withProv = record("with-prov", 10_000L, prov = provenance(GenericObservationSourceKind.HISTORY))
            val withoutProv = record("without-prov", 20_000L, metric = "steps", value = 55.0, unit = "count", prov = null)
            assertTrue(DatabaseCanonicalObservationStore(source).appendAtomic(listOf(withProv, withoutProv)).committed)

            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                assertEquals(1L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            val query = HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(30_000L), limit = 100)
            val restored = HistoricalObservationRepository(target).read(query).observations.associateBy { it.sampleId }
            assertEquals(setOf("with-prov", "without-prov"), restored.keys)
            val generic = restored.getValue("with-prov")
            assertEquals(HistoricalObservationSource.GENERIC, generic.source)
            assertNull("generic provenance must not be exposed as FIT provenance", generic.provenance)
            assertEquals(provenance(GenericObservationSourceKind.HISTORY), generic.genericProvenance)
            assertNull(restored.getValue("without-prov").genericProvenance)
            assertEquals(HistoricalObservationSource.UNATTRIBUTED, restored.getValue("without-prov").source)
            assertEquals("S2 Provenance Profil",
                target.getSharedPreferences("local_personal_profile", Context.MODE_PRIVATE)
                    .getString("display_name", null))
            assertTrue(File(target.noBackupFilesDir, "sport_model_v5.bin").readBytes().contentEquals(modelBytes))

            // Simulated old v20 archive (no generic entry): restores old data as UNATTRIBUTED, preserves config/model.
            val oldArchive = downgradeToVersion20(archive)
            DatabaseBackup.prepareRestore(oldTarget, ByteArrayInputStream(oldArchive)).use { plan ->
                assertEquals(20, plan.version)
                assertEquals(0L, plan.genericProvenance)
                DatabaseBackup.restore(oldTarget, plan)
            }
            val oldRestored = HistoricalObservationRepository(oldTarget).read(query).observations.associateBy { it.sampleId }
            assertEquals(setOf("with-prov", "without-prov"), oldRestored.keys)
            assertTrue(oldRestored.values.all {
                it.source == HistoricalObservationSource.UNATTRIBUTED && it.provenance == null && it.genericProvenance == null
            })
            assertEquals(0, count(oldTarget, "generic_observation_provenance"))
            assertEquals("S2 Provenance Profil",
                oldTarget.getSharedPreferences("local_personal_profile", Context.MODE_PRIVATE)
                    .getString("display_name", null))
            assertTrue(File(oldTarget.noBackupFilesDir, "sport_model_v5.bin").readBytes().contentEquals(modelBytes))
        } finally {
            SportRecognizer.restoreModelBytes(source, null)
            SportRecognizer.restoreModelBytes(target, null)
            SportRecognizer.restoreModelBytes(oldTarget, null)
            source.clearPrefs(); target.clearPrefs(); oldTarget.clearPrefs()
            sourceRoot.deleteRecursively(); targetRoot.deleteRecursively(); oldTargetRoot.deleteRecursively()
        }
    }

    private fun rewriteZip(archive: ByteArray, block: (LinkedHashMap<String, ByteArray>) -> Unit): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        block(entries)
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    @Test fun backupWithOrphanGenericProvenanceIsRejectedBeforeRestore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "s2-backup-orphan-").toFile()
        val context = IsolatedContext(base, root)
        try {
            assertTrue(DatabaseCanonicalObservationStore(context).appendAtomic(
                listOf(record("existing", 5_000L))
            ).committed)
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val entryName = "canonical_generic_observation_provenance.jsonl"
            val badLine = """{"device_id":"s2-device","metric":"heart_rate","measured_at_ms":9999,"sample_id":"missing","vendor":"acme-test","protocol":"acme-protocol-v2","decoder_version":"decoder-9","source_kind":"HISTORY","quality_code":"UNATTESTED","time_basis":"DEVICE_CLOCK","schema_version":1}"""
            val corrupted = rewriteZip(archive) { entries ->
                val old = entries.getValue(entryName).toString(Charsets.UTF_8).trim().lines().filter { it.isNotBlank() }
                val lines = old + badLine
                val bytes = (lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
                entries[entryName] = bytes
                val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                manifest.getJSONObject("entries").put(entryName, JSONObject()
                    .put("records", lines.size).put("bytes", bytes.size).put("sha256", digest))
                entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
            }
            try {
                DatabaseBackup.prepareRestore(context, ByteArrayInputStream(corrupted)).use {
                    throw AssertionError("orphan generic provenance must be rejected before restore confirmation")
                }
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("Generische Provenienz verweist auf fehlende kanonische Beobachtung"))
            }
            assertEquals("rejected backup must not mutate stored rows", 1, count(context, "generic_observation_provenance"))
        } finally {
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test fun unknownProtocolRoundTripsAsNullThroughStoreRepositoryAndBackupWithoutInventingMetadata() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q3-unknown-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q3-unknown-tgt-").toFile()
        val source = IsolatedContext(base, sourceRoot, "q3-${System.nanoTime()}")
        val target = IsolatedContext(base, targetRoot, "q3t-${System.nanoTime()}")
        try {
            val unknown = provenance(GenericObservationSourceKind.HISTORY, quality = null).copy(protocol = null)
            val item = record("unknown-protocol", 10_000L, prov = unknown)
            val store = DatabaseCanonicalObservationStore(source)
            val first = store.appendAtomic(listOf(item))
            assertTrue(first.committed)
            assertEquals(1, first.persistedCount)
            CirqaDatabase(source).use { database ->
                database.readableDatabase.rawQuery(
                    """SELECT protocol IS NULL, vendor, decoder_version, source_kind, quality_code, time_basis
                       FROM generic_observation_provenance WHERE sample_id='unknown-protocol'""", null
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(1, c.getInt(0))
                    assertEquals("acme-test", c.getString(1))
                    assertEquals("decoder-9", c.getString(2))
                    assertEquals("HISTORY", c.getString(3))
                    assertTrue(c.isNull(4))
                    assertEquals("DEVICE_CLOCK", c.getString(5))
                }
            }
            val duplicate = store.appendAtomic(listOf(item.copy()))
            assertTrue(duplicate.committed)
            assertEquals(1, duplicate.identicalDuplicateCount)
            val conflict = store.appendAtomic(listOf(item.copy(provenance = unknown.copy(protocol = "later-known"))))
            assertFalse(conflict.committed)
            assertEquals(1, conflict.conflictCount)
            val reading = HistoricalObservationRepository(source).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(20_000L), limit = 100)
            ).observations.single()
            assertEquals(HistoricalObservationSource.GENERIC, reading.source)
            assertNull(reading.provenance)
            assertEquals(unknown, reading.genericProvenance)

            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(1L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            val restored = HistoricalObservationRepository(target).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(20_000L), limit = 100)
            ).observations.single()
            assertEquals(HistoricalObservationSource.GENERIC, restored.source)
            assertEquals(unknown, restored.genericProvenance)
            assertNull(restored.genericProvenance!!.protocol)
            assertEquals(1, count(target, "generic_observation_provenance"))
        } finally {
            source.clearPrefs(); target.clearPrefs()
            sourceRoot.deleteRecursively(); targetRoot.deleteRecursively()
        }
    }



    // Extracted verbatim from the real Welle-13C debug build (commit 79045c88, app-debug.apk SHA-256
    // bf17e6965e3270c22b7c533d6f4955c1d8ec2df8ad16b8297ef07a1a44f8cc29, classes14.dex string constant).
    private val wave13cLegacyProvenanceTableDdl = """CREATE TABLE generic_observation_provenance (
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

    /** Replace the additive table with the exact Welle-13C schema (protocol NOT NULL, older checks). */
    private fun installWave13cProvenanceTable(context: Context, filled: Boolean) {
        CirqaDatabase(context).use { database ->
            val db = database.writableDatabase
            db.execSQL("DROP INDEX IF EXISTS generic_provenance_by_vendor_protocol")
            db.execSQL("DROP TABLE generic_observation_provenance")
            db.execSQL(wave13cLegacyProvenanceTableDdl)
            db.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
            if (filled) {
                db.execSQL("""INSERT INTO observations
                    (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                    VALUES('welle13c-device', 'heart_rate', 1000, 70.0, 'bpm', 'legacy-1', 1100)""")
                db.execSQL("""INSERT INTO generic_observation_provenance
                    (device_id, metric, measured_at_ms, sample_id, vendor, protocol,
                     decoder_version, source_kind, quality_code, time_basis, schema_version)
                    VALUES('welle13c-device', 'heart_rate', 1000, 'legacy-1', 'acme', 'old-proto',
                     'dec-1', 'HISTORY', 'UNATTESTED', 'DEVICE_CLOCK', 1)""")
            }
        }
    }

    private data class RawLegacyState(val tableSql: String?, val rowCount: Int, val protocol: String?)

    private fun readLegacyStateRaw(context: Context): RawLegacyState {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val sql = raw.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            val (count, protocol) = raw.rawQuery(
                "SELECT COUNT(*), MAX(protocol) FROM generic_observation_provenance", null
            ).use { c -> c.moveToFirst(); c.getInt(0) to if (c.isNull(1)) null else c.getString(1) }
            return RawLegacyState(sql, count, protocol)
        } finally { raw.close() }
    }

    private fun expectFailure(block: () -> Unit): Throwable {
        try { block() } catch (failure: Throwable) { return failure }
        throw AssertionError("expected fail-closed exception")
    }

    private fun assertCompatibilityFailure(failure: Throwable) {
        val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue(messages, messages.contains("incompatible schema"))
    }

    @Test fun welle13cEmptyLegacyProvenanceTableIsRejectedFailClosedWithoutMutation() = withContext { _, context ->
        installWave13cProvenanceTable(context, filled = false)
        val before = readLegacyStateRaw(context)
        assertTrue(before.tableSql!!.contains("protocol TEXT NOT NULL"))
        assertEquals(0, before.rowCount)
        assertCompatibilityFailure(expectFailure { CirqaDatabase(context).use { it.readableDatabase } })
        assertCompatibilityFailure(expectFailure {
            CirqaDatabaseEventLineStore(context).use { it.appendLine("{}") }
        })
        assertCompatibilityFailure(expectFailure { CirqaDashboardReader(context).read() })
        assertCompatibilityFailure(expectFailure { DatabaseBackup.write(context, ByteArrayOutputStream()) })
        val after = readLegacyStateRaw(context)
        assertEquals("empty legacy schema must stay untouched (no silent recreate/migration)", before, after)
    }

    @Test fun welle13cFilledLegacyProvenanceTableIsKeptIntactWhenRecorderDashboardAndRestoreFailClosed() = withContext { base, context ->
        installWave13cProvenanceTable(context, filled = true)
        val before = readLegacyStateRaw(context)
        assertEquals(1, before.rowCount)
        assertEquals("old-proto", before.protocol)
        assertTrue(before.tableSql!!.contains("protocol TEXT NOT NULL"))

        // Recorder, dashboard, repository and backup all share the helper-open validation and fail closed.
        assertCompatibilityFailure(expectFailure { CirqaDatabaseEventLineStore(context).use { it.appendLine("{}") } })
        assertCompatibilityFailure(expectFailure { CirqaDashboardReader(context).read() })
        assertCompatibilityFailure(expectFailure {
            HistoricalObservationRepository(context).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000L))
            )
        })
        assertCompatibilityFailure(expectFailure { DatabaseBackup.write(context, ByteArrayOutputStream()) })

        // A valid current backup into a fresh target restores; restoring it over the old table must not mutate it.
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q0-source-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q0-target-").toFile()
        val source = IsolatedContext(base, sourceRoot, "q0s-${System.nanoTime()}")
        val target = IsolatedContext(base, targetRoot, "q0t-${System.nanoTime()}")
        try {
            assertTrue(DatabaseCanonicalObservationStore(source).appendAtomic(
                listOf(record("valid-source", 20_000L, device = "source-device"))
            ).committed)
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                DatabaseBackup.restore(target, plan)
            }
            assertEquals(1, count(target, "generic_observation_provenance"))

            installWave13cProvenanceTable(target, filled = true)
            val targetBefore = readLegacyStateRaw(target)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertCompatibilityFailure(expectFailure { DatabaseBackup.restore(target, plan) })
            }
            assertEquals("failed restore must not mutate legacy provenance rows/schema", targetBefore, readLegacyStateRaw(target))
        } finally {
            source.clearPrefs(); target.clearPrefs()
            sourceRoot.deleteRecursively(); targetRoot.deleteRecursively()
        }
        assertEquals("failed recorder/dashboard/backup opens must not delete old provenance", before, readLegacyStateRaw(context))
        // The legacy observation row (without provenance lookup) is still present as raw data.
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            raw.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='legacy-1'", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0))
            }
        } finally { raw.close() }
    }

    @Test fun backupV21WithNullProtocolIsCurrentParseableButLegacyParserCoercesNullToLiteral() = withContext { _, context ->
        val unknown = provenance(GenericObservationSourceKind.HISTORY, quality = null).copy(protocol = null)
        val item = record("null-protocol-line", 30_000L, prov = unknown)
        val store = DatabaseCanonicalObservationStore(context)
        assertTrue(store.appendAtomic(listOf(item)).committed)
        val codec = de.pulselibre.backup.BackupCoreJsonLinesCodec()
        val line = codec.encodeGenericProvenance(StoredGenericObservationProvenance(
            deviceId = item.deviceId, metric = item.metric, measuredAtEpochMillis = item.measuredAtEpochMillis,
            sampleId = item.sampleId, provenance = unknown,
        ))
        assertTrue("current encoder must keep unknown protocol explicitly null", line.contains("\"protocol\":null"))
        val parsed = codec.parseGenericProvenance(line)
        assertNull(parsed.provenance.protocol)
        // Welle 13C (commit 5560f8a3) parsed protocol with item.getString("protocol"). Android's org.json
        // coerces JSONObject.NULL to the string "null" instead of failing: the legacy parser would silently restore
        // that invented literal as protocol metadata (and old schema accepts non-empty "null").
        val legacyProtocol = JSONObject(line).getString("protocol")
        assertEquals("null", legacyProtocol)
        assertTrue(legacyProtocol.isNotBlank())
        val legacyParsed = GenericObservationProvenance(
            vendor = JSONObject(line).getString("vendor"),
            protocol = legacyProtocol,
            decoderVersion = JSONObject(line).getString("decoder_version"),
            sourceKind = GenericObservationSourceKind.HISTORY,
            qualityCode = null,
            timeBasis = JSONObject(line).getString("time_basis"),
            schemaVersion = 1,
        )
        assertEquals("null", legacyParsed.protocol)
        assertTrue("legacy parse would accept the invented literal protocol",
            StoredGenericObservationProvenance(item.deviceId, item.metric, item.measuredAtEpochMillis,
                item.sampleId, legacyParsed).isValid())
        // The archive version is still 21, so old builds cannot reject this archive by version before line parsing.
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use { plan ->
            assertEquals(21, plan.version)
            assertEquals(1L, plan.genericProvenance)
        }
        val manifest = java.util.zip.ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            var found: JSONObject? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "manifest.json") {
                    found = JSONObject(zip.readBytes().toString(Charsets.UTF_8)); break
                }
            }
            requireNotNull(found)
        }
        assertEquals(21, manifest.getInt("version"))
    }

    @Test fun concurrentFreshHelperOpensCreateOneValidSchemaOnFirstObservationWriteGate() = withContext { _, context ->
        // Create the base schema once, then drop only the additive table as in an old schema-12 DB.
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DROP TABLE generic_observation_provenance") }
        // Four helpers race through onOpen under the shared fair write gate to re-create the additive table.
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        try {
            val tasks = (1..4).map {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        CirqaDatabase(context).use { db ->
                            val dbh = db.readableDatabase
                            val exists = dbh.rawQuery(
                                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                            ).use { c -> c.moveToFirst() }
                            assertTrue(exists)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        failWith(failure.get())
        assertTrue(DatabaseCanonicalObservationStore(context).appendAtomic(
            listOf(record("concurrent-fresh", 40_000L))
        ).committed)
        assertEquals(1, count(context, "generic_observation_provenance"))
    }

    private fun failWith(failure: Throwable?) {
        if (failure != null) throw AssertionError("concurrent helper open failed", failure)
    }
}
