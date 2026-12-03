package de.pulselibre

import android.content.Context
import android.util.Base64
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import org.json.JSONObject
import java.security.MessageDigest

/** Versioned, size-limited backup envelope for the private Sport Intelligence model. */
internal object SportModelBackup {
    const val ENTRY = "sport_model.jsonl"
    internal const val MAX_BYTES = 4 * 1024 * 1024
    private const val FORMAT = "pulselibre-sport-recognition-model"

    data class Model(val bytes: ByteArray?)

    fun export(context: Context, emit: (String) -> Unit): Int {
        val bytes = SportRecognizer.exportModelBytes(context)
        require(bytes == null || bytes.size in 1..MAX_BYTES) { "Sportmodell überschreitet das Backup-Limit" }
        val payload = bytes ?: ByteArray(0)
        val line = JSONObject().put("format", FORMAT).put("version", SportRecognition.VERSION)
            .put("present", bytes != null).put("bytes", payload.size)
            .put("sha256", sha256(payload)).put("data", Base64.encodeToString(payload, Base64.NO_WRAP)).toString()
        emit(line)
        return payload.size
    }

    fun parse(line: String): Model {
        val o = JSONObject(line)
        require(o.length() == 6 && o.getString("format") == FORMAT) { "Ungültiges Sportmodell im Backup" }
        require(o.getInt("version") == SportRecognition.VERSION) { "Nicht unterstützte Sportmodellversion" }
        val present = o.getBoolean("present")
        val bytes = Base64.decode(o.getString("data"), Base64.NO_WRAP)
        require(bytes.size <= MAX_BYTES && o.getInt("bytes") == bytes.size) { "Ungültige Sportmodellgröße" }
        require(o.getString("sha256") == sha256(bytes)) { "Sportmodell-Prüfsumme stimmt nicht" }
        require(present == bytes.isNotEmpty()) { "Ungültiger Sportmodellstatus" }
        if (present) SportRecognizer.validateModelBytes(bytes)
        return Model(bytes.takeIf { present })
    }

    fun validateAll(lines: Sequence<String>): Model {
        val values = lines.map(::parse).toList()
        require(values.size == 1) { "Sportmodell fehlt oder ist mehrfach vorhanden" }
        return values.single()
    }

    fun restore(context: Context, model: Model) = SportRecognizer.restoreModelBytes(context, model.bytes)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
