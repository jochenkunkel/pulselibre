package de.pulselibre

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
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
        val historyRows = JSONArray()
        snapshot.gateOwnerHistory.forEach { row ->
            historyRows.put(JSONObject()
                .put("kind", row.kind?.name ?: JSONObject.NULL)
                .put("wait_count", row.waitCount)
                .put("total_wait_ms", row.totalWaitMs)
                .put("max_wait_ms", row.maxWaitMs))
        }
        return JSONObject()
            .put("current", snapshot.current.name)
            .put("active_ms", snapshot.activeMs ?: JSONObject.NULL)
            .put("gate_owner", snapshot.gateOwner?.name ?: JSONObject.NULL)
            .put("durations", durationRows)
            .put("gate_owner_history", historyRows)
            .put("task_diagnostics", snapshot.taskDiagnostics?.let(::encodeTaskDiagnostics) ?: JSONObject.NULL)
    }

    private fun encodeTaskDiagnostics(task: RecorderTaskDiagnostics): JSONObject {
        val phases = JSONObject()
        task.slowestTaskPhasesMs.forEach { (phase, ms) -> phases.put(phase.name, ms) }
        fun putOptional(target: JSONObject, key: String, value: Any?) =
            target.put(key, value ?: JSONObject.NULL)
        return JSONObject()
            .put("completed_tasks", task.completedTasks)
            .put("slowest_task_phases_ms", phases)
            .put("exhausted_task_count", task.exhaustedTaskCount)
            .put("last_wait_correlation", encodeCorrelation(task.lastWaitCorrelation))
            .put("slowest_task_correlation", encodeCorrelation(task.slowestTaskCorrelation))
            .also { json ->
                putOptional(json, "slowest_task_total_ms", task.slowestTaskTotalMs)
                putOptional(json, "slowest_task_sqlite_attempts", task.slowestTaskSqliteAttempts)
                putOptional(json, "slowest_task_busy_backoffs", task.slowestTaskBusyBackoffs)
                putOptional(json, "slowest_task_busy_backoff_ms", task.slowestTaskBusyBackoffMs)
                putOptional(json, "slowest_task_gate_wait_ms", task.slowestTaskGateWaitMs)
                putOptional(json, "slowest_task_error_code", task.slowestTaskErrorCode)
                putOptional(json, "slowest_task_exhausted", task.slowestTaskExhausted)
                putOptional(json, "max_sqlite_attempts_per_task", task.maxSqliteAttemptsPerTask)
                putOptional(json, "max_busy_backoffs_per_task", task.maxBusyBackoffsPerTask)
                putOptional(json, "max_busy_backoff_wait_ms", task.maxBusyBackoffWaitMs)
                putOptional(json, "last_error_code", task.lastErrorCode)
                putOptional(json, "last_error_exhausted", task.lastErrorExhausted)
            }
    }

    private fun encodeCorrelation(value: RecorderWaitCorrelation?): Any = value?.let {
        JSONObject()
            .put("gate_owner", it.gateOwner?.name ?: JSONObject.NULL)
            .put("maintenance", it.maintenance.name)
            .put("backup_phase", it.backupPhase?.name ?: JSONObject.NULL)
            .put("fit_import_active", it.fitImportActive ?: JSONObject.NULL)
    } ?: JSONObject.NULL

    private fun decodeOptionalLong(json: JSONObject, key: String): Long? =
        if (!json.has(key) || json.isNull(key)) null else json.getLong(key)

    private fun decodeOptionalInt(json: JSONObject, key: String): Int? =
        if (!json.has(key) || json.isNull(key)) null else json.getInt(key)

    private fun decodeOptionalString(json: JSONObject, key: String): String? =
        if (!json.has(key) || json.isNull(key)) null else json.getString(key)

    private fun decodeOptionalBoolean(json: JSONObject, key: String): Boolean? =
        if (!json.has(key) || json.isNull(key)) null else json.getBoolean(key)

    private fun decodeCorrelation(json: JSONObject?): RecorderWaitCorrelation? {
        if (json == null) return null
        val ownerText = decodeOptionalString(json, "gate_owner")
        val gateOwner = if (ownerText == null) null
        else try { CoordinatedWriteKind.valueOf(ownerText) } catch (_: Exception) { null }
        val maintenanceText = decodeOptionalString(json, "maintenance")
        val maintenance = if (maintenanceText == null) RecorderMaintenanceCorrelation.UNKNOWN
        else try { RecorderMaintenanceCorrelation.valueOf(maintenanceText) } catch (_: Exception) {
            RecorderMaintenanceCorrelation.UNKNOWN
        }
        val backupText = decodeOptionalString(json, "backup_phase")
        val backupPhase = if (backupText == null) null
        else try { BackupProgress.Phase.valueOf(backupText) } catch (_: Exception) { null }
        return RecorderWaitCorrelation(
            gateOwner = gateOwner,
            maintenance = maintenance,
            backupPhase = backupPhase,
            fitImportActive = decodeOptionalBoolean(json, "fit_import_active"),
        )
    }

    private fun decodeTaskDiagnostics(json: JSONObject?): RecorderTaskDiagnostics? {
        if (json == null) return null
        val phaseJson = json.optJSONObject("slowest_task_phases_ms") ?: JSONObject()
        val phases = RecorderWritePhase.entries.mapNotNull { phase ->
            if (phaseJson.has(phase.name)) phase to phaseJson.getLong(phase.name) else null
        }.toMap()
        return RecorderTaskDiagnostics(
            completedTasks = json.optLong("completed_tasks"),
            slowestTaskTotalMs = decodeOptionalLong(json, "slowest_task_total_ms"),
            slowestTaskPhasesMs = phases,
            slowestTaskSqliteAttempts = decodeOptionalInt(json, "slowest_task_sqlite_attempts"),
            slowestTaskBusyBackoffs = decodeOptionalInt(json, "slowest_task_busy_backoffs"),
            slowestTaskBusyBackoffMs = decodeOptionalLong(json, "slowest_task_busy_backoff_ms"),
            slowestTaskGateWaitMs = decodeOptionalLong(json, "slowest_task_gate_wait_ms"),
            slowestTaskErrorCode = decodeOptionalString(json, "slowest_task_error_code"),
            slowestTaskExhausted = decodeOptionalBoolean(json, "slowest_task_exhausted"),
            maxSqliteAttemptsPerTask = decodeOptionalInt(json, "max_sqlite_attempts_per_task"),
            maxBusyBackoffsPerTask = decodeOptionalInt(json, "max_busy_backoffs_per_task"),
            maxBusyBackoffWaitMs = decodeOptionalLong(json, "max_busy_backoff_wait_ms"),
            lastErrorCode = decodeOptionalString(json, "last_error_code"),
            lastErrorExhausted = decodeOptionalBoolean(json, "last_error_exhausted"),
            exhaustedTaskCount = json.optLong("exhausted_task_count"),
            lastWaitCorrelation = decodeCorrelation(json.optJSONObject("last_wait_correlation")),
            slowestTaskCorrelation = decodeCorrelation(json.optJSONObject("slowest_task_correlation")),
        )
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
            val historyJson = json.optJSONArray("gate_owner_history")
            val history = if (historyJson == null) emptyList() else buildList {
                for (index in 0 until historyJson.length()) {
                    val row = historyJson.optJSONObject(index) ?: continue
                    val kind = decodeOptionalString(row, "kind")?.let {
                        runCatching { CoordinatedWriteKind.valueOf(it) }.getOrNull()
                    }
                    add(RecorderGateOwnerHistory(
                        kind = kind,
                        waitCount = row.optLong("wait_count"),
                        totalWaitMs = row.optLong("total_wait_ms"),
                        maxWaitMs = row.optLong("max_wait_ms"),
                    ))
                }
            }
            val taskDiagnostics = if (json.has("task_diagnostics") && !json.isNull("task_diagnostics")) {
                decodeTaskDiagnostics(json.optJSONObject("task_diagnostics"))
            } else null
            RecorderWritePhaseSnapshot(
                current = RecorderWritePhase.valueOf(json.getString("current")),
                activeMs = if (json.isNull("active_ms")) null else json.getLong("active_ms"),
                durations = durations,
                gateOwner = if (json.isNull("gate_owner")) null else CoordinatedWriteKind.valueOf(json.getString("gate_owner")),
                gateOwnerHistory = history,
                taskDiagnostics = taskDiagnostics,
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
            appendFormatTaskDiagnostics(phases)
        }
    }

    private fun knownUi(value: Boolean?): String = when (value) {
        true -> "ja"
        false -> "nein"
        null -> "UNBEKANNT"
    }

    private fun correlationText(value: RecorderWaitCorrelation?): String =
        if (value == null) "UNBEKANNT (keine Gate-Wartezeit beobachtet)"
        else "Gate-Eigentümer=${value.gateOwner?.name ?: "UNBEKANNT"}, Maintenance=${value.maintenance.name}, " +
            "Backup=${value.backupPhase?.name ?: "nein"}, Import=${knownUi(value.fitImportActive)}"

    private fun StringBuilder.appendFormatTaskDiagnostics(phases: RecorderWritePhaseSnapshot) {
        appendLine()
        val gateHistory = phases.gateOwnerHistory
        append("Gate-Eigentümer-Historie (Klassifikation, KEIN Nachweis des tatsächlichen nativen SQLite-Lock-Halters): ")
        if (gateHistory.isEmpty()) append("UNBEKANNT") else append(gateHistory.joinToString(", ") { row ->
            "${row.kind?.name ?: "UNBEKANNT"} n=${row.waitCount} gesamt=${row.totalWaitMs}ms max=${row.maxWaitMs}ms"
        })
        val task = phases.taskDiagnostics
        if (task == null) {
            appendLine()
            append("Taskdiagnostik: UNBEKANNT (keine abgeschlossenen Schreibaufträge beobachtet)")
            return
        }
        appendLine()
        append("Langsamster Schreibauftrag: Dauer=${task.slowestTaskTotalMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("SQLite-Versuche=${task.slowestTaskSqliteAttempts ?: "UNBEKANNT"}; ")
        append("BUSY-Backoffs=${task.slowestTaskBusyBackoffs ?: "UNBEKANNT"} ")
        append("(Wartezeit=${task.slowestTaskBusyBackoffMs?.let { "${it} ms" } ?: "UNBEKANNT"}); ")
        append("Gate-Wartezeit=${task.slowestTaskGateWaitMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("Fehlercode=${task.slowestTaskErrorCode ?: "kein Fehler beobachtet"}; ")
        append("Retries ausgeschöpft=${knownUi(task.slowestTaskExhausted)}")
        appendLine()
        val taskPhases = RecorderWritePhase.entries.filter {
            it != RecorderWritePhase.IDLE && it != RecorderWritePhase.DRAIN_WAIT && it != RecorderWritePhase.DRAINED
        }
        append("Phasen kumuliert (langsamster Task): ")
        append(taskPhases.joinToString(", ") { phase ->
            "${phase.name}=${task.slowestTaskPhasesMs[phase]?.let { "${it}ms" } ?: "UNBEKANNT"}"
        })
        appendLine()
        append("Task-Summen: n=${task.completedTasks}; max SQLite-Versuche=${task.maxSqliteAttemptsPerTask ?: "UNBEKANNT"}; ")
        append("max BUSY-Backoffs=${task.maxBusyBackoffsPerTask ?: "UNBEKANNT"}; ")
        append("max Backoff-Wartezeit=${task.maxBusyBackoffWaitMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("ausgeschöpfte Tasks=${task.exhaustedTaskCount}; ")
        append("letzter Fehlercode=${task.lastErrorCode ?: "kein Fehler beobachtet"}; ")
        append("letzte Retries ausgeschöpft=${knownUi(task.lastErrorExhausted)}")
        appendLine()
        appendLine("Korrelation letzte Gate-Wartezeit: ${correlationText(task.lastWaitCorrelation)}")
        append("Korrelation langsamster Task: ${correlationText(task.slowestTaskCorrelation)}")
    }
}
