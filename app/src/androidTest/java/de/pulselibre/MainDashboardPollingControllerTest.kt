package de.pulselibre

import android.os.Handler
import android.os.Looper
import android.os.Debug
import android.os.SystemClock
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.main.MainDashboardPollingController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainDashboardPollingControllerTest {
    @Test fun skipsIneligibleEventLookupsWithoutChangingRefreshOutput() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val handler = Handler(Looper.getMainLooper())
        val worker = Executors.newSingleThreadExecutor()
        val database = SQLiteDatabase.create(null)
        database.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY)")
        database.execSQL("INSERT INTO events(id) VALUES (1)")
        val queryCount = AtomicInteger()
        val workerCpuNs = AtomicLong()
        val refreshCount = AtomicInteger()
        val secondRefresh = CountDownLatch(1)
        val startedAtNs = SystemClock.elapsedRealtimeNanos()
        val controller = MainDashboardPollingController(
            context = context,
            handler = handler,
            worker = worker,
            latestEventId = {
                val cpuStart = Debug.threadCpuTimeNanos()
                val value = database.rawQuery("SELECT COALESCE(MAX(id), 0) FROM events", null).use {
                    it.moveToFirst()
                    it.getLong(0)
                }
                workerCpuNs.addAndGet(Debug.threadCpuTimeNanos() - cpuStart)
                queryCount.incrementAndGet()
                value
            },
            isFinishing = { false },
            isDestroyed = { false },
            isPollingStopped = { false },
            isDashboardVisible = { true },
            isHistoryVisible = { false },
            onPollingTick = {},
            onDashboardRefresh = {
                if (refreshCount.incrementAndGet() == 2) secondRefresh.countDown()
            },
            onHistoryRefresh = {},
            onDailyFreshnessRefresh = {},
        )

        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.start() }
            Thread.sleep(2_100)
            database.execSQL("INSERT INTO events(id) VALUES (2)")
            assertTrue("new event is applied after unchanged 5s minimum refresh interval",
                secondRefresh.await(7, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.stop() }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(SystemClock.elapsedRealtimeNanos() - startedAtNs)
            Log.i("DashboardPollBenchmark", "OPTIMIZED visible elapsedMs=$elapsedMs latestEventQueries=${queryCount.get()} " +
                "queryWorkerCpuMs=${workerCpuNs.get() / 1_000_000.0} refreshes=${refreshCount.get()}")
            assertEquals("refresh result parity: initial + one new-data refresh", 2, refreshCount.get())
            assertTrue("sub-minimum window should perform no redundant latest-event lookups", queryCount.get() <= 3)
            assertTrue("new-data refresh must still respect the existing 5s minimum", elapsedMs >= 4_800)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.stop() }
            worker.shutdownNow()
            database.close()
        }
    }

    @Test fun staleDashboardReadIsDroppedWhenANewerRequestIsPending() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val handler = Handler(Looper.getMainLooper())
        val worker = Executors.newSingleThreadExecutor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondDelivered = CountDownLatch(1)
        val firstDelivered = AtomicBoolean(false)
        val calls = AtomicInteger()
        val controller = MainDashboardPollingController(
            context = context,
            handler = handler,
            worker = worker,
            latestEventId = { 1L },
            isFinishing = { false },
            isDestroyed = { false },
            isPollingStopped = { false },
            isDashboardVisible = { true },
            isHistoryVisible = { false },
            onPollingTick = {},
            onDashboardRefresh = {},
            onHistoryRefresh = {},
            onDailyFreshnessRefresh = {},
            summaryReader = { includeTotals ->
                if (includeTotals) throw AssertionError("unexpected totals read")
                if (calls.incrementAndGet() == 1) {
                    firstStarted.countDown()
                    assertTrue("first read not released", releaseFirst.await(5, TimeUnit.SECONDS))
                    CirqaDashboardReader.Summary(emptyList(), 1, 1, StepActivityEstimate.UNKNOWN)
                } else {
                    CirqaDashboardReader.Summary(emptyList(), 2, 2, StepActivityEstimate.UNKNOWN)
                }
            },
        )
        try {
            controller.readDashboard { firstDelivered.set(true) }
            assertTrue("first read did not start", firstStarted.await(5, TimeUnit.SECONDS))
            controller.readDashboard { secondDelivered.countDown() }
            releaseFirst.countDown()
            assertTrue("newer read did not complete", secondDelivered.await(5, TimeUnit.SECONDS))
            assertTrue("stale first result must not be delivered", !firstDelivered.get())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun refreshesOnlyVisibleScreensAndStopsWithItsLifecycle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val handler = Handler(Looper.getMainLooper())
        val worker = Executors.newSingleThreadExecutor()
        val dashboardVisible = AtomicBoolean(false)
        val refreshCount = AtomicInteger()
        val refreshed = CountDownLatch(1)
        val controller = MainDashboardPollingController(
            context = context,
            handler = handler,
            worker = worker,
            latestEventId = { 7L },
            isFinishing = { false },
            isDestroyed = { false },
            isPollingStopped = { false },
            isDashboardVisible = dashboardVisible::get,
            isHistoryVisible = { false },
            onPollingTick = {},
            onDashboardRefresh = {
                refreshCount.incrementAndGet()
                refreshed.countDown()
            },
            onHistoryRefresh = {},
            onDailyFreshnessRefresh = {},
        )

        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.start() }
            Thread.sleep(1_200)
            assertEquals("Unsichtbare Übersicht darf keine Refreshs auslösen", 0, refreshCount.get())

            dashboardVisible.set(true)
            assertTrue("Sichtbare Übersicht sollte neue Ereignisse laden", refreshed.await(4, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.stop() }
            Thread.sleep(1_200)
            assertEquals("Nach stop() darf kein weiterer Refresh auftreten", 1, refreshCount.get())
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { controller.stop() }
            worker.shutdownNow()
        }
        assertTrue("Worker muss beendet sein", worker.isShutdown)
    }
}
