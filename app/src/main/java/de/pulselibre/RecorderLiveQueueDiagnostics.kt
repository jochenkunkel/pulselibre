package de.pulselibre

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Payload-free snapshot of one recorder generation. The generation value is a one-way short fingerprint. */
internal data class RecorderGenerationQueueSample(
    val generationFingerprint: String,
    val sampledAtMs: Long,
    val queue: RecorderQueueDiagnostics,
    val storePhases: RecorderWritePhaseSnapshot?,
    val state: State,
) {
    enum class State { ACTIVE, COMPLETED, ENDED_WITH_ERROR, UNCONFIRMED }
}

internal data class RecorderLiveQueueDiagnostics(
    /** Present only when the recorder service is currently alive. */
    val current: RecorderGenerationQueueSample?,
    /** Last observed active snapshot, explicitly stale when the service is no longer alive. */
    val staleCurrent: RecorderGenerationQueueSample?,
    val lastCompleted: RecorderGenerationQueueSample?,
    val lastEnded: RecorderGenerationQueueSample?,
)

/**
 * Private, bounded diagnostics state. SharedPreferences writes are asynchronous and are never used as
 * recorder persistence acknowledgements. A missing, malformed, or unavailable snapshot stays unknown.
 */
internal object RecorderLiveQueueDiagnosticsStore {
    const val PREFS_NAME = "recorder_live_queue_diagnostics"
    private const val KEY_CURRENT = "current"
    private const val KEY_LAST_COMPLETED = "last_completed"
    private const val KEY_LAST_ENDED = "last_ended"
    private val lock = Any()

    fun begin(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
    ) = begin(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, storePhases)

    fun publish(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
    ) = publish(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, storePhases)

    fun finish(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        clean: Boolean,
        storePhases: RecorderWritePhaseSnapshot?,
    ) = finish(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, clean, storePhases)

    fun read(context: Context, recorderServiceAlive: Boolean): RecorderLiveQueueDiagnostics =
        read(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), recorderServiceAlive)

    internal fun begin(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
    ) =
        synchronized(lock) {
            val nextFingerprint = fingerprint(generation)
            val prior = decode(prefs.getString(KEY_CURRENT, null))
                ?.takeIf { it.generationFingerprint != nextFingerprint }
                ?.copy(state = RecorderGenerationQueueSample.State.UNCONFIRMED)
            val editor = prefs.edit()
            prior?.let { editor.putString(KEY_LAST_ENDED, encode(it)) }
            editor.putString(KEY_CURRENT, encode(sample(generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE))).apply()
        }

    /** Ignore a delayed sampler from an older generation after finish/restart. */
    internal fun publish(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
    ) =
        synchronized(lock) {
            val current = decode(prefs.getString(KEY_CURRENT, null)) ?: return@synchronized
            if (current.generationFingerprint != fingerprint(generation) || current.state != RecorderGenerationQueueSample.State.ACTIVE) {
                return@synchronized
            }
            prefs.edit().putString(KEY_CURRENT, encode(sample(generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE))).apply()
        }

    internal fun finish(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        clean: Boolean,
        storePhases: RecorderWritePhaseSnapshot? = null,
    ) = synchronized(lock) {
        val fingerprint = fingerprint(generation)
        val current = decode(prefs.getString(KEY_CURRENT, null)) ?: return@synchronized
        if (current.generationFingerprint != fingerprint) return@synchronized
        val ended = sample(
            generation,
            snapshot,
            storePhases,
            if (clean) RecorderGenerationQueueSample.State.COMPLETED else RecorderGenerationQueueSample.State.ENDED_WITH_ERROR,
        )
        val editor = prefs.edit().remove(KEY_CURRENT).putString(KEY_LAST_ENDED, encode(ended))
        if (clean) editor.putString(KEY_LAST_COMPLETED, encode(ended))
        // The final post-drain snapshot is authoritative for queue totals, even if an earlier sample was lost.
        editor.apply()
    }

    internal fun read(prefs: SharedPreferences, recorderServiceAlive: Boolean): RecorderLiveQueueDiagnostics = synchronized(lock) {
        val storedCurrent = decode(prefs.getString(KEY_CURRENT, null))
        RecorderLiveQueueDiagnostics(
            current = storedCurrent?.takeIf { recorderServiceAlive && it.state == RecorderGenerationQueueSample.State.ACTIVE },
            staleCurrent = storedCurrent?.takeIf { !recorderServiceAlive },
            lastCompleted = decode(prefs.getString(KEY_LAST_COMPLETED, null))
                ?.takeIf { it.state == RecorderGenerationQueueSample.State.COMPLETED },
            lastEnded = decode(prefs.getString(KEY_LAST_ENDED, null)),
        )
    }

    internal fun fingerprint(generation: String): String = MessageDigest.getInstance("SHA-256")
        .digest(generation.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    private fun sample(
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        state: RecorderGenerationQueueSample.State,
    ) = RecorderGenerationQueueSample(
        generationFingerprint = fingerprint(generation),
        sampledAtMs = System.currentTimeMillis(),
        queue = RecorderQueueDiagnostics.from(snapshot),
        storePhases = storePhases,
        state = state,
    )

    private fun encode(sample: RecorderGenerationQueueSample): String = JSONObject()
        .put("generation", sample.generationFingerprint)
        .put("sampled_at_ms", sample.sampledAtMs)
        .put("state", sample.state.name)
        .put("queue", JSONObject()
            .put("in_flight", sample.queue.inFlight)
            .put("peak_in_flight", sample.queue.peakInFlight)
            .put("oldest_age_ms", sample.queue.oldestAgeMs ?: JSONObject.NULL)
            .put("admission_accepted", sample.queue.admissionAccepted)
            .put("finished", sample.queue.finished)
            .put("persisted", sample.queue.persisted)
            .put("failed", sample.queue.failed)
            .put("admission_rejected", sample.queue.admissionRejected)
            .put("executor_rejected", sample.queue.executorRejected)
            .put("max_task_latency_ms", sample.queue.maxTaskLatencyMs)
            .put("total_queue_wait_ms", sample.queue.totalQueueWaitMs)
            .put("max_queue_wait_ms", sample.queue.maxQueueWaitMs)
            .put("total_execution_ms", sample.queue.totalExecutionMs)
            .put("max_execution_ms", sample.queue.maxExecutionMs)
            .put("total_callback_ms", sample.queue.totalCallbackMs)
            .put("max_callback_ms", sample.queue.maxCallbackMs)
            .put("callback_failures", sample.queue.callbackFailures)
            .put("total_store_call_ms", sample.queue.totalStoreCallMs)
            .put("max_store_call_ms", sample.queue.maxStoreCallMs)
            .put("total_busy_retry_wait_ms", sample.queue.totalBusyRetryWaitMs)
            .put("max_busy_retry_wait_ms", sample.queue.maxBusyRetryWaitMs)
            .put("busy_retries", sample.queue.busyRetries)
            .put("phase", sample.queue.phase.name)
            .put("active_task_age_ms", sample.queue.activeTaskAgeMs ?: JSONObject.NULL)
            .put("active_phase_ms", sample.queue.activePhaseMs ?: JSONObject.NULL)
            .put("active_callback_ms", sample.queue.activeCallbackMs ?: JSONObject.NULL)
            .put("active_store_call_ms", sample.queue.activeStoreCallMs ?: JSONObject.NULL))
        .put("store_phases", sample.storePhases?.let(::encodePhases) ?: JSONObject.NULL)
        .toString()

    private fun encodePhases(snapshot: RecorderWritePhaseSnapshot): JSONObject {
        val durationRows = JSONObject()
        snapshot.durations.forEach { (phase, duration) ->
            durationRows.put(phase.name, JSONObject()
                .put("count", duration.count)
                .put("total_ms", duration.totalMs)
                .put("max_ms", duration.maxMs))
        }
        return JSONObject()
            .put("current", snapshot.current.name)
            .put("active_ms", snapshot.activeMs ?: JSONObject.NULL)
            .put("gate_owner", snapshot.gateOwner?.name ?: JSONObject.NULL)
            .put("durations", durationRows)
    }

    private fun decode(raw: String?): RecorderGenerationQueueSample? = runCatching {
        if (raw == null) return null
        val root = JSONObject(raw)
        val queue = root.getJSONObject("queue")
        fun optionalLong(key: String) = if (queue.isNull(key)) null else queue.getLong(key)
        val phaseJson = if (root.isNull("store_phases")) null else root.getJSONObject("store_phases")
        val storePhases = phaseJson?.let { json ->
            val durationJson = json.getJSONObject("durations")
            val durations = RecorderWritePhase.entries.mapNotNull { phase ->
                if (!durationJson.has(phase.name)) null else {
                    val row = durationJson.getJSONObject(phase.name)
                    phase to RecorderPhaseDuration(row.getLong("count"), row.getLong("total_ms"), row.getLong("max_ms"))
                }
            }.toMap()
            RecorderWritePhaseSnapshot(
                current = RecorderWritePhase.valueOf(json.getString("current")),
                activeMs = if (json.isNull("active_ms")) null else json.getLong("active_ms"),
                durations = durations,
                gateOwner = if (json.isNull("gate_owner")) null else CoordinatedWriteKind.valueOf(json.getString("gate_owner")),
            )
        }
        RecorderGenerationQueueSample(
            generationFingerprint = root.getString("generation").takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return null,
            sampledAtMs = root.getLong("sampled_at_ms"),
            state = RecorderGenerationQueueSample.State.valueOf(root.getString("state")),
            queue = RecorderQueueDiagnostics(
                inFlight = queue.getInt("in_flight"),
                peakInFlight = queue.getInt("peak_in_flight"),
                oldestAgeMs = optionalLong("oldest_age_ms"),
                admissionAccepted = queue.getLong("admission_accepted"),
                finished = queue.getLong("finished"),
                persisted = queue.getLong("persisted"),
                failed = queue.getLong("failed"),
                admissionRejected = queue.getLong("admission_rejected"),
                executorRejected = queue.getLong("executor_rejected"),
                maxTaskLatencyMs = queue.getLong("max_task_latency_ms"),
                totalQueueWaitMs = queue.getLong("total_queue_wait_ms"),
                maxQueueWaitMs = queue.getLong("max_queue_wait_ms"),
                totalExecutionMs = queue.getLong("total_execution_ms"),
                maxExecutionMs = queue.getLong("max_execution_ms"),
                totalCallbackMs = queue.getLong("total_callback_ms"),
                maxCallbackMs = queue.getLong("max_callback_ms"),
                callbackFailures = queue.getLong("callback_failures"),
                totalStoreCallMs = queue.getLong("total_store_call_ms"),
                maxStoreCallMs = queue.getLong("max_store_call_ms"),
                totalBusyRetryWaitMs = queue.getLong("total_busy_retry_wait_ms"),
                maxBusyRetryWaitMs = queue.getLong("max_busy_retry_wait_ms"),
                busyRetries = queue.getLong("busy_retries"),
                sampledAtMs = root.getLong("sampled_at_ms"),
                phase = BoundedLiveWriteQueue.ProcessingPhase.valueOf(queue.getString("phase")),
                activeTaskAgeMs = optionalLong("active_task_age_ms"),
                activePhaseMs = optionalLong("active_phase_ms"),
                activeCallbackMs = optionalLong("active_callback_ms"),
                activeStoreCallMs = optionalLong("active_store_call_ms"),
            ),
            storePhases = storePhases,
        )
    }.getOrNull()
}

internal object RecorderLiveQueueDiagnosticsFormat {
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault())
    private fun value(value: Long?) = value?.toString() ?: "UNBEKANNT"

    fun report(diagnostics: RecorderLiveQueueDiagnostics): String = buildString {
        val current = diagnostics.current?.let(::sample) ?: if (diagnostics.staleCurrent != null) {
            "UNBEKANNT (Dienst beendet; letzter Snapshot ist veraltet)"
        } else {
            "UNBEKANNT (kein Snapshot verfügbar)"
        }
        appendLine("Aktuelle Generation: $current")
        diagnostics.staleCurrent?.let { appendLine("Zuletzt beobachtete Generation: ${sample(it)}") }
        appendLine("Zuletzt sauber abgeschlossene Generation: ${diagnostics.lastCompleted?.let(::sample) ?: "UNBEKANNT (kein sauberer Abschluss gespeichert)"}")
        diagnostics.lastEnded?.takeIf { it.state != RecorderGenerationQueueSample.State.COMPLETED }?.let {
            val label = if (it.state == RecorderGenerationQueueSample.State.ENDED_WITH_ERROR) {
                "Letzte mit Fehler beendete Generation"
            } else {
                "Letzte unbestätigt beendete Generation (Abbruchursache UNBEKANNT)"
            }
            append("$label: ${sample(it)}")
        }
    }

    private fun sample(sample: RecorderGenerationQueueSample): String = buildString {
        append("id=${sample.generationFingerprint}; Zustand=${sample.state.name}; Snapshot=${timestamp.format(Instant.ofEpochMilli(sample.sampledAtMs))}; ")
        append("Queue=${sample.queue.inFlight}, Peak=${sample.queue.peakInFlight}, ältestes Alter=${value(sample.queue.oldestAgeMs)} ms; ")
        append("angenommen=${sample.queue.admissionAccepted}, fertig=${sample.queue.finished}, persistiert=${sample.queue.persisted}, fehlgeschlagen=${sample.queue.failed}, ")
        append("Admission-Rejections=${sample.queue.admissionRejected}, Executor-Rejections=${sample.queue.executorRejected}; ")
        append("Wartezeit max=${sample.queue.maxQueueWaitMs} ms / gesamt=${sample.queue.totalQueueWaitMs} ms; ")
        append("Task-Latenz max=${sample.queue.maxTaskLatencyMs} ms; ")
        append("Writer max=${sample.queue.maxExecutionMs} ms / gesamt=${sample.queue.totalExecutionMs} ms; ")
        append("Callback max=${sample.queue.maxCallbackMs} ms / gesamt=${sample.queue.totalCallbackMs} ms / Fehler=${sample.queue.callbackFailures}; ")
        append("Store max=${sample.queue.maxStoreCallMs} ms / gesamt=${sample.queue.totalStoreCallMs} ms; ")
        append("SQLite BUSY retries=${sample.queue.busyRetries}, Wartezeit max=${sample.queue.maxBusyRetryWaitMs} ms / gesamt=${sample.queue.totalBusyRetryWaitMs} ms; ")
        append("aktive Phase=${sample.queue.phase}, Phasenalter=${value(sample.queue.activePhaseMs)} ms, ")
        append("Taskalter=${value(sample.queue.activeTaskAgeMs)} ms, Callback=${value(sample.queue.activeCallbackMs)} ms, Store=${value(sample.queue.activeStoreCallMs)} ms")
        appendLine()
        val phases = sample.storePhases
        if (phases == null) {
            append("Store-Unterphase: UNBEKANNT (kein Phasensnapshot)")
        } else {
            append("Store-Unterphase=${phases.current}, Alter=${value(phases.activeMs)} ms, Gate-Eigentümer=${phases.gateOwner?.name ?: "UNBEKANNT"}")
            if (phases.durations.isEmpty()) append("; abgeschlossene Phasen=UNBEKANNT")
            else {
                append("; abgeschlossene Phasen: ")
                append(phases.durations.entries.joinToString(", ") { (phase, duration) ->
                    "${phase.name} n=${duration.count} gesamt=${duration.totalMs}ms max=${duration.maxMs}ms"
                })
            }
            append("; SQLite BEGIN/COMMIT: UNBEKANNT (Recorder-Einzelzeile nutzt Autocommit; Android-API trennt diese Zeiten nicht)")
        }
    }
}
