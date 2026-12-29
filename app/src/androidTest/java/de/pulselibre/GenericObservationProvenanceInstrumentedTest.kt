package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportRecognition.Feature
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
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
    private class FailingDiagnosticPreferences(
        private val delegate: SharedPreferences,
        private val mode: () -> String?,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit(), mode)

        private class FailingEditor(
            private val delegate: SharedPreferences.Editor,
            private val mode: () -> String?,
        ) : SharedPreferences.Editor by delegate {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                delegate.putString(key, value); return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                delegate.putStringSet(key, values); return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                delegate.putInt(key, value); return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                delegate.putLong(key, value); return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                delegate.putFloat(key, value); return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                delegate.putBoolean(key, value); return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                delegate.remove(key); return this
            }
            override fun clear(): SharedPreferences.Editor {
                delegate.clear(); return this
            }
            override fun commit(): Boolean = when (mode()) {
                "false" -> false
                "throw" -> throw IllegalStateException("synthetic diagnostic commit exception")
                else -> delegate.commit()
            }
            override fun apply() = when (mode()) {
                "false" -> Unit
                "throw" -> throw IllegalStateException("synthetic diagnostic apply exception")
                else -> delegate.apply()
            }
        }
    }

    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String = "s2-${System.nanoTime()}",
    ) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val names = LinkedHashSet<String>()
        @Volatile var diagnosticCommitMode: String? = null
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val diskName = "${prefix}_$name"
            names += diskName
            val backing = base.getSharedPreferences(diskName, mode)
            return if (name == "generic_provenance_migration_diagnostics") {
                FailingDiagnosticPreferences(backing) { diagnosticCommitMode }
            } else backing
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
        val report = DatabaseCanonicalObservationStore(context).use { it.appendAtomic(
            listOf(record("new-s2", 2_000L, device = "legacy-device"))
        ) }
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
        val removed = listOf("canonical_generic_observation_provenance.jsonl", "activity_database.jsonl")
        removed.forEach { metadata.remove(it); entries.remove(it) }
        manifest.put("version", 20).put("entries", metadata)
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
            assertTrue(DatabaseCanonicalObservationStore(source).use { it.appendAtomic(listOf(withProv, withoutProv)) }.committed)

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
            assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(
                listOf(record("existing", 5_000L))
            ) }.committed)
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

    private data class LegacyRow(
        val device: String,
        val metric: String,
        val at: Long,
        val sample: String,
        val value: Double,
        val unit: String,
        val receivedAt: Long?,
        val vendor: String?,
        val protocol: String,
        val decoder: String?,
        val sourceKind: String,
        val quality: String?,
        val timeBasis: String?,
        val schemaVersion: Int,
    )

    private fun installWave13cRows(context: Context, rows: List<LegacyRow>) {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        if (!File(path).exists()) CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            helper.writableDatabase
        }
        val db = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.execSQL("DROP INDEX IF EXISTS generic_provenance_by_vendor_protocol")
            db.execSQL("DROP TABLE generic_observation_provenance")
            db.execSQL(wave13cLegacyProvenanceTableDdl)
            db.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
            rows.forEach { row ->
                db.execSQL(
                    """INSERT OR IGNORE INTO observations
                       (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?)""",
                    arrayOf<Any?>(row.device, row.metric, row.at, row.value, row.unit, row.sample, row.receivedAt),
                )
                db.execSQL(
                    """INSERT INTO generic_observation_provenance
                       (device_id, metric, measured_at_ms, sample_id, vendor, protocol,
                        decoder_version, source_kind, quality_code, time_basis, schema_version)
                       VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    arrayOf<Any?>(row.device, row.metric, row.at, row.sample, row.vendor, row.protocol,
                        row.decoder, row.sourceKind, row.quality, row.timeBasis, row.schemaVersion),
                )
            }
        } finally { db.close() }
    }

    private fun normalizedRow(device: String, metric: String, at: Long, sample: String, value: Double, unit: String,
                              receivedAt: Long?, vendor: String? = "acme", protocol: String = "old-proto",
                              decoder: String? = "dec-1", sourceKind: String = "HISTORY",
                              quality: String? = "UNATTESTED", timeBasis: String? = "DEVICE_CLOCK",
                              schemaVersion: Int = 1) = LegacyRow(device, metric, at, sample, value, unit, receivedAt,
        vendor, protocol, decoder, sourceKind, quality, timeBasis, schemaVersion)

    private fun rawProvenanceState(context: Context): List<List<String?>> {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            return raw.rawQuery(
                """SELECT device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                          source_kind, quality_code, time_basis, schema_version
                   FROM generic_observation_provenance ORDER BY measured_at_ms, device_id, metric, sample_id""",
                null,
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add((0 until c.columnCount).map { i -> if (c.isNull(i)) null else c.getString(i) })
                    }
                }
            }
        } finally { raw.close() }
    }

    private fun rawTableSql(context: Context, table: String): String? {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            return raw.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } finally { raw.close() }
    }

    private fun resetMigrationHooks() {
        CirqaDatabase.migrationBeforeCopyForTest = null
        CirqaDatabase.migrationAfterCopyForTest = null
        CirqaDatabase.migrationBeforeCommitForTest = null
    }

    @Test fun welle13cEmptyLegacyProvenanceTableMigratesAtomicallyToCurrentSchema() = withContext { _, context ->
        installWave13cRows(context, emptyList())
        assertTrue(rawTableSql(context, "generic_observation_provenance")!!.contains("protocol TEXT NOT NULL"))
        CirqaDatabase(context).use { db ->
            val schemaVersion = db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(0, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null)
                .use { it.moveToFirst(); it.getInt(0) })
            val tableSql = db.readableDatabase.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { it.moveToFirst(); it.getString(0) }
            assertTrue(tableSql.contains("protocol TEXT CHECK(protocol IS NULL"))
            assertFalse(tableSql.contains("protocol TEXT NOT NULL"))
            assertTrue(db.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
            val firstDiagnostics = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("migrated", firstDiagnostics.status)
            assertEquals(0, firstDiagnostics.rowCount)
            assertTrue(firstDiagnostics.normalized.values.all { it == 0 })
            // Repeated opens are read-only: no new migration/DDL and unchanged diagnostics.
            val schemaAfter = db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(schemaVersion, schemaAfter)
            db.close()
            CirqaDatabase.migrationBeforeCopyForTest = { throw AssertionError("migration must not run again") }
            try {
                CirqaDatabase(context).use { repeated ->
                    assertEquals(0, repeated.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM generic_observation_provenance", null
                    ).use { it.moveToFirst(); it.getInt(0) })
                }
            } finally { resetMigrationHooks() }
            assertEquals(firstDiagnostics, GenericProvenanceMigrationDiagnostics.read(context))
        }
    }

    @Test fun welle13cFilledLegacyTableNormalizesWhitespaceOnlyPreservesVerbatimValuesAndSupportsProductivePaths() = withContext { base, context ->
        val rows = listOf(
            normalizedRow("welle13c-device", "heart_rate", 10_000L, "legacy-1", 70.0, "bpm", 10_100L),
            normalizedRow("welle13c-ws", "steps", 20_000L, "ws-1", 120.0, "count", null,
                vendor = "   ", protocol = " \t\n ", decoder = "\r\n", sourceKind = "LIVE",
                quality = "  ", timeBasis = "\t", schemaVersion = 2),
            normalizedRow("welle13c-ws2", "heart_rate", 30_000L, "ws-2", 71.0, "bpm", 30_100L,
                vendor = "", protocol = "  \n", decoder = "", sourceKind = "HISTORY",
                quality = "\t", timeBasis = "  ", schemaVersion = 3),
            normalizedRow("welle13c-space", "heart_rate", 40_000L, " space-1 ", 72.0, "bpm", null,
                vendor = " acme ", protocol = " old-proto ", decoder = " dec 1 ", sourceKind = "LIVE",
                quality = " UNATTESTED ", timeBasis = " DEVICE_CLOCK ", schemaVersion = 4),
            normalizedRow("welle13c-sleep", "sleep_level", 1_000L, "legacy-sleep", 2.0, "profile_code", 1_100L,
                vendor = "band", protocol = "fit-old", decoder = "dec", sourceKind = "HISTORY",
                quality = "UNATTESTED", timeBasis = "DEVICE", schemaVersion = 1),
        )
        installWave13cRows(context, rows)
        val beforeRaw = rawProvenanceState(context)
        assertEquals(5, beforeRaw.size)

        CirqaDatabase(context).use { db ->
            assertEquals(5, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null)
                .use { it.moveToFirst(); it.getInt(0) })
            val after = rawProvenanceState(context)
            assertEquals(5, after.size)
            // Keys, source kind, schema version and non-provenance columns remain exact; only whitespace fields -> null.
            val bySample = after.associateBy { it[3] }
            val normal = bySample.getValue("legacy-1")
            assertEquals(listOf("welle13c-device", "heart_rate", "10000", "legacy-1", "acme", "old-proto", "dec-1",
                "HISTORY", "UNATTESTED", "DEVICE_CLOCK", "1"), normal)
            val ws1 = bySample.getValue("ws-1")
            assertEquals(listOf("welle13c-ws", "steps", "20000", "ws-1", null, null, null, "LIVE", null, null, "2"), ws1)
            val ws2 = bySample.getValue("ws-2")
            assertEquals(listOf("welle13c-ws2", "heart_rate", "30000", "ws-2", null, null, null, "HISTORY", null, null, "3"), ws2)
            val spaced = bySample.getValue(" space-1 ")
            assertEquals(listOf("welle13c-space", "heart_rate", "40000", " space-1 ", " acme ", " old-proto ", " dec 1 ",
                "LIVE", " UNATTESTED ", " DEVICE_CLOCK ", "4"), spaced)
            val sleep = bySample.getValue("legacy-sleep")
            assertEquals(listOf("welle13c-sleep", "sleep_level", "1000", "legacy-sleep", "band", "fit-old", "dec",
                "HISTORY", "UNATTESTED", "DEVICE", "1"), sleep)
            assertEquals(5, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance g "
                + "JOIN observations o ON o.device_id=g.device_id AND o.metric=g.metric "
                + "AND o.measured_at_ms=g.measured_at_ms AND o.sample_id=g.sample_id", null)
                .use { it.moveToFirst(); it.getInt(0) })
            assertTrue(db.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
            val schemaVersion = db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
            assertTrue(schemaVersion > 0)
        }
        val diagnostics = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", diagnostics.status)
        assertEquals(5, diagnostics.rowCount)
        assertEquals(mapOf("vendor" to 2, "protocol" to 2, "decoder_version" to 2, "quality_code" to 2, "time_basis" to 2),
            diagnostics.normalized)
        val summary = diagnostics.summary()
        assertTrue(summary.contains("5 Zeilen"))
        assertTrue(summary.contains("protocol=2") && summary.contains("time_basis=2"))
        assertFalse("diagnostics must not contain identifiers or values",
            summary.contains("welle13c") || summary.contains("acme") || summary.contains("old-proto") || summary.contains("legacy-1"))

        // Recorder event append, dashboard, history, retention, backup and restore work after migration.
        assertTrue(CirqaDatabaseEventLineStore(context).use {
            it.appendLine("""{"schema":1,"type":"reading","received_at_utc":"2026-12-24T00:00:00Z","service":6,"bpm":72}""")
        })
        assertNotNull(CirqaDashboardReader(context).read(Instant.parse("2026-12-24T00:00:01Z")))
        assertNotNull(CirqaHistoryReader(context).read(HistoryRange.DAY, Instant.parse("2026-12-24T00:00:01Z")))
        val migratedRepo = HistoricalObservationRepository(context).read(
            HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(50_000), limit = 100)
        ).observations
        assertEquals(5, migratedRepo.size)
        val reading = migratedRepo.single { it.sampleId == "legacy-1" }
        assertEquals(HistoricalObservationSource.GENERIC, reading.source)
        assertEquals("old-proto", reading.genericProvenance!!.protocol)

        // Sleep retention deletes the old sleep observation and cascades its provenance row only.
        val retained = CirqaDatabase(context).use { db ->
            SleepPhaseRetention.apply(db.writableDatabase, ZoneOffset.UTC, 2_678_401_000L, days = 30)
        }
        assertEquals(1L, retained)
        CirqaDatabase(context).use { db ->
            assertEquals(4, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null)
                .use { it.moveToFirst(); it.getInt(0) })
            assertEquals(0, db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM observations WHERE sample_id='legacy-sleep'", null
            ).use { it.moveToFirst(); it.getInt(0) })
        }

        // Backup and isolated restore preserve the migrated canonical rows/provenance (and v20/v21/v22 versions as applicable).
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q1-restore-").toFile()
        val target = IsolatedContext(base, targetRoot, "q1t-${System.nanoTime()}")
        try {
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                assertEquals(4L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            val restored = HistoricalObservationRepository(target).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(50_000), limit = 100)
            ).observations.associateBy { it.sampleId }
            assertEquals(setOf("legacy-1", "ws-1", "ws-2", " space-1 "), restored.keys)
            assertNull(restored.getValue("ws-1").genericProvenance!!.protocol)
            assertEquals(" acme ", restored.getValue(" space-1 ").genericProvenance!!.vendor)
            assertEquals(" old-proto ", restored.getValue(" space-1 ").genericProvenance!!.protocol)
        } finally {
            target.clearPrefs(); targetRoot.deleteRecursively()
        }
    }

    @Test fun migrationFailureDuringCopyOrCommitRollsBackAndKeepsOriginal() = withContext { _, context ->
        val fixture = listOf(normalizedRow("welle13c-device", "heart_rate", 10_000L, "legacy-1", 70.0, "bpm", 10_100L,
            vendor = "   ", protocol = "   "))
        try {
            for ((hookName, stage) in listOf("copy" to "copy", "commit" to "commit")) {
                installWave13cRows(context, fixture)
                val beforeSql = rawTableSql(context, "generic_observation_provenance")
                val beforeRows = rawProvenanceState(context)
                if (hookName == "copy") {
                    CirqaDatabase.migrationBeforeCopyForTest = { throw SQLiteException("synthetic migration copy failure") }
                } else {
                    CirqaDatabase.migrationBeforeCommitForTest = { throw SQLiteException("synthetic migration commit failure") }
                }
                val failure = expectFailure { CirqaDatabase(context).use { it.readableDatabase } }
                assertTrue(failure.toString().contains("synthetic migration"))
                resetMigrationHooks()
                assertEquals("failed migration must preserve old table DDL", beforeSql, rawTableSql(context, "generic_observation_provenance"))
                assertEquals("failed migration must preserve every old provenance row", beforeRows, rawProvenanceState(context))
                val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
                assertEquals("failed", diag.status)
                assertEquals(stage, diag.failureStage)
                assertEquals("SQLiteException", diag.failureType)
                assertEquals("diagnostics must not contain failure messages", false, diag.summary().contains("synthetic"))
            }
            // After clearing the injected failures the next open migrates the retained original successfully.
            CirqaDatabase(context).use { db ->
                db.readableDatabase
                val rows = rawProvenanceState(context)
                assertEquals(1, rows.size)
                assertEquals(null, rows.single()[4])
                assertEquals(null, rows.single()[5])
            }
            val success = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("migrated", success.status)
            assertEquals(1, success.rowCount)
            assertEquals(1, success.normalized["vendor"])
            assertEquals(1, success.normalized["protocol"])
            assertNull(success.failureStage)
        } finally { resetMigrationHooks() }
    }

    @Test fun unknownIncompatibleLegacySchemasStayFailClosedWithoutMutation() = withContext { _, context ->
        // Known Welle-13C table but missing index -> unknown fingerprint, fail closed.
        installWave13cRows(context, listOf(normalizedRow("welle13c-device", "heart_rate", 10_000L, "legacy-1", 70.0, "bpm", 10_100L)))
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val dropIndex = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        try { dropIndex.execSQL("DROP INDEX generic_provenance_by_vendor_protocol") } finally { dropIndex.close() }
        val noIndexBefore = rawProvenanceState(context)
        assertCompatibilityFailure(expectFailure { CirqaDatabase(context).use { it.readableDatabase } })
        assertEquals(noIndexBefore, rawProvenanceState(context))

        // Unknown variant with an extra column -> fail closed, original table/rows unchanged.
        val mutate = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            mutate.execSQL("DROP TABLE generic_observation_provenance")
            mutate.execSQL("""CREATE TABLE generic_observation_provenance (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
                sample_id TEXT NOT NULL DEFAULT '', vendor TEXT, protocol TEXT NOT NULL,
                decoder_version TEXT, source_kind TEXT NOT NULL, quality_code TEXT, time_basis TEXT,
                schema_version INTEGER NOT NULL DEFAULT 1, extra TEXT)""")
            mutate.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
            mutate.execSQL("""INSERT INTO generic_observation_provenance
                (device_id, metric, measured_at_ms, sample_id, vendor, protocol, source_kind, schema_version, extra)
                VALUES('unknown-device', 'heart_rate', 1000, 'unknown-1', 'v', 'p', 'HISTORY', 1, 'x')""")
        } finally { mutate.close() }
        val variantBefore = rawProvenanceState(context)
        assertCompatibilityFailure(expectFailure { CirqaDatabase(context).use { it.readableDatabase } })
        assertEquals(variantBefore, rawProvenanceState(context))
        assertTrue(rawTableSql(context, "generic_observation_provenance")!!.contains("extra TEXT"))
    }

    @Test fun parallelHelperOpenMigratesLegacyTableOnceAndReopenIsReadOnlyIdempotent() = withContext { _, context ->
        installWave13cRows(context, listOf(
            normalizedRow("welle13c-device", "heart_rate", 10_000L, "legacy-1", 70.0, "bpm", 10_100L,
                vendor = " ", protocol = "   "),
        ))
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        try {
            val tasks = (1..4).map {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        CirqaDatabase(context).use { db ->
                            val count = db.readableDatabase.rawQuery(
                                "SELECT COUNT(*) FROM generic_observation_provenance", null
                            ).use { it.moveToFirst(); it.getInt(0) }
                            assertEquals(1, count)
                        }
                    } catch (t: Throwable) { failure.compareAndSet(null, t) }
                }
            }
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        failWith(failure.get())
        val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", diag.status)
        assertEquals(1, diag.rowCount)
        assertEquals(1, diag.normalized["vendor"])
        assertEquals(1, diag.normalized["protocol"])
        val rawBefore = rawProvenanceState(context)
        val schemaBefore = CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
        }
        repeat(3) {
            CirqaDatabase(context).use { db ->
                val schemaAfter = db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(schemaBefore, schemaAfter)
                assertEquals(rawBefore, rawProvenanceState(context))
            }
        }
        assertEquals(diag, GenericProvenanceMigrationDiagnostics.read(context))
    }

    @Test fun processAbortDuringMigrationRollsBackToOriginalAndNextOpenMigrates() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val suffix = System.nanoTime()
        val root = File(base.cacheDir, "prov-migration-crash-$suffix").apply { mkdirs() }
        val dbRoot = File(root, "database").apply { mkdirs() }
        val signals = File(root, "process_crash_signals")
        val runToken = UUID.randomUUID().toString().replace("-", "")
        val serviceName = "de.pulselibre/.ProvenanceMigrationCrashTestService"
        var childPid = -1
        try {
            val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "am startservice -n $serviceName --es ${ProvenanceMigrationCrashTestService.EXTRA_ROOT} " +
                    "${root.canonicalPath} --es ${ProvenanceMigrationCrashTestService.EXTRA_RUN_TOKEN} $runToken"
            )
            val startOutput = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
            assertTrue("could not start migration crash service: $startOutput", "Starting service" in startOutput)
            childPid = awaitCrashChild(signals, runToken, 30)
            awaitCrashSignal(signals, "migration_copy_done", runToken, 60)
            val cmdline = File("/proc/$childPid/cmdline").readBytes().toString(Charsets.UTF_8).trimEnd('\u0000')
            assertTrue(cmdline.startsWith("${base.packageName}:provenanceMigrationCrashTest"))
            Process.killProcess(childPid)
            val exitDeadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < exitDeadline && File("/proc/$childPid/stat").exists() &&
                File("/proc/$childPid/stat").readText().split(' ').getOrNull(2) != "Z") SystemClock.sleep(25)
            childPid = -1

            // Original legacy table and row survive the abrupt process death; uncommitted migration is rolled back.
            val path = File(dbRoot, CirqaDatabase.DATABASE_NAME).absolutePath
            val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                val tableSql = raw.rawQuery(
                    "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                ).use { if (it.moveToFirst()) it.getString(0) else null }
                assertNotNull(tableSql)
                assertTrue(tableSql!!.contains("protocol TEXT NOT NULL"))
                assertFalse(tableSql.contains("protocol TEXT CHECK"))
                val presence = raw.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance__wave13c_legacy'", null
                ).use { it.moveToFirst() }
                assertFalse("intermediate legacy table must roll back", presence)
                val rows = raw.rawQuery(
                    "SELECT device_id, protocol, vendor FROM generic_observation_provenance", null
                ).use { c -> buildList { while (c.moveToNext()) add(listOf(c.getString(0), c.getString(1), c.getString(2))) } }
                assertEquals(listOf(listOf("welle13c-crash", "   ", "  ")), rows)
            } finally { raw.close() }
            val parentContext = IsolatedContext(base, dbRoot, "q1crash-$suffix")
            try {
                CirqaDatabase(parentContext).use { db ->
                    db.readableDatabase
                    val rows = rawProvenanceState(parentContext)
                    assertEquals(1, rows.size)
                    assertEquals(listOf("welle13c-crash", "heart_rate", "1000", "crash-1", null, null, null,
                        "HISTORY", "UNATTESTED", "DEVICE_CLOCK", "1"), rows.single())
                    assertEquals(1, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='crash-1'", null)
                        .use { it.moveToFirst(); it.getInt(0) })
                }
                val diag = GenericProvenanceMigrationDiagnostics.read(parentContext)!!
                assertEquals("migrated", diag.status)
                assertEquals(1, diag.normalized["vendor"])
                assertEquals(1, diag.normalized["protocol"])
            } finally { parentContext.clearPrefs() }
        } finally {
            if (childPid > 0) {
                try { Process.killProcess(childPid) } catch (_: Exception) { }
            }
            root.deleteRecursively()
        }
    }

    private fun awaitCrashChild(signals: File, runToken: String, timeoutSeconds: Long): Int {
        val started = File(signals, "started")
        val failure = File(signals, "failure")
        val deadline = SystemClock.elapsedRealtime() + timeoutSeconds * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("migration crash child failed before start: ${failure.readText()}")
            if (started.isFile) {
                val parts = started.readText().trim().split('|')
                check(parts.size == 2 && parts[0] == runToken) { "started marker mismatch" }
                val pid = parts[1].toIntOrNull() ?: error("invalid child pid")
                check(pid > 0 && pid != Process.myPid()) { "child pid is not distinct" }
                return pid
            }
            SystemClock.sleep(25)
        }
        error("migration crash child did not start within ${timeoutSeconds}s")
    }

    private fun awaitCrashSignal(signals: File, name: String, runToken: String, timeoutSeconds: Long) {
        val signal = File(signals, name)
        val failure = File(signals, "failure")
        val deadline = SystemClock.elapsedRealtime() + timeoutSeconds * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("migration crash child failed before $name: ${failure.readText()}")
            if (signal.isFile) {
                check(signal.readText().startsWith("$runToken|")) { "checkpoint marker mismatch" }
                return
            }
            SystemClock.sleep(25)
        }
        error("migration crash child did not reach $name within ${timeoutSeconds}s")
    }

    private fun rewriteManifestVersion(archive: ByteArray, version: Int): ByteArray = rewriteZip(archive) { entries ->
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        manifest.put("version", version)
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
    }

    /** Converts a current archive into an exact legacy-version archive (v23 added activity_database.jsonl). */
    private fun asLegacyVersion(archive: ByteArray, version: Int): ByteArray = rewriteZip(archive) { entries ->
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        manifest.put("version", version)
        if (version < 23) {
            entries.remove("activity_database.jsonl")
            manifest.getJSONObject("entries").remove("activity_database.jsonl")
        }
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
    }

    @Test fun backupV22WithNullProtocolIsParseableAndLegacyParserCoercesNullToLiteral() = withContext { _, context ->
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
        // The current version is rejected by old builds by unknown version before any provenance line is parsed or data mutated.
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use { plan ->
            assertEquals(BACKUP_VERSION, plan.version)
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
        assertEquals(BACKUP_VERSION, manifest.getInt("version"))
        assertTrue("old build version whitelist ends at 21", manifest.getInt("version") !in 1..21)
    }

    @Test fun backupVersions21And22PreserveNullAndLiteralProtocolWithoutRewriting() = withContext { base, context ->
        val literal = provenance(GenericObservationSourceKind.HISTORY).copy(protocol = "null")
        val unknown = provenance(GenericObservationSourceKind.HISTORY).copy(protocol = null)
        assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
            record("literal-null-protocol", 10_000L, prov = literal),
            record("json-null-protocol", 20_000L, prov = unknown),
        )) }.committed)
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        val entryName = "canonical_generic_observation_provenance.jsonl"
        val entryText = java.util.zip.ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            var text: String? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == entryName) { text = zip.readBytes().toString(Charsets.UTF_8); break }
            }
            requireNotNull(text)
        }
        val lines = entryText.trim().lines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val literalLine = lines.single { it.getString("sample_id") == "literal-null-protocol" }
        val nullLine = lines.single { it.getString("sample_id") == "json-null-protocol" }
        assertEquals("literal must stay the literal string, not be normalized away", "null", literalLine.getString("protocol"))
        assertTrue("JSON null must stay JSON null", nullLine.isNull("protocol"))

        for (version in listOf(22, 21)) {
            val versionArchive = asLegacyVersion(archive, version)
            val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q2-v$version-").toFile()
            val target = IsolatedContext(base, targetRoot, "q2v$version-${System.nanoTime()}")
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(versionArchive)).use { plan ->
                    assertEquals(version, plan.version)
                    assertEquals(2L, plan.genericProvenance)
                    DatabaseBackup.restore(target, plan)
                }
                val restored = HistoricalObservationRepository(target).read(
                    HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(30_000L), limit = 100)
                ).observations.associateBy { it.sampleId }
                assertEquals("null", restored.getValue("literal-null-protocol").genericProvenance!!.protocol)
                assertNull(restored.getValue("json-null-protocol").genericProvenance!!.protocol)
                assertEquals(HistoricalObservationSource.GENERIC, restored.getValue("literal-null-protocol").source)
            } finally {
                target.clearPrefs(); targetRoot.deleteRecursively()
            }
        }
    }

    @Test fun backupV22RejectsDerivedEntryOrChecksumTamperingBeforeRestore() = withContext { base, context ->
        assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
            record("tamper", 10_000L, prov = provenance(GenericObservationSourceKind.HISTORY).copy(protocol = null))
        )) }.committed)
        val archive = asLegacyVersion(ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray(), 22)
        val entryName = "canonical_generic_observation_provenance.jsonl"
        // Checksum tamper: entry bytes differ from manifest digest.
        val checksumTampered = rewriteZip(archive) { entries ->
            val bytes = entries.getValue(entryName) + " ".toByteArray()
            entries[entryName] = bytes
        }
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q2-tamper-").toFile()
        val target = IsolatedContext(base, targetRoot, "q2t-${System.nanoTime()}")
        try {
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(checksumTampered)).use {
                    throw AssertionError("checksum tamper must fail")
                }
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("Prüfsumme"))
            }
            // v22 with v20 entry set (missing generic entry) must be rejected by version/entry validation.
            val missingEntry = rewriteZip(archive) { entries ->
                val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
                manifest.getJSONObject("entries").remove(entryName)
                entries.remove(entryName)
                entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
            }
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(missingEntry)).use {
                    throw AssertionError("missing v22 entry must fail")
                }
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("Einträge"))
            }
            // Version 22 with generic provenance FK referring to a missing observation is rejected in prepareRestore.
            val orphanLine = """{"device_id":"missing-device","metric":"heart_rate","measured_at_ms":9999,"sample_id":"orphan","vendor":"acme-test","protocol":null,"decoder_version":"decoder-9","source_kind":"HISTORY","quality_code":"UNATTESTED","time_basis":"DEVICE_CLOCK","schema_version":1}"""
            val orphanTampered = rewriteZip(archive) { entries ->
                val existing = entries.getValue(entryName).toString(Charsets.UTF_8).trim().lines()
                    .filter { it.isNotBlank() }
                val lines = existing + orphanLine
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
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(orphanTampered)).use {
                    throw AssertionError("orphan FK must fail")
                }
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("Generische Provenienz verweist auf fehlende kanonische Beobachtung"))
            }
            assertEquals("no restore mutation after rejected archives", 0, count(target, "observations"))
        } finally {
            target.clearPrefs(); targetRoot.deleteRecursively()
        }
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
        assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(
            listOf(record("concurrent-fresh", 40_000L))
        ) }.committed)
        assertEquals(1, count(context, "generic_observation_provenance"))
    }

    private fun failWith(failure: Throwable?) {
        if (failure != null) throw AssertionError("concurrent helper open failed", failure)
    }

    private fun assetBytes(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { stream ->
            Base64.decode(stream.readBytes().toString(Charsets.UTF_8), Base64.DEFAULT)
        }

    @Test fun realWelle13cDatabaseFixtureMigratesToCurrentSchemaPreservingRows() = withContext { _, context ->
        val dbBytes = GZIPInputStream(ByteArrayInputStream(
            assetBytes("wave15b1_v21_database.sqlite.gz.b64")
        )).use { it.readBytes() }
        val dbFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.writeBytes(dbBytes)
        val raw = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val legacySql = raw.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            assertNotNull(legacySql)
            assertTrue(legacySql!!.contains("protocol TEXT NOT NULL CHECK(length(protocol) > 0)"))
            assertEquals(2, raw.rawQuery("SELECT COUNT(*) FROM generic_observation_provenance", null)
                .use { it.moveToFirst(); it.getInt(0) })
            assertEquals(2, raw.rawQuery("SELECT COUNT(*) FROM observations", null)
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { raw.close() }

        CirqaDatabase(context).use { db ->
            val tableSql = db.readableDatabase.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
            ).use { it.moveToFirst(); it.getString(0) }
            assertTrue(tableSql.contains("protocol TEXT CHECK(protocol IS NULL"))
            assertFalse(tableSql.contains("protocol TEXT NOT NULL"))
            assertTrue(db.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
            assertEquals(12, db.readableDatabase.rawQuery("PRAGMA user_version", null)
                .use { it.moveToFirst(); it.getInt(0) })
            assertEquals(2, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null)
                .use { it.moveToFirst(); it.getInt(0) })
            val delta = db.readableDatabase.rawQuery("""SELECT value, unit, received_at_ms FROM observations
                WHERE sample_id='legacy-v21-full'""", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                listOf(cursor.getDouble(0), cursor.getString(1), cursor.getLong(2))
            }
            assertEquals(listOf(72.0, "bpm", 10_100L), delta)
        }
        val rows = rawProvenanceState(context).associateBy { it[3] }
        assertEquals(setOf("legacy-v21-full", "legacy-v21-min"), rows.keys)
        assertEquals(listOf("legacy-v21-device", "heart_rate", "10000", "legacy-v21-full", "acme-test",
            "acme-protocol-v2", "decoder-9", "HISTORY", "UNATTESTED", "DEVICE_CLOCK", "1"),
            rows.getValue("legacy-v21-full"))
        assertEquals(listOf("legacy-v21-device", "steps", "20000", "legacy-v21-min", null,
            "legacy-only-protocol", null, "LIVE", null, null, "2"), rows.getValue("legacy-v21-min"))
        val diagnostics = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", diagnostics.status)
        assertEquals(2, diagnostics.rowCount)
        assertTrue(diagnostics.normalized.values.all { it == 0 })
        val beforeReopen = CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("PRAGMA schema_version", null).use { it.moveToFirst(); it.getInt(0) }
        }
        CirqaDatabase.migrationBeforeCopyForTest = { throw AssertionError("real migrated DB must stay read-only") }
        try {
            CirqaDatabase(context).use { db ->
                assertEquals(beforeReopen, db.readableDatabase.rawQuery("PRAGMA schema_version", null)
                    .use { it.moveToFirst(); it.getInt(0) })
            }
        } finally { resetMigrationHooks() }
        assertEquals(diagnostics, GenericProvenanceMigrationDiagnostics.read(context))
    }

    @Test fun realWelle13cV21ArchiveAndDerivedV22RestorePortableConfigModelAndProvenance() = withContext { base, context ->
        val archive = assetBytes("wave15b1_v21_backup.b64")
        val variants = listOf(21 to archive, 22 to rewriteManifestVersion(archive, 22))
        for ((version, bytes) in variants) {
            val root = Files.createTempDirectory(base.cacheDir.toPath(), "q2-real-$version-").toFile()
            val target = IsolatedContext(base, root, "q2real$version-${System.nanoTime()}")
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(bytes)).use { plan ->
                    assertEquals(version, plan.version)
                    assertEquals(2L, plan.genericProvenance)
                    assertEquals(1L, plan.appSettings)
                    assertTrue(plan.sportModelBytes > 0)
                    DatabaseBackup.restore(target, plan)
                }
                val restored = HistoricalObservationRepository(target).read(
                    HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(30_000L), limit = 100)
                ).observations.associateBy { it.sampleId }
                assertEquals(setOf("legacy-v21-full", "legacy-v21-min"), restored.keys)
                val full = restored.getValue("legacy-v21-full")
                assertEquals(HistoricalObservationSource.GENERIC, full.source)
                assertEquals("acme-protocol-v2", full.genericProvenance!!.protocol)
                assertEquals("acme-test", full.genericProvenance!!.vendor)
                assertEquals("decoder-9", full.genericProvenance!!.decoderVersion)
                assertEquals("DEVICE_CLOCK", full.genericProvenance!!.timeBasis)
                val minimal = restored.getValue("legacy-v21-min")
                assertEquals(HistoricalObservationSource.GENERIC, minimal.source)
                assertEquals("legacy-only-protocol", minimal.genericProvenance!!.protocol)
                assertNull(minimal.genericProvenance!!.vendor)
                assertNull(minimal.genericProvenance!!.decoderVersion)
                assertEquals(2, minimal.genericProvenance!!.schemaVersion)
                assertEquals("Legacy V21 Fixture",
                    target.getSharedPreferences("local_personal_profile", Context.MODE_PRIVATE)
                        .getString("display_name", null))
                val model = File(target.noBackupFilesDir, "sport_model_v5.bin")
                assertTrue("learned model reference must be restored", model.isFile && model.length() > 0)
            } finally {
                target.clearPrefs(); root.deleteRecursively()
            }
        }
    }

    @Test fun realV20ArchiveRestoresUnattributedAndPreservesPortableConfigAndModel() = withContext { base, context ->
        val archive = assetBytes("wave15b1_v20_backup.b64")
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "q2-real-v20-").toFile()
        val target = IsolatedContext(base, root, "q2realv20-${System.nanoTime()}")
        try {
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(20, plan.version)
                assertEquals(0L, plan.genericProvenance)
                assertEquals(1L, plan.appSettings)
                assertTrue(plan.sportModelBytes > 0)
                DatabaseBackup.restore(target, plan)
            }
            val restored = HistoricalObservationRepository(target).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(30_000L), limit = 100)
            ).observations.associateBy { it.sampleId }
            assertEquals(setOf("legacy-v20-hr", "legacy-v20-steps"), restored.keys)
            assertTrue("v20 backup has no generic provenance and must restore as UNATTRIBUTED",
                restored.values.all { it.source == HistoricalObservationSource.UNATTRIBUTED &&
                    it.genericProvenance == null && it.provenance == null })
            assertEquals(0, count(target, "generic_observation_provenance"))
            assertEquals("Legacy V20 Fixture",
                target.getSharedPreferences("local_personal_profile", Context.MODE_PRIVATE)
                    .getString("display_name", null))
            val model = File(target.noBackupFilesDir, "sport_model_v5.bin")
            assertTrue("learned model reference must be restored from real v20 archive", model.isFile && model.length() > 0)
        } finally {
            target.clearPrefs(); root.deleteRecursively()
        }
    }
    @Test fun diagnosticPersistenceFailureIsHonestNeverMasksOutcomeAndRetryClearsUncertainty() {
        withContext { _, context ->
            context.diagnosticCommitMode = "throw"
            val counts = mapOf("vendor" to 2, "protocol" to 1, "decoder_version" to 0, "quality_code" to 0, "time_basis" to 0)
            assertFalse(GenericProvenanceMigrationDiagnostics.recordSuccess(context, 1_234L, 7, counts))
            val afterException = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("migrated", afterException.status)
            assertEquals(7, afterException.rowCount)
            assertEquals(counts, afterException.normalized)
            assertTrue(afterException.diagnosticPersistenceUncertain)
            assertEquals("IllegalStateException", afterException.diagnosticPersistenceFailureType)
            val uncertainSummary = afterException.summary()
            assertTrue(uncertainSummary.contains("migriert"))
            assertTrue(uncertainSummary.contains("Persistenz unsicher"))
            assertFalse(uncertainSummary.contains("fehlgeschlagen"))

            context.diagnosticCommitMode = "false"
            assertFalse(GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context))
            val retryFalse = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("migrated", retryFalse.status)
            assertTrue(retryFalse.diagnosticPersistenceUncertain)
            assertEquals("CommitReturnedFalse", retryFalse.diagnosticPersistenceFailureType)

            context.diagnosticCommitMode = null
            assertTrue(GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context))
            val persisted = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("migrated", persisted.status)
            assertEquals(7, persisted.rowCount)
            assertEquals(counts, persisted.normalized)
            assertFalse(persisted.diagnosticPersistenceUncertain)
            assertNull(persisted.diagnosticPersistenceFailureType)
            assertFalse(persisted.summary().contains("unsicher"))

            context.diagnosticCommitMode = "false"
            assertFalse(GenericProvenanceMigrationDiagnostics.recordFailure(context, "copy", "SQLiteException", 9_999L))
            val failedUncertain = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("failed", failedUncertain.status)
            assertEquals("copy", failedUncertain.failureStage)
            assertEquals("SQLiteException", failedUncertain.failureType)
            assertTrue(failedUncertain.diagnosticPersistenceUncertain)
            assertEquals("CommitReturnedFalse", failedUncertain.diagnosticPersistenceFailureType)
            assertTrue(failedUncertain.summary().contains("fehlgeschlagen"))
            assertTrue(failedUncertain.summary().contains("Persistenz unsicher"))
            context.diagnosticCommitMode = null
            assertTrue(GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context))
            val failedPersisted = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("failed", failedPersisted.status)
            assertEquals("copy", failedPersisted.failureStage)
            assertFalse(failedPersisted.diagnosticPersistenceUncertain)
            assertNull(failedPersisted.diagnosticPersistenceFailureType)
        }
    }

    @Test fun successfulMigrationIsNeverReportedFailedWhenDiagnosticCommitFailsAndRetryPersists() = withContext { _, context ->
        installWave13cRows(context, listOf(
            normalizedRow("welle13c-diagfail", "heart_rate", 10_000L, "diagfail-1", 70.0, "bpm", 10_100L,
                vendor = "  ", protocol = "   ")
        ))
        context.diagnosticCommitMode = "false"
        CirqaDatabase(context).use { db ->
            assertEquals(1, db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM generic_observation_provenance WHERE sample_id='diagfail-1'", null
            ).use { it.moveToFirst(); it.getInt(0) })
        }
        val row = rawProvenanceState(context).single()
        assertNull(row[4])
        assertNull(row[5])
        assertEquals("dec-1", row[6])
        val uncertain = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", uncertain.status)
        assertEquals(1, uncertain.rowCount)
        assertEquals(1, uncertain.normalized["vendor"])
        assertEquals(1, uncertain.normalized["protocol"])
        assertTrue(uncertain.diagnosticPersistenceUncertain)
        assertEquals("CommitReturnedFalse", uncertain.diagnosticPersistenceFailureType)
        assertTrue(uncertain.summary().contains("migriert"))
        assertFalse(uncertain.summary().contains("fehlgeschlagen"))

        // A successful re-open is read-only and must not convert the diagnostic state to failed or re-run DDL.
        CirqaDatabase(context).use { it.readableDatabase }
        val stillUncertain = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", stillUncertain.status)
        assertTrue(stillUncertain.diagnosticPersistenceUncertain)

        context.diagnosticCommitMode = null
        assertTrue(GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context))
        val persisted = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", persisted.status)
        assertFalse(persisted.diagnosticPersistenceUncertain)
        assertNull(persisted.diagnosticPersistenceFailureType)
        assertFalse(persisted.summary().contains("unsicher"))
        CirqaDatabase.migrationBeforeCopyForTest = { throw AssertionError("diagnostic retry/open must not rerun migration") }
        try {
            CirqaDatabase(context).use { it.readableDatabase }
        } finally {
            resetMigrationHooks()
        }
    }

    @Test fun welle13cUnicodeWhitespaceLegacyValuesNormalizeAndNonBlankValuesStayVerbatim() = withContext { _, context ->
        val unicodeBlankRow = normalizedRow("welle13c-unicode-blank", "heart_rate", 10_000L, "unicode-blank-1",
            70.0, "bpm", 10_100L,
            vendor = "\u00A0", protocol = "\u3000", decoder = "\u2007", sourceKind = "LIVE",
            quality = "\u202F", timeBasis = "\t")
        val unicodeVerbatimRow = normalizedRow("welle13c-unicode-verbatim", "heart_rate", 20_000L, "unicode-verbatim-1",
            71.0, "bpm", 20_100L,
            vendor = "\u00A0acme\u00A0", protocol = "\u2007proto\u2007", decoder = "\u202Fdec\u202F",
            sourceKind = "HISTORY", quality = "\u3000q\u3000", timeBasis = "\r\ntime\r\n")
        installWave13cRows(context, listOf(unicodeBlankRow, unicodeVerbatimRow))
        CirqaDatabase(context).use { it.readableDatabase }
        val rows = rawProvenanceState(context).associateBy { it[3] }
        assertEquals(listOf("welle13c-unicode-blank", "heart_rate", "10000", "unicode-blank-1",
            null, null, null, "LIVE", null, null, "1"), rows.getValue("unicode-blank-1"))
        assertEquals(listOf("welle13c-unicode-verbatim", "heart_rate", "20000", "unicode-verbatim-1",
            "\u00A0acme\u00A0", "\u2007proto\u2007", "\u202Fdec\u202F", "HISTORY",
            "\u3000q\u3000", "\r\ntime\r\n", "1"), rows.getValue("unicode-verbatim-1"))
        val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", diag.status)
        assertEquals(2, diag.rowCount)
        assertEquals(mapOf("vendor" to 1, "protocol" to 1, "decoder_version" to 1, "quality_code" to 1, "time_basis" to 1),
            diag.normalized)
    }

    @Test fun backupRestoreNormalizesUnicodeWhitespaceOnlyProvenanceFieldsToNull() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q4-unicode-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "q4-unicode-tgt-").toFile()
        val source = IsolatedContext(base, sourceRoot, "q4s-${System.nanoTime()}")
        val target = IsolatedContext(base, targetRoot, "q4t-${System.nanoTime()}")
        try {
            assertTrue(DatabaseCanonicalObservationStore(source).use { it.appendAtomic(
                listOf(record("unicode-backup-1", 10_000L))
            ) }.committed)
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            val entryName = "canonical_generic_observation_provenance.jsonl"
            val mutated = rewriteZip(archive) { entries ->
                val line = entries.getValue(entryName).toString(Charsets.UTF_8).trim().lines().single()
                val bad = JSONObject(line)
                    .put("vendor", "\u00A0").put("protocol", "\u3000").put("decoder_version", "\u2007")
                    .put("quality_code", "\u202F").put("time_basis", "\t\n").toString()
                val bytes = (bad + "\n").toByteArray(Charsets.UTF_8)
                entries[entryName] = bytes
                val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                manifest.getJSONObject("entries").put(entryName, JSONObject()
                    .put("records", 1).put("bytes", bytes.size).put("sha256", digest))
                entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
            }
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(mutated)).use { plan ->
                assertEquals(1L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            assertEquals(1, rawProvenanceState(target).size)
            val row = rawProvenanceState(target).single()
            assertEquals(listOf("s2-device", "heart_rate", "10000", "unicode-backup-1", null, null, null,
                "HISTORY", null, null, "1"), row)
            val restored = HistoricalObservationRepository(target).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(20_000L), limit = 100)
            ).observations.single()
            val provenance = restored.genericProvenance!!
            assertNull(provenance.vendor)
            assertNull(provenance.protocol)
            assertNull(provenance.decoderVersion)
            assertNull(provenance.qualityCode)
            assertNull(provenance.timeBasis)
            assertEquals(GenericObservationSourceKind.HISTORY, provenance.sourceKind)
        } finally {
            source.clearPrefs(); target.clearPrefs()
            sourceRoot.deleteRecursively(); targetRoot.deleteRecursively()
        }
    }

    @Test fun sqliteAsciiCheckLimitationIsContainedByReadExportAndWriteBoundariesWithoutSchemaChange() = withContext { _, context ->
        // The unchanged schema CHECK uses trim(), so raw SQLite accepts Unicode whitespace-only values. No app
        // writer can pass one (GenericObservationProvenance constructor rejects it), and read/export normalize it.
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            db.execSQL("""INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                VALUES('raw-sqlite-device', 'heart_rate', 5000, 70.0, 'bpm', 'raw-unicode-1', 5100)""")
            db.execSQL("""INSERT INTO generic_observation_provenance
                (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                 source_kind, quality_code, time_basis, schema_version)
                VALUES('raw-sqlite-device', 'heart_rate', 5000, 'raw-unicode-1', ?, ?, ?, 'HISTORY', ?, ?, 1)""",
                arrayOf<Any?>("\u00A0", "\u3000", "\u2007", "\u202F", "\t"))
        }
        val raw = rawProvenanceState(context).single { it[3] == "raw-unicode-1" }
        assertEquals("\u00A0", raw[4])
        assertEquals("\u3000", raw[5])
        val reading = HistoricalObservationRepository(context).read(
            HistoricalObservationQuery(Instant.ofEpochMilli(0), Instant.ofEpochMilli(6_000L), limit = 10)
        ).observations.single { it.sampleId == "raw-unicode-1" }
        val normalized = reading.genericProvenance!!
        assertNull(normalized.vendor)
        assertNull(normalized.protocol)
        assertNull(normalized.decoderVersion)
        assertNull(normalized.qualityCode)
        assertNull(normalized.timeBasis)
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        val entry = ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            var text: String? = null
            while (true) {
                val item = zip.nextEntry ?: break
                if (item.name == "canonical_generic_observation_provenance.jsonl") {
                    text = zip.readBytes().toString(Charsets.UTF_8)
                }
                zip.closeEntry()
            }
            text!!
        }
        val exported = JSONObject(entry.trim().lines().single())
        assertTrue(exported.isNull("vendor"))
        assertTrue(exported.isNull("protocol"))
        assertTrue(exported.isNull("decoder_version"))
        assertTrue(exported.isNull("quality_code"))
        assertTrue(exported.isNull("time_basis"))
    }


    private fun freshIsolatedContext(base: Context, label: String): Pair<IsolatedContext, File> {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "wave16a-$label-").toFile()
        return IsolatedContext(base, root, "w16a-$label-${System.nanoTime()}") to root
    }

    private fun schemaSnapshot(context: Context): List<String> {
        val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
        val raw = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            return raw.rawQuery(
                "SELECT type, name, tbl_name, COALESCE(sql, '') FROM sqlite_master ORDER BY type, name", null
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add((0..3).joinToString("|") { if (cursor.isNull(it)) "" else cursor.getString(it) })
                    }
                }
            }
        } finally { raw.close() }
    }

    @Test fun unknownDependentSchemaObjectsRejectA2MigrationWithoutAnyMutation() = withContext { base, _ ->
        val variants = listOf(
            "extra-index" to listOf(
                "CREATE INDEX l3_extra_index ON generic_observation_provenance(sample_id)",
            ),
            "trigger-on-target" to listOf(
                "CREATE TRIGGER l3_extra_trigger AFTER INSERT ON generic_observation_provenance BEGIN SELECT 1; END",
            ),
            "trigger-on-other-quoted" to listOf(
                "CREATE TABLE l3_other(id INTEGER PRIMARY KEY, sid TEXT)",
                "CREATE TRIGGER l3_other_trigger AFTER INSERT ON l3_other BEGIN " +
                    "UPDATE \"generic_observation_provenance\" SET vendor = vendor WHERE sample_id = NEW.sid; END",
            ),
            "view-bracket-quoted" to listOf(
                "CREATE VIEW l3_extra_view AS SELECT sample_id, protocol FROM [generic_observation_provenance]",
            ),
            "incoming-fk-quoted" to listOf(
                "CREATE TABLE l3_external_child(id INTEGER PRIMARY KEY, dev TEXT, met TEXT, at INTEGER, sid TEXT, " +
                    "FOREIGN KEY(dev, met, at, sid) REFERENCES \"generic_observation_provenance\"" +
                    "(device_id, metric, measured_at_ms, sample_id))",
            ),
            "quoted-case-variants" to listOf(
                "CREATE TABLE l3_case_child(id INTEGER PRIMARY KEY, dev TEXT, met TEXT, at INTEGER, sid TEXT, " +
                    "FOREIGN KEY(dev, met, at, sid) REFERENCES [GENERIC_OBSERVATION_PROVENANCE]" +
                    "(device_id, metric, measured_at_ms, sample_id))",
                "CREATE VIEW l3_tick_view AS SELECT sample_id FROM `generic_observation_provenance`",
            ),
            "combination" to listOf(
                "CREATE INDEX l3_extra_index ON generic_observation_provenance(sample_id)",
                "CREATE TRIGGER l3_extra_trigger AFTER INSERT ON generic_observation_provenance BEGIN SELECT 1; END",
                "CREATE VIEW l3_extra_view AS SELECT sample_id FROM generic_observation_provenance",
                "CREATE TABLE l3_external_child(id INTEGER PRIMARY KEY, dev TEXT, met TEXT, at INTEGER, sid TEXT, " +
                    "FOREIGN KEY(dev, met, at, sid) REFERENCES generic_observation_provenance" +
                    "(device_id, metric, measured_at_ms, sample_id))",
            ),
        )
        for ((label, statements) in variants) {
            val (context, root) = freshIsolatedContext(base, label)
            try {
                installWave13cRows(context, listOf(
                    normalizedRow("welle13c-dep", "heart_rate", 10_000L, "dep-1", 70.0, "bpm", 10_100L,
                        vendor = " l3w15-vendor ", protocol = " \t\n ")
                ))
                val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
                SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                    statements.forEach { raw.execSQL(it) }
                }
                val beforeSchema = schemaSnapshot(context)
                val beforeRows = rawProvenanceState(context)
                val failure = expectFailure { CirqaDatabase(context).use { it.readableDatabase } }
                assertTrue("$label: unexpected failure $failure",
                    failure is IllegalArgumentException && failure.message!!.contains("unknown dependent schema objects"))
                assertEquals("$label: original schema/extras must stay untouched", beforeSchema, schemaSnapshot(context))
                assertEquals("$label: original provenance rows must stay untouched", beforeRows, rawProvenanceState(context))
                assertTrue("$label: legacy table fingerprint stays intact",
                    rawTableSql(context, "generic_observation_provenance")!!.contains("protocol TEXT NOT NULL"))
                val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
                assertEquals("$label", "failed", diag.status)
                assertEquals("$label", "dependencies", diag.failureStage)
                assertEquals("$label", "IllegalArgumentException", diag.failureType)
            } finally {
                resetMigrationHooks()
                context.clearPrefs()
                root.deleteRecursively()
            }
        }
    }

    @Test fun realSqliteCommitFailureViaDeferredForeignKeyRollsBackAndRecordsCommitStage() = withContext { _, context ->
        installWave13cRows(context, listOf(
            normalizedRow("welle13c-commit", "heart_rate", 10_000L, "commit-1", 70.0, "bpm", 10_100L,
                vendor = "  ", protocol = "   ")
        ))
        CirqaDatabase.migrationBeforeCommitForTest = { db ->
            db.execSQL("CREATE TABLE l3_commit_parent(id INTEGER PRIMARY KEY)")
            db.execSQL("""CREATE TABLE l3_commit_child(pid INTEGER NOT NULL,
                FOREIGN KEY(pid) REFERENCES l3_commit_parent(id) DEFERRABLE INITIALLY DEFERRED)""")
            db.execSQL("INSERT INTO l3_commit_child(pid) VALUES (1)")
        }
        val failure = try {
            expectFailure { CirqaDatabase(context).use { it.readableDatabase } }
        } finally {
            resetMigrationHooks()
        }
        assertTrue("expected real SQLite constraint failure, got $failure", failure is SQLiteException || failure.cause is SQLiteException)
        assertTrue("original legacy DDL must survive failed COMMIT",
            rawTableSql(context, "generic_observation_provenance")!!.contains("protocol TEXT NOT NULL"))
        assertEquals(listOf("welle13c-commit", "heart_rate", "10000", "commit-1", "  ", "   ", "dec-1",
            "HISTORY", "UNATTESTED", "DEVICE_CLOCK", "1"), rawProvenanceState(context).single())
        assertFalse("temporary legacy table must roll back",
            schemaSnapshot(context).any { it.contains("|generic_observation_provenance__wave13c_legacy|") })
        assertFalse("hook-created deferred FK tables must roll back",
            schemaSnapshot(context).any { it.contains("|l3_commit_child|") || it.contains("|l3_commit_parent|") })
        val failedDiag = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("failed", failedDiag.status)
        assertEquals("commit", failedDiag.failureStage)
        assertEquals("SQLiteConstraintException", failedDiag.failureType)

        // Without the hook the retained original migrates successfully and normalizes whitespace-only texts.
        CirqaDatabase(context).use { it.readableDatabase }
        val rows = rawProvenanceState(context)
        assertEquals(listOf("welle13c-commit", "heart_rate", "10000", "commit-1", null, null, "dec-1",
            "HISTORY", "UNATTESTED", "DEVICE_CLOCK", "1"), rows.single())
        val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
        assertEquals("migrated", diag.status)
        assertEquals(1, diag.normalized["vendor"])
        assertEquals(1, diag.normalized["protocol"])
        assertNull(diag.failureStage)
    }
}
