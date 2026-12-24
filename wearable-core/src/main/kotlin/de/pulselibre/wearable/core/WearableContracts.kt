package de.pulselibre.wearable.core

import de.pulselibre.GenericObservationSourceKind

/** Platform-neutral identity; [id] is opaque to the application and may be resolved by a transport adapter. */
data class WearableIdentity(
    val id: String,
    val advertisedName: String? = null,
    val modelHint: String? = null,
)

enum class WearableTransport {
    BLE_GATT,
    BLUETOOTH_CLASSIC,
    /** Test/fixture-only virtual transport; never claims hardware BLE/GATT support. */
    SYNTHETIC,
}

enum class WearableCapability {
    LIVE_METRICS,
    ACTIVITY_DETECTION,
    HISTORICAL_SYNC,
    DEVICE_METADATA,
    ACTIVITY_CONTROL,
}

data class WearableProfile(
    val adapterId: String,
    val transports: Set<WearableTransport>,
    val capabilities: Set<WearableCapability>,
)

/** One deterministic discovery result from a hardware-independent adapter. */
data class WearableDiscoveredDevice(
    val identity: WearableIdentity,
    val profile: WearableProfile,
    val available: Boolean = true,
)

/**
 * Optional hardware-independent discovery capability. Production Android BLE scanning remains the Android
 * adapter's transport concern until a vendor-neutral scan contract is needed by a real second consumer.
 */
fun interface WearableDiscovery {
    fun discover(): List<WearableDiscoveredDevice>
}

enum class WearableOperation {
    FULL_RECORDING,
    VISIBLE_REALTIME,
    ACTIVITY_WATCH,
    HISTORICAL_SYNC,
    METADATA_REFRESH,
}

/** A history request states why work was requested; the adapter owns its protocol-specific paging and cursor rules. */
enum class WearableSyncReason {
    AUTOMATIC,
    MANUAL,
}

sealed interface WearableEvent {
    data class Measurement(val observation: WearableObservation) : WearableEvent
    /** Raw, provenance-bearing device metadata. Field keys are stable identifiers, never localized labels. */
    data class Metadata(val values: List<WearableMetadataValue>) : WearableEvent
    data class ActivityChanged(val state: WearableActivityState, val observedAtEpochMillis: Long) : WearableEvent
    data class Progress(
        val operation: WearableOperation,
        val completed: Long?,
        val total: Long?,
        val stage: String? = null,
    ) : WearableEvent
    data class Completed(val operation: WearableOperation) : WearableEvent
    data class Failed(val operation: WearableOperation, val failure: WearableFailure) : WearableEvent
    data class Status(val message: String) : WearableEvent
    /** A transport session has terminated; summary is adapter-authored and must not contain device identifiers. */
    data class SessionEnded(val summary: String) : WearableEvent
}

data class WearableMetadataValue(
    val fieldKey: String,
    val valueText: String,
    val unit: String? = null,
    val source: String,
    val observedAtEpochMillis: Long,
)

enum class WearableActivityState { ACTIVE, INACTIVE, UNKNOWN }

/** Values are carried without assuming a device's health semantics or validation policy. */
data class WearableObservation(
    val metricId: String,
    val value: WearableValue,
    val unit: String,
    val measuredAtEpochMillis: Long?,
    val receivedAtEpochMillis: Long,
    val provenance: WearableProvenance,
)

/** Platform-neutral typed values; adapters must not coerce counters or discrete states into fake decimals. */
sealed interface WearableValue {
    data class Scalar(val value: Double) : WearableValue
    data class Integer(val value: Long) : WearableValue
    data class Pair(val first: Long, val second: Long) : WearableValue
}

data class WearableProvenance(
    val deviceId: String,
    val protocolId: String,
    val decoderVersion: String? = null,
    val sampleId: String? = null,
    /** Explicit generic provenance fields; null means the adapter did not provide the metadata. */
    val vendor: String? = null,
    val sourceKind: GenericObservationSourceKind? = null,
    val qualityCode: String? = null,
    val timeBasis: String? = null,
)

enum class WearableFailureKind {
    UNAVAILABLE,
    PERMISSION_DENIED,
    CONNECTION,
    PROTOCOL,
    TIMEOUT,
    STORAGE,
    CANCELLED,
    UNKNOWN,
}

data class WearableFailure(
    val kind: WearableFailureKind,
    val retryable: Boolean,
    val safeMessage: String,
)

fun interface WearableEventListener {
    fun onEvent(event: WearableEvent)
}

/** Cancelling ends only this operation; it does not imply that another session can start before quiescence. */
fun interface WearableOperationHandle {
    fun cancel(reason: String?)

    fun cancel() = cancel(null)
}

interface WearableAdapter {
    val id: String

    fun supports(identity: WearableIdentity): Boolean

    fun profile(identity: WearableIdentity): WearableProfile

    fun openSession(identity: WearableIdentity): WearableSession
}

interface WearableSession {
    val identity: WearableIdentity
    val profile: WearableProfile

    fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener)

    /** Binds an already accepted transport job to this session before its first GATT operation. */
    fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation)

    fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle

    fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle

    fun requestEndActivity(): Boolean

    fun close()

    fun closeWhenQuiescent(onQuiescent: () -> Unit)
}

/** Structured discovery result that keeps adapter failures distinguishable from a confirmed empty list. */
data class WearableDiscoveryResult(
    val devices: List<WearableDiscoveredDevice>,
    val adaptersConsulted: Int,
    val failedAdapters: Int,
) {
    val complete: Boolean get() = failedAdapters == 0
}

/** Resolves devices without importing Android discovery types or assuming a vendor. */
class WearableAdapterRegistry(adapters: Collection<WearableAdapter>) {
    private val byId = adapters.associateBy(WearableAdapter::id)

    init {
        require(byId.size == adapters.size) { "Wearable adapter IDs must be unique" }
        require(byId.keys.none(String::isBlank)) { "Wearable adapter IDs must not be blank" }
    }

    fun adapterFor(identity: WearableIdentity): WearableAdapter? =
        byId.values.firstOrNull { it.supports(identity) }

    /** Optional discovery results from registered adapters that implement [WearableDiscovery]. */
    fun discoverAll(): List<WearableDiscoveredDevice> = discoverAllWithResult().devices

    /**
     * Discovery with explicit completeness: an adapter exception is counted and never reported as a confirmed empty
     * device list. Callers that only need devices can keep using [discoverAll]; UI/status callers use this result.
     */
    fun discoverAllWithResult(): WearableDiscoveryResult {
        val devices = ArrayList<WearableDiscoveredDevice>()
        var consulted = 0
        var failed = 0
        byId.values.filterIsInstance<WearableDiscovery>().forEach { discovery ->
            consulted++
            try {
                devices += discovery.discover()
            } catch (_: Exception) {
                failed++
            }
        }
        return WearableDiscoveryResult(devices, consulted, failed)
    }
}

/** Process-wide vendor-neutral job reservation and exclusive transport ownership. */
object WearableSessionCoordinator {
    private var owner: Any? = null
    private var ownerSinceMs = 0L
    private var ownerKind: JobKind? = null
    private var reservation: Reservation? = null
    private val scopedReservation = ThreadLocal<Reservation?>()
    private val availabilityWaiters = mutableListOf<() -> Unit>()
    private val reservationOwnerWaiters = mutableMapOf<Long, MutableList<() -> Unit>>()

    enum class JobKind { LIVE, HISTORY, RECONNECT, DEVICE_STATUS, CHARGE_END, PAIRING, SETTINGS, MANUAL_SYNC, DATABASE_MAINTENANCE, DIAGNOSTIC, OTHER }

    /** A history request owns admission before it reaches GATT, e.g. while DB maintenance drains. */
    class Reservation internal constructor(
        val id: Long,
        val kind: JobKind,
        internal var claimedBy: Any? = null,
        internal var cancelWhenReleased: Boolean = false,
    )

    private var nextReservationId = 0L

    /** Who holds the session and for how long; only a type name, never device or measurement data. */
    data class Holder(val name: String, val heldMs: Long, val kind: JobKind? = null)

    data class Snapshot(
        val reservationId: Long?,
        val reservedKind: JobKind?,
        val ownerKind: JobKind?,
        val ownerName: String?,
        val transportHeld: Boolean,
    )

    enum class ReservationReadiness { READY, WAITING, STALE }

    /** Returns null when another queued/active job already owns admission. */
    @Synchronized fun reserve(kind: JobKind): Reservation? {
        if (reservation != null) return null
        return Reservation(++nextReservationId, kind).also { reservation = it }
    }

    /** Releases a waiting reservation. A transport owner is released separately by [release]. */
    fun releaseReservation(candidate: Reservation) {
        val callbacks = synchronized(this) {
            val reservationCallbacks = mutableListOf<() -> Unit>()
            if (reservation === candidate) {
                if (candidate.claimedBy == null) {
                    reservation = null
                    reservationCallbacks += reservationOwnerWaiters.remove(candidate.id).orEmpty()
                } else candidate.cancelWhenReleased = true
            }
            reservationCallbacks + takeAvailabilityWaitersIfFree()
        }
        callbacks.forEach { it() }
    }

    /** Waits for an already active non-Live GATT owner while retaining this job's admission reservation. */
    fun whenReservationOwnerReleased(candidate: Reservation, callback: () -> Unit): ReservationReadiness {
        val readiness = synchronized(this) {
            when {
                reservation !== candidate -> ReservationReadiness.STALE
                owner == null -> ReservationReadiness.READY
                else -> {
                    reservationOwnerWaiters.getOrPut(candidate.id) { mutableListOf() }.add(callback)
                    ReservationReadiness.WAITING
                }
            }
        }
        if (readiness == ReservationReadiness.READY) callback()
        return readiness
    }

    /** Scopes the imminent synchronous GATT admission to a previously accepted job. */
    fun <T> withReservation(candidate: Reservation, block: () -> T): T {
        synchronized(this) { check(reservation === candidate) { "stale wearable job reservation" } }
        val previous = scopedReservation.get()
        scopedReservation.set(candidate)
        return try { block() } finally { scopedReservation.set(previous) }
    }

    @Synchronized fun acquire(
        candidate: Any,
        nowMs: Long = System.currentTimeMillis(),
        kind: JobKind = JobKind.OTHER,
    ): Boolean {
        if (owner === candidate) return true
        if (owner != null) return false
        val reserved = reservation
        if (reserved == null && scopedReservation.get() != null) return false
        if (reserved != null && scopedReservation.get() !== reserved) return false
        owner = candidate
        ownerSinceMs = nowMs
        ownerKind = reserved?.kind ?: kind
        if (reserved != null) reserved.claimedBy = candidate
        return true
    }

    fun release(candidate: Any) {
        val callbacks = synchronized(this) {
            val reservationCallbacks = mutableListOf<() -> Unit>()
            if (owner === candidate) {
                owner = null
                ownerKind = null
                reservation?.takeIf { it.claimedBy === candidate }?.let {
                    it.claimedBy = null
                    if (it.cancelWhenReleased) {
                        reservationCallbacks += reservationOwnerWaiters.remove(it.id).orEmpty()
                        reservation = null
                    }
                }
                reservation?.let { activeReservation ->
                    reservationCallbacks += reservationOwnerWaiters.remove(activeReservation.id).orEmpty()
                }
            }
            reservationCallbacks + takeAvailabilityWaitersIfFree()
        }
        callbacks.forEach { it() }
    }

    @Synchronized fun isBusy(): Boolean = owner != null

    @Synchronized fun isAvailable(): Boolean = owner == null && reservation == null

    @Synchronized fun holder(nowMs: Long = System.currentTimeMillis()): Holder? = owner?.let {
        val name = it.javaClass.simpleName.ifBlank { it.javaClass.name.substringAfterLast('.') }
        Holder(name, (nowMs - ownerSinceMs).coerceAtLeast(0L), ownerKind)
    }

    @Synchronized fun reservedJob(): Pair<Long, JobKind>? = reservation?.let { it.id to it.kind }

    @Synchronized fun snapshot(): Snapshot {
        val reserved = reservation
        val currentOwner = owner
        val name = currentOwner?.let { it.javaClass.simpleName.ifBlank { it.javaClass.name.substringAfterLast('.') } }
        return Snapshot(reserved?.id, reserved?.kind, ownerKind, name, currentOwner != null)
    }

    /** Registers one deferred retry instead of opening GATT while a higher-level job is admitted. */
    fun whenAvailable(callback: () -> Unit): Boolean {
        val available = synchronized(this) {
            if (owner == null && reservation == null) true else {
                availabilityWaiters += callback
                false
            }
        }
        if (available) callback()
        return !available
    }

    private fun takeAvailabilityWaitersIfFree(): List<() -> Unit> {
        if (owner != null || reservation != null || availabilityWaiters.isEmpty()) return emptyList()
        return availabilityWaiters.toList().also { availabilityWaiters.clear() }
    }
}
