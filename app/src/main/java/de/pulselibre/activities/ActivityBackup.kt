package de.pulselibre.activities

import android.content.ContentValues
import android.content.Context
import org.json.JSONObject

/** Strict JSON-lines backup of the separate activity database (#1439, backup v23). */
internal object ActivityBackup {
    const val ENTRY = "activity_database.jsonl"
    private val MAX_KEY = Regex("[\\s\\S]{1,256}")
    private val TRACK_KEY = Regex("gps:[0-9]{1,16}")
    private val BAND_KEY = Regex("[A-Za-z0-9:_.\\-]{1,128}")

    fun export(context: Context, emit: (String) -> Unit) {
        // A standalone activity export is only COMPLETE when the archive signature matches the current source.
        val expectedSourceSignature = try {
            ActivityMigration.legacySignature(context).takeIf(ActivityMigration::isUsableSourceSignature)
        } catch (_: Exception) { null }
        export(context, expectedSourceSignature, emit)
    }

    internal fun export(context: Context, expectedSourceSignature: String?, emit: (String) -> Unit) {
        // Never create the store merely to back it up; an absent archive is an empty PENDING import.
        if (!context.getDatabasePath(ActivityDatabase.NAME).isFile) return
        val expected = expectedSourceSignature?.takeIf(ActivityMigration::isUsableSourceSignature)
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            // Consistent snapshot across all tables: a concurrent migration commit must not pair
            // a COMPLETE state row with only partially exported tables.
            db.beginTransactionNonExclusive()
            try {
            db.rawQuery("SELECT * FROM ${ActivityDatabase.BAND} ORDER BY start_ms,activity_key", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "band")
                    for (i in 0 until c.columnCount) {
                        val name = c.getColumnName(i)
                        put(name, when (c.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                            else -> c.getString(i)
                        })
                    }
                }.toString())
            }
            db.rawQuery("""SELECT activity_key,metric,unit,measured_at_ms,value,source,quality,device_id,sample_id,source_sha256,origin
                FROM ${ActivityDatabase.SERIES} ORDER BY activity_key,measured_at_ms,metric,unit,device_id,sample_id,source""", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "series"); put("activity", c.getString(0)); put("metric", c.getString(1)); put("unit", c.getString(2))
                    put("t", c.getLong(3)); put("v", c.getDouble(4)); put("source", c.getString(5))
                    put("quality", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
                    put("device", c.getString(7)); put("sample", c.getString(8))
                    put("sha", if (c.isNull(9)) JSONObject.NULL else c.getString(9)); put("origin", c.getString(10))
                }.toString())
            }
            db.rawQuery("SELECT activity_key,at_ms,metric,value,device_id,source_sha256 FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric,device_id", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "lap"); put("activity", c.getString(0)); put("t", c.getLong(1))
                    put("metric", c.getString(2)); put("v", c.getDouble(3)); put("device", c.getString(4))
                    put("sha", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
                }.toString())
            }
            db.rawQuery("SELECT track_id,track_key,start_ms,end_ms,label,updated_at_ms FROM ${ActivityDatabase.TRACKS} ORDER BY track_id", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "track"); put("id", c.getLong(0)); put("key", c.getString(1))
                    put("start", c.getLong(2)); put("end", if (c.isNull(3)) JSONObject.NULL else c.getLong(3))
                    put("label", if (c.isNull(4)) JSONObject.NULL else c.getString(4)); put("updated", c.getLong(5))
                }.toString())
            }
            db.rawQuery("""SELECT track_id,time_ms,provider,lat,lon,accuracy_m,altitude_m,speed_mps,bearing_deg
                FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider""", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "point"); put("track", c.getLong(0)); put("t", c.getLong(1)); put("prov", c.getString(2))
                    put("lat", c.getDouble(3)); put("lon", c.getDouble(4))
                    put("acc", if (c.isNull(5)) JSONObject.NULL else c.getDouble(5))
                    put("alt", if (c.isNull(6)) JSONObject.NULL else c.getDouble(6))
                    put("spd", if (c.isNull(7)) JSONObject.NULL else c.getDouble(7))
                    put("brg", if (c.isNull(8)) JSONObject.NULL else c.getDouble(8))
                }.toString())
            }
            db.rawQuery("""SELECT activity_key,manual_sport,hidden,saved_json,places_json,multi_profile_json
                FROM ${ActivityDatabase.PREFERENCES} ORDER BY activity_key""", null).use { c ->
                while (c.moveToNext()) emit(JSONObject().apply {
                    put("kind", "pref"); put("key", c.getString(0))
                    put("sport", if (c.isNull(1)) JSONObject.NULL else c.getInt(1))
                    put("hidden", c.getInt(2) != 0)
                    put("saved", if (c.isNull(3)) JSONObject.NULL else c.getString(3))
                    put("places", if (c.isNull(4)) JSONObject.NULL else c.getString(4))
                    put("multi", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
                }.toString())
            }
            db.rawQuery("SELECT * FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { c ->
                if (c.moveToFirst()) {
                    val status = c.getString(1)
                    val storedError = if (c.isNull(9)) null else c.getString(9)
                    val signature = if (c.isNull(10)) null else c.getString(10)
                    val verified = expected != null && status == "COMPLETE" && signature == expected
                    val checkFailed = expected == null || status == "FAILED" ||
                        storedError == ActivityMigration.BACKUP_SOURCE_CHECK_FAILED ||
                        ActivityMigration.hasFailedBackgroundVerification(context)
                    emit(JSONObject().apply {
                        put("kind", "state")
                        if (verified) {
                            put("status", status); put("phase", c.getString(2))
                            put("track_start", c.getLong(3)); put("track_id", c.getLong(4))
                            put("band_start", c.getLong(5)); put("band_key", c.getString(6))
                            put("bands", c.getInt(7)); put("tracks", c.getInt(8))
                            put("error", if (c.isNull(9)) JSONObject.NULL else c.getString(9))
                            put("signature", if (c.isNull(10)) JSONObject.NULL else c.getString(10))
                            put("updated", c.getLong(11))
                        } else {
                            // Never claim COMPLETE when the archive could not be matched to the source snapshot.
                            // A known failed background check or failed snapshot signature is reported as FAILED,
                            // not softened into the pending state used for in-flight verification.
                            put("status", if (checkFailed) "FAILED" else "PENDING"); put("phase", "TRACKS")
                            put("track_start", -1L); put("track_id", -1L)
                            put("band_start", -1L); put("band_key", "")
                            put("bands", 0); put("tracks", 0)
                            put("error", if (checkFailed) ActivityMigration.BACKUP_SOURCE_CHECK_FAILED
                                else ActivityMigration.BACKUP_SOURCE_CHECK_PENDING)
                            put("signature", JSONObject.NULL)
                            put("updated", System.currentTimeMillis())
                        }
                    }.toString())
                }
            }
            db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private val COMPLETENESS = setOf("COMPLETE", "PARTIAL")
    private val MIGRATION_STATUS = setOf("PENDING", "RUNNING", "COMPLETE", "FAILED")
    private val MIGRATION_PHASE = setOf("TRACKS", "BANDS", "PREFS", "DONE")

    private fun JSONObject.requirePresent(key: String) {
        require(has(key)) { "Pflichtfeld fehlt im Aktivitätsbackup: $key" }
    }

    private fun JSONObject.requireString(key: String): String {
        requirePresent(key)
        val value = get(key)
        require(value is String) { "Ungültiges Textfeld im Aktivitätsbackup: $key" }
        return value
    }

    private fun JSONObject.requireNullableString(key: String): String? {
        requirePresent(key)
        if (isNull(key)) return null
        val value = get(key)
        require(value is String) { "Ungültiges Textfeld im Aktivitätsbackup: $key" }
        return value
    }

    private fun JSONObject.requireNumber(key: String): Number {
        requirePresent(key)
        val value = get(key)
        require(value is Number) { "Ungültiges Zahlenfeld im Aktivitätsbackup: $key" }
        return value
    }

    private fun JSONObject.requireLong(key: String): Long {
        val number = requireNumber(key)
        require(number is Byte || number is Short || number is Int || number is Long) {
            "Ungültiges Ganzzahlfeld im Aktivitätsbackup: $key"
        }
        return number.toLong()
    }

    private fun JSONObject.requireNullableLong(key: String): Long? {
        requirePresent(key)
        return if (isNull(key)) null else requireLong(key)
    }

    private fun JSONObject.requireInt(key: String): Int {
        val number = requireNumber(key)
        require(number is Byte || number is Short || number is Int || number is Long) {
            "Ungültiges Ganzzahlfeld im Aktivitätsbackup: $key"
        }
        val value = number.toLong()
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            "Ungültiges Ganzzahlfeld im Aktivitätsbackup: $key"
        }
        return value.toInt()
    }

    private fun JSONObject.requireNullableInt(key: String): Int? {
        requirePresent(key)
        return if (isNull(key)) null else requireInt(key)
    }

    private fun JSONObject.requireDouble(key: String): Double {
        val value = requireNumber(key).toDouble()
        require(value.isFinite()) { "Ungültiges Zahlenfeld im Aktivitätsbackup: $key" }
        return value
    }

    private fun JSONObject.requireNullableDouble(key: String): Double? {
        requirePresent(key)
        return if (isNull(key)) null else requireDouble(key)
    }

    private fun JSONObject.requireBoolean(key: String): Boolean {
        requirePresent(key)
        val value = get(key)
        require(value is Boolean) { "Ungültiges Wahrheitswertfeld im Aktivitätsbackup: $key" }
        return value
    }

    private fun JSONObject.requireSha256OrNull(key: String): String? = requireNullableString(key)

    fun parse(line: String): JSONObject {
        val o = JSONObject(line)
        when (val kind = o.getString("kind")) {
            "band" -> {
                val key = o.requireString("activity_key")
                require(BAND_KEY.matches(key)) { "Ungültige Aktivitätskennung im Backup" }
                o.requireNullableString("legacy_key")
                val start = o.requireLong("start_ms"); require(start >= 0) { "Ungültige Bandaktivität im Backup" }
                val duration = o.requireDouble("duration_s"); require(duration > 0.0) { "Ungültige Bandaktivität im Backup" }
                val end = o.requireLong("end_ms"); require(end >= start) { "Ungültige Bandaktivität im Backup" }
                o.requireNullableDouble("avg_hr")
                o.requireNullableDouble("max_hr")
                o.requireNullableDouble("calories")
                o.requireNullableInt("sport")
                o.requireNullableDouble("distance_m")
                o.requireNullableDouble("timer_s")
                o.requireNullableDouble("avg_speed_mps")
                o.requireNullableDouble("training_effect")
                o.requireNullableDouble("moving_s")
                require(runCatching { JSONObject(o.requireString("extras_json")) }.isSuccess) { "Ungültige Aktivitätsmetadaten" }
                o.requireString("source_device")
                o.requireString("source_record")
                o.requireSha256OrNull("source_sha256")
                val completeness = o.requireString("completeness")
                require(completeness in COMPLETENESS) { "Ungültiger Vollständigkeitsstatus" }
                o.requireNullableString("completeness_reason")
                require(o.requireLong("updated_at_ms") >= 0) { "Ungültiger Aktualisierungszeitpunkt im Backup" }
            }
            "series" -> {
                require(MAX_KEY.matches(o.requireString("activity")) && MAX_KEY.matches(o.requireString("metric")))
                o.requireString("unit")
                require(o.requireLong("t") >= 0) { "Ungültige Aktivitätszeitreihe im Backup" }
                o.requireDouble("v")
                o.requireString("source")
                o.requireNullableString("quality")
                o.requireString("device")
                o.requireString("sample")
                o.requireSha256OrNull("sha")
                o.requireString("origin")
            }
            "lap" -> {
                require(MAX_KEY.matches(o.requireString("activity")) && MAX_KEY.matches(o.requireString("metric")))
                require(o.requireLong("t") >= 0) { "Ungültige Aktivitätsrunde im Backup" }
                o.requireDouble("v")
                o.requireString("device")
                o.requireSha256OrNull("sha")
            }
            "track" -> {
                val id = o.requireLong("id"); require(id > 0) { "Ungültige Aktivitätsspur im Backup" }
                require(TRACK_KEY.matches(o.requireString("key"))) { "Ungültige Aktivitätsspur im Backup" }
                val start = o.requireLong("start"); require(start >= 0) { "Ungültige Aktivitätsspur im Backup" }
                val end = o.requireNullableLong("end")
                require(end == null || end >= start) { "Ungültiges Spurende im Backup" }
                o.requireNullableString("label")
                require(o.requireLong("updated") >= 0) { "Ungültiger Aktualisierungszeitpunkt im Backup" }
            }
            "point" -> {
                val track = o.requireLong("track"); val t = o.requireLong("t")
                val lat = o.requireDouble("lat"); val lon = o.requireDouble("lon")
                require(track > 0 && t >= 0 && lat in -90.0..90.0 && lon in -180.0..180.0) { "Ungültiger Spurpunkt im Backup" }
                o.requireString("prov")
                for (k in listOf("acc", "alt", "spd", "brg")) o.requireNullableDouble(k)
            }
            "pref" -> {
                require(MAX_KEY.matches(o.requireString("key"))) { "Ungültige Aktivitätseinstellung im Backup" }
                o.requireNullableInt("sport")
                o.requireBoolean("hidden")
                o.requireNullableString("saved")
                o.requireNullableString("places")
                o.requireNullableString("multi")
            }
            "state" -> {
                require(o.requireString("status") in MIGRATION_STATUS) { "Ungültiger Aktivitätsmigrationsstatus" }
                require(o.requireString("phase") in MIGRATION_PHASE) { "Ungültige Aktivitätsmigrationsphase" }
                o.requireLong("track_start")
                o.requireLong("track_id")
                o.requireLong("band_start")
                o.requireString("band_key")
                require(o.requireInt("bands") >= 0 && o.requireInt("tracks") >= 0) { "Ungültiger Migrationszähler" }
                o.requireNullableString("error")
                o.requireNullableString("signature")
                require(o.requireLong("updated") >= 0) { "Ungültiger Aktualisierungszeitpunkt im Backup" }
            }
            else -> throw IllegalArgumentException("Unbekannter Aktivitätsbackupeintrag: $kind")
        }
        return o
    }

    fun validateAll(lines: Sequence<String>): List<JSONObject> {
        val out = lines.map(::parse).toList()
        val bands = out.filter { it.getString("kind") == "band" }.mapTo(HashSet()) { it.getString("activity_key") }
        val tracks = out.filter { it.getString("kind") == "track" }.mapTo(HashSet()) { it.getLong("id") }
        val trackKeys = out.filter { it.getString("kind") == "track" }.mapTo(HashSet()) { it.getString("key") }
        val keys = HashSet<String>()
        for (o in out) {
            val kind = o.getString("kind")
            val identity = when (kind) {
                "band" -> "band|${o.getString("activity_key")}"
                "track" -> "track|${o.getLong("id")}"
                "series" -> "series|" + listOf(o.getString("activity"), o.getString("metric"), o.getString("unit"),
                    o.getLong("t").toString(), o.getString("device"), o.getString("sample"), o.getString("source")).joinToString("|")
                "lap" -> "lap|" + listOf(o.getString("activity"), o.getLong("t").toString(), o.getString("metric"), o.getString("device")).joinToString("|")
                "point" -> "point|${o.getLong("track")}|${o.getLong("t")}|${o.getString("prov")}"
                "pref" -> "pref|${o.getString("key")}"
                "state" -> "state"
                else -> error("unreachable")
            }
            require(keys.add(identity)) { "Doppelter Aktivitätseintrag im Backup" }
            when (kind) {
                "series" -> require(o.getString("activity") in bands || o.getString("activity") in trackKeys) { "Zeitreihe ohne Aktivität im Backup" }
                "lap" -> require(o.getString("activity") in bands) { "Runde ohne Aktivität im Backup" }
                "point" -> require(o.getLong("track") in tracks) { "Spurpunkt ohne Spur im Backup" }
            }
        }
        require(out.count { it.getString("kind") == "state" } <= 1) { "Mehrere Aktivitätsmigrationszustände im Backup" }
        return out
    }

    fun restore(context: Context, lines: List<JSONObject>) {
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                db.delete(ActivityDatabase.BAND, null, null)
                db.delete(ActivityDatabase.SERIES, null, null)
                db.delete(ActivityDatabase.LAPS, null, null)
                db.delete(ActivityDatabase.TRACKS, null, null)
                db.delete(ActivityDatabase.POINTS, null, null)
                db.delete(ActivityDatabase.PREFERENCES, null, null)
                db.delete(ActivityDatabase.STATE, null, null)
                for (o in lines) when (o.getString("kind")) {
                    "band" -> db.insertOrThrow(ActivityDatabase.BAND, null, ContentValues().apply {
                        put("activity_key", o.getString("activity_key"))
                        putNullable("legacy_key", o.optNullableString("legacy_key"))
                        put("start_ms", o.getLong("start_ms")); put("duration_s", o.getDouble("duration_s")); put("end_ms", o.getLong("end_ms"))
                        putNullable("avg_hr", o.optNullableDouble("avg_hr")); putNullable("max_hr", o.optNullableDouble("max_hr"))
                        putNullable("calories", o.optNullableDouble("calories"))
                        if (o.isNull("sport")) putNull("sport") else put("sport", o.getInt("sport"))
                        putNullable("distance_m", o.optNullableDouble("distance_m")); putNullable("timer_s", o.optNullableDouble("timer_s"))
                        putNullable("avg_speed_mps", o.optNullableDouble("avg_speed_mps")); putNullable("training_effect", o.optNullableDouble("training_effect"))
                        putNullable("moving_s", o.optNullableDouble("moving_s")); put("extras_json", o.getString("extras_json"))
                        put("source_device", o.getString("source_device")); put("source_record", o.getString("source_record"))
                        putNullable("source_sha256", o.optNullableString("source_sha256"))
                        put("completeness", o.getString("completeness")); putNullable("completeness_reason", o.optNullableString("completeness_reason"))
                        put("updated_at_ms", o.getLong("updated_at_ms"))
                    })
                    "series" -> db.insertOrThrow(ActivityDatabase.SERIES, null, ContentValues().apply {
                        put("activity_key", o.getString("activity")); put("metric", o.getString("metric")); put("unit", o.getString("unit"))
                        put("measured_at_ms", o.getLong("t")); put("value", o.getDouble("v")); put("source", o.getString("source"))
                        put("quality", o.optNullableString("quality")); put("device_id", o.getString("device")); put("sample_id", o.getString("sample"))
                        put("source_sha256", o.optNullableString("sha")); put("origin", o.getString("origin"))
                    })
                    "lap" -> db.insertOrThrow(ActivityDatabase.LAPS, null, ContentValues().apply {
                        put("activity_key", o.getString("activity")); put("at_ms", o.getLong("t")); put("metric", o.getString("metric"))
                        put("value", o.getDouble("v")); put("device_id", o.getString("device")); put("source_sha256", o.optNullableString("sha"))
                    })
                    "track" -> db.insertOrThrow(ActivityDatabase.TRACKS, null, ContentValues().apply {
                        put("track_id", o.getLong("id")); put("track_key", o.getString("key")); put("start_ms", o.getLong("start"))
                        if (o.isNull("end")) putNull("end_ms") else put("end_ms", o.getLong("end"))
                        putNullable("label", o.optNullableString("label"))
                        put("updated_at_ms", o.getLong("updated"))
                    })
                    "point" -> db.insertOrThrow(ActivityDatabase.POINTS, null, ContentValues().apply {
                        put("track_id", o.getLong("track")); put("time_ms", o.getLong("t")); put("provider", o.getString("prov"))
                        put("lat", o.getDouble("lat")); put("lon", o.getDouble("lon"))
                        putNullable("accuracy_m", o.optNullableDouble("acc")); putNullable("altitude_m", o.optNullableDouble("alt"))
                        putNullable("speed_mps", o.optNullableDouble("spd")); putNullable("bearing_deg", o.optNullableDouble("brg"))
                    })
                    "pref" -> db.insertOrThrow(ActivityDatabase.PREFERENCES, null, ContentValues().apply {
                        put("activity_key", o.getString("key"))
                        if (o.isNull("sport")) putNull("manual_sport") else put("manual_sport", o.getInt("sport"))
                        put("hidden", if (o.getBoolean("hidden")) 1 else 0)
                        putNullable("saved_json", o.optNullableString("saved")); putNullable("places_json", o.optNullableString("places"))
                        putNullable("multi_profile_json", o.optNullableString("multi")); put("updated_at_ms", System.currentTimeMillis())
                    })
                    "state" -> db.insertOrThrow(ActivityDatabase.STATE, null, ContentValues().apply {
                        put("id", 1); put("status", o.getString("status")); put("phase", o.getString("phase"))
                        put("track_cursor_start_ms", o.getLong("track_start")); put("track_cursor_id", o.getLong("track_id"))
                        put("band_cursor_start_ms", o.getLong("band_start")); put("band_cursor_key", o.getString("band_key"))
                        put("migrated_bands", o.getInt("bands")); put("migrated_tracks", o.getInt("tracks"))
                        putNullable("last_error", o.optNullableString("error")); putNullable("legacy_signature", o.optNullableString("signature"))
                        put("updated_at_ms", o.getLong("updated"))
                    })
                }
                val hasState = lines.any { it.getString("kind") == "state" }
                if (!hasState) helper.resetState(db)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private fun JSONObject.optNullableString(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
    private fun JSONObject.optNullableDouble(key: String): Double? = if (!has(key) || isNull(key)) null else getDouble(key)
    private fun ContentValues.putNullable(key: String, value: String?) = if (value == null) putNull(key) else put(key, value)
    private fun ContentValues.putNullable(key: String, value: Double?) = if (value == null) putNull(key) else put(key, value)
}
