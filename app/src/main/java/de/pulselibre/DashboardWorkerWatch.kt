package de.pulselibre

import android.content.Context
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The single background thread that serves the overview tiles and the day dialogs, and a diagnostic for it.
 *
 * A dialog that still says "reading" after [STALL_AFTER_MS] records where this thread is stuck (stack frames only, never
 * measured values) in private app storage. It appears in the user-exported diagnostics package (no logcat, A6-5).
 */
internal object DashboardWorkerWatch {
    const val THREAD_NAME = "pulselibre-dashboard"
    const val MAINTENANCE_THREAD_NAME = "pulselibre-maintenance"
    const val STALL_AFTER_MS = 15_000L
    private const val PREFS = "dashboard_diagnostics"
    private const val KEY_LAST_STALL = "last_stall"

    fun newDashboardWorker(): ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, THREAD_NAME) }

    /** Long, best-effort work (FIT re-indexing) that must never make the tiles and dialogs wait. */
    fun newMaintenanceWorker(): ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, MAINTENANCE_THREAD_NAME).apply { priority = Thread.MIN_PRIORITY }
    }

    private val maintenance by lazy { newMaintenanceWorker() }
    private val maintenanceBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val maintenanceSyncLock = Any()
    private var activeHistorySyncReservations = 0
    private var maintenanceSkippedForHistorySync = false
    private var activeHistoryMaintenanceWaiters = 0
    private var maintenanceYieldProtected = false
    @Volatile private var maintenanceLabel = "none"
    @Volatile private var maintenanceSinceMs = 0L
    /** #875: step name of the running maintenance (no data); shown while the status says "running". */
    @Volatile var maintenanceStage = ""

    /** Prevents app-start database maintenance from starting while a historical file transfer is active. */
    class HistoricalSyncLease internal constructor(private val onRelease: () -> Unit) {
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) onRelease() }
    }

    fun reserveHistoricalSync(): HistoricalSyncLease = synchronized(maintenanceSyncLock) {
        activeHistorySyncReservations++
        HistoricalSyncLease {
            synchronized(maintenanceSyncLock) { activeHistorySyncReservations-- }
        }
    }

    /** Payload-free wait signal held only while History is actually waiting for the maintenance slot. */
    class MaintenanceWaitLease internal constructor(private val onRelease: () -> Unit) {
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) onRelease() }
    }

    /** A separate lease from [HistoricalSyncLease]: it exists only during the maintenance wait, never during GATT/retry. */
    fun beginHistoryMaintenanceWait(): MaintenanceWaitLease = synchronized(maintenanceSyncLock) {
        activeHistoryMaintenanceWaiters++
        MaintenanceWaitLease {
            synchronized(maintenanceSyncLock) {
                if (activeHistoryMaintenanceWaiters > 0) activeHistoryMaintenanceWaiters--
            }
        }
    }

    fun isHistoryWaitingForMaintenance(): Boolean = synchronized(maintenanceSyncLock) {
        activeHistoryMaintenanceWaiters > 0
    }

    /**
     * Cooperative yield request for a running maintenance pass. It is checked only by maintenance code at
     * explicitly proven boundaries outside SQLite transactions. A yielded run protects its immediate follow-up
     * run from another yield until that follow-up ends, preventing repeated History requests from starving it.
     */
    fun maintenanceShouldYield(): Boolean = synchronized(maintenanceSyncLock) {
        activeHistoryMaintenanceWaiters > 0 && !maintenanceYieldProtected
    }

    internal fun markMaintenanceYielded() = synchronized(maintenanceSyncLock) {
        maintenanceYieldProtected = true
    }

    internal fun resetMaintenanceYieldForTest() = synchronized(maintenanceSyncLock) {
        activeHistoryMaintenanceWaiters = 0
        maintenanceYieldProtected = false
    }

    fun isMaintenanceBusy(): Boolean = maintenanceBusy.get()

    fun consumeDeferredMaintenanceRequest(): Boolean = synchronized(maintenanceSyncLock) {
        val requested = maintenanceSkippedForHistorySync
        maintenanceSkippedForHistorySync = false
        requested
    }

    /**
     * Runs [task] on the process-wide maintenance thread unless one is already running. Every new MainActivity
     * instance (relaunch, notification tap) used to start its own full FIT re-indexing; on the S10 three ran in parallel
     * for minutes. Returns false when the request was skipped.
     */
    fun runMaintenanceOnce(label: String = "unnamed", task: () -> Unit): Boolean {
        var protectedFollowUp = false
        val writerLease = synchronized(maintenanceSyncLock) {
            if (activeHistorySyncReservations > 0) {
                maintenanceSkippedForHistorySync = true
                return false
            }
            if (RestoreQuiescenceGate.isExclusive() || !maintenanceBusy.compareAndSet(false, true)) return false
            maintenanceLabel = label
            maintenanceStage = ""
            maintenanceSinceMs = (System.nanoTime() / 1_000_000L)
            protectedFollowUp = maintenanceYieldProtected
            RestoreQuiescenceGate.beginWriter() ?: run {
                maintenanceBusy.set(false)
                return false
            }
        }
        try {
            maintenance.execute {
                try { if (!RestoreQuiescenceGate.isExclusive()) task() }
                finally {
                    writerLease.release()
                    if (protectedFollowUp) synchronized(maintenanceSyncLock) { maintenanceYieldProtected = false }
                    maintenanceBusy.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            writerLease.release(); maintenanceBusy.set(false)
            return false
        }
        return true
    }

    /** Waits for queued FIT reindex/backfill maintenance to finish before a database replacement. */
    fun awaitMaintenanceIdle(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (maintenanceBusy.get()) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return false
            try { Thread.sleep(minOf(25L, remaining / 1_000_000L).coerceAtLeast(1L)) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    /**
     * #1065: names the app method the maintenance thread is in (class.method only, no data), so a restore that
     * timed out waiting for maintenance reports which step held it.
     */
    /**
     * #875 (S10 11.12.: "running" for hours, release build without app frame names): the step, its duration, the
     * thread state and the top three frames (framework frames keep their names under R8). Null when idle.
     */
    fun maintenanceNow(): String? {
        if (!maintenanceBusy.get()) return null
        val entry = Thread.getAllStackTraces().entries.firstOrNull { it.key.name == MAINTENANCE_THREAD_NAME }
        return describeNow(maintenanceLabel, maintenanceStage, (System.nanoTime() / 1_000_000L) - maintenanceSinceMs,
            entry?.key?.state?.name, entry?.value)
    }

    /** Pure so it can be tested: class and method names only, never values. */
    fun describeNow(label: String, stage: String, elapsedMs: Long, threadState: String?, stack: Array<StackTraceElement>?): String {
        val frames = stack?.take(3)?.joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" } ?: "none"
        return "$label/${stage.ifEmpty { "start" }} ${elapsedMs / 60_000} min ${threadState ?: "no-thread"}: $frames"
    }

    fun maintenanceStep(): String {
        val entry = Thread.getAllStackTraces().entries.firstOrNull { it.key.name == MAINTENANCE_THREAD_NAME }
        return describeStep(maintenanceLabel, (System.nanoTime() / 1_000_000L) - maintenanceSinceMs,
            entry?.key?.state?.name, entry?.value)
    }

    /**
     * #1065 (S10 09.12.: the step was "unknown"): who started the maintenance, for how long, the thread state, and the
     * app frame – or, when there is none, the top frame – so a waiting restore can tell a stuck step from an idle or
     * missing thread. Class and method names only. Pure so it can be tested.
     */
    fun describeStep(label: String, elapsedMs: Long, threadState: String?, stack: Array<StackTraceElement>?): String {
        val app = topAppFrame(stack)
        val frame = if (app != "unknown") app else stack?.firstOrNull()?.let { "${it.className}.${it.methodName}" } ?: "none"
        return "$label ${elapsedMs / 1000}s ${threadState ?: "no-thread"} $frame"
    }

    /** First `de.pulselibre` frame outside this watch, or "unknown"; pure so it can be tested. */
    fun topAppFrame(stack: Array<StackTraceElement>?): String = stack
        ?.firstOrNull { it.className.startsWith("de.pulselibre.") && !it.className.startsWith(DashboardWorkerWatch::class.java.name) }
        ?.let { "${it.className.removePrefix("de.pulselibre.")}.${it.methodName}" } ?: "unknown"

    /** Stack of every app worker thread, for [recordStall]; pure so it can be tested. */
    fun describe(threads: Map<Thread, Array<StackTraceElement>>): String = threads.entries
        .filter { it.key.name == THREAD_NAME || it.key.name == MAINTENANCE_THREAD_NAME }
        .sortedBy { it.key.name }
        .joinToString("\n") { (thread, stack) ->
            "${thread.name} ${thread.state}:\n" + stack.take(40).joinToString("\n") { "  at $it" }
        }

    fun recordStall(context: Context, where: String, nowMs: Long = System.currentTimeMillis()) {
        val report = "${java.time.Instant.ofEpochMilli(nowMs)} $where wartete > ${STALL_AFTER_MS / 1000} s\n" +
            describe(Thread.getAllStackTraces())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST_STALL, report.take(8_000)).apply()
    }

    fun lastStall(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_STALL, null)
}
