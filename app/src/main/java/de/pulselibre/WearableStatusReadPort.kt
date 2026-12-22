package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Instant

/** Typed read boundary for the header wear/battery status inputs. */
internal fun interface WearableStatusReadPort {
    fun read(): WearableStatusReader.Inputs
}

/** Preserves the caller's best-effort behavior: an unreadable database leaves all status inputs null. */
internal fun readWearableStatusOrNull(port: WearableStatusReadPort): WearableStatusReader.Inputs? = try {
    port.read()
} catch (_: Exception) { null }

/**
 * SQLite adapter retaining the existing header-status reads on one helper: newest respiration event, newest live
 * metadata battery, newest valid live pulse in the last 30 heart-rate events, and the existing FIT battery fallback.
 */
internal class DatabaseWearableStatusReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : WearableStatusReadPort {
    override fun read(): WearableStatusReader.Inputs = helperFactory(context).use { database ->
        val respiration = try {
            queryObserver()
            database.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = 21
                   ORDER BY dashboard_time DESC, id DESC LIMIT 1""", null
            ).use { c ->
                if (!c.moveToFirst()) null else {
                    val item = JSONObject(c.getString(0))
                    val time = Instant.parse(item.getString("received_at_utc")).toEpochMilli()
                    val value = (item.opt("breaths_per_min") as? Number)?.toDouble()
                    value?.let { RespirationSample(time, it) }
                }
            }
        } catch (_: Exception) { null }
        val live = try {
            queryObserver()
            DeviceMetadataFormat.batteryReading(database.latestLiveDeviceMetadata())
        } catch (_: Exception) { null }
        // newest valid live pulse (service 6), for the "not worn" inference
        val lastPulse = try {
            queryObserver()
            database.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = 6
                   ORDER BY dashboard_time DESC, id DESC LIMIT 30""", null
            ).use { c ->
                var found: Long? = null
                while (found == null && c.moveToNext()) {
                    val item = JSONObject(c.getString(0))
                    if (item.optLong("bpm", -1) in 1..240) found = Instant.parse(item.getString("received_at_utc")).toEpochMilli()
                }
                found
            }
        } catch (_: Exception) { null }
        val fitBattery = try {
            queryObserver()
            readNewestDeviceBattery(database.readableDatabase)
        } catch (_: Exception) { null }
        WearableStatusReader.Inputs(respiration, WearableStatus.newestBattery(live, fitBattery), lastPulse)
    }
}
