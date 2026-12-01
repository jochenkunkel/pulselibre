package de.pulselibre

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalFileDeletionTest {
    @Test fun deletesDifferentInventoriesAndEmptyDirectories() {
        val root = Files.createTempDirectory("original-delete-").toFile()
        try {
            val fit = File(root, "verified_fit").apply { mkdir() }
            File(fit, "one.fit").writeText("one")
            val nested = File(root, "verified_raw/nested").apply { mkdirs() }
            File(nested, "two.bin").writeText("two")
            File(root, "empty").mkdir()

            val report = OriginalFileDeletion.delete(root, listOf("verified_fit", "verified_raw", "empty", "absent"))

            assertEquals(2, report.deletedFiles)
            assertEquals(0, report.failedFiles)
            assertEquals(0, report.failedDirectories)
            assertTrue(report.complete)
            assertFalse(File(root, "verified_fit").exists())
            assertFalse(File(root, "verified_raw").exists())
            assertFalse(File(root, "empty").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun reportsUndeletableOriginalAndItsRemainingDirectory() {
        val root = Files.createTempDirectory("original-delete-failure-").toFile()
        try {
            val directory = File(root, "verified_fit").apply { mkdir() }
            val blocked = File(directory, "private-original.fit").apply { writeText("keep") }
            File(directory, "removed.fit").writeText("remove")

            val report = OriginalFileDeletion.delete(root, listOf("verified_fit"), FailingOperations(setOf(blocked)))
            val failure = OriginalFileDeletionException(report)

            assertEquals(1, report.deletedFiles)
            assertEquals(1, report.failedFiles)
            assertEquals(1, report.failedDirectories)
            assertFalse(report.complete)
            assertTrue(blocked.exists())
            assertFalse(File(directory, "removed.fit").exists())
            assertFalse(failure.message.orEmpty().contains(blocked.name))
        } finally { root.deleteRecursively() }
    }

    @Test fun unreadableDirectoryIsReportedAndNotTraversed() {
        val root = Files.createTempDirectory("original-delete-unreadable-").toFile()
        try {
            val directory = File(root, "verified_raw").apply { mkdir() }
            val original = File(directory, "preserved.fit").apply { writeText("keep") }
            val report = OriginalFileDeletion.delete(root, listOf("verified_raw"), FailingOperations(unreadable = setOf(directory)))

            assertEquals(0, report.deletedFiles)
            assertEquals(0, report.failedFiles)
            assertEquals(1, report.failedDirectories)
            assertFalse(report.complete)
            assertTrue(original.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun removesSymbolicLinkWithoutTouchingItsExternalTarget() {
        val root = Files.createTempDirectory("original-delete-link-").toFile()
        val external = Files.createTempDirectory("original-delete-outside-").toFile()
        try {
            val target = File(external, "keep.fit").apply { writeText("keep") }
            val link = File(root, "verified_fit")
            Files.createSymbolicLink(link.toPath(), external.toPath())

            val report = OriginalFileDeletion.delete(root, listOf("verified_fit"))

            assertEquals(1, report.deletedFiles)
            assertEquals(0, report.failedFiles)
            assertEquals(0, report.failedDirectories)
            assertTrue(report.complete)
            assertFalse(Files.exists(link.toPath()))
            assertTrue(target.exists())
        } finally {
            root.deleteRecursively()
            external.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDirectoryNamesThatCouldEscapeThePrivateRoot() {
        val root = Files.createTempDirectory("original-delete-invalid-").toFile()
        try { OriginalFileDeletion.delete(root, listOf("../outside")) } finally { root.deleteRecursively() }
    }

    private class FailingOperations(
        private val undeletable: Set<File> = emptySet(),
        private val unreadable: Set<File> = emptySet()
    ) : OriginalFileOperations {
        override fun exists(file: File) = file.exists()
        override fun isDirectory(file: File) = file.isDirectory
        override fun isSymbolicLink(file: File) = Files.isSymbolicLink(file.toPath())
        override fun listFiles(directory: File): Array<File>? = if (directory in unreadable) null else directory.listFiles()
        override fun delete(file: File) = if (file in undeletable) false else file.delete()
    }
}
