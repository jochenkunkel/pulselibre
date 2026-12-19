package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real SQLite backup/restore path with durable FIT originals and queue recovery. */
@RunWith(AndroidJUnit4::class)
class FitImportQueueBackupRestoreTest {
    private fun syntheticMonitoringFit(heartRate: Int): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 55, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            27, 1, 0x02,
            0,
            0, 0, 0, 0x50, heartRate.toByte()
        )
        val file = ByteArray(14 + data.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        file[4] = data.size.toByte()
        file[5] = (data.size ushr 8).toByte()
        ".FIT".toByteArray().copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        data.copyInto(file, 14)
        val crc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.size - 2] = crc.toByte()
        file[file.size - 1] = (crc ushr 8).toByte()
        return file
    }

    @Test fun restoredDatabaseGenerationOverridesStaleQueueAndReplaysMissingJobsExactlyOnce() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-queue-restore-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(context.filesDir, "verified_fit")
        val queue = FitImportQueue(originals, File(context.filesDir, "fit_import_queue"))
        val originalsBySha = linkedMapOf<String, ByteArray>()
        fun enqueue(rate: Int): String {
            val bytes = syntheticMonitoringFit(rate)
            val saved = queue.saveAndEnqueue(bytes)
            originalsBySha[saved.sha256] = bytes
            return saved.sha256
        }
        fun activeSources(): Set<String> = CirqaDatabase(context).use { db ->
            db.fitSourcesWithActiveGeneration(
                FitHistoricalObservations.DECODER_VERSION,
                FitHistoricalObservations.PROFILE_VERSION
            )
        }
        fun importPending() = CirqaDatabase(context).use { db ->
            CirqaFitBackfill(
                originals,
                db,
                currentSources = db.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ),
                importQueue = queue
            ).run()
        }

        try {
            val includedInBackup = enqueue(72)
            assertEquals(1, importPending().filesImported)
            assertEquals(setOf(includedInBackup), activeSources())
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

            // These queue records and B's generation are newer than the backup snapshot.
            val completedAfterBackup = enqueue(73)
            assertEquals(1, importPending().filesImported)
            val interruptedAfterBackup = enqueue(74)
            File(queueJournal(root), "$interruptedAfterBackup.job").writeText("RUNNING 1\n")
            val failedAfterBackup = enqueue(75)
            try {
                queue.process(failedAfterBackup) { throw IOException("simulated interrupted source read") }
                throw AssertionError("Expected simulated queue failure")
            } catch (_: IOException) {
                // The queue must preserve the failed attempt for retry after restore.
            }
            assertEquals(FitImportQueue.State.COMPLETED, queue.reconcile(activeSources())
                .single { it.sha256 == completedAfterBackup }.state)

            // The archive intentionally excludes the local queue journal and verified originals.
            // Exercise missing records and a damaged record across the real restore path.
            File(queueJournal(root), "$includedInBackup.job").delete()
            File(queueJournal(root), "$completedAfterBackup.job").delete()
            File(queueJournal(root), "$failedAfterBackup.job").writeText("damaged queue state\n")

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use {
                DatabaseBackup.restore(context, it)
            }

            // Only A exists in the restored active DB. Journal states cannot override it or assert B is present.
            val restoredActiveSources = activeSources()
            assertEquals(setOf(includedInBackup), restoredActiveSources)
            try {
                queue.reconcile(restoredActiveSources)
                throw AssertionError("A damaged journal must fail closed after restore")
            } catch (_: IllegalArgumentException) {
                // A journal parse error cannot be mistaken for successful reconciliation.
            }
            originalsBySha.forEach { (sha, bytes) ->
                assertArrayEquals("Restore must preserve the FIT original $sha", bytes, File(originals, "$sha.fit").readBytes())
            }
            // Removing the damaged metadata permits deterministic reconstruction from originals + active DB.
            File(queueJournal(root), "$failedAfterBackup.job").delete()
            val recovered = queue.reconcile(restoredActiveSources).associateBy { it.sha256 }
            assertEquals(FitImportQueue.State.COMPLETED, recovered.getValue(includedInBackup).state)
            assertEquals(FitImportQueue.State.PENDING, recovered.getValue(completedAfterBackup).state)
            assertEquals(FitImportQueue.State.PENDING, recovered.getValue(interruptedAfterBackup).state)
            assertEquals(FitImportQueue.State.PENDING, recovered.getValue(failedAfterBackup).state)

            val replay = importPending()
            assertEquals(3, replay.filesImported)
            assertTrue("Restore should retain the backed-up active source", includedInBackup in activeSources())
            assertEquals(originalsBySha.keys, activeSources())
            val jobs = queue.reconcile(activeSources()).associateBy { it.sha256 }
            assertTrue(jobs.values.all { it.state == FitImportQueue.State.COMPLETED })
            originalsBySha.forEach { (sha, bytes) ->
                assertArrayEquals(bytes, File(originals, "$sha.fit").readBytes())
            }
            CirqaDatabase(context).use { db ->
                val activeRows = db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_generation_observations o " +
                        "JOIN fit_active_generations a ON a.generation_id=o.generation_id",
                    null
                ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                assertEquals("One active observation per distinct source", 4, activeRows)
                assertEquals(originalsBySha.keys, db.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ))
            }

            // A second pass must be a no-op, including for previously completed journal records.
            assertEquals(0, importPending().filesImported)
            CirqaDatabase(context).use { db ->
                val activeRows = db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_generation_observations o " +
                        "JOIN fit_active_generations a ON a.generation_id=o.generation_id",
                    null
                ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                assertEquals(4, activeRows)
            }

            // A legacy v10 database backup has no queue journal. Its restored DB is authoritative;
            // all local originals must become pending and replay safely.
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(emptyVersionTenBackup())).use {
                DatabaseBackup.restore(context, it)
            }
            assertTrue("Legacy backup contains no active FIT generations", activeSources().isEmpty())
            val afterLegacyRestore = queue.reconcile(activeSources())
            assertEquals(4, afterLegacyRestore.size)
            assertTrue(afterLegacyRestore.all { it.state == FitImportQueue.State.PENDING })
            assertEquals(4, importPending().filesImported)
            assertEquals(originalsBySha.keys, activeSources())
            originalsBySha.forEach { (sha, bytes) ->
                assertArrayEquals("Legacy restore replay preserves original $sha", bytes, File(originals, "$sha.fit").readBytes())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun restoreDuringInflightSqliteImportReconcilesCommittedQueueStateAgainstRestoredDatabase() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-restore-inflight-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(context.filesDir, "verified_fit")
        val queue = FitImportQueue(originals, File(context.filesDir, "fit_import_queue"))
        val first = queue.saveAndEnqueue(syntheticMonitoringFit(72))
        CirqaDatabase(context).use { db ->
            assertEquals(FitImportQueue.State.COMPLETED, queue.process(first.sha256) { original ->
                CirqaFitBackfill.importVerifiedFile(original, db, "restore-inflight-test")
            }.state)
        }
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        val second = queue.saveAndEnqueue(syntheticMonitoringFit(73))
        val committed = CountDownLatch(1)
        val continueWorker = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val worker = executor.submit<FitImportQueue.Job> {
            queue.process(second.sha256) { original ->
                CirqaDatabase(context).use { db ->
                    checkNotNull(CirqaFitBackfill.importVerifiedFile(
                        original,
                        db,
                        "restore-inflight-test",
                        onAfterSqliteCommit = {
                            committed.countDown()
                            check(continueWorker.await(30, TimeUnit.SECONDS)) { "Timed out waiting for restore test" }
                        }
                    ))
                }
            }
        }

        try {
            assertTrue("Worker must commit the second SQLite generation before restore", committed.await(30, TimeUnit.SECONDS))
            assertEquals(setOf(first.sha256, second.sha256), activeSources(context))
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive)).use {
                DatabaseBackup.restore(context, it)
            }
            assertEquals(setOf(first.sha256), activeSources(context))

            // The import process remains alive across restore and now writes COMPLETED after
            // the restored DB has removed its generation. Reconciliation must distrust that bit.
            continueWorker.countDown()
            assertEquals(FitImportQueue.State.COMPLETED, worker.get(30, TimeUnit.SECONDS).state)
            val recovered = queue.reconcile(activeSources(context)).associateBy { it.sha256 }
            assertEquals(FitImportQueue.State.COMPLETED, recovered.getValue(first.sha256).state)
            assertEquals(FitImportQueue.State.PENDING, recovered.getValue(second.sha256).state)
            CirqaDatabase(context).use { db ->
                val replay = CirqaFitBackfill(
                    originals,
                    db,
                    currentSources = db.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    ),
                    importQueue = queue
                ).run()
                assertEquals(1, replay.filesImported)
            }
            assertEquals(setOf(first.sha256, second.sha256), activeSources(context))
            assertEquals(FitImportQueue.State.COMPLETED,
                queue.reconcile(activeSources(context)).single { it.sha256 == second.sha256 }.state)
            assertArrayEquals(syntheticMonitoringFit(73), File(originals, "${second.sha256}.fit").readBytes())
        } finally {
            continueWorker.countDown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    private fun activeSources(context: Context): Set<String> = CirqaDatabase(context).use { db ->
        db.fitSourcesWithActiveGeneration(
            FitHistoricalObservations.DECODER_VERSION,
            FitHistoricalObservations.PROFILE_VERSION
        )
    }

    private fun emptyVersionTenBackup(): ByteArray {
        val entries = listOf(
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
        val manifestEntries = JSONObject()
        entries.forEach { name -> manifestEntries.put(name, JSONObject().put("records", 0).put("bytes", 0).put("sha256", emptySha)) }
        val manifest = JSONObject()
            .put("format", "de.pulselibre.local-database-backup")
            .put("version", 10)
            .put("app_id", "de.pulselibre")
            .put("created_at", "2026-11-18T00:00:00Z")
            .put("encryption", "none")
            .put("entries", manifestEntries)
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                (entries + "manifest.json").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    if (name == "manifest.json") zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun queueJournal(root: File) = File(root, "fit_import_queue")

    private fun isolatedContext(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
