package de.pulselibre

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.main.MainDashboardPollingController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainDashboardPollingControllerTest {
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
