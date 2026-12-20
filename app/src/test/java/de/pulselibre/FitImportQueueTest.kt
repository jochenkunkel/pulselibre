package de.pulselibre

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class FitImportQueueTest {
    private fun fit(): ByteArray {
        val data = byteArrayOf(0x40, 0, 0, 20, 0, 2, 253.toByte(), 4, 0x86.toByte(), 3, 1, 2,
            0, 0x10, 0x27, 0, 0x10, 72)
        val file = ByteArray(14 + data.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        file[4] = data.size.toByte()
        ".FIT".toByteArray().copyInto(file, 8)
        fun crcAt(offset: Int) {
            val crc = FitFileHeader.crc16(file, 0, offset)
            file[offset] = crc.toByte()
            file[offset + 1] = (crc ushr 8).toByte()
        }
        crcAt(12)
        data.copyInto(file, 14)
        crcAt(file.size - 2)
        return file
    }

    private fun withQueue(block: (File, File, FitImportQueue) -> Unit) {
        val root = Files.createTempDirectory("fit-queue-test").toFile()
        try {
            val originals = File(root, "verified_fit")
            val journal = File(root, "import_queue")
            block(originals, journal, FitImportQueue(originals, journal))
        } finally { root.deleteRecursively() }
    }

    @Test fun duplicateEnqueuePreservesOriginalAndCompletedState() = withQueue { originals, journal, queue ->
        val bytes = fit()
        val saved = queue.saveAndEnqueue(bytes)
        assertEquals(saved.sha256, queue.saveAndEnqueue(bytes).sha256)
        assertEquals(1, queue.reconcile(emptySet()).size)
        var calls = 0
        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { calls++; 1 }.state)
        val reopened = FitImportQueue(originals, journal)
        reopened.saveAndEnqueue(bytes)
        assertEquals(FitImportQueue.State.COMPLETE, reopened.process(saved.sha256) { calls++; 1 }.state)
        assertEquals(1, calls)
        assertArrayEquals(bytes, saved.file.readBytes())
    }

    @Test fun reconciliationRepairsArchiveBeforeEnqueueAndInterruptedImport() = withQueue { originals, journal, queue ->
        val saved = CirqaVerifiedFitStore(originals).saveVerified(fit())
        assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
        // Simulate process death after the durable claim but before completion.
        File(journal, "${saved.sha256}.job").writeText("RUNNING 1\n")
        val reopened = FitImportQueue(originals, journal)
        assertEquals(FitImportQueue.State.PENDING, reopened.reconcile(emptySet()).single().state)
        val job = reopened.process(saved.sha256) { 1 }
        assertEquals(FitImportQueue.State.COMPLETE, job.state)
        assertEquals(2, job.attempts)
    }

    @Test fun failedImportWaitsForDurableRetryTimeAndAuthoritativeGenerationRepairsCommitGap() = withQueue { originals, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        val now = 1_000L
        assertThrows(IOException::class.java) {
            queue.process(saved.sha256, now) { throw IOException("test") }
        }
        val reopened = FitImportQueue(originals, journal)
        val retry = reopened.reconcile(emptySet(), now).single()
        assertEquals(FitImportQueue.State.RETRY, retry.state)
        assertEquals(now + FitImportQueue.RETRY_BASE_MS, retry.retryAtEpochMillis)
        assertEquals("IOException", retry.lastErrorCode)
        assertEquals(FitImportQueue.State.RETRY,
            reopened.process(saved.sha256, retry.retryAtEpochMillis - 1) { fail("retry ran early"); 1 }.state)
        assertEquals(FitImportQueue.State.PENDING,
            reopened.reconcile(emptySet(), retry.retryAtEpochMillis).single().state)
        assertEquals(2, reopened.process(saved.sha256, retry.retryAtEpochMillis) { 1 }.attempts)
        assertEquals(FitImportQueue.State.PENDING,
            reopened.reconcile(emptySet(), retry.retryAtEpochMillis + FitImportQueue.RETRY_BASE_MS).single().state)
        File(journal, "${saved.sha256}.job").writeText("RUNNING 3\n")
        val committed = reopened.reconcile(setOf(saved.sha256), retry.retryAtEpochMillis).single()
        assertEquals(FitImportQueue.State.COMPLETE, committed.state)
        assertEquals(3, committed.attempts)
    }

    @Test fun retryBackoffIsBoundedAndTerminalFailureRetainsOriginal() = withQueue { _, _, queue ->
        val saved = queue.saveAndEnqueue(fit())
        var now = 10_000L
        repeat(FitImportQueue.MAX_ATTEMPTS) { index ->
            if (index > 0) {
                assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet(), now).single().state)
            }
            assertThrows(IOException::class.java) {
                queue.process(saved.sha256, now) { throw IOException("private detail is not persisted") }
            }
            val stored = queue.reconcile(emptySet(), now).single()
            assertEquals(index + 1, stored.attempts)
            assertEquals("IOException", stored.lastErrorCode)
            if (index + 1 < FitImportQueue.MAX_ATTEMPTS) {
                assertEquals(FitImportQueue.State.RETRY, stored.state)
                assertEquals(now + FitImportQueue.retryDelayMs(index + 1), stored.retryAtEpochMillis)
                assertTrue(FitImportQueue.retryDelayMs(index + 1) <= FitImportQueue.RETRY_MAX_MS)
                now = stored.retryAtEpochMillis
            } else {
                assertEquals(FitImportQueue.State.FAILED, stored.state)
                assertEquals(0L, stored.retryAtEpochMillis)
            }
        }
        assertEquals(FitImportQueue.State.FAILED,
            queue.process(saved.sha256, now) { fail("terminal failure retried without policy change"); 1 }.state)
        assertTrue(saved.file.isFile)
    }

    @Test fun cooperativeCancellationReturnsClaimWithoutConsumingRetryAttempt() = withQueue { _, _, queue ->
        val saved = queue.saveAndEnqueue(fit())
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            queue.process(saved.sha256) { throw java.util.concurrent.CancellationException("cancel") }
        }
        val resumed = queue.reconcile(emptySet()).single()
        assertEquals(FitImportQueue.State.PENDING, resumed.state)
        assertEquals(0, resumed.attempts)
        assertTrue(saved.file.isFile)
    }

    @Test fun decoderTargetChangeRequeuesAndPersistsTargetVersions() = withQueue { originals, journal, queue ->
        val saved = queue.saveAndEnqueue(fit(), decoderVersion = "16", profileVersion = "21.222.0")
        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { 1 }.state)
        val reopened = FitImportQueue(originals, journal)
        val decoderUpgrade = reopened.reconcile(
            emptySet(), decoderVersion = "17", profileVersion = "21.222.0"
        ).single()
        assertEquals(FitImportQueue.State.PENDING, decoderUpgrade.state)
        assertEquals(0, decoderUpgrade.attempts)
        assertEquals("17", decoderUpgrade.decoderVersion)
        assertEquals("21.222.0", decoderUpgrade.profileVersion)
        assertEquals(FitImportQueue.SOURCE_IDENTITY, decoderUpgrade.sourceIdentity)
        assertEquals(FitImportQueue.State.COMPLETE, reopened.process(saved.sha256) { 1 }.state)

        val profileUpgrade = reopened.reconcile(
            emptySet(), decoderVersion = "17", profileVersion = "21.223.0"
        ).single()
        assertEquals(FitImportQueue.State.PENDING, profileUpgrade.state)
        assertEquals(0, profileUpgrade.attempts)
        assertEquals("17", profileUpgrade.decoderVersion)
        assertEquals("21.223.0", profileUpgrade.profileVersion)
    }

    @Test fun bandSourceIdentityChangeRequeuesSameOriginalForNewSource() = withQueue { originals, journal, queue ->
        val saved = queue.saveAndEnqueue(fit(), sourceIdentity = "band-a")
        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { 1 }.state)

        val reopened = FitImportQueue(originals, journal)
        val changedSource = reopened.reconcile(emptySet(), sourceIdentity = "band-b").single()

        assertEquals(FitImportQueue.State.PENDING, changedSource.state)
        assertEquals(0, changedSource.attempts)
        assertEquals("band-b", changedSource.sourceIdentity)
        assertTrue(File(originals, "${saved.sha256}.fit").isFile)
    }

    @Test fun legacyAp1JournalStatesMigrateFailClosedToCurrentRetryModel() = withQueue { _, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        File(journal, "${saved.sha256}.job").writeText("FAILED 2\n")
        val recoveredFailure = queue.reconcile(emptySet(), nowEpochMillis = 1L).single()
        assertEquals(FitImportQueue.State.PENDING, recoveredFailure.state)
        assertEquals(2, recoveredFailure.attempts)
        File(journal, "${saved.sha256}.job").writeText("COMPLETED 3\n")
        assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
        assertTrue(saved.file.isFile)
    }

    @Test fun concurrentWorkersCannotImportSameJobTwice() = withQueue { originals, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(3)
        try {
            val a = workers.submit<FitImportQueue.Job> {
                queue.process(saved.sha256) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); 1 }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val b = workers.submit<FitImportQueue.Job> {
                FitImportQueue(originals, journal).process(saved.sha256) { error("duplicate import") }
            }
            val enqueue = workers.submit<CirqaVerifiedFitStore.Saved> { queue.saveAndEnqueue(fit()) }
            assertEquals(saved.sha256, enqueue.get(5, TimeUnit.SECONDS).sha256)
            release.countDown()
            assertEquals(FitImportQueue.State.COMPLETE, a.get(5, TimeUnit.SECONDS).state)
            assertEquals(1, b.get(5, TimeUnit.SECONDS).attempts)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun invalidImportRetainsOriginal() = withQueue { _, _, queue ->
        val saved = queue.saveAndEnqueue(fit())
        assertEquals(FitImportQueue.State.INVALID, queue.process(saved.sha256) { null }.state)
        assertTrue(saved.file.isFile)
    }
    @Test fun corruptJournalFailsClosedAndOriginalSurvives() = withQueue { _, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        File(journal, "${saved.sha256}.job").writeText("corrupt")
        assertThrows(IllegalArgumentException::class.java) { queue.reconcile(emptySet()) }
        assertTrue(saved.file.isFile)
    }

    @Test fun missingJournalIsRebuiltFromOriginalAndActiveState() = withQueue { _, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        assertTrue(File(journal, "${saved.sha256}.job").delete())
        assertEquals(FitImportQueue.State.COMPLETE, queue.reconcile(setOf(saved.sha256)).single().state)
        assertTrue(saved.file.isFile)
        assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
    }

    @Test fun missingOriginalIsTerminalAndCanRecoverWhenVerifiedOriginalReturns() = withQueue { _, _, queue ->
        val bytes = fit()
        val saved = queue.saveAndEnqueue(bytes)
        assertTrue(saved.file.delete())

        val missing = queue.reconcile(emptySet()).single()
        assertEquals(FitImportQueue.State.INVALID, missing.state)
        assertEquals("MissingOriginal", missing.lastErrorCode)
        assertEquals(FitImportQueue.State.INVALID, queue.reconcile(emptySet()).single().state)

        val restored = queue.saveAndEnqueue(bytes)
        assertEquals(saved.sha256, restored.sha256)
        val pending = queue.reconcile(emptySet()).single()
        assertEquals(FitImportQueue.State.PENDING, pending.state)
        assertEquals(0, pending.attempts)
        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { 1 }.state)
        assertTrue(restored.file.isFile)
    }

    @Test fun unchangedInvalidJobStaysTerminalUntilDecoderTargetChanges() = withQueue { _, _, queue ->
        val saved = queue.saveAndEnqueue(fit(), decoderVersion = "16", profileVersion = "21.222.0")
        assertEquals(FitImportQueue.State.INVALID, queue.process(saved.sha256) { null }.state)
        val unchanged = queue.reconcile(emptySet(), decoderVersion = "16", profileVersion = "21.222.0").single()
        assertEquals(FitImportQueue.State.INVALID, unchanged.state)
        assertEquals("InvalidFit", unchanged.lastErrorCode)
        assertEquals(1, unchanged.attempts)
        assertEquals(FitImportQueue.State.INVALID,
            queue.process(saved.sha256) { fail("terminal invalid source must not be decoded again"); 1 }.state)
        val targetChange = queue.reconcile(emptySet(), decoderVersion = "17", profileVersion = "21.222.0").single()
        assertEquals(FitImportQueue.State.PENDING, targetChange.state)
        assertEquals(0, targetChange.attempts)
        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { 1 }.state)
        assertTrue(saved.file.isFile)
    }

    @Test fun restoredDatabaseOverridesStaleQueueForEveryState() = withQueue { _, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        for (state in FitImportQueue.State.values()) {
            File(journal, "${saved.sha256}.job").writeText("${state.name} 1\n")
            assertEquals(FitImportQueue.State.COMPLETE, queue.reconcile(setOf(saved.sha256)).single().state)
            assertTrue(saved.file.isFile)
            assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
        }
    }

    @Test fun abruptTerminationAfterClaimRecoversWithoutDiscardingOriginal() = withQueue { originals, journal, queue ->
        val bytes = fit()
        val saved = queue.saveAndEnqueue(bytes)
        class SimulatedProcessDeath : Error()
        try {
            queue.process(saved.sha256) { throw SimulatedProcessDeath() }
            fail("expected simulated termination")
        } catch (_: SimulatedProcessDeath) { }
        val reopened = FitImportQueue(originals, journal)
        assertEquals(FitImportQueue.State.PENDING, reopened.reconcile(emptySet()).single().state)
        assertArrayEquals(bytes, saved.file.readBytes())
        assertEquals(FitImportQueue.State.COMPLETE, reopened.process(saved.sha256) { 1 }.state)
    }

    @Test fun databaseCommitBeforeJournalCompletionDoesNotReimport() = withQueue { originals, journal, queue ->
        val bytes = fit()
        val saved = queue.saveAndEnqueue(bytes)
        val active = mutableSetOf<String>()
        class SimulatedProcessDeath : Error()
        try {
            queue.process(saved.sha256) {
                active.add(saved.sha256)
                throw SimulatedProcessDeath()
            }
            fail("expected simulated termination")
        } catch (_: SimulatedProcessDeath) { }
        val reopened = FitImportQueue(originals, journal)
        assertEquals(FitImportQueue.State.COMPLETE, reopened.reconcile(active).single().state)
        reopened.process(saved.sha256) { fail("committed source must not be reimported"); 1 }
        assertEquals(1, active.size)
        assertArrayEquals(bytes, saved.file.readBytes())
    }

}
