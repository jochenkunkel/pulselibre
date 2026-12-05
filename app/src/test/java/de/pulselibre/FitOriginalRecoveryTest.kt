package de.pulselibre

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class FitOriginalRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun missingOriginalIsRecreatedFromHashIdenticalArchiveAndMarkerRemoved() {
        val root = tmp.newFolder("verified_fit"); val content = byteArrayOf(14, 16, 1, 2, 3); val s = sha(content)
        java.io.File(root, "$s.fit.discarded").writeText("5")
        val r = FitOriginalRecovery.recover(root, listOf(FitOriginalRecovery.Source(s, 5)), emptySet()) { _, _ -> content }
        assertEquals(1, r.restored)
        assertArrayEquals(content, java.io.File(root, "$s.fit").readBytes())
        assertFalse(java.io.File(root, "$s.fit.discarded").exists())
    }

    @Test fun deletedSourcesWrongContentMissingContentAndExistingFilesAreLeftAlone() {
        val root = tmp.newFolder("verified_fit")
        val a = byteArrayOf(1, 2, 3); val b = byteArrayOf(4, 5, 6); val c = byteArrayOf(7, 8, 9); val d = byteArrayOf(10)
        java.io.File(root, "${sha(d)}.fit").writeBytes(byteArrayOf(99))
        val r = FitOriginalRecovery.recover(root, listOf(
            FitOriginalRecovery.Source(sha(a), 3),   // in deletion ledger
            FitOriginalRecovery.Source(sha(b), 3),   // archive holds other bytes
            FitOriginalRecovery.Source(sha(c), 3),   // nothing archived
            FitOriginalRecovery.Source(sha(d), 1)    // file already there
        ), setOf(sha(a))) { s, _ -> when (s) { sha(a) -> a; sha(b) -> c; else -> null } }
        assertEquals(FitOriginalRecovery.Result(restored = 0, missingContent = 1, mismatched = 1), r)
        assertFalse(java.io.File(root, "${sha(a)}.fit").exists())
        assertFalse(java.io.File(root, "${sha(b)}.fit").exists())
        assertArrayEquals(byteArrayOf(99), java.io.File(root, "${sha(d)}.fit").readBytes())
        assertTrue(root.listFiles()!!.none { it.name.endsWith(".recover") })
    }
}
