package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryCancellationTest {
    @Test fun sqliteCancellationReleasesWorkerForNextRequest() {
        val db = SQLiteDatabase.create(null)
        val worker = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val releaseSql = CountDownLatch(1)
        val signal = CancellationSignal()
        db.setCustomScalarFunction("test_barrier") { value ->
            started.countDown()
            check(releaseSql.await(5, TimeUnit.SECONDS))
            value
        }
        try {
            val first = worker.submit {
                try {
                    db.rawQuery("WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<1000000000) SELECT sum(x + length(test_barrier(CAST(x AS TEXT)))) FROM n", null, signal).use { it.moveToFirst() }
                } catch (_: OperationCanceledException) {
                    cancelled.countDown()
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue("long query finished before cancellation", !first.isDone)
            signal.cancel()
            releaseSql.countDown()
            val next = worker.submit<Boolean> { db.rawQuery("SELECT 1", null).use { it.moveToFirst() } }
            assertTrue("SQLite did not report cancellation", cancelled.await(5, TimeUnit.SECONDS))
            assertTrue("new request remained queued", next.get(5, TimeUnit.SECONDS))
        } finally {
            releaseSql.countDown()
            worker.shutdownNow()
            db.close()
        }
    }

    @Test fun rapidRangeChangeCancelsOldLoadAndStartsNewLoad() {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val newest = CountDownLatch(1)
        val now = java.time.Instant.now()
        lateinit var view: HistoryOverviewView
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            view = HistoryOverviewView(context) { range, _, _, signal ->
                if (range == HistoryRange.MONTH) {
                    started.countDown()
                    while (!signal.isCanceled) {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { }
                    }
                    cancelled.countDown()
                    signal.throwIfCanceled()
                }
                if (range == HistoryRange.WEEK) newest.countDown()
                HistorySnapshot(range, range.startAt(now), now, emptyList(), emptyList())
            }
            view.refreshSynchronously()
            view.findViewWithTag<android.view.View>("history_range_MONTH").performClick()
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        instrumentation.runOnMainSync {
            view.findViewWithTag<android.view.View>("history_range_WEEK").performClick()
        }
        assertTrue("old load not cancelled", cancelled.await(5, TimeUnit.SECONDS))
        assertTrue("new load remained queued", newest.await(5, TimeUnit.SECONDS))
    }

    @Test fun refreshWaitingForLockCanBeInterrupted() {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val db = SQLiteDatabase.create(null)
        val holder = Thread {
            UnifiedMeasurements.exclusiveOfRefresh {
                locked.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val waiter = Thread {
            entered.countDown()
            try { UnifiedMeasurements(db).refresh() }
            catch (_: InterruptedException) { interrupted.countDown() }
        }
        try {
            holder.start()
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            waiter.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            waiter.interrupt()
            assertTrue("waiting refresh ignored interruption", interrupted.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            holder.join(5000)
            waiter.join(5000)
            db.close()
        }
    }

    @Test fun cancelledUnifiedQueryDoesNotBecomeEmptyResult() {
        val db = SQLiteDatabase.create(null)
        val signal = CancellationSignal().apply { cancel() }
        try {
            var cancelled = false
            try {
                UnifiedMeasurements(db, signal).dailySummary(0, 1000, 0)
            } catch (_: OperationCanceledException) {
                cancelled = true
            }
            assertTrue(cancelled)
        } finally { db.close() }
    }
    @Test fun cancelledRollupReadsPropagateCancellation() {
        val db = SQLiteDatabase.create(null)
        val signal = CancellationSignal().apply { cancel() }
        try {
            for (read in listOf<() -> Unit>(
                { ObservationRollups.forDisplay(db, 0, 1000, signal) },
                { LiveRollups.forDisplay(db, 0, 1000, signal) },
                { FineObservationRollups.displayRows(db, 0, 1000, cancellation = signal) }
            )) {
                var cancelled = false
                try { read() } catch (_: OperationCanceledException) { cancelled = true }
                assertTrue("rollup read swallowed cancellation", cancelled)
            }
        } finally { db.close() }
    }

    @Test fun cancelledRefreshForReadPropagatesCancellation() {
        val db = SQLiteDatabase.create(null)
        val signal = CancellationSignal().apply { cancel() }
        try {
            var cancelled = false
            try { UnifiedMeasurements(db, signal).refreshForRead() }
            catch (_: OperationCanceledException) { cancelled = true }
            assertTrue("refresh swallowed cancellation", cancelled)
        } finally { db.close() }
    }

}
