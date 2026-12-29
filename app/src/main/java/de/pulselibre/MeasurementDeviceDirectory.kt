package de.pulselibre

import android.content.Context
import de.pulselibre.wearable.cirqa.CirqaWearableProfile
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableDiscoveryResult
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile

/** Connection state derived only from an actual discovery result, never from adapter registration. */
internal enum class DeviceConnectionStatus { AVAILABLE, UNAVAILABLE, UNKNOWN }

/** Whether capabilities were actually reported; an absent profile is unknown, not "none". */
internal enum class DeviceCapabilityState { KNOWN, NONE_REPORTED, UNKNOWN }

/** Completeness of one directory source; FAILED/PARTIAL must not be presented as confirmed absence. */
internal enum class DeviceDirectoryLoadState { LOADED, PARTIAL, FAILED }

/** One selectable measurement device candidate: stored canonical data, registered adapter and/or discovery result. */
internal data class MeasurementDeviceChoice(
    val deviceId: String,
    val stored: Boolean,
    val registered: Boolean,
    val discovered: Boolean,
    val connection: DeviceConnectionStatus,
    val capabilities: DeviceCapabilityState,
    val staleSelection: Boolean,
    val profile: WearableProfile?,
) {
    /** Compatibility read for callers that only ask whether a currently usable connection was discovered. */
    val available: Boolean get() = connection == DeviceConnectionStatus.AVAILABLE
}

/** Complete directory snapshot with source status so failures/stale selections stay visible to the UI. */
internal data class MeasurementDeviceDirectorySnapshot(
    val choices: List<MeasurementDeviceChoice>,
    val selectedDeviceId: String?,
    val storedState: DeviceDirectoryLoadState,
    val discoveryState: DeviceDirectoryLoadState,
    val adaptersConsulted: Int,
    val failedDiscoveryAdapters: Int,
) {
    val selectedStale: Boolean get() = choices.any { it.staleSelection }
}

/**
 * Productive device directory for the settings UI. Lists only actually stored canonical devices (non-FIT rows in
 * the local canonical observation store), adapters discovered by the registered wearable layer, and the currently
 * persisted selection (so a stale selection stays visible and can be cleared). Never creates CIRQA or fake devices.
 *
 * DB or discovery exceptions are returned as FAILED/PARTIAL source state instead of an empty confirmed list.
 * Availability only becomes AVAILABLE when discovery explicitly reports an available device; registration alone is
 * not a connection.
 */
internal object MeasurementDeviceDirectory {
    fun list(
        context: Context,
        registry: WearableAdapterRegistry = WearableAdapters.registry(context),
    ): List<MeasurementDeviceChoice> = snapshot(context, registry).choices

    fun snapshot(
        context: Context,
        registry: WearableAdapterRegistry = WearableAdapters.registry(context),
    ): MeasurementDeviceDirectorySnapshot {
        val app = context.applicationContext
        val selected = MeasurementDeviceSelectionStore.selectedDeviceId(app)

        val storedResult = runCatching { storedCanonicalDeviceIds(app) }
        val stored = storedResult.getOrElse { emptySet() }
        val storedState = if (storedResult.isSuccess) DeviceDirectoryLoadState.LOADED else DeviceDirectoryLoadState.FAILED

        val discovery: WearableDiscoveryResult = try {
            registry.discoverAllWithResult()
        } catch (_: Exception) {
            WearableDiscoveryResult(emptyList(), adaptersConsulted = 1, failedAdapters = 1)
        }
        val discoveryState = when {
            discovery.failedAdapters == 0 -> DeviceDirectoryLoadState.LOADED
            discovery.failedAdapters >= discovery.adaptersConsulted -> DeviceDirectoryLoadState.FAILED
            else -> DeviceDirectoryLoadState.PARTIAL
        }
        val discovered = discovery.devices
            .filter { it.identity.id != CirqaWearableProfile.IDENTITY_ID && it.identity.id != LiveReadingFields.DEVICE_ID }
        val discoveredById = discovered.associateBy { it.identity.id }

        val ids = LinkedHashSet<String>()
        ids += stored
        selected?.takeIf { it != CirqaWearableProfile.IDENTITY_ID && it != LiveReadingFields.DEVICE_ID }?.let(ids::add)
        ids += discoveredById.keys
        return MeasurementDeviceDirectorySnapshot(
            choices = ids.sorted().map { id ->
                val found = discoveredById[id]
                val identity = found?.identity ?: WearableIdentity(id)
                val adapter = try { registry.adapterFor(identity) } catch (_: Exception) { null }
                val profile = found?.profile ?: adapter?.let { registered ->
                    try { registered.profile(identity) } catch (_: Exception) { null }
                }
                val connection = when {
                    found == null -> DeviceConnectionStatus.UNKNOWN
                    found.available -> DeviceConnectionStatus.AVAILABLE
                    else -> DeviceConnectionStatus.UNAVAILABLE
                }
                val capabilities = when {
                    profile == null -> DeviceCapabilityState.UNKNOWN
                    profile.capabilities.isEmpty() -> DeviceCapabilityState.NONE_REPORTED
                    else -> DeviceCapabilityState.KNOWN
                }
                MeasurementDeviceChoice(
                    deviceId = id,
                    stored = id in stored,
                    registered = adapter != null,
                    discovered = found != null,
                    connection = connection,
                    capabilities = capabilities,
                    staleSelection = id == selected && storedState == DeviceDirectoryLoadState.LOADED &&
                        discoveryState == DeviceDirectoryLoadState.LOADED && id !in stored && found == null,
                    profile = profile,
                )
            },
            selectedDeviceId = selected,
            storedState = storedState,
            discoveryState = discoveryState,
            adaptersConsulted = discovery.adaptersConsulted,
            failedDiscoveryAdapters = discovery.failedAdapters,
        )
    }

    /** DB errors propagate to [snapshot]; the UI shows a load failure instead of a confirmed empty list. */
    private fun storedCanonicalDeviceIds(context: Context): Set<String> {
        if (!context.getDatabasePath(CirqaDatabase.DATABASE_NAME).exists()) return emptySet()
        return CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val out = LinkedHashSet<String>()
            helper.readableDatabase.rawQuery(
                """SELECT DISTINCT o.device_id FROM observations o
                   LEFT JOIN generic_observation_provenance gp ON gp.device_id = o.device_id
                       AND gp.metric = o.metric AND gp.measured_at_ms = o.measured_at_ms
                       AND gp.sample_id = o.sample_id
                   LEFT JOIN fit_observation_provenance fp ON fp.sample_id = o.sample_id
                   WHERE (gp.device_id IS NOT NULL OR fp.sample_id IS NULL)
                   ORDER BY o.device_id""",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    if (isSelectableDeviceId(id)) out += id
                }
            }
            // Garmin/multi-device FIT rows can carry an explicit device key (canonical FIT source).
            // The legacy CIRQA FIT/file keys remain routed through the CIRQA default and never
            // appear as separate selectable devices; explicit non-legacy FIT device keys do.
            helper.readableDatabase.rawQuery(
                """SELECT DISTINCT g.device_id
                   FROM fit_generation_observations g
                   JOIN fit_active_generations a ON a.generation_id = g.generation_id
                   ORDER BY g.device_id""",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    if (isSelectableDeviceId(id)) out += id
                }
            }
            out
        }
    }

    private val LEGACY_DEVICE_IDS = setOf(
        LiveReadingFields.DEVICE_ID,
        CirqaWearableProfile.IDENTITY_ID,
        "cirqa-fit",
    )

    private fun isSelectableDeviceId(id: String): Boolean =
        id.isNotBlank() && id !in LEGACY_DEVICE_IDS
}
