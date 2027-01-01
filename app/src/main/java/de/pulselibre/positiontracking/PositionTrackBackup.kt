package de.pulselibre.positiontracking

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/**
 * Backup v13 (#144/#792): position tracks are user data like measurements, so a restore must bring them back. One JSON
 * line per session (`kind=session`) or point (`kind=point`); strict parser, restore replaces the track database.
 */
object PositionTrackBackup {
    const val ENTRY = "position_tracks.jsonl"

    fun export(context: Context, emit: (String) -> Unit) {
        PositionTrackStore(context).use { store ->
            export(store.readableDatabase, emit)
        }
    }

    internal fun export(db: SQLiteDatabase, emit: (String) -> Unit) {
        db.rawQuery("SELECT id,start_ms,end_ms,label FROM sessions ORDER BY id", null).use { sessions ->
            while (sessions.moveToNext()) {
                val id = sessions.getLong(0)
                emit(JSONObject().put("kind", "session").put("id", id).put("start", sessions.getLong(1))
                    .put("end", if (sessions.isNull(2)) JSONObject.NULL else sessions.getLong(2))
                    .put("label", if (sessions.isNull(3)) JSONObject.NULL else sessions.getString(3)).toString())
                db.rawQuery(
                    """SELECT time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg
                       FROM points WHERE session_id=? ORDER BY time_ms""",
                    arrayOf(id.toString())
                ).use { points ->
                    while (points.moveToNext()) {
                        emit(pointLine(id, PositionPoint(
                            points.getLong(0), points.getDouble(1), points.getDouble(2),
                            if (points.isNull(3)) null else points.getDouble(3).toFloat(),
                            if (points.isNull(4)) null else points.getString(4).ifEmpty { null },
                            if (points.isNull(5)) null else points.getDouble(5),
                            if (points.isNull(6)) null else points.getDouble(6).toFloat(),
                            if (points.isNull(7)) null else points.getDouble(7).toFloat(),
                        )))
                    }
                }
            }
        }
    }

    internal fun pointLine(sessionId: Long, p: PositionPoint): String = JSONObject().put("kind", "point").put("session", sessionId)
        .put("t", p.timeMs).put("lat", p.latitude).put("lon", p.longitude)
        .put("acc", p.accuracyMeters?.toDouble() ?: JSONObject.NULL).put("prov", p.provider ?: JSONObject.NULL)
        .put("alt", p.altitudeMeters ?: JSONObject.NULL).put("spd", p.speedMps?.toDouble() ?: JSONObject.NULL)
        .put("brg", p.bearingDeg?.toDouble() ?: JSONObject.NULL).toString()

    sealed interface Line
    data class Session(val id: Long, val startMs: Long, val endMs: Long?, val label: String?) : Line
    data class Point(val sessionId: Long, val point: PositionPoint) : Line

    fun parse(line: String): Line {
        val o = JSONObject(line)
        fun optD(k: String) = if (o.isNull(k)) null else o.getDouble(k).also { require(it.isFinite()) { "Ungültiger Spurwert" } }
        return when (o.getString("kind")) {
            "session" -> {
                require(o.length() == 5) { "Ungültige Spur im Backup" }
                Session(o.getLong("id").also { require(it > 0) }, o.getLong("start"), if (o.isNull("end")) null else o.getLong("end"),
                    if (o.isNull("label")) null else o.getString("label").also { require(it.length <= 200) })
            }
            "point" -> {
                require(o.length() == 10) { "Ungültiger Spurpunkt im Backup" }
                val p = PositionPoint(o.getLong("t"), o.getDouble("lat"), o.getDouble("lon"), optD("acc")?.toFloat(),
                    if (o.isNull("prov")) null else o.getString("prov").also { require(it.length <= 32) },
                    optD("alt"), optD("spd")?.toFloat(), optD("brg")?.toFloat())
                require(p.isValid()) { "Ungültiger Spurpunkt im Backup" }
                Point(o.getLong("session"), p)
            }
            else -> throw IllegalArgumentException("Unbekannter Spureintrag im Backup")
        }
    }

    /** Every point must belong to a session listed before it. */
    fun validateAll(lines: Sequence<String>): List<Line> {
        val out = lines.map(::parse).toList()
        val ids = HashSet<Long>()
        out.forEach { l -> when (l) { is Session -> require(ids.add(l.id)) { "Doppelte Spur im Backup" }
            is Point -> require(l.sessionId in ids) { "Spurpunkt ohne Spur im Backup" } } }
        return out
    }

    fun restore(context: Context, lines: List<Line>) {
        PositionTrackStore(context).use { store ->
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                db.delete("points", null, null); db.delete("sessions", null, null)
                lines.forEach { l ->
                    when (l) {
                        is Session -> db.insertOrThrow("sessions", null, ContentValues().apply {
                            put("id", l.id); put("start_ms", l.startMs); put("end_ms", l.endMs ?: l.startMs); put("label", l.label) })
                        is Point -> store.add(l.sessionId, l.point)
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        PositionTracking.setActive(context, null)
    }
}
