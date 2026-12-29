package de.pulselibre

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FitImportJournalDiagnosticsTest {
    private fun key(c: Char) = c.toString().repeat(64)

    private fun jobLine(
        state: String,
        attempts: Int,
        retryAt: Long = 0L,
        error: String = "-",
        decoder: String = "17",
        profile: String = "21.223.0",
        source: String = "cirqa-fit"
    ) = "v2|$state|$attempts|$retryAt|$decoder|$profile|$source|$error\n"

    private fun writeJob(dir: File, sha: String, text: String) {
        dir.mkdirs()
        File(dir, "$sha.job").writeText(text, Charsets.UTF_8)
    }

    private fun tempDir(label: String): File =
        Files.createTempDirectory("fit-diag-$label-").toFile()

    private fun snapshot(
        fitImport: FitImportDiagnostics?,
        capturedAtMs: Long,
        tableCounts: Map<String, Long?> = emptyMap()
    ) = DiagnosticsSnapshot(
        appVersion = "2.0.0_build1", androidRelease = "15", sdkInt = 35, deviceModel = "synthetic",
        dbIntegrity = "ok", dbBytes = 1024L, tableCounts = tableCounts,
        verifiedFitFiles = 0, verifiedFitBytes = 0L, recorderFlagFresh = false, serviceAlive = false,
        lastReadingAgeSeconds = null, heartbeatAgeSeconds = null, bluetoothEnabled = null,
        permissionConnect = false, permissionScan = false, permissionNotifications = false,
        fitInventory = "FIT Offline-Inventur",
        fitImport = fitImport, capturedAtMs = capturedAtMs
    )

    @Test fun readsAllStatesAttemptsErrorCategoriesAndRetryAges() {
        val root = tempDir("states")
        try {
            val journal = File(root, "fit_import_queue").apply { mkdirs() }
            val now = 1_800_000_000_000L
            writeJob(journal, key('a'), jobLine("PENDING", 0))
            writeJob(journal, key('b'), jobLine("RUNNING", 1))
            writeJob(journal, key('c'), jobLine("RETRY", 3, now - 120_000L, "IOException"))
            writeJob(journal, key('d'), jobLine("RETRY", 2, now + 300_000L, "PatientSecretCode"))
            writeJob(journal, key('e'), jobLine("FAILED", 5, error = "SQLiteFullException"))
            writeJob(journal, key('f'), jobLine("COMPLETE", 1))
            writeJob(journal, key('0'), jobLine("INVALID", 0, error = "InvalidFit"))
            writeJob(journal, key('1'), "COMPLETED 2\n")
            writeJob(journal, key('2'), "FAILED 4\n")

            val result = FitImportDiagnosticsReader.collect(
                journal, File(root, "verified_fit"), DatabaseDiagnosticsData(), now
            )
            val j = result.journal
            assertTrue(j.available)
            assertEquals(j.toString(), 9, j.readableJobs)
            assertEquals(j.toString(), 0, j.corruptJobFiles)
            assertEquals(
                mapOf(
                    FitImportQueue.State.PENDING to 1,
                    FitImportQueue.State.RUNNING to 1,
                    FitImportQueue.State.RETRY to 3,
                    FitImportQueue.State.FAILED to 1,
                    FitImportQueue.State.COMPLETE to 2,
                    FitImportQueue.State.INVALID to 1
                ),
                j.states
            )
            assertEquals(18L, j.attemptsTotal)
            assertEquals(5, j.attemptsMax)
            assertEquals(7, j.jobsWithAttempts)
            assertEquals(
                mapOf(
                    FitImportErrorCategory.IO to 1,
                    FitImportErrorCategory.OTHER to 1,
                    FitImportErrorCategory.SQLITE to 1,
                    FitImportErrorCategory.INVALID_FIT to 1
                ),
                j.errorCategories
            )
            assertEquals(1, j.retryDue)
            assertEquals(1, j.retryScheduled)
            assertEquals(1, j.retryWithoutTime)
            assertEquals(120L, j.oldestOverdueRetrySeconds)
            assertEquals(300L, j.nextRetryInSeconds)
            // Originals directory absent is a reliably empty local set; database remains explicitly unknown.
            assertTrue(result.correspondence.originalsAvailable)
            assertEquals(0, result.correspondence.originals)
            assertEquals(0, result.correspondence.journalJobsWithOriginal)
            assertEquals(9, result.correspondence.journalJobsWithoutOriginal)
            assertNull(result.correspondence.databaseSources)
            assertNull(result.correspondence.completeJobsInDatabase)
            assertNull(result.correspondence.databaseFitObservations)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun missingAndUnreadableJournalAreExplicitlyUnknown() {
        val root = tempDir("missing")
        try {
            val missing = File(root, "absent")
            val result = FitImportDiagnosticsReader.collect(
                missing, File(root, "verified_fit"), DatabaseDiagnosticsData(), 1_800_000_000_000L
            )
            assertFalse(result.journal.available)
            assertNull(result.journal.readableJobs)
            assertNull(result.journal.states)
            assertNull(result.journal.attemptsTotal)
            assertNull(result.journal.errorCategories)
            assertNull(result.journal.retryDue)
            val text = DiagnosticsFormat.fitImport(snapshot(result, 1_800_000_000_000L))
            assertTrue(text, text.contains("Journal: nicht vorhanden oder nicht lesbar"))
            assertTrue(text, text.contains("Zustände, Versuche, Fehlerkategorien und Retry: unbekannt"))
            assertFalse(text, text.contains("PENDING 0"))

            val fileInsteadOfDirectory = File(root, "not-a-directory").apply { writeText("x") }
            val unreadable = FitImportDiagnosticsReader.collect(
                fileInsteadOfDirectory, File(root, "verified_fit"), DatabaseDiagnosticsData(), 1_800_000_000_000L
            )
            assertFalse(unreadable.journal.available)
            assertNull(unreadable.journal.readableJobs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptAndUnsafeJournalEntriesAreCountedAndOtherJobsRemainReadable() {
        val root = tempDir("corrupt")
        try {
            val journal = File(root, "fit_import_queue").apply { mkdirs() }
            writeJob(journal, key('a'), jobLine("PENDING", 1))
            File(journal, "bad.job").writeText("v2|PENDING|1\n")
            writeJob(journal, "not-a-sha", jobLine("COMPLETE", 1))
            File(journal, "unexpected-name.job").mkdirs()
            File(journal, "queue.lock").writeText("lock")
            File(journal, "worker.lock").writeText("lock")
            File(journal, "ignored.tmp").writeText("temp")

            val result = FitImportDiagnosticsReader.collect(
                journal, File(root, "verified_fit"), DatabaseDiagnosticsData(), 1_800_000_000_000L
            )
            val j = result.journal
            assertTrue(j.available)
            assertEquals(1, j.readableJobs)
            assertEquals(3, j.corruptJobFiles)
            assertEquals(1, j.states?.get(FitImportQueue.State.PENDING))
            assertEquals(0, j.states?.get(FitImportQueue.State.COMPLETE))
            assertEquals(1L, j.attemptsTotal)
            val text = DiagnosticsFormat.fitImport(snapshot(result, 1_800_000_000_000L))
            assertTrue(text, text.contains("Lesbare Jobs: 1; beschädigte/unlesbare Jobdateien: 3"))
            assertFalse(text, text.contains("bad.job"))
            assertFalse(text, text.contains("not-a-sha"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aggregatesCorrespondenceWithoutLeakingHashesNamesErrorsOrSamples() {
        val root = tempDir("correspondence")
        try {
            val now = 1_800_000_000_000L
            val journal = File(root, "fit_import_queue").apply { mkdirs() }
            writeJob(journal, key('a'), jobLine("COMPLETE", 1))
            writeJob(journal, key('b'), jobLine("COMPLETE", 1))
            writeJob(journal, key('c'), jobLine("PENDING", 0))
            writeJob(journal, key('d'), jobLine("FAILED", 5, error = "PatientSecret1"))
            val originals = File(root, "verified_fit").apply { mkdirs() }
            File(originals, "${key('a')}.fit").writeBytes(byteArrayOf(1))
            File(originals, "${key('c')}.fit").writeBytes(byteArrayOf(2))
            File(originals, "${key('e')}.fit").writeBytes(byteArrayOf(3))
            File(originals, "not-a-key.fit").writeBytes(byteArrayOf(4))
            val database = DatabaseDiagnosticsData(
                integrity = "ok",
                tableCounts = linkedMapOf(
                    "observations" to 42L, "fit_sources" to 4L, "fit_observation_provenance" to 10L
                ),
                databaseBytes = 4096L,
                sampleIds = setOf("sample-secret-value"),
                sourceHashes = setOf(key('a'), key('d'), key('f'), key('0')),
                databaseAvailable = true,
                sourceHashesAvailable = true,
                fitReferenceAnomalies = 2L
            )
            val result = FitImportDiagnosticsReader.collect(journal, originals, database, now)
            val c = result.correspondence
            assertTrue(c.originalsAvailable)
            assertEquals(3, c.originals)
            assertEquals(2, c.journalJobsWithOriginal)
            assertEquals(2, c.journalJobsWithoutOriginal)
            assertEquals(1, c.originalsWithoutJournal)
            assertEquals(1, c.completeJobsInDatabase)
            assertEquals(1, c.completeJobsMissingInDatabase)
            assertEquals(1, c.nonCompleteJobsInDatabase)
            assertEquals(4L, c.databaseSources)
            assertEquals(2, c.databaseSourcesWithoutJournal)
            assertEquals(1, c.databaseSourcesWithOriginal)
            assertEquals(3, c.databaseSourcesWithoutOriginal)
            assertEquals(10L, c.databaseFitObservations)
            assertEquals(2L, c.databaseInconsistentFitReferences)

            val report = DiagnosticsFormat.exportPackage(
                snapshot(result, now, database.tableCounts), "29.12.2026 19:00"
            )
            assertTrue(report, report.contains("COMPLETE mit Quelle 1; COMPLETE ohne Quelle 1; andere Zustände mit Quelle 1"))
            assertTrue(report, report.contains("Datenbank-FIT-Quellen: 4; FIT-Beobachtungszeilen: 10; inkonsistente FIT-Referenzen: 2"))
            assertTrue(report, report.contains("sonstige Kategorie: 1"))
            assertFalse("raw error code must not be exported", report.contains("PatientSecret1"))
            assertFalse("sample id must not be exported", report.contains("sample-secret-value"))
            assertFalse("hashes must not be exported", Regex("[0-9a-f]{64}").containsMatchIn(report))
            assertFalse("FIT filenames must not be exported", report.contains(".fit"))
            assertFalse(report.contains(key('a')))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun unavailableDatabaseValuesRemainUnknownInsteadOfZero() {
        val root = tempDir("db-unknown")
        try {
            val journal = File(root, "fit_import_queue").apply { mkdirs() }
            writeJob(journal, key('a'), jobLine("COMPLETE", 1))
            val partial = DatabaseDiagnosticsData(
                integrity = "ok",
                tableCounts = linkedMapOf("fit_sources" to null, "fit_observation_provenance" to 0L),
                databaseAvailable = false,
                sourceHashesAvailable = false,
                fitReferenceAnomalies = null
            )
            val result = FitImportDiagnosticsReader.collect(journal, File(root, "missing-originals"), partial, 1_800_000_000_000L)
            val c = result.correspondence
            assertNull(c.databaseSources)
            assertNull(c.completeJobsInDatabase)
            assertNull(c.completeJobsMissingInDatabase)
            assertNull(c.nonCompleteJobsInDatabase)
            assertNull(c.databaseSourcesWithoutJournal)
            assertNull(c.databaseSourcesWithOriginal)
            assertNull(c.databaseSourcesWithoutOriginal)
            assertNull(c.databaseInconsistentFitReferences)
            assertEquals(0L, c.databaseFitObservations)
            val text = DiagnosticsFormat.fitImport(snapshot(result, 1_800_000_000_000L, partial.tableCounts))
            assertTrue(text, text.contains("COMPLETE mit Quelle unbekannt"))
            assertTrue(text, text.contains("Datenbank-FIT-Quellen: unbekannt"))
            assertTrue(text, text.contains("FIT-Beobachtungszeilen: 0"))
            assertTrue(text, text.contains("inkonsistente FIT-Referenzen: unbekannt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readsJobsWrittenAndTransitionedByTheExistingQueue() {
        val root = tempDir("queue-integration")
        try {
            val originals = File(root, "verified_fit")
            val journal = File(root, "fit_import_queue")
            val data = byteArrayOf(0x40, 0, 0, 20, 0, 2, 253.toByte(), 4, 0x86.toByte(), 3, 1, 2,
                0, 0x10, 0x27, 0, 0x10, 72)
            val bytes = ByteArray(14 + data.size + 2)
            bytes[0] = 14; bytes[1] = 0x20; bytes[2] = 0x64; bytes[4] = data.size.toByte()
            ".FIT".toByteArray().copyInto(bytes, 8)
            fun crcAt(offset: Int) {
                val crc = FitFileHeader.crc16(bytes, 0, offset)
                bytes[offset] = crc.toByte()
                bytes[offset + 1] = (crc ushr 8).toByte()
            }
            crcAt(12)
            data.copyInto(bytes, 14)
            crcAt(bytes.size - 2)
            val queue = FitImportQueue(originals, journal)
            val now = 1_800_000_000_000L
            val saved = queue.saveAndEnqueue(bytes)

            val pending = FitImportDiagnosticsReader.collect(journal, originals, DatabaseDiagnosticsData(), now)
            assertEquals(1, pending.journal.states?.get(FitImportQueue.State.PENDING))
            assertEquals(0L, pending.journal.attemptsTotal)
            assertEquals(1, pending.correspondence.journalJobsWithOriginal)

            try {
                queue.process(saved.sha256, now) { throw IOException("SyntheticSecretMessage") }
            } catch (_: IOException) {
                // Expected persisted RETRY for the second diagnostic snapshot.
            }
            val retry = FitImportDiagnosticsReader.collect(journal, originals, DatabaseDiagnosticsData(), now)
            assertEquals(1, retry.journal.states?.get(FitImportQueue.State.RETRY))
            assertEquals(1L, retry.journal.attemptsTotal)
            assertEquals(1, retry.journal.retryScheduled)
            assertEquals(60L, retry.journal.nextRetryInSeconds)
            assertEquals(mapOf(FitImportErrorCategory.IO to 1), retry.journal.errorCategories)
            assertFalse(DiagnosticsFormat.fitImport(snapshot(retry, now)).contains("SyntheticSecretMessage"))

            assertEquals(
                FitImportQueue.State.COMPLETE,
                queue.process(saved.sha256, now + 60_000L) { 1 }.state
            )
            val complete = FitImportDiagnosticsReader.collect(journal, originals, DatabaseDiagnosticsData(), now + 60_000L)
            assertEquals(1, complete.journal.states?.get(FitImportQueue.State.COMPLETE))
            assertEquals(2L, complete.journal.attemptsTotal)
            assertEquals(emptyMap<FitImportErrorCategory, Int>(), complete.journal.errorCategories)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readerAndFormatterDoNotModifyJournalOrOriginalFiles() {
        val root = tempDir("readonly")
        try {
            val journal = File(root, "fit_import_queue").apply { mkdirs() }
            writeJob(journal, key('a'), jobLine("COMPLETE", 1))
            writeJob(journal, key('b'), jobLine("RETRY", 2, 1_900_000_000_000L, "IOException"))
            File(journal, "corrupt.job").writeText("broken")
            val originals = File(root, "verified_fit").apply { mkdirs() }
            File(originals, "${key('a')}.fit").writeBytes(byteArrayOf(1, 2, 3))
            val beforeJournal = journal.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
            val beforeOriginals = originals.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
            val result = FitImportDiagnosticsReader.collect(journal, originals, DatabaseDiagnosticsData(), 1_800_000_000_000L)
            DiagnosticsFormat.exportPackage(snapshot(result, 1_800_000_000_000L), "29.12.2026 19:00")
            val afterJournal = journal.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
            val afterOriginals = originals.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
            assertEquals(beforeJournal, afterJournal)
            assertEquals(beforeOriginals, afterOriginals)
            assertFalse(File(journal, "queue.lock").exists())
            assertFalse(File(journal, "worker.lock").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
