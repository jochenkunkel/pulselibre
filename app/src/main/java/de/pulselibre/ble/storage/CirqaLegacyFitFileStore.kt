package de.pulselibre.ble.storage

import java.io.File
import java.io.FileOutputStream

/** Stores a CRC-verified legacy FIT file in the current private download session. */
internal class CirqaLegacyFitFileStore(
    private val filesDirectory: File,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    private var outputDirectory: File? = null

    val outputDirectoryName: String?
        get() = outputDirectory?.name

    fun beginSession() {
        outputDirectory = null
    }

    fun persist(index: Int, bytes: ByteArray): Boolean {
        return try {
            val parent = File(filesDirectory, HISTORY_DIRECTORY)
            if (!parent.exists() && !parent.mkdirs()) return false
            val directory = outputDirectory ?: File(parent, "session_${currentTimeMillis()}").also {
                if (!it.mkdir()) return false
                outputDirectory = it
            }
            val target = File(directory, "fit_index_${index}.fit")
            if (target.exists()) return false
            val temporary = File.createTempFile("fit_${index}_", ".part", directory)
            try {
                FileOutputStream(temporary).use { stream ->
                    stream.write(bytes)
                    stream.fd.sync()
                }
                if (!temporary.renameTo(target)) return false
                true
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        const val HISTORY_DIRECTORY = "cirqa_fit_history"
    }
}
