package de.pulselibre

import java.util.concurrent.TimeUnit

/** Fixed, payload-free phases in the live recorder's synchronous SQLite append path. */
internal enum class RecorderWritePhase {
    IDLE,
    APPEND_MONITOR_WAIT,
    EVENT_BUILD,
    STORE_LOCK_WAIT,
    STORE_HANDLE_OPEN,
    WRITE_GATE_WAIT,
    DATABASE_HELPER_MONITOR_WAIT,
    DATABASE_CONNECTION,
    SQLITE_AUTOCOMMIT_INSERT,
    SQLITE_BUSY_RETRY,
    SQLITE_BUSY_BACKOFF,
    COMPLETION_CALLBACK,
    DRAIN_WAIT,
    DRAINED,
}

internal enum class CoordinatedWriteKind {
    RECORDER_EVENT,
    FIT_IMPORT,
    OBSERVATION_WRITE,
    UNIFIED_REFRESH,
    ROLLUP,
    MAINTENANCE,
    BACKUP,
    OTHER,
}

/** Explicitly marks whether owner evidence is only the entry sample or legacy/unverified. */
internal enum class RecorderOwnerSamplePoint {
    WAIT_ENTRY_INITIAL,
    LEGACY_UNSPECIFIED,
}

/** No interval tracing exists in this diagnostic version; do not interpret entry samples as hold durations. */
internal enum class RecorderGateOwnerEvidence {
    ENTRY_SAMPLE_ONLY_NO_INTERVALS,
    LEGACY_UNVERIFIED_ENTRY_SAMPLE_ONLY,
}

/** Fixed classification of maintenance state observed at a write-gate wait; never stores SQL or payloads. */
internal enum class RecorderMaintenanceCorrelation {
    NOT_RUNNING,
    FIT_IMPORT,
    ROLLUP,
    RETENTION,
    GENERATION,
    OTHER,
    UNKNOWN,
}

internal data class RecorderWaitCorrelation(
    val gateOwner: CoordinatedWriteKind?,
    val maintenance: RecorderMaintenanceCorrelation,
    val backupPhase: BackupProgress.Phase?,
    val fitImportActive: Boolean?,
    val samplePoint: RecorderOwnerSamplePoint = RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL,
)

internal data class RecorderGateOwnerHistory(
    val kind: CoordinatedWriteKind?,
    val waitCount: Long,
    val totalWaitMs: Long,
    val maxWaitMs: Long,
    val samplePoint: RecorderOwnerSamplePoint = RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL,
)

internal data class RecorderTaskDiagnostics(
    val completedTasks: Long,
    val slowestTaskTotalMs: Long?,
    val slowestTaskPhasesMs: Map<RecorderWritePhase, Long>,
    val slowestTaskSqliteAttempts: Int?,
    val slowestTaskBusyBackoffs: Int?,
    val slowestTaskBusyBackoffMs: Long?,
    val slowestTaskGateWaitMs: Long?,
    val slowestTaskErrorCode: String?,
    val slowestTaskExhausted: Boolean?,
    val maxSqliteAttemptsPerTask: Int?,
    val maxBusyBackoffsPerTask: Int?,
    val maxBusyBackoffWaitMs: Long?,
    val lastErrorCode: String?,
    val lastErrorExhausted: Boolean?,
    val exhaustedTaskCount: Long,
    val lastWaitCorrelation: RecorderWaitCorrelation?,
    val slowestTaskCorrelation: RecorderWaitCorrelation?,
)

internal data class RecorderPhaseDuration(val count: Long, val totalMs: Long, val maxMs: Long)

internal data class RecorderWritePhaseSnapshot(
    val current: RecorderWritePhase,
    val activeMs: Long?,
    val durations: Map<RecorderWritePhase, RecorderPhaseDuration>,
    val gateOwner: CoordinatedWriteKind?,
    val gateOwnerHistory: List<RecorderGateOwnerHistory> = emptyList(),
    val taskDiagnostics: RecorderTaskDiagnostics? = null,
    val gateOwnerEvidence: RecorderGateOwnerEvidence = RecorderGateOwnerEvidence.ENTRY_SAMPLE_ONLY_NO_INTERVALS,
)

/**
 * Bounded, cross-service observation of the currently active backup phase. This is an operation-type
 * correlation only; it is not a SQLite lock holder and never carries row, SQL or health data.
 */
internal object RecorderEnvironmentCorrelation {
    @Volatile internal var backupPhase: BackupProgress.Phase? = null
}

/**
 * One bounded phase recorder per recorder service. The recorder path updates fixed-size enum-indexed arrays under
 * one tiny monitor without allocating per phase transition; sampling copies only the bounded arrays under that
 * monitor and formats outside it. The monitor is never held across store, gate, SQLite or callback work.
 */
internal class RecorderWritePhaseTracker(
    private val nanoTime: java.util.function.LongSupplier = java.util.function.LongSupplier { System.nanoTime() },
    private val gateOwner: () -> CoordinatedWriteKind? = CirqaSqliteWriteGate::activeOwner,
    private val maintenanceActive: () -> Boolean = { DashboardWorkerWatch.isMaintenanceBusy() },
    private val maintenanceStage: () -> String? = { DashboardWorkerWatch.maintenanceStage },
    private val backupPhase: () -> BackupProgress.Phase? = { RecorderEnvironmentCorrelation.backupPhase },
) {
    private val lock = Any()
    private val phaseSlots = RecorderWritePhase.entries.size
    private val counts = LongArray(phaseSlots)
    private val totalsNs = LongArray(phaseSlots)
    private val maximaNs = LongArray(phaseSlots)
    private var current = RecorderWritePhase.IDLE
    private var startedAtNs: Long = 0L
    /**
     * Stop/drain phases are driven by the main thread while the ordered writer may still finish an append.
     * Keep them separate from [current] so a concurrent stop can never shorten or overwrite a writer phase.
     */
    private var stopPhase: RecorderWritePhase? = null
    private var stopStartedAtNs: Long = 0L
    /** Incremented under [lock] on every state change so stale gate-owner samples can be rejected. */
    @Volatile private var version = 0L

    private val kindSlots = CoordinatedWriteKind.entries.size + 1
    private val unknownKindIndex = CoordinatedWriteKind.entries.size
    private val gateOwnerCounts = LongArray(kindSlots)
    private val gateOwnerTotalsNs = LongArray(kindSlots)
    private val gateOwnerMaxNs = LongArray(kindSlots)

    private val taskObserved = BooleanArray(phaseSlots)
    private val taskPhaseNs = LongArray(phaseSlots)
    private val slowestTaskObserved = BooleanArray(phaseSlots)
    private val slowestTaskPhaseNs = LongArray(phaseSlots)
    private var taskActive = false
    private var taskTotalNs = 0L
    private var taskMaxGateWaitNs = 0L
    private var taskMaxGateOwnerIndex = unknownKindIndex
    private var taskMaxGateMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
    private var taskMaxGateBackupPhaseOrdinal = -1
    private var taskMaxGateFitImport = -1
    private var hasSlowestTask = false
    private var slowestTaskTotalNs = 0L
    private var slowestAttempts = -1
    private var slowestBackoffs = -1
    private var slowestBackoffWaitNs = 0L
    private var slowestGateWaitNs = 0L
    private var slowestErrorCode: String? = null
    private var slowestExhausted: Boolean? = null
    private var slowestGateOwnerIndex = unknownKindIndex
    private var slowestMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
    private var slowestBackupPhaseOrdinal = -1
    private var slowestFitImport = -1
    private var completedTasks = 0L
    private var maxSqliteAttempts = -1
    private var maxBusyBackoffs = -1
    private var maxBusyBackoffWaitNs = 0L
    private var lastErrorCode: String? = null
    private var lastErrorExhausted: Boolean? = null
    private var exhaustedTaskCount = 0L

    private var waitOwnerIndex = unknownKindIndex
    private var waitMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
    private var waitBackupPhaseOrdinal = -1
    private var waitFitImport = -1
    private var hasLastWait = false
    private var lastWaitOwnerIndex = unknownKindIndex
    private var lastWaitMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
    private var lastWaitBackupPhaseOrdinal = -1
    private var lastWaitFitImport = -1

    fun enter(next: RecorderWritePhase) {
        when (next) {
            RecorderWritePhase.IDLE -> finishPhase()
            RecorderWritePhase.DRAIN_WAIT -> enterDrainWait()
            RecorderWritePhase.DRAINED -> enterDrained()
            else -> {
                synchronized(lock) {
                    val now = nanoTime.getAsLong()
                    accrueLocked(now)
                    if (next == RecorderWritePhase.WRITE_GATE_WAIT) captureWaitContextLocked()
                    current = next
                    startedAtNs = now
                    version++
                }
            }
        }
    }

    /** Begin one payload-free writer task; all per-task phase accumulators are fixed arrays. */
    fun beginTask() {
        synchronized(lock) {
            taskActive = true
            taskObserved.fill(false)
            taskPhaseNs.fill(0L)
            taskTotalNs = 0L
            taskMaxGateWaitNs = 0L
            taskMaxGateOwnerIndex = unknownKindIndex
            taskMaxGateMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
            taskMaxGateBackupPhaseOrdinal = -1
            taskMaxGateFitImport = -1
        }
    }

    /** Close one writer task with bounded code-only metrics supplied by CirqaLocalLog. */
    fun finishTask(metrics: CirqaAppendMetrics) {
        synchronized(lock) {
            if (!taskActive) return
            taskActive = false
            completedTasks++
            val attempts = metrics.sqliteAttempts.coerceAtLeast(0)
            val backoffs = metrics.busyBackoffs.coerceAtLeast(0)
            val backoffWaitNs = metrics.busyRetryWaitNs.coerceAtLeast(0L)
            if (attempts > maxSqliteAttempts) maxSqliteAttempts = attempts
            if (backoffs > maxBusyBackoffs) maxBusyBackoffs = backoffs
            if (backoffWaitNs > maxBusyBackoffWaitNs) maxBusyBackoffWaitNs = backoffWaitNs
            if (metrics.errorCode != null) {
                lastErrorCode = metrics.errorCode
                lastErrorExhausted = metrics.exhausted
            }
            if (metrics.exhausted) exhaustedTaskCount++
            if (!hasSlowestTask || taskTotalNs > slowestTaskTotalNs) {
                hasSlowestTask = true
                slowestTaskTotalNs = taskTotalNs
                System.arraycopy(taskObserved, 0, slowestTaskObserved, 0, phaseSlots)
                System.arraycopy(taskPhaseNs, 0, slowestTaskPhaseNs, 0, phaseSlots)
                slowestAttempts = attempts
                slowestBackoffs = backoffs
                slowestBackoffWaitNs = backoffWaitNs
                slowestGateWaitNs = taskMaxGateWaitNs
                slowestErrorCode = metrics.errorCode
                slowestExhausted = metrics.exhausted
                slowestGateOwnerIndex = taskMaxGateOwnerIndex
                slowestMaintenance = taskMaxGateMaintenance
                slowestBackupPhaseOrdinal = taskMaxGateBackupPhaseOrdinal
                slowestFitImport = taskMaxGateFitImport
            }
        }
    }

    private fun captureWaitContextLocked() {
        val owner = gateOwner()
        waitOwnerIndex = owner?.ordinal ?: unknownKindIndex
        val active = maintenanceActive()
        val stageText = if (active) maintenanceStage().orEmpty() else ""
        waitMaintenance = when {
            !active -> RecorderMaintenanceCorrelation.NOT_RUNNING
            stageText.startsWith("FIT-import") -> RecorderMaintenanceCorrelation.FIT_IMPORT
            stageText.startsWith("fine-rollups") || stageText.startsWith("Live-rollups") ||
                stageText.startsWith("post-sync") -> RecorderMaintenanceCorrelation.ROLLUP
            stageText.startsWith("FIT-retention") -> RecorderMaintenanceCorrelation.RETENTION
            stageText.startsWith("FIT-generations") || stageText.startsWith("FIT-inventory") ->
                RecorderMaintenanceCorrelation.GENERATION
            stageText.isBlank() -> RecorderMaintenanceCorrelation.UNKNOWN
            else -> RecorderMaintenanceCorrelation.OTHER
        }
        waitBackupPhaseOrdinal = backupPhase()?.ordinal ?: -1
        waitFitImport = when {
            owner == CoordinatedWriteKind.FIT_IMPORT || waitMaintenance == RecorderMaintenanceCorrelation.FIT_IMPORT -> 1
            owner == null || waitMaintenance == RecorderMaintenanceCorrelation.UNKNOWN -> -1
            else -> 0
        }
    }

    /** Stop was requested; the writer keeps its own active phase until its task finishes. */
    fun enterDrainWait() {
        synchronized(lock) {
            if (stopPhase == RecorderWritePhase.DRAIN_WAIT) return
            stopPhase = RecorderWritePhase.DRAIN_WAIT
            stopStartedAtNs = nanoTime.getAsLong()
            version++
        }
    }

    /** Writer drained: finish the one-shot wait metric; DRAINED is terminal and never reports running time. */
    fun enterDrained() {
        synchronized(lock) {
            if (stopPhase == RecorderWritePhase.DRAINED) return
            val now = nanoTime.getAsLong()
            if (stopPhase == RecorderWritePhase.DRAIN_WAIT) accrueStopLocked(now)
            stopPhase = RecorderWritePhase.DRAINED
            stopStartedAtNs = 0L
            version++
        }
    }

    fun finishPhase() {
        synchronized(lock) {
            if (current == RecorderWritePhase.IDLE) return
            accrueLocked(nanoTime.getAsLong())
            current = RecorderWritePhase.IDLE
            startedAtNs = 0L
            version++
        }
    }

    fun reset() {
        synchronized(lock) {
            counts.fill(0L)
            totalsNs.fill(0L)
            maximaNs.fill(0L)
            current = RecorderWritePhase.IDLE
            startedAtNs = 0L
            stopPhase = null
            stopStartedAtNs = 0L
            gateOwnerCounts.fill(0L)
            gateOwnerTotalsNs.fill(0L)
            gateOwnerMaxNs.fill(0L)
            taskObserved.fill(false)
            taskPhaseNs.fill(0L)
            slowestTaskObserved.fill(false)
            slowestTaskPhaseNs.fill(0L)
            taskActive = false
            taskTotalNs = 0L
            taskMaxGateWaitNs = 0L
            taskMaxGateOwnerIndex = unknownKindIndex
            taskMaxGateMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
            taskMaxGateBackupPhaseOrdinal = -1
            taskMaxGateFitImport = -1
            hasSlowestTask = false
            slowestTaskTotalNs = 0L
            slowestAttempts = -1
            slowestBackoffs = -1
            slowestBackoffWaitNs = 0L
            slowestGateWaitNs = 0L
            slowestErrorCode = null
            slowestExhausted = null
            slowestGateOwnerIndex = unknownKindIndex
            slowestMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
            slowestBackupPhaseOrdinal = -1
            slowestFitImport = -1
            completedTasks = 0L
            maxSqliteAttempts = -1
            maxBusyBackoffs = -1
            maxBusyBackoffWaitNs = 0L
            lastErrorCode = null
            lastErrorExhausted = null
            exhaustedTaskCount = 0L
            waitOwnerIndex = unknownKindIndex
            waitMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
            waitBackupPhaseOrdinal = -1
            waitFitImport = -1
            hasLastWait = false
            lastWaitOwnerIndex = unknownKindIndex
            lastWaitMaintenance = RecorderMaintenanceCorrelation.UNKNOWN
            lastWaitBackupPhaseOrdinal = -1
            lastWaitFitImport = -1
            version++
        }
    }

    fun snapshot(): RecorderWritePhaseSnapshot {
        val observedVersion: Long
        val observedCurrent: RecorderWritePhase
        val observedStartedAtNs: Long?
        val countsCopy: LongArray
        val totalsCopy: LongArray
        val maximaCopy: LongArray
        val gateCountsCopy: LongArray
        val gateTotalsCopy: LongArray
        val gateMaxCopy: LongArray
        val taskObservedCopy: BooleanArray
        val taskPhaseCopy: LongArray
        val hasTask: Boolean
        val taskCompleted: Long
        val slowestTotalNs: Long
        val slowestAttemptsValue: Int
        val slowestBackoffsValue: Int
        val slowestBackoffWaitValue: Long
        val slowestGateWaitValue: Long
        val slowestError: String?
        val slowestExhaustedValue: Boolean?
        val maxAttemptsValue: Int
        val maxBackoffsValue: Int
        val maxBackoffWaitValue: Long
        val lastError: String?
        val lastExhausted: Boolean?
        val exhaustedTasks: Long
        val hasLastWaitValue: Boolean
        val lastOwner: Int
        val lastMaintenance: RecorderMaintenanceCorrelation
        val lastBackupOrdinal: Int
        val lastFitImportValue: Int
        val slowestOwner: Int
        val slowestMaintenanceValue: RecorderMaintenanceCorrelation
        val slowestBackupOrdinal: Int
        val slowestFitImportValue: Int
        synchronized(lock) {
            observedVersion = version
            observedCurrent = when {
                current != RecorderWritePhase.IDLE -> current
                else -> stopPhase ?: RecorderWritePhase.IDLE
            }
            observedStartedAtNs = when {
                current != RecorderWritePhase.IDLE -> startedAtNs
                stopPhase == RecorderWritePhase.DRAIN_WAIT -> stopStartedAtNs
                else -> null
            }
            countsCopy = counts.copyOf()
            totalsCopy = totalsNs.copyOf()
            maximaCopy = maximaNs.copyOf()
            gateCountsCopy = gateOwnerCounts.copyOf()
            gateTotalsCopy = gateOwnerTotalsNs.copyOf()
            gateMaxCopy = gateOwnerMaxNs.copyOf()
            taskObservedCopy = slowestTaskObserved.copyOf()
            taskPhaseCopy = slowestTaskPhaseNs.copyOf()
            hasTask = hasSlowestTask
            taskCompleted = completedTasks
            slowestTotalNs = slowestTaskTotalNs
            slowestAttemptsValue = slowestAttempts
            slowestBackoffsValue = slowestBackoffs
            slowestBackoffWaitValue = slowestBackoffWaitNs
            slowestGateWaitValue = slowestGateWaitNs
            slowestError = slowestErrorCode
            slowestExhaustedValue = slowestExhausted
            maxAttemptsValue = maxSqliteAttempts
            maxBackoffsValue = maxBusyBackoffs
            maxBackoffWaitValue = maxBusyBackoffWaitNs
            lastError = lastErrorCode
            lastExhausted = lastErrorExhausted
            exhaustedTasks = exhaustedTaskCount
            hasLastWaitValue = hasLastWait
            lastOwner = lastWaitOwnerIndex
            lastMaintenance = lastWaitMaintenance
            lastBackupOrdinal = lastWaitBackupPhaseOrdinal
            lastFitImportValue = lastWaitFitImport
            slowestOwner = slowestGateOwnerIndex
            slowestMaintenanceValue = slowestMaintenance
            slowestBackupOrdinal = slowestBackupPhaseOrdinal
            slowestFitImportValue = slowestFitImport
        }
        val now = nanoTime.getAsLong()
        val ownerCandidate = if (observedCurrent == RecorderWritePhase.WRITE_GATE_WAIT) gateOwner() else null
        // A gate waiter can acquire (or time out) while the sampler reads the owner. Never attach a
        // later holder's label to an older WAIT snapshot.
        val coherentOwner = if (version == observedVersion) ownerCandidate else null
        val durations = RecorderWritePhase.entries.asSequence()
            .filter { it != RecorderWritePhase.IDLE }
            .mapNotNull { phase ->
                val index = phase.ordinal
                if (countsCopy[index] == 0L) null else phase to RecorderPhaseDuration(
                    count = countsCopy[index],
                    totalMs = TimeUnit.NANOSECONDS.toMillis(totalsCopy[index]),
                    maxMs = TimeUnit.NANOSECONDS.toMillis(maximaCopy[index]),
                )
            }.toMap()
        val gateHistory = buildList {
            CoordinatedWriteKind.entries.forEachIndexed { index, kind ->
                if (gateCountsCopy[index] > 0L) {
                    add(RecorderGateOwnerHistory(
                        kind = kind,
                        waitCount = gateCountsCopy[index],
                        totalWaitMs = TimeUnit.NANOSECONDS.toMillis(gateTotalsCopy[index]),
                        maxWaitMs = TimeUnit.NANOSECONDS.toMillis(gateMaxCopy[index]),
                    ))
                }
            }
            if (gateCountsCopy[unknownKindIndex] > 0L) {
                add(RecorderGateOwnerHistory(
                    kind = null,
                    waitCount = gateCountsCopy[unknownKindIndex],
                    totalWaitMs = TimeUnit.NANOSECONDS.toMillis(gateTotalsCopy[unknownKindIndex]),
                    maxWaitMs = TimeUnit.NANOSECONDS.toMillis(gateMaxCopy[unknownKindIndex]),
                ))
            }
        }
        val taskDiagnostics = if (taskCompleted == 0L) null else RecorderTaskDiagnostics(
            completedTasks = taskCompleted,
            slowestTaskTotalMs = if (hasTask) TimeUnit.NANOSECONDS.toMillis(slowestTotalNs) else null,
            slowestTaskPhasesMs = if (!hasTask) emptyMap() else RecorderWritePhase.entries
                .filter { it != RecorderWritePhase.IDLE && taskObservedCopy[it.ordinal] }
                .associateWith { TimeUnit.NANOSECONDS.toMillis(taskPhaseCopy[it.ordinal]) },
            slowestTaskSqliteAttempts = slowestAttemptsValue.takeIf { it >= 0 },
            slowestTaskBusyBackoffs = slowestBackoffsValue.takeIf { it >= 0 },
            slowestTaskBusyBackoffMs = if (hasTask) TimeUnit.NANOSECONDS.toMillis(slowestBackoffWaitValue) else null,
            slowestTaskGateWaitMs = if (hasTask) TimeUnit.NANOSECONDS.toMillis(slowestGateWaitValue) else null,
            slowestTaskErrorCode = slowestError,
            slowestTaskExhausted = slowestExhaustedValue,
            maxSqliteAttemptsPerTask = maxAttemptsValue.takeIf { it >= 0 },
            maxBusyBackoffsPerTask = maxBackoffsValue.takeIf { it >= 0 },
            maxBusyBackoffWaitMs = if (maxBackoffsValue >= 0) TimeUnit.NANOSECONDS.toMillis(maxBackoffWaitValue) else null,
            lastErrorCode = lastError,
            lastErrorExhausted = lastExhausted,
            exhaustedTaskCount = exhaustedTasks,
            lastWaitCorrelation = if (hasLastWaitValue) correlation(
                lastOwner, lastMaintenance, lastBackupOrdinal, lastFitImportValue,
            ) else null,
            slowestTaskCorrelation = if (hasTask && slowestGateWaitValue > 0L) correlation(
                slowestOwner, slowestMaintenanceValue, slowestBackupOrdinal, slowestFitImportValue,
            ) else null,
        )
        return RecorderWritePhaseSnapshot(
            current = observedCurrent,
            activeMs = observedStartedAtNs?.let { TimeUnit.NANOSECONDS.toMillis((now - it).coerceAtLeast(0L)) },
            durations = durations,
            gateOwner = coherentOwner,
            gateOwnerHistory = gateHistory,
            taskDiagnostics = taskDiagnostics,
            gateOwnerEvidence = RecorderGateOwnerEvidence.ENTRY_SAMPLE_ONLY_NO_INTERVALS,
        )
    }

    private fun correlation(ownerIndex: Int, maintenance: RecorderMaintenanceCorrelation,
                            backupOrdinal: Int, fitImport: Int): RecorderWaitCorrelation =
        RecorderWaitCorrelation(
            gateOwner = CoordinatedWriteKind.entries.getOrNull(ownerIndex),
            maintenance = maintenance,
            backupPhase = BackupProgress.Phase.entries.getOrNull(backupOrdinal),
            fitImportActive = when (fitImport) { 1 -> true; 0 -> false; else -> null },
        )

    /** Caller holds [lock]. */
    private fun accrueLocked(now: Long) {
        val phase = current
        if (phase == RecorderWritePhase.IDLE) return
        recordLocked(phase, (now - startedAtNs).coerceAtLeast(0L))
    }

    /** Caller holds [lock]. */
    private fun accrueStopLocked(now: Long) {
        recordLocked(RecorderWritePhase.DRAIN_WAIT, (now - stopStartedAtNs).coerceAtLeast(0L))
    }

    /** Caller holds [lock]. */
    private fun recordLocked(phase: RecorderWritePhase, elapsed: Long) {
        val index = phase.ordinal
        if (counts[index] != Long.MAX_VALUE) counts[index]++
        totalsNs[index] = saturatingAdd(totalsNs[index], elapsed)
        if (elapsed > maximaNs[index]) maximaNs[index] = elapsed
        if (taskActive && phase != RecorderWritePhase.DRAIN_WAIT && phase != RecorderWritePhase.DRAINED) {
            taskObserved[index] = true
            taskPhaseNs[index] = saturatingAdd(taskPhaseNs[index], elapsed)
            taskTotalNs = saturatingAdd(taskTotalNs, elapsed)
        }
        if (phase == RecorderWritePhase.WRITE_GATE_WAIT) {
            val ownerIndex = waitOwnerIndex.coerceIn(0, kindSlots - 1)
            val ownerObserved = waitOwnerIndex != unknownKindIndex
            val environmentObserved = (waitMaintenance != RecorderMaintenanceCorrelation.NOT_RUNNING &&
                waitMaintenance != RecorderMaintenanceCorrelation.UNKNOWN) || waitBackupPhaseOrdinal >= 0
            // History buckets are grouped ONLY by the sample taken at WRITE_GATE_WAIT entry. A missing entry
            // owner is kept as UNKNOWN instead of disappearing; later/actual owner changes are not observed and
            // therefore not attributed. Uncontended waits may also land in UNKNOWN, which is explicit.
            if (gateOwnerCounts[ownerIndex] != Long.MAX_VALUE) gateOwnerCounts[ownerIndex]++
            gateOwnerTotalsNs[ownerIndex] = saturatingAdd(gateOwnerTotalsNs[ownerIndex], elapsed)
            if (elapsed > gateOwnerMaxNs[ownerIndex]) gateOwnerMaxNs[ownerIndex] = elapsed
            // Keep the last meaningful entry classification when one exists, but never leave an unknown-only
            // generation without a last-wait sample. This is still an entry sample, never an interval trace.
            if (ownerObserved || environmentObserved || !hasLastWait) {
                hasLastWait = true
                lastWaitOwnerIndex = waitOwnerIndex
                lastWaitMaintenance = waitMaintenance
                lastWaitBackupPhaseOrdinal = waitBackupPhaseOrdinal
                lastWaitFitImport = waitFitImport
            }
            if (taskActive && elapsed > taskMaxGateWaitNs) {
                taskMaxGateWaitNs = elapsed
                taskMaxGateOwnerIndex = waitOwnerIndex
                taskMaxGateMaintenance = waitMaintenance
                taskMaxGateBackupPhaseOrdinal = waitBackupPhaseOrdinal
                taskMaxGateFitImport = waitFitImport
            }
        }
    }

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
}
