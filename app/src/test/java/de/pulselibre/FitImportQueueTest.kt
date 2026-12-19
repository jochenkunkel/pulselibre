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
        assertEquals(FitImportQueue.State.COMPLETED, queue.process(saved.sha256) { calls++; 1 }.state)
        val reopened = FitImportQueue(originals, journal)
        reopened.saveAndEnqueue(bytes)
        assertEquals(FitImportQueue.State.COMPLETED, reopened.process(saved.sha256) { calls++; 1 }.state)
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
        assertEquals(FitImportQueue.State.COMPLETED, job.state)
        assertEquals(2, job.attempts)
    }

    @Test fun failedImportIsRetriedAndAuthoritativeGenerationRepairsCommitGap() = withQueue { originals, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        assertThrows(IOException::class.java) { queue.process(saved.sha256) { throw IOException("test") } }
        val reopened = FitImportQueue(originals, journal)
        assertEquals(FitImportQueue.State.FAILED, reopened.reconcile(emptySet()).single().state)
        assertEquals(2, reopened.process(saved.sha256) { 1 }.attempts)
        assertEquals(FitImportQueue.State.PENDING, reopened.reconcile(emptySet()).single().state)
        File(journal, "${saved.sha256}.job").writeText("RUNNING 3\n")
        val committed = reopened.reconcile(setOf(saved.sha256)).single()
        assertEquals(FitImportQueue.State.COMPLETED, committed.state)
        assertEquals(3, committed.attempts)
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
            assertEquals(FitImportQueue.State.COMPLETED, a.get(5, TimeUnit.SECONDS).state)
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
        assertEquals(FitImportQueue.State.COMPLETED, queue.reconcile(setOf(saved.sha256)).single().state)
        assertTrue(saved.file.isFile)
        assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
    }

    @Test fun invalidJobCanBeReevaluatedAfterDecoderOrRestoreChange() = withQueue { _, _, queue ->
        val saved = queue.saveAndEnqueue(fit())
        assertEquals(FitImportQueue.State.INVALID, queue.process(saved.sha256) { null }.state)
        assertEquals(FitImportQueue.State.PENDING, queue.reconcile(emptySet()).single().state)
        assertEquals(FitImportQueue.State.COMPLETED, queue.process(saved.sha256) { 1 }.state)
    }

    @Test fun restoredDatabaseOverridesStaleQueueForEveryState() = withQueue { _, journal, queue ->
        val saved = queue.saveAndEnqueue(fit())
        for (state in FitImportQueue.State.values()) {
            File(journal, "${saved.sha256}.job").writeText("${state.name} 1\n")
            assertEquals(FitImportQueue.State.COMPLETED, queue.reconcile(setOf(saved.sha256)).single().state)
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
        assertEquals(FitImportQueue.State.COMPLETED, reopened.process(saved.sha256) { 1 }.state)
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
        assertEquals(FitImportQueue.State.COMPLETED, reopened.reconcile(active).single().state)
        reopened.process(saved.sha256) { fail("committed source must not be reimported"); 1 }
        assertEquals(1, active.size)
        assertArrayEquals(bytes, saved.file.readBytes())
    }

}
