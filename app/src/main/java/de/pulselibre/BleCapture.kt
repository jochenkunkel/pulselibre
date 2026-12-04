package de.pulselibre

import java.util.ArrayDeque
import java.util.UUID

/**
 * Bounded, process-local observer for events already produced by normal app actions.
 * Starting a capture never scans, connects, or sends a command. BLE callbacks only
 * append a small immutable event; formatting and export happen on the caller thread.
 */
internal object BleCapture {
    const val MAX_EVENTS = 1_024
    const val MAX_BYTES = 256 * 1_024
    const val MAX_DURATION_MS = 15 * 60_000L

    enum class Profile { LIVE_ONLY, HISTORY_ALL, HISTORY_RANGE, DEVICE_METADATA, TRANSACTION_DIAGNOSTICS }
    enum class Level { METADATA, PAYLOAD }
    enum class Kind { SCAN_RESULT, CONNECT, DISCONNECT, SERVICE_DISCOVERY, GATT_READ, NOTIFICATION, WRITE, FILE_LIST_PAGE, IMPORT_STAGE, ERROR }
    enum class ImportStage { TRANSFER, INTEGRITY, PRIVATE_STORAGE, DECODE, SQLITE_COMMIT }
    enum class ImportOutcome { SUCCEEDED, FAILED, UNSUPPORTED, NOT_REACHED, NOT_APPLICABLE }

    data class Event(
        val sequence: Long,
        val atMs: Long,
        val kind: Kind,
        val size: Int = 0,
        val status: Int? = null,
        val channel: Int? = null,
        val itemCount: Int? = null,
        val importStage: ImportStage? = null,
        val importOutcome: ImportOutcome? = null,
        val syncSessionId: String? = null,
        val transactionId: String? = null,
        val payload: ByteArray? = null
    )

    data class Snapshot(
        val captureId: String,
        val profile: Profile,
        val startedAtMs: Long,
        val events: List<Event>,
        val dropped: Long
    )

    private val lock = Any()
    private val events = ArrayDeque<Event>()
    private var profile: Profile? = null
    private var level = Level.METADATA
    private var recording = false
    private var captureId = ""
    private var nextSequence = 1L
    private var startedAtMs = 0L
    private var lastAtMs = 0L
    private var bytes = 0
    private var dropped = 0L

    fun start(profile: Profile, level: Level = Level.METADATA, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        events.clear()
        this.profile = profile
        this.level = level
        recording = true
        captureId = UUID.randomUUID().toString()
        nextSequence = 1L
        startedAtMs = nowMs
        lastAtMs = nowMs
        bytes = 0
        dropped = 0
    }

    fun stop() = synchronized(lock) { recording = false }

    fun isRecording(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        active(nowMs)
    }

    /** Safe for a BLE callback: bounded work, no I/O, no payload copy unless explicitly enabled. */
    fun record(
        kind: Kind,
        size: Int = 0,
        status: Int? = null,
        channel: Int? = null,
        itemCount: Int? = null,
        importStage: ImportStage? = null,
        importOutcome: ImportOutcome? = null,
        syncSessionId: String? = null,
        transactionId: String? = null,
        payload: ByteArray? = null,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        if (!active(nowMs) || !accepts(profile!!, kind)) return@synchronized
        val safeSize = size.coerceAtLeast(0)
        val safePayload = if (level == Level.PAYLOAD && payload != null) payload.copyOfRange(0, minOf(payload.size, BleSafetyPolicy.maximumDiagnosticBytes)) else null
        val storedBytes = safeSize.toLong() + (safePayload?.size ?: 0)
        if (events.size >= MAX_EVENTS || bytes.toLong() + storedBytes > MAX_BYTES) {
            dropped++
            return@synchronized
        }
        val event = Event(
            sequence = nextSequence++, atMs = nowMs, kind = kind, size = safeSize, status = status,
            channel = channel, itemCount = itemCount?.coerceAtLeast(0),
            importStage = importStage, importOutcome = importOutcome,
            syncSessionId = syncSessionId, transactionId = transactionId, payload = safePayload
        )
        events.addLast(event)
        bytes += storedBytes.toInt()
        lastAtMs = nowMs
    }

    fun recordImportStage(
        stage: ImportStage,
        outcome: ImportOutcome,
        nowMs: Long = System.currentTimeMillis(),
        syncSessionId: String? = null,
        transactionId: String? = null
    ) = record(
        Kind.IMPORT_STAGE, importStage = stage, importOutcome = outcome, syncSessionId = syncSessionId,
        transactionId = transactionId, nowMs = nowMs
    )

    fun snapshot(nowMs: Long = System.currentTimeMillis()): Snapshot? = synchronized(lock) {
        val current = profile ?: return@synchronized null
        active(nowMs)
        Snapshot(captureId, current, startedAtMs, events.map { it.copy(payload = it.payload?.clone()) }, dropped)
    }

    fun format(nowMs: Long = System.currentTimeMillis()): String = snapshot(nowMs)?.let { s ->
        buildString {
            appendLine("Capture=${s.captureId}; Profil=${s.profile}; Ebene=${if (s.events.any { it.payload != null }) "Payload Opt-in" else "Metadaten"}")
            appendLine("Ereignisse=${s.events.size}; verworfen=${s.dropped}; Fenster=${MAX_DURATION_MS / 60_000} min; keine eigene Verbindung")
            s.events.forEach { e ->
                append("#${e.sequence} +${(e.atMs - s.startedAtMs).coerceAtLeast(0)}ms ${e.kind} bytes=${e.size}")
                e.status?.let { append(" status=$it") }
                e.channel?.let { append(" channel=0x%02X".format(it and 0xff)) }
                e.itemCount?.let { append(" items=$it") }
                e.syncSessionId?.let { append(" syncSession=$it") }
                e.transactionId?.let { append(" transaction=$it") }
                e.importStage?.let { append(" stage=$it") }
                e.importOutcome?.let { append(" outcome=$it") }
                e.payload?.let { append(" payload=${BleSafetyPolicy.safeHex(it)}") }
                appendLine()
            }
        }
    } ?: "Kein aktiver Trace."

    /** JSONL export; identifiers and payload are absent unless payload capture was explicitly selected. */
    fun jsonLines(nowMs: Long = System.currentTimeMillis()): String = snapshot(nowMs)?.let { s ->
        buildString {
            appendLine("{\"type\":\"capture\",\"captureId\":\"${s.captureId}\",\"profile\":\"${s.profile}\",\"startedAtMs\":${s.startedAtMs},\"payloadOptIn\":${s.events.any { it.payload != null}}}")
            s.events.forEach { e ->
                append("{\"type\":\"event\",\"captureId\":\"${s.captureId}\",\"sequence\":${e.sequence},\"atMs\":${e.atMs},\"kind\":\"${e.kind}\",\"size\":${e.size}")
                e.status?.let { append(",\"status\":$it") }
                e.channel?.let { append(",\"channel\":${it and 0xff}") }
                e.itemCount?.let { append(",\"itemCount\":$it") }
                e.syncSessionId?.let { append(",\"syncSessionId\":\"$it\"") }
                e.transactionId?.let { append(",\"transactionId\":\"$it\"") }
                e.importStage?.let { append(",\"stage\":\"$it\"") }
                e.importOutcome?.let { append(",\"outcome\":\"$it\"") }
                e.payload?.let { append(",\"payloadHex\":\"${BleSafetyPolicy.safeHex(it)}\"") }
                appendLine("}")
            }
            appendLine("{\"type\":\"summary\",\"events\":${s.events.size},\"dropped\":${s.dropped}}")
        }
    } ?: ""

    private fun active(nowMs: Long): Boolean {
        if (profile == null || !recording) return false
        if (nowMs < startedAtMs || nowMs - startedAtMs >= MAX_DURATION_MS) {
            recording = false
            return false
        }
        return true
    }

    private fun accepts(profile: Profile, kind: Kind): Boolean = when (profile) {
        Profile.LIVE_ONLY -> kind in setOf(Kind.SCAN_RESULT, Kind.CONNECT, Kind.DISCONNECT, Kind.NOTIFICATION, Kind.ERROR)
        Profile.HISTORY_ALL -> true
        // This is explicitly a trace filter; it does not change the remote request or local manifest.
        Profile.HISTORY_RANGE -> kind in setOf(Kind.CONNECT, Kind.DISCONNECT, Kind.SERVICE_DISCOVERY, Kind.NOTIFICATION, Kind.WRITE, Kind.FILE_LIST_PAGE, Kind.IMPORT_STAGE, Kind.ERROR)
        Profile.DEVICE_METADATA -> kind in setOf(Kind.CONNECT, Kind.DISCONNECT, Kind.SERVICE_DISCOVERY, Kind.GATT_READ, Kind.NOTIFICATION, Kind.WRITE, Kind.ERROR)
        Profile.TRANSACTION_DIAGNOSTICS -> kind in setOf(Kind.CONNECT, Kind.DISCONNECT, Kind.SERVICE_DISCOVERY, Kind.WRITE, Kind.ERROR)
    }
}
