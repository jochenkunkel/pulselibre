package de.pulselibre.ble.storage

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CirqaLegacyFitFileStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun persistsBytesInPrivateSessionAndReportsOnlySessionDirectoryName() {
        val appFiles = File(temporaryFolder.root, "app-files")
        val store = CirqaLegacyFitFileStore(appFiles) { 123L }
        val bytes = byteArrayOf(1, 2, 3, 4)

        assertNull(store.outputDirectoryName)
        assertTrue(store.persist(17, bytes))

        val sessionDirectory = File(appFiles, "cirqa_fit_history/session_123")
        assertEquals("session_123", store.outputDirectoryName)
        assertArrayEquals(bytes, File(sessionDirectory, "fit_index_17.fit").readBytes())
        assertEquals(setOf("fit_index_17.fit"), sessionDirectory.list()?.toSet())
    }

    @Test
    fun duplicateIndexDoesNotOverwriteExistingFile() {
        val appFiles = File(temporaryFolder.root, "app-files")
        val store = CirqaLegacyFitFileStore(appFiles) { 123L }
        val original = byteArrayOf(4, 3, 2, 1)

        assertTrue(store.persist(17, original))
        assertFalse(store.persist(17, byteArrayOf(9)))

        val directory = File(appFiles, "cirqa_fit_history/session_123")
        assertArrayEquals(original, File(directory, "fit_index_17.fit").readBytes())
        assertEquals(setOf("fit_index_17.fit"), directory.list()?.toSet())
    }

    @Test
    fun nextSessionUsesANewPrivateDirectory() {
        val appFiles = File(temporaryFolder.root, "app-files")
        var timestamp = 123L
        val store = CirqaLegacyFitFileStore(appFiles) { timestamp }

        assertTrue(store.persist(1, byteArrayOf(1)))
        store.beginSession()
        timestamp = 456L
        assertTrue(store.persist(2, byteArrayOf(2)))

        assertEquals("session_456", store.outputDirectoryName)
        assertTrue(File(appFiles, "cirqa_fit_history/session_123/fit_index_1.fit").exists())
        assertTrue(File(appFiles, "cirqa_fit_history/session_456/fit_index_2.fit").exists())
    }
}
