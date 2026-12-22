package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** Database-free boundary for the newest stored FIT device-info battery reading. */
internal fun interface DeviceBatteryReadPort {
    fun read(): BatteryReading?
}

/** Existing newest non-null battery query, usable on a caller's open database session. */
internal fun readNewestDeviceBattery(db: SQLiteDatabase): BatteryReading? =
    db.rawQuery(
        """SELECT battery_level_percent, battery_status_code, observed_at_ms
           FROM fit_device_metadata
           WHERE battery_level_percent IS NOT NULL
           ORDER BY observed_at_ms DESC LIMIT 1""", null
    ).use { c ->
        if (!c.moveToFirst()) null
        else BatteryReading(c.getInt(0), if (c.isNull(1)) null else c.getInt(1), if (c.isNull(2)) null else c.getLong(2))
    }

/** SQLite adapter retaining the existing newest non-null battery query. */
internal class DatabaseDeviceBatteryReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : DeviceBatteryReadPort {
    override fun read(): BatteryReading? = helperFactory(context).use { database ->
        readNewestDeviceBattery(database.readableDatabase)
    }
}
