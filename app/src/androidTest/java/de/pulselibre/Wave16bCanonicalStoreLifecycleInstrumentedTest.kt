package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16B Quest 1: lifecycle-owned canonical store helper (lazy, single owner, no global singleton,
 * OPEN/CLOSING/CLOSED/FAILED, physical close once, close races, typed outcomes, commit-failure retirement).
 * Isolated synthetic SQLite only; no hardware, production data, energy or release evidence.
 */
@RunWith(AndroidJUnit4::class)
class Wave16bCanonicalStoreLifecycleInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun isolated(label: String): Pair<IsolatedContext, File> {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16b-$label-").toFile()
        return IsolatedContext(base, root) to root
    }

    private fun rec(sample: String, at: Long = 1_000L, value: Double = 72.0) = CanonicalObservationRecord(
        deviceId = "w16b-device", metric = "heart_rate", measuredAtEpochMillis = at,
        value = value, unit = "bpm", sampleId = sample, receivedAtEpochMillis = at + 100L,
    )

    private fun observationCount(context: Context): Int =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use {
                it.moveToFirst(); it.getInt(0)
            }
        }

    @After fun clearHooks() {
        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        DatabaseCanonicalObservationStore.endTransactionForTest = null
        DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
    }

    @Test fun helperIsLazyReusedPerOwnerAndNeverSharedBetweenLiveAndHistoryStores() {
        val (context, root) = isolated("lazy-owned")
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val factory: (Context) -> CirqaDatabase = { ctx -> opens.incrementAndGet(); CirqaDatabase(ctx) }
        val closer: (CirqaDatabase) -> Unit = { db -> closes.incrementAndGet(); db.close() }
        val live = DatabaseCanonicalObservationStore(context, helperCloser = closer, helperFactory = factory)
        val history = DatabaseCanonicalObservationStore(context, helperCloser = closer, helperFactory = factory)
        try {
            assertEquals(CanonicalObservationStoreLifecycle.State.OPEN, live.helperState)
            assertFalse(live.helperIsOpen)
            assertEquals(0, live.helperOpenCount)

            // Invalid and immediately cancelled writes stay typed and must not lazily open/create a helper.
            assertTrue(live.appendOne(rec(" ", value = 70.0)) is CanonicalObservationWriteOutcome.Invalid)
            assertFalse(history.appendAtomic(listOf(rec("cancel"))) { true }.committed)
            assertEquals(0, opens.get())
            assertEquals(0, live.helperOpenCount)
            assertEquals(0, history.helperOpenCount)

            // First valid write opens exactly one helper; subsequent live/history calls reuse the same owner helper.
            assertTrue(live.appendOne(rec("live-a")) is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1, opens.get())
            assertEquals(1, live.helperOpenCount)
            assertEquals(0, history.helperOpenCount)
            assertTrue(live.appendOne(rec("live-a")) is CanonicalObservationWriteOutcome.IdenticalDuplicate)
            assertTrue(live.appendOne(rec("live-a", value = 73.0)) is CanonicalObservationWriteOutcome.IdentityConflict)
            assertTrue(live.appendAtomic(listOf(rec("history-a", at = 2_000L))).committed)
            assertEquals("same owner helper must be reused across live/history calls", 1, opens.get())
            assertEquals(1, live.helperOpenCount)
            assertEquals("history owner must not share the live owner's helper", 0, history.helperOpenCount)

            assertTrue(history.appendAtomic(listOf(rec("history-b", at = 3_000L))).committed)
            assertEquals(2, opens.get())
            assertEquals(1, history.helperOpenCount)
            assertTrue(live.helperIsOpen && history.helperIsOpen)

            // Closing one owner never closes the other's helper or blocks its writes.
            live.close()
            assertEquals(1, closes.get())
            assertEquals(1, live.helperCloseCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, live.helperState)
            assertTrue(history.helperIsOpen)
            assertTrue(history.appendAtomic(listOf(rec("history-c", at = 4_000L))).committed)
            assertEquals(2, opens.get())

            // No writes after close: typed storage failures, no reopen, no DB mutation.
            val before = observationCount(context)
            val closedOne = live.appendOne(rec("after-close-live", at = 5_000L))
            assertEquals("closed", (closedOne as CanonicalObservationWriteOutcome.StorageFailure).operation)
            val closedBatch = live.appendAtomic(listOf(rec("after-close-history", at = 6_000L)))
            assertFalse(closedBatch.committed)
            assertEquals(0, closedBatch.persistedCount)
            assertTrue(closedBatch.outcomes.any {
                it is CanonicalObservationWriteOutcome.StorageFailure && it.operation == "closed"
            })
            assertEquals(before, observationCount(context))
            assertEquals("closed owner must not lazily open another helper", 2, opens.get())
            assertEquals(1, live.helperOpenCount)

            // Repeated close is idempotent and performs no second physical close.
            live.close()
            live.close()
            assertEquals(1, live.helperCloseCount)
            assertEquals(1, closes.get())
            assertEquals(3, live.helperCloseRequestedCount)

            history.close()
            assertEquals(2, closes.get())
            assertEquals(1, history.helperCloseCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, history.helperState)
            assertEquals(3, observationCount(context))
        } finally {
            try { live.close() } catch (_: Throwable) {}
            try { history.close() } catch (_: Throwable) {}
            root.deleteRecursively()
        }
    }

    @Test fun closeWithoutOpenAndConcurrentCloseAreSafeAndPhysicalCloseRunsOnce() {
        val (context, root) = isolated("close-race")
        val neverOpenedCloses = AtomicInteger(0)
        val neverOpened = DatabaseCanonicalObservationStore(context,
            helperCloser = { db -> neverOpenedCloses.incrementAndGet(); db.close() },
            helperFactory = { CirqaDatabase(it) })
        try {
            neverOpened.close()
            neverOpened.close()
            assertEquals(0, neverOpenedCloses.get())
            assertEquals(0, neverOpened.helperOpenCount)
            assertEquals(0, neverOpened.helperCloseCount)
            assertEquals(2, neverOpened.helperCloseRequestedCount)
            assertEquals(1, neverOpened.helperCloseStartedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, neverOpened.helperState)
            assertTrue(neverOpened.appendOne(rec("never-opened-after-close")) is CanonicalObservationWriteOutcome.StorageFailure)
        } finally {
            try { neverOpened.close() } catch (_: Throwable) {}
        }

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeCalls = AtomicInteger(0)
        val store = DatabaseCanonicalObservationStore(context,
            helperCloser = { db ->
                closeCalls.incrementAndGet()
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "test did not release physical helper close" }
                db.close()
            },
            helperFactory = { CirqaDatabase(it) })
        val executor = Executors.newFixedThreadPool(2)
        try {
            assertTrue(store.appendOne(rec("race")) is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1, store.helperOpenCount)
            val close1 = executor.submit { store.close() }
            assertTrue("close must reach physical close", entered.await(5, TimeUnit.SECONDS))
            val close2 = executor.submit { store.close() }
            Thread.sleep(100L)
            assertFalse("second close must wait for physical close to finish", close2.isDone)
            assertEquals("closer must be entered exactly once", 1, closeCalls.get())
            release.countDown()
            close1.get(5, TimeUnit.SECONDS)
            close2.get(5, TimeUnit.SECONDS)
            assertEquals(1, closeCalls.get())
            assertEquals(1, store.helperCloseCount)
            assertEquals(2, store.helperCloseRequestedCount)
            assertEquals(1, store.helperCloseStartedCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, store.helperState)
            assertFalse(store.helperIsOpen)
            assertTrue(store.appendOne(rec("after-race-close")) is CanonicalObservationWriteOutcome.StorageFailure)
            assertEquals(1, observationCount(context))
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            try { store.close() } catch (_: Throwable) {}
            root.deleteRecursively()
        }
    }

    @Test fun closeFailureIsFailClosedAndRepeatedCloseDoesNotRetryPhysicalClose() {
        val (context, root) = isolated("close-failure")
        val attempts = AtomicInteger(0)
        val store = DatabaseCanonicalObservationStore(context,
            helperCloser = {
                attempts.incrementAndGet()
                throw IllegalStateException("synthetic canonical helper close failure")
            },
            helperFactory = { CirqaDatabase(it) })
        try {
            assertTrue(store.appendOne(rec("close-fail")) is CanonicalObservationWriteOutcome.Inserted)
            assertEquals(1, store.helperOpenCount)
            try {
                store.close()
                fail("close failure must be propagated fail-closed")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("synthetic canonical helper close failure"))
            }
            assertEquals(CanonicalObservationStoreLifecycle.State.FAILED, store.helperState)
            assertEquals(0, store.helperCloseCount)
            assertEquals(1, store.helperCloseFailureCount)
            assertEquals(1, attempts.get())
            assertFalse(store.helperIsOpen)
            try {
                store.close()
                fail("second close must report the held failure without another physical attempt")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("synthetic canonical helper close failure"))
            }
            assertEquals(1, attempts.get())
            val after = store.appendOne(rec("after-close-failure"))
            assertTrue(after is CanonicalObservationWriteOutcome.StorageFailure)
            assertEquals("closed", (after as CanonicalObservationWriteOutcome.StorageFailure).operation)
            val batch = store.appendAtomic(listOf(rec("after-close-failure-2", at = 2_000L)))
            assertFalse(batch.committed)
            assertEquals(0, batch.persistedCount)
            assertEquals(1, observationCount(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun closeWaitsForInFlightTransactionWithoutClosingUnderTheWrite() {
        val (context, root) = isolated("close-inflight")
        val store = DatabaseCanonicalObservationStore(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            assertTrue(store.appendOne(rec("seed")) is CanonicalObservationWriteOutcome.Inserted)
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "test did not release in-flight canonical transaction" }
            }
            val writer = executor.submit<CanonicalObservationWriteReport> {
                store.appendAtomic(listOf(rec("inflight-a", at = 2_000L), rec("inflight-b", at = 3_000L)))
            }
            assertTrue("writer must reach commit boundary", entered.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { store.close() }
            Thread.sleep(100L)
            assertFalse("close must wait for the in-flight write, not close its helper", closer.isDone)
            assertEquals(CanonicalObservationStoreLifecycle.State.OPEN, store.helperState)
            assertTrue(store.helperIsOpen)
            release.countDown()
            val report = writer.get(5, TimeUnit.SECONDS)
            assertTrue(report.committed)
            assertEquals(2, report.persistedCount)
            closer.get(5, TimeUnit.SECONDS)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, store.helperState)
            assertEquals(1, store.helperCloseCount)
            assertTrue(store.appendOne(rec("after-inflight-close")) is CanonicalObservationWriteOutcome.StorageFailure)
            assertEquals(3, observationCount(context))
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            try { store.close() } catch (_: Throwable) {}
            root.deleteRecursively()
        }
    }

    @Test fun actualCommitFailureRetiresHelperAndNextWriteUsesFreshOwnedHelper() {
        val (context, root) = isolated("commit-retire")
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val store = DatabaseCanonicalObservationStore(context,
            helperCloser = { db -> closes.incrementAndGet(); db.close() },
            helperFactory = { ctx -> opens.incrementAndGet(); CirqaDatabase(ctx) })
        try {
            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("CREATE TABLE l3_parent(id INTEGER PRIMARY KEY)")
                db.writableDatabase.execSQL(
                    """CREATE TABLE l3_child(pid INTEGER NOT NULL,
                       FOREIGN KEY(pid) REFERENCES l3_parent(id) DEFERRABLE INITIALLY DEFERRED)"""
                )
                db.writableDatabase.execSQL(
                    """CREATE TRIGGER l3_deferred_commit_failure AFTER INSERT ON observations
                       BEGIN INSERT INTO l3_child(pid) VALUES (NEW.measured_at_ms); END"""
                )
            }
            val failed = store.appendAtomic(listOf(rec("commit-fail-a", at = 1_000L), rec("commit-fail-b", at = 2_000L)))
            assertFalse(failed.committed)
            assertEquals(0, failed.persistedCount)
            assertEquals(listOf("commit"),
                failed.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().map { it.operation })
            assertEquals(0, observationCount(context))
            assertEquals(1, opens.get())
            assertEquals("broken helper must be retired after COMMIT failure", 1, closes.get())
            assertEquals(1, store.helperCloseCount)
            assertFalse(store.helperIsOpen)
            assertEquals(CanonicalObservationStoreLifecycle.State.OPEN, store.helperState)

            CirqaDatabase(context).use { db ->
                db.writableDatabase.execSQL("DROP TRIGGER l3_deferred_commit_failure")
            }
            val retry = store.appendAtomic(listOf(rec("commit-retry", at = 3_000L)))
            assertTrue(retry.committed)
            assertEquals(1, retry.persistedCount)
            assertEquals("next write must lazily open a fresh helper", 2, opens.get())
            assertEquals(2, store.helperOpenCount)
            assertTrue(store.helperIsOpen)
            assertEquals(1, observationCount(context))

            store.close()
            assertEquals(2, closes.get())
            assertEquals(2, store.helperCloseCount)
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, store.helperState)
        } finally {
            try { store.close() } catch (_: Throwable) {}
            root.deleteRecursively()
        }
    }

    @Test fun retentionBackupRestoreAndResetStayConsistentWithLifecycleOwnedHelper() {
        val (source, sourceRoot) = isolated("backup-source")
        val (target, targetRoot) = isolated("backup-target")
        val store = DatabaseCanonicalObservationStore(source)
        try {
            assertTrue(store.appendAtomic(listOf(rec("retain-me", at = 1_000L))).committed)
            assertEquals(1, observationCount(source))
            // External retention/delete via another connection is visible to the reused WAL helper.
            CirqaDatabase(source).use { db ->
                db.writableDatabase.execSQL("DELETE FROM observations WHERE sample_id = 'retain-me'")
            }
            val afterDelete = store.appendAtomic(listOf(rec("retain-me", at = 2_000L, value = 75.0)))
            assertTrue(afterDelete.committed)
            assertEquals(1, afterDelete.persistedCount)
            assertEquals(1, observationCount(source))
            assertEquals(1, store.helperOpenCount)

            // Backup while the lazy helper is open sees a consistent committed snapshot.
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            assertTrue(archive.isNotEmpty())
            store.close()
            assertEquals(CanonicalObservationStoreLifecycle.State.CLOSED, store.helperState)
            assertTrue("closed owner must not write after close",
                store.appendOne(rec("after-close-before-reset", at = 3_000L)) is CanonicalObservationWriteOutcome.StorageFailure)

            // Restore into a fresh isolated DB then open a new lifecycle owner and write.
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertTrue(plan.canonicalReadings >= 1L)
                DatabaseBackup.restore(target, plan)
            }
            val restoredStore = DatabaseCanonicalObservationStore(target)
            try {
                assertEquals(1, observationCount(target))
                val appended = restoredStore.appendAtomic(listOf(rec("restored-plus", at = 4_000L)))
                assertTrue(appended.committed)
                assertEquals(1, appended.persistedCount)
                assertEquals(1, restoredStore.helperOpenCount)
            } finally {
                restoredStore.close()
            }

            // Reset source DB after closing the old owner; creating a new owner must see an empty fresh DB.
            DatabaseBackup.reset(source)
            assertEquals(0, observationCount(source))
            val afterReset = DatabaseCanonicalObservationStore(source)
            try {
                assertTrue(afterReset.appendOne(rec("after-reset")) is CanonicalObservationWriteOutcome.Inserted)
                assertEquals(1, observationCount(source))
                assertEquals(1, afterReset.helperOpenCount)
            } finally {
                afterReset.close()
            }
        } finally {
            try { store.close() } catch (_: Throwable) {}
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }
}
