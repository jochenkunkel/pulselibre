package de.pulselibre

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import de.pulselibre.avatar.AvatarStore
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Versioned archive envelope for the optional, private 512x512 profile avatar. */
internal object AvatarBackup {
    const val ENTRY = "profile_avatar.jsonl"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val FORMAT = "pulselibre-profile-avatar"

    data class Image(val bytes: ByteArray?)

    fun export(context: Context, emit: (String) -> Unit): Int {
        val source = File(context.filesDir, "profile_avatar.webp")
        val bytes = if (source.isFile) source.readBytes().also(::validateImage) else null
        val payload = bytes ?: ByteArray(0)
        emit(JSONObject().put("format", FORMAT).put("present", bytes != null)
            .put("bytes", payload.size).put("sha256", sha256(payload))
            .put("data", Base64.encodeToString(payload, Base64.NO_WRAP)).toString())
        return payload.size
    }

    fun parse(line: String): Image {
        val json = JSONObject(line)
        require(json.length() == 5 && json.getString("format") == FORMAT) { "Ungültiges Profilbild-Backup" }
        val bytes = Base64.decode(json.getString("data"), Base64.NO_WRAP)
        require(bytes.size <= MAX_BYTES && json.getInt("bytes") == bytes.size) { "Ungültige Profilbildgröße" }
        require(json.getString("sha256") == sha256(bytes)) { "Profilbild-Prüfsumme stimmt nicht" }
        val present = json.getBoolean("present")
        require(present == bytes.isNotEmpty()) { "Ungültiger Profilbildstatus" }
        if (present) validateImage(bytes)
        return Image(bytes.takeIf { present })
    }

    fun validateAll(lines: Sequence<String>): Image {
        val parsed = lines.map(::parse).toList()
        require(parsed.size == 1) { "Profilbild-Eintrag fehlt oder ist mehrfach vorhanden" }
        return parsed.single()
    }

    fun restore(context: Context, image: Image) {
        val destination = File(context.filesDir, "profile_avatar.webp")
        val bytes = image.bytes
        if (bytes == null) {
            check(AvatarStore.remove(context)) { "Profilbild konnte nicht entfernt werden" }
            return
        }
        val temporary = File(context.filesDir, "profile_avatar.restore.tmp")
        try {
            FileOutputStream(temporary).use { output -> output.write(bytes); output.fd.sync() }
            check(temporary.renameTo(destination)) { "Profilbild konnte nicht wiederhergestellt werden" }
        } finally { temporary.delete() }
    }

    private fun validateImage(bytes: ByteArray) {
        require(bytes.size in 1..MAX_BYTES) { "Profilbild überschreitet das Backup-Limit" }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outWidth == 512 && options.outHeight == 512 && options.outMimeType == "image/webp") {
            "Ungültiges Profilbild"
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("Profilbild kann nicht dekodiert werden")
        try {
            require(decoded.width == 512 && decoded.height == 512) { "Ungültige Profilbildabmessungen" }
        } finally { decoded.recycle() }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
