package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime

import android.content.Context
import org.json.JSONObject
import java.time.Instant

fun interface CirqaEventLineStore {
    fun appendLine(line: String): Boolean
}

/** Timing for one append attempt; retry wait is isolated from line building and SQLite operation time. */
internal data class CirqaAppendMetrics(
    val type: String,
    val elapsedNs: Long,
    /** Sum of time spent inside the SQLite store call, including calls that return SQLITE_BUSY. */
    val sqliteCallNs: Long,
    val busyRetryWaitNs: Long,
    val busyRetries: Int,
    /** Actual SQLite insert attempts in this task (1..BUSY_RETRIES), independent of retry sleeps. */
    val sqliteAttempts: Int = 1,
    /** Actual BUSY backoff sleeps performed in this task (0..BUSY_RETRIES-1). */
    val busyBackoffs: Int = 0,
    /** Bounded error classification; null when the task persisted or no error was observed. */
    val errorCode: String? = null,
    val exhausted: Boolean = false,
)

/**
 * SQLite-backed CIRQA event store. No device IDs, MACs,
 * raw GATT payloads, cloud, or external storage permission.
 */
class CirqaLocalLog private constructor(
    private val context: Context?,
    private val lineStore: CirqaEventLineStore,
    private val lineBuilder: (type: String, fields: Map<String, Any?>) -> String,
    @Volatile internal var writePhases: RecorderWritePhaseTracker?,
) {
    constructor(context: Context) : this(
        context = context,
        lineStore = CirqaEventLineStore { line ->
            CirqaDatabase(context).use { db -> db.insertLine(line) }
        },
        lineBuilder = Companion::buildLine,
        writePhases = null,
    )

    internal constructor(
        lineStore: CirqaEventLineStore,
        lineBuilder: (type: String, fields: Map<String, Any?>) -> String = Companion::buildLine,
    ) : this(context = null, lineStore = lineStore, lineBuilder = lineBuilder, writePhases = null)

    internal constructor(lineStore: CirqaEventLineStore, writePhases: RecorderWritePhaseTracker) : this(
        context = null, lineStore = lineStore, lineBuilder = Companion::buildLine, writePhases = writePhases,
    )

    /** Test observation for a real SQLite BUSY result, used to release a competing FIT transaction deterministically. */
    @Volatile internal var onSqliteBusyForTest: (() -> Unit)? = null
    /** Test/diagnostic observation; callers must not block or throw from this callback. */
    @Volatile internal var onAppendMetrics: ((CirqaAppendMetrics) -> Unit)? = null
    /** Bounded, non-sensitive classification for the most recent append; never includes SQL or event contents. */
    @Volatile internal var lastFailureCode: String? = null

    fun append(type: String, fields: Map<String, Any?> = emptyMap()): Boolean {
        val phases = writePhases
        phases?.beginTask()
        phases?.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
        return synchronized(this) {
            appendWhileMonitorHeld(type, fields, phases)
        }
    }

    private fun appendWhileMonitorHeld(
        type: String,
        fields: Map<String, Any?>,
        phases: RecorderWritePhaseTracker?,
    ): Boolean {
        val startedNs = System.nanoTime()
        phases?.enter(RecorderWritePhase.EVENT_BUILD)
        lastFailureCode = null
        var sqliteCallNs = 0L
        var retryWaitNs = 0L
        var retries = 0
        var sqliteAttempts = 0
        var busyBackoffs = 0
        var exhausted = false
        try {
            val line = lineBuilder(type, fields)
            // A transient SQLITE_BUSY ("database is locked") from a concurrent connection of this process must not
            // look like a full store: the recorder stops if the bounded retry cannot persist the row.
            repeat(BUSY_RETRIES) { attempt ->
                sqliteAttempts++
                try {
                    val callStartedNs = System.nanoTime()
                    try {
                        val persisted = lineStore.appendLine(line)
                        if (!persisted) {
                            lastFailureCode = "store_returned_false"
                        } else if (RecorderPersistenceReferenceTracker.isEnabled) {
                            // AP17.9: exact used line hash is captured internally only after a new INSERT;
                            // the tracker still marks it valid only when the queue confirms PERSISTED.
                            RecorderPersistenceReferenceTracker.onPersistedLine(line)
                        }
                        return persisted
                    } finally {
                        sqliteCallNs += (System.nanoTime() - callStartedNs).coerceAtLeast(0L)
                    }
                } catch (_: android.database.sqlite.SQLiteDatabaseLockedException) {
                    retries++
                    if (attempt == BUSY_RETRIES - 1) {
                        lastFailureCode = "sqlite_busy_exhausted"
                        exhausted = true
                    }
                    phases?.enter(RecorderWritePhase.SQLITE_BUSY_RETRY)
                    try { onSqliteBusyForTest?.invoke() } catch (_: Exception) { }
                    if (attempt < BUSY_RETRIES - 1) {
                        busyBackoffs++
                        val waitStartedNs = System.nanoTime()
                        phases?.enter(RecorderWritePhase.SQLITE_BUSY_BACKOFF)
                        try {
                            Thread.sleep(BUSY_RETRY_DELAY_MS)
                        } catch (_: InterruptedException) {
                            lastFailureCode = "sqlite_busy_interrupted"
                            Thread.currentThread().interrupt()
                            return false
                        } finally {
                            retryWaitNs += (System.nanoTime() - waitStartedNs).coerceAtLeast(0L)
                        }
                    }
                } catch (failure: Exception) {
                    lastFailureCode = when (failure) {
                        is android.database.sqlite.SQLiteFullException -> "sqlite_full"
                        is android.database.sqlite.SQLiteCantOpenDatabaseException -> "sqlite_open_failed"
                        is android.database.sqlite.SQLiteDiskIOException -> "sqlite_io"
                        is android.database.sqlite.SQLiteDatabaseCorruptException -> "sqlite_corrupt"
                        else -> "append_exception_${failure.javaClass.simpleName.take(48)}"
                    }
                    return false
                }
            }
            return false
        } finally {
            val metrics = CirqaAppendMetrics(
                type = type,
                elapsedNs = (System.nanoTime() - startedNs).coerceAtLeast(0L),
                sqliteCallNs = sqliteCallNs,
                busyRetryWaitNs = retryWaitNs,
                busyRetries = retries,
                sqliteAttempts = sqliteAttempts,
                busyBackoffs = busyBackoffs,
                errorCode = lastFailureCode,
                exhausted = exhausted,
            )
            phases?.finishPhase()
            try {
                onAppendMetrics?.invoke(metrics)
            } catch (_: Exception) {
                // Observability must never affect write outcome or queue drain.
            }
            phases?.finishTask(metrics)
        }
    }

    private companion object {
        const val BUSY_RETRIES = 6
        const val BUSY_RETRY_DELAY_MS = 250L

        fun buildLine(type: String, fields: Map<String, Any?>): String {
            val item = JSONObject()
                .put("schema", 1)
                .put("received_at_utc", Instant.now().toString())
                .put("type", type)
            for ((key, value) in fields) item.put(key, value ?: JSONObject.NULL)
            return item.toString()
        }
    }

    fun reading(service: Int, value: GarminRealtime.Reading): Boolean {
        val fields: Map<String, Any?> = when (value) {
            is GarminRealtime.Reading.HeartRate -> mapOf("bpm" to value.bpm, "resting_bpm" to value.restingBpm)
            is GarminRealtime.Reading.Steps -> mapOf("steps" to value.count, "goal" to value.goal)
            is GarminRealtime.Reading.SpO2 -> mapOf("spo2_percent" to value.percent)
            is GarminRealtime.Reading.Hrv -> mapOf("rr_ms" to value.rrMs)
            is GarminRealtime.Reading.Stress -> mapOf("stress" to value.level)
            is GarminRealtime.Reading.BodyBattery -> mapOf("body_battery" to value.level)
            is GarminRealtime.Reading.Respiration -> mapOf("breaths_per_min" to value.breathsPerMinute)
            is GarminRealtime.Reading.Calories -> mapOf("total" to value.total, "active" to value.active)
            is GarminRealtime.Reading.Intensity -> mapOf("moderate" to value.moderate, "vigorous" to value.vigorous)
        }
        return append("reading", fields + ("service" to service))
    }

    fun sizeBytes(): Long = withDatabase { db -> db.eventBytes() }
    fun lines(): Int = withDatabase { db -> db.eventCount().toInt() }
    fun copyTo(targetContext: Context, uri: android.net.Uri) {
        CirqaDatabase(targetContext).use { db ->
            targetContext.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { output ->
                db.allLines().forEach { output.append(it).append('\n') }
            } ?: error("Exportziel nicht beschreibbar")
        }
    }

    private fun <T> withDatabase(block: (CirqaDatabase) -> T): T {
        val appContext = requireNotNull(context) { "CirqaLocalLog requires context for database reads" }
        return CirqaDatabase(appContext).use(block)
    }
}
