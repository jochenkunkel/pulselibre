package de.pulselibre

import java.io.File
import java.io.IOException
import java.nio.file.Files

internal data class OriginalFileDeletionReport(
    val deletedFiles: Int,
    val failedFiles: Int,
    val failedDirectories: Int
) {
    val complete: Boolean get() = failedFiles == 0 && failedDirectories == 0
}

internal class OriginalFileDeletionException(val report: OriginalFileDeletionReport) : IOException(
    "Original-file deletion incomplete: ${report.failedFiles} files, ${report.failedDirectories} directories"
)

internal interface OriginalFileOperations {
    fun exists(file: File): Boolean
    fun isDirectory(file: File): Boolean
    fun isSymbolicLink(file: File): Boolean
    fun listFiles(directory: File): Array<File>?
    fun delete(file: File): Boolean
}

internal object SystemOriginalFileOperations : OriginalFileOperations {
    override fun exists(file: File) = file.exists()
    override fun isDirectory(file: File) = file.isDirectory
    override fun isSymbolicLink(file: File) = Files.isSymbolicLink(file.toPath())
    override fun listFiles(directory: File) = directory.listFiles()
    override fun delete(file: File) = file.delete()
}

/** Deletes app-owned originals without following links and accounts for every failed/unreadable path. */
internal object OriginalFileDeletion {
    fun delete(
        filesDir: File,
        directoryNames: List<String>,
        operations: OriginalFileOperations = SystemOriginalFileOperations
    ): OriginalFileDeletionReport {
        require(directoryNames.all { it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\\' !in it }) {
            "Original directories must be app-private child names"
        }
        var deletedFiles = 0
        var failedFiles = 0
        var failedDirectories = 0

        fun remains(path: File): Boolean = try {
            operations.isSymbolicLink(path) || operations.exists(path)
        } catch (_: Exception) { true }

        fun remove(path: File) {
            val symbolicLink = try { operations.isSymbolicLink(path) } catch (_: Exception) {
                failedFiles++
                return
            }
            if (symbolicLink) {
                val removed = try { operations.delete(path) } catch (_: Exception) { false }
                if (removed && !remains(path)) deletedFiles++ else if (remains(path)) failedFiles++
                return
            }
            if (!try { operations.exists(path) } catch (_: Exception) { true }) return
            val directory = try { operations.isDirectory(path) } catch (_: Exception) {
                failedFiles++
                return
            }
            if (directory) {
                val children = try { operations.listFiles(path) } catch (_: Exception) { null }
                if (children == null) {
                    if (remains(path)) failedDirectories++
                    return
                }
                children.forEach(::remove)
                try { operations.delete(path) } catch (_: Exception) { /* verify below */ }
                if (remains(path)) failedDirectories++
            } else {
                val removed = try { operations.delete(path) } catch (_: Exception) { false }
                if (removed && !remains(path)) deletedFiles++ else if (remains(path)) failedFiles++
            }
        }

        val rootIsLink = try { operations.isSymbolicLink(filesDir) } catch (_: Exception) { true }
        if (rootIsLink) {
            failedDirectories++
            return OriginalFileDeletionReport(deletedFiles, failedFiles, failedDirectories)
        }
        val rootExists = try { operations.exists(filesDir) } catch (_: Exception) { true }
        if (!rootExists) return OriginalFileDeletionReport(deletedFiles, failedFiles, failedDirectories)
        val rootIsDirectory = try { operations.isDirectory(filesDir) } catch (_: Exception) { false }
        if (!rootIsDirectory) {
            failedDirectories++
            return OriginalFileDeletionReport(deletedFiles, failedFiles, failedDirectories)
        }

        directoryNames.forEach { name -> remove(File(filesDir, name)) }
        return OriginalFileDeletionReport(deletedFiles, failedFiles, failedDirectories)
    }
}
