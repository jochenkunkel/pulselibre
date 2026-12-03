package de.pulselibre.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/** Stores a single cropped avatar in private app storage. Never uploads or shares profile pictures. */
internal object AvatarStore {
    private const val FILE_NAME = "profile_avatar.webp"
    private const val MAX_FILE_SIZE = 2L * 1024 * 1024

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun exists(context: Context): Boolean = file(context).isFile

    fun read(context: Context): Bitmap? {
        val source = file(context)
        if (!source.isFile || source.length() !in 1..MAX_FILE_SIZE) return null
        return try {
            BitmapFactory.decodeFile(source.path)?.takeIf { it.width == 512 && it.height == 512 }
        } catch (_: Exception) {
            null
        }
    }

    /** Replaces the old image only after the new image was encoded successfully. */
    fun save(context: Context, bitmap: Bitmap): Boolean {
        require(bitmap.width == 512 && bitmap.height == 512)
        val destination = file(context)
        val temporary = File(context.filesDir, "$FILE_NAME.tmp")
        return try {
            FileOutputStream(temporary).use { output ->
                @Suppress("DEPRECATION")
                val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                if (!bitmap.compress(format, 88, output)) return false
                output.fd.sync()
            }
            if (temporary.length() !in 1..MAX_FILE_SIZE) return false
            // Same-directory rename replaces the target atomically on Android filesystems.
            temporary.renameTo(destination)
        } catch (_: Exception) {
            false
        } finally {
            temporary.delete()
        }
    }

    fun remove(context: Context): Boolean {
        val destination = file(context)
        return !destination.exists() || destination.delete()
    }
}
