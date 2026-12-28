package de.pulselibre

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Out-of-band recorder fault latch. SharedPreferences.apply updates the in-process view immediately and
 * schedules disk persistence asynchronously; this is not a synchronous durability guarantee across process
 * death, abrupt power loss, or storage exhaustion.
 */
internal data class RecorderStorageFault(
    val active: Boolean,
    val failedWrites: Int,
    val droppedReadings: Int,
    val reason: String?,
    val cause: String?,
    val atMs: Long?,
    val recordingGeneration: String?,
    val queueDepthAtFailure: Int? = null,
    val queueCapacity: Int? = null,
    val queueDiagnostics: RecorderQueueDiagnostics? = null,
    val eventHistory: List<RecorderFaultEvent> = emptyList(),
)

/** Small payload-free ring entries preserve later failure causes without changing the stable first-fault fields. */
internal data class RecorderFaultEvent(
    val atMs: Long,
    val reason: String,
    val cause: String,
    val droppedReadings: Int,
    val queueDepthAtFailure: Int?,
    val queueCapacity: Int?,
    val queueDiagnostics: RecorderQueueDiagnostics?,
)

/** Payload-free counters captured once per failure generation; queue tasks and dropped readings stay distinct. */
internal data class RecorderQueueDiagnostics(
    val inFlight: Int,
    val peakInFlight: Int,
    val oldestAgeMs: Long?,
    val admissionAccepted: Long,
    val finished: Long,
    val persisted: Long,
    val failed: Long,
    val admissionRejected: Long,
    val executorRejected: Long,
    val maxTaskLatencyMs: Long,
    val totalQueueWaitMs: Long,
    val maxQueueWaitMs: Long,
    val totalExecutionMs: Long,
    val maxExecutionMs: Long,
    val totalCallbackMs: Long,
    val maxCallbackMs: Long,
    val callbackFailures: Long,
    val totalStoreCallMs: Long,
    val maxStoreCallMs: Long,
    val totalBusyRetryWaitMs: Long,
    val maxBusyRetryWaitMs: Long,
    val busyRetries: Long,
    val sampledAtMs: Long = 0L,
    val phase: BoundedLiveWriteQueue.ProcessingPhase = BoundedLiveWriteQueue.ProcessingPhase.IDLE,
    val activeTaskAgeMs: Long? = null,
    val activePhaseMs: Long? = null,
    val activeCallbackMs: Long? = null,
    val activeStoreCallMs: Long? = null,
) {
    companion object {
        fun from(snapshot: BoundedLiveWriteQueue.Snapshot) = RecorderQueueDiagnostics(
            inFlight = snapshot.inFlight,
            peakInFlight = snapshot.peakInFlight,
            oldestAgeMs = snapshot.oldestAgeMs,
            admissionAccepted = snapshot.admissionAccepted,
            finished = snapshot.finished,
            persisted = snapshot.persisted,
            failed = snapshot.failed,
            admissionRejected = snapshot.admissionRejected,
            executorRejected = snapshot.executorRejected,
            maxTaskLatencyMs = snapshot.maxTaskLatencyMs,
            totalQueueWaitMs = snapshot.totalQueueWaitMs,
            maxQueueWaitMs = snapshot.maxQueueWaitMs,
            totalExecutionMs = snapshot.totalExecutionMs,
            maxExecutionMs = snapshot.maxExecutionMs,
            totalCallbackMs = snapshot.totalCallbackMs,
            maxCallbackMs = snapshot.maxCallbackMs,
            callbackFailures = snapshot.callbackFailures,
            totalStoreCallMs = snapshot.totalStoreCallMs,
            maxStoreCallMs = snapshot.maxStoreCallMs,
            totalBusyRetryWaitMs = snapshot.totalBusyRetryWaitMs,
            maxBusyRetryWaitMs = snapshot.maxBusyRetryWaitMs,
            busyRetries = snapshot.busyRetries,
            sampledAtMs = System.currentTimeMillis(),
            phase = snapshot.phase,
            activeTaskAgeMs = snapshot.activeTaskAgeMs,
            activePhaseMs = snapshot.activePhaseMs,
            activeCallbackMs = snapshot.activeCallbackMs,
            activeStoreCallMs = snapshot.activeStoreCallMs,
        )
    }
}

internal object RecorderStorageFaultStore {
    const val KEY_ACTIVE = "storage_fault_active"
    const val KEY_FAILED_WRITES = "storage_fault_failed_writes"
    const val KEY_DROPPED_READINGS = "storage_fault_dropped_readings"
    const val KEY_REASON = "storage_fault_reason"
    const val KEY_CAUSE = "storage_fault_cause"
    const val KEY_AT_MS = "storage_fault_at_ms"
    const val KEY_GENERATION = "storage_fault_generation"
    const val KEY_QUEUE_DEPTH = "storage_fault_queue_depth"
    const val KEY_QUEUE_CAPACITY = "storage_fault_queue_capacity"
    private const val KEY_QUEUE_DIAGNOSTICS = "storage_fault_queue_diagnostics"
    private const val KEY_EVENT_HISTORY = "storage_fault_event_history"
    const val MAX_EVENT_HISTORY = 3

    private val lock = Any()

    fun record(
        prefs: SharedPreferences,
        reason: String,
        cause: String,
        recordingGeneration: String?,
        droppedReadings: Int = 0,
        atMs: Long = System.currentTimeMillis(),
        queueDepthAtFailure: Int? = null,
        queueCapacity: Int? = null,
        queueDiagnostics: RecorderQueueDiagnostics? = null,
    ): RecorderStorageFault = synchronized(lock) {
        val previousGeneration = prefs.getString(KEY_GENERATION, null)
        val sameFailureEpisode = prefs.getBoolean(KEY_ACTIVE, false) &&
            (recordingGeneration == null || previousGeneration == recordingGeneration)
        val writes = (prefs.getInt(KEY_FAILED_WRITES, 0).toLong() + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dropped = (prefs.getInt(KEY_DROPPED_READINGS, 0).toLong() + droppedReadings)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val diagnostics = if (sameFailureEpisode) readQueueDiagnostics(prefs) else queueDiagnostics
        val event = RecorderFaultEvent(
            atMs = atMs,
            reason = reason,
            cause = cause,
            droppedReadings = droppedReadings.coerceAtLeast(0),
            queueDepthAtFailure = queueDepthAtFailure,
            queueCapacity = queueCapacity,
            queueDiagnostics = queueDiagnostics,
        )
        val previousEvents = if (sameFailureEpisode) readFaultEvents(prefs) else emptyList()
        // Keep the first event anchored even if an active fault predates event-history persistence.
        val historyPrefix = when {
            previousEvents.isNotEmpty() -> previousEvents
            sameFailureEpisode -> listOf(
                RecorderFaultEvent(
                    atMs = prefs.getLong(KEY_AT_MS, atMs),
                    reason = prefs.getString(KEY_REASON, reason) ?: reason,
                    cause = prefs.getString(KEY_CAUSE, cause) ?: cause,
                    droppedReadings = prefs.getInt(KEY_DROPPED_READINGS, 0).coerceAtLeast(0),
                    queueDepthAtFailure = prefs.getInt(KEY_QUEUE_DEPTH, -1).takeIf { it >= 0 },
                    queueCapacity = prefs.getInt(KEY_QUEUE_CAPACITY, -1).takeIf { it >= 0 },
                    queueDiagnostics = readQueueDiagnostics(prefs),
                )
            )
            else -> emptyList()
        }
        val allEvents = historyPrefix + event
        val eventHistory = if (allEvents.size <= MAX_EVENT_HISTORY) {
            allEvents
        } else {
            listOf(allEvents.first()) + allEvents.drop(1).takeLast(MAX_EVENT_HISTORY - 1)
        }
        val editor = prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putInt(KEY_FAILED_WRITES, writes)
            .putInt(KEY_DROPPED_READINGS, dropped)
            .putString(KEY_REASON, if (sameFailureEpisode) prefs.getString(KEY_REASON, reason) else reason)
            .putString(KEY_CAUSE, if (sameFailureEpisode) prefs.getString(KEY_CAUSE, cause) else cause)
            .putLong(KEY_AT_MS, if (sameFailureEpisode) prefs.getLong(KEY_AT_MS, atMs) else atMs)
            .putString(KEY_GENERATION, if (sameFailureEpisode) previousGeneration else recordingGeneration)
            .putInt(
                KEY_QUEUE_DEPTH,
                if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_DEPTH, -1) else queueDepthAtFailure ?: -1,
            )
            .putInt(
                KEY_QUEUE_CAPACITY,
                if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_CAPACITY, -1) else queueCapacity ?: -1,
            )
        writeQueueDiagnostics(editor, diagnostics)
        writeFaultEvents(editor, eventHistory)
        editor.apply()
        RecorderStorageFault(
            true,
            writes,
            dropped,
            if (sameFailureEpisode) prefs.getString(KEY_REASON, reason) else reason,
            if (sameFailureEpisode) prefs.getString(KEY_CAUSE, cause) else cause,
            if (sameFailureEpisode) prefs.getLong(KEY_AT_MS, atMs) else atMs,
            if (sameFailureEpisode) previousGeneration else recordingGeneration,
            if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_DEPTH, -1).takeIf { it >= 0 } else queueDepthAtFailure,
            if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_CAPACITY, -1).takeIf { it >= 0 } else queueCapacity,
            diagnostics,
            eventHistory,
        )
    }

    fun read(prefs: SharedPreferences): RecorderStorageFault = synchronized(lock) {
        RecorderStorageFault(
            active = prefs.getBoolean(KEY_ACTIVE, false),
            failedWrites = prefs.getInt(KEY_FAILED_WRITES, 0),
            droppedReadings = prefs.getInt(KEY_DROPPED_READINGS, 0),
            reason = prefs.getString(KEY_REASON, null),
            cause = prefs.getString(KEY_CAUSE, null),
            atMs = prefs.getLong(KEY_AT_MS, -1L).takeIf { it >= 0L },
            recordingGeneration = prefs.getString(KEY_GENERATION, null),
            queueDepthAtFailure = prefs.getInt(KEY_QUEUE_DEPTH, -1).takeIf { it >= 0 },
            queueCapacity = prefs.getInt(KEY_QUEUE_CAPACITY, -1).takeIf { it >= 0 },
            queueDiagnostics = readQueueDiagnostics(prefs),
            eventHistory = readFaultEvents(prefs),
        )
    }

    /** User acknowledgement is the only automatic UI path that clears the fault latch. */
    fun acknowledge(prefs: SharedPreferences) = synchronized(lock) {
        prefs.edit()
            .remove(KEY_ACTIVE)
            .remove(KEY_FAILED_WRITES)
            .remove(KEY_DROPPED_READINGS)
            .remove(KEY_REASON)
            .remove(KEY_CAUSE)
            .remove(KEY_AT_MS)
            .remove(KEY_GENERATION)
            .remove(KEY_QUEUE_DEPTH)
            .remove(KEY_QUEUE_CAPACITY)
            .remove(KEY_QUEUE_DIAGNOSTICS)
            .remove(KEY_EVENT_HISTORY)
            .apply()
    }

    private fun writeQueueDiagnostics(
        editor: SharedPreferences.Editor,
        value: RecorderQueueDiagnostics?,
    ) {
        if (value == null) {
            editor.remove(KEY_QUEUE_DIAGNOSTICS)
            return
        }
        editor.putString(KEY_QUEUE_DIAGNOSTICS, queueDiagnosticsJson(value).toString())
    }

    private fun queueDiagnosticsJson(value: RecorderQueueDiagnostics): JSONObject = JSONObject()
            .put("in_flight", value.inFlight)
            .put("peak_in_flight", value.peakInFlight)
            .put("oldest_age_ms", value.oldestAgeMs ?: JSONObject.NULL)
            .put("admission_accepted", value.admissionAccepted)
            .put("finished", value.finished)
            .put("persisted", value.persisted)
            .put("failed", value.failed)
            .put("admission_rejected", value.admissionRejected)
            .put("executor_rejected", value.executorRejected)
            .put("max_task_latency_ms", value.maxTaskLatencyMs)
            .put("total_queue_wait_ms", value.totalQueueWaitMs)
            .put("max_queue_wait_ms", value.maxQueueWaitMs)
            .put("total_execution_ms", value.totalExecutionMs)
            .put("max_execution_ms", value.maxExecutionMs)
            .put("total_callback_ms", value.totalCallbackMs)
            .put("max_callback_ms", value.maxCallbackMs)
            .put("callback_failures", value.callbackFailures)
            .put("total_store_call_ms", value.totalStoreCallMs)
            .put("max_store_call_ms", value.maxStoreCallMs)
            .put("total_busy_retry_wait_ms", value.totalBusyRetryWaitMs)
            .put("max_busy_retry_wait_ms", value.maxBusyRetryWaitMs)
            .put("busy_retries", value.busyRetries)
            .put("sampled_at_ms", value.sampledAtMs)
            .put("phase", value.phase.name)
            .put("active_task_age_ms", value.activeTaskAgeMs ?: JSONObject.NULL)
            .put("active_phase_ms", value.activePhaseMs ?: JSONObject.NULL)
            .put("active_callback_ms", value.activeCallbackMs ?: JSONObject.NULL)
            .put("active_store_call_ms", value.activeStoreCallMs ?: JSONObject.NULL)

    private fun readQueueDiagnostics(prefs: SharedPreferences): RecorderQueueDiagnostics? {
        val raw = prefs.getString(KEY_QUEUE_DIAGNOSTICS, null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()?.let(::queueDiagnosticsFromJson)
    }

    private fun queueDiagnosticsFromJson(json: JSONObject): RecorderQueueDiagnostics =
            RecorderQueueDiagnostics(
                inFlight = json.optInt("in_flight"),
                peakInFlight = json.optInt("peak_in_flight"),
                oldestAgeMs = if (json.isNull("oldest_age_ms")) null else json.optLong("oldest_age_ms"),
                admissionAccepted = json.optLong("admission_accepted"),
                finished = json.optLong("finished"),
                persisted = json.optLong("persisted"),
                failed = json.optLong("failed"),
                admissionRejected = json.optLong("admission_rejected"),
                executorRejected = json.optLong("executor_rejected"),
                maxTaskLatencyMs = json.optLong("max_task_latency_ms"),
                totalQueueWaitMs = json.optLong("total_queue_wait_ms"),
                maxQueueWaitMs = json.optLong("max_queue_wait_ms"),
                totalExecutionMs = json.optLong("total_execution_ms"),
                maxExecutionMs = json.optLong("max_execution_ms"),
                totalCallbackMs = json.optLong("total_callback_ms"),
                maxCallbackMs = json.optLong("max_callback_ms"),
                callbackFailures = json.optLong("callback_failures"),
                totalStoreCallMs = json.optLong("total_store_call_ms"),
                maxStoreCallMs = json.optLong("max_store_call_ms"),
                totalBusyRetryWaitMs = json.optLong("total_busy_retry_wait_ms"),
                maxBusyRetryWaitMs = json.optLong("max_busy_retry_wait_ms"),
                busyRetries = json.optLong("busy_retries"),
                sampledAtMs = json.optLong("sampled_at_ms"),
                phase = runCatching {
                    BoundedLiveWriteQueue.ProcessingPhase.valueOf(json.optString("phase"))
                }.getOrDefault(BoundedLiveWriteQueue.ProcessingPhase.IDLE),
                activeTaskAgeMs = if (json.isNull("active_task_age_ms")) null else json.optLong("active_task_age_ms"),
                activePhaseMs = if (json.isNull("active_phase_ms")) null else json.optLong("active_phase_ms"),
                activeCallbackMs = if (json.isNull("active_callback_ms")) null else json.optLong("active_callback_ms"),
                activeStoreCallMs = if (json.isNull("active_store_call_ms")) null else json.optLong("active_store_call_ms"),
            )

    private fun writeFaultEvents(editor: SharedPreferences.Editor, events: List<RecorderFaultEvent>) {
        editor.putString(KEY_EVENT_HISTORY, JSONArray().apply {
            events.takeLast(MAX_EVENT_HISTORY).forEach { event ->
                put(JSONObject()
                    .put("at_ms", event.atMs)
                    .put("reason", event.reason)
                    .put("cause", event.cause)
                    .put("dropped_readings", event.droppedReadings)
                    .put("queue_depth", event.queueDepthAtFailure ?: JSONObject.NULL)
                    .put("queue_capacity", event.queueCapacity ?: JSONObject.NULL)
                    .put("queue_diagnostics", event.queueDiagnostics?.let(::queueDiagnosticsJson) ?: JSONObject.NULL))
            }
        }.toString())
    }

    private fun readFaultEvents(prefs: SharedPreferences): List<RecorderFaultEvent> {
        val raw = prefs.getString(KEY_EVENT_HISTORY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until minOf(array.length(), MAX_EVENT_HISTORY)).mapNotNull { index ->
                runCatching {
                    val json = array.getJSONObject(index)
                    val diagnosticValue = json.opt("queue_diagnostics")
                    RecorderFaultEvent(
                        atMs = json.getLong("at_ms"),
                        reason = json.getString("reason"),
                        cause = json.getString("cause"),
                        droppedReadings = json.optInt("dropped_readings").coerceAtLeast(0),
                        queueDepthAtFailure = if (json.isNull("queue_depth")) null else json.optInt("queue_depth"),
                        queueCapacity = if (json.isNull("queue_capacity")) null else json.optInt("queue_capacity"),
                        queueDiagnostics = if (diagnosticValue is JSONObject) queueDiagnosticsFromJson(diagnosticValue) else null,
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }
}
