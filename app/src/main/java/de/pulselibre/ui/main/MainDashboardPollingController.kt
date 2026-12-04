package de.pulselibre.ui.main

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Handler
import android.os.SystemClock
import de.pulselibre.CirqaDashboardReader
import de.pulselibre.HistoryRefreshSettings
import de.pulselibre.LiveRefreshPolicy
import java.util.concurrent.ExecutorService

/** Owns dashboard reads and the lifecycle-bound change poll for overview/history. */
internal class MainDashboardPollingController(
    private val context: Context,
    private val handler: Handler,
    private val worker: ExecutorService,
    private val latestEventId: () -> Long?,
    private val isFinishing: () -> Boolean,
    private val isDestroyed: () -> Boolean,
    private val isPollingStopped: () -> Boolean,
    private val isDashboardVisible: () -> Boolean,
    private val isHistoryVisible: () -> Boolean,
    private val onPollingTick: () -> Unit,
    private val onDashboardRefresh: () -> Unit,
    private val onHistoryRefresh: () -> Unit,
    private val onDailyFreshnessRefresh: () -> Unit,
) {
    private var polling = false
    private var dashboardLastEventId = -1L
    private var dashboardLastRefreshAt = 0L
    private var historyLastEventId = -1L
    private var historyLastRefreshAt = 0L
    private var pollInFlight = false
    private var readingDashboard = false
    private var pendingDashboard: ((CirqaDashboardReader.Summary) -> Unit)? = null

    fun readDashboard(
        includeTotals: Boolean = false,
        show: (CirqaDashboardReader.Summary) -> Unit,
    ) {
        if (worker.isShutdown) return
        if (!includeTotals && readingDashboard) {
            pendingDashboard = show
            return
        }
        if (!includeTotals) readingDashboard = true
        worker.execute {
            val summary = try {
                CirqaDashboardReader(context).read(includeTotals = includeTotals)
            } catch (_: SQLiteException) {
                null
            }
            handler.post {
                if (!includeTotals) readingDashboard = false
                if (!isFinishing() && !isDestroyed()) {
                    if (summary != null) show(summary)
                    if (!includeTotals) {
                        val pending = pendingDashboard
                        pendingDashboard = null
                        if (pending != null) readDashboard(show = pending)
                    }
                }
            }
        }
    }

    fun start() {
        if (polling) return
        polling = true
        dashboardLastEventId = -1L
        dashboardLastRefreshAt = 0L
        handler.post(dashboardPoll)
    }

    fun stop() {
        polling = false
        handler.removeCallbacks(dashboardPoll)
    }

    fun resetDashboardRefreshWindow() {
        dashboardLastEventId = -1L
        dashboardLastRefreshAt = 0L
    }

    private val dashboardPoll = object : Runnable {
        override fun run() {
            if (!polling || isPollingStopped()) return
            onPollingTick()
            if ((isDashboardVisible() || isHistoryVisible()) && !pollInFlight) {
                pollInFlight = true
                worker.execute {
                    val latest = try {
                        latestEventId()
                    } catch (_: SQLiteException) {
                        null
                    }
                    handler.post {
                        pollInFlight = false
                        if (polling && !isPollingStopped() && latest != null) {
                            val now = SystemClock.elapsedRealtime()
                            // Keep visible screens quiet between new events and their minimum refresh intervals.
                            if (isDashboardVisible() && LiveRefreshPolicy.due(
                                    latest != dashboardLastEventId,
                                    now - dashboardLastRefreshAt,
                                    LiveRefreshPolicy.DASHBOARD_MIN_MS,
                                )) {
                                dashboardLastEventId = latest
                                dashboardLastRefreshAt = now
                                onDashboardRefresh()
                            }
                            if (isHistoryVisible() && LiveRefreshPolicy.due(
                                    latest != historyLastEventId,
                                    now - historyLastRefreshAt,
                                    HistoryRefreshSettings.newDataMinutes(context) * 60_000L,
                                    HistoryRefreshSettings.idleMinutes(context) * 60_000L,
                                )) {
                                historyLastEventId = latest
                                historyLastRefreshAt = now
                                onHistoryRefresh()
                                onDailyFreshnessRefresh()
                            }
                        }
                    }
                }
            }
            if (polling && !isPollingStopped()) handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_000L
    }
}
