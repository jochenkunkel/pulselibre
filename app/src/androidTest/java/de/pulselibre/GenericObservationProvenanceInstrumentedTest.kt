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


}
