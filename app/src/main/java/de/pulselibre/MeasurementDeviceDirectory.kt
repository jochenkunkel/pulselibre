package de.pulselibre

import android.content.Context
import de.pulselibre.wearable.cirqa.CirqaWearableProfile
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile

/** One selectable measurement device candidate: a stored canonical device and/or a currently discovered adapter. */
internal data class MeasurementDeviceChoice(
    val deviceId: String,
    val stored: Boolean,
    val discovered: Boolean,
    val available: Boolean,
    val profile: WearableProfile?,
)

/**
 * Productive device directory for the settings UI. Lists only actually stored canonical devices (non-FIT rows in
 * the local canonical observation store), adapters discovered by the registered wearable layer, and the currently
 * persisted selection (so a stale selection stays visible and can be cleared). Never creates CIRQA or fake devices.
 */
internal object MeasurementDeviceDirectory {
    fun list(
        context: Context,
        registry: WearableAdapterRegistry = WearableAdapters.registry(context),
    ): List<MeasurementDeviceChoice> {
        val app = context.applicationContext
        val selected = MeasurementDeviceSelectionStore.selectedDeviceId(app)
        val stored = storedCanonicalDeviceIds(app)
        val discovered = try { registry.discoverAll() } catch (_: Exception) { emptyList() }
            .filter { it.identity.id != CirqaWearableProfile.IDENTITY_ID && it.identity.id != LiveReadingFields.DEVICE_ID }
        val discoveredById = discovered.associateBy { it.identity.id }
        val ids = LinkedHashSet<String>()
        ids += stored
        selected?.takeIf { it != CirqaWearableProfile.IDENTITY_ID && it != LiveReadingFields.DEVICE_ID }?.let(ids::add)
        ids += discoveredById.keys
        return ids.sorted().map { id ->
            val found = discoveredById[id]
            val identity = found?.identity ?: WearableIdentity(id)
            val adapter = try { registry.adapterFor(identity) } catch (_: Exception) { null }
            val profile = found?.profile ?: adapter?.let { registered ->
                try { registered.profile(identity) } catch (_: Exception) { null }
            }
            MeasurementDeviceChoice(
                deviceId = id,
                stored = id in stored,
                discovered = found != null,
                available = found?.available ?: (adapter != null),
                profile = profile,
            )
        }
    }

    private fun storedCanonicalDeviceIds(context: Context): Set<String> = try {
        if (!context.getDatabasePath(CirqaDatabase.DATABASE_NAME).exists()) emptySet()
        else CirqaDatabase(context).use { helper ->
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
                    if (id.isNotBlank() && id != CirqaWearableProfile.IDENTITY_ID &&
                        id != LiveReadingFields.DEVICE_ID) out += id
                }
            }
            out
        }
    } catch (_: Exception) { emptySet() }
}
