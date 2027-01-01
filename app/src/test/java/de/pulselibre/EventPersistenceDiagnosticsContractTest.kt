package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Pure JVM contract checks for single-event persistence diagnostics; no Android database needed. */
class EventPersistenceDiagnosticsContractTest {
    private val src = listOf(File("src/main/java/de/pulselibre"), File("app/src/main/java/de/pulselibre"))
        .first { it.isDirectory }

    @Test fun identityRequiresExactly64HexCharactersAndHashesTheFullLine() {
        val key = "A".repeat(64)
        assertEquals("a".repeat(64), EventPersistenceIdentity.normalizeLineSha256(key))
        assertEquals("a".repeat(64), EventPersistenceIdentity.normalizeLineSha256("  ${"a".repeat(64)}  "))
        assertNull(EventPersistenceIdentity.normalizeLineSha256(null))
        assertNull(EventPersistenceIdentity.normalizeLineSha256(""))
        assertNull(EventPersistenceIdentity.normalizeLineSha256("a".repeat(63)))
        assertNull(EventPersistenceIdentity.normalizeLineSha256("g".repeat(64)))

        val line = """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T00:00:00Z","service":6,"bpm":70}"""
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(line.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expected, EventPersistenceIdentity.lineSha256(line))
        assertTrue(expected.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun resultAndFormatterNeverExposeTheLookupKeyOrPayload() {
        val key = "secret".repeat(10).take(64).lowercase()
        val result = EventPersistenceResult(EventPersistenceStatus.NOT_FOUND, "no_match")
        val formatted = EventPersistenceDiagnosticsFormat.text(result)
        assertTrue(formatted.contains("NICHT GEFUNDEN"))
        assertTrue(formatted.contains("no_match"))
        assertFalse(formatted.contains(key))
        assertFalse(formatted.contains("6e6f5f6d61746368"))
        val labels = EventPersistenceStatus.entries.map { EventPersistenceDiagnosticsFormat.statusLabel(it) }
        assertEquals(7, labels.distinct().size)
        assertTrue(labels.contains("GEFUNDEN"))
        assertTrue(labels.contains("NICHT GEFUNDEN"))
        assertTrue(labels.contains("ZEITBUDGET ÜBERSCHRITTEN"))
        assertTrue(labels.contains("ABGEBROCHEN"))
        assertTrue(labels.contains("NICHT VERFÜGBAR"))
        assertTrue(labels.contains("BESCHÄFTIGT"))
        assertTrue(labels.contains("UNBEKANNT"))
    }

    @Test fun lookupUsesReadOnlyExistingIndexAndSharedWorkerInfrastructure() {
        val lookup = File(src, "EventPersistenceDiagnostics.kt").readText()
        assertTrue(lookup.contains("SQLiteDatabase.OPEN_READONLY"))
        assertTrue(lookup.contains("SELECT 1 FROM events WHERE line_sha256 = ? LIMIT 1"))
        assertTrue(lookup.contains("EXPLAIN QUERY PLAN SELECT 1 FROM events WHERE line_sha256 = ? LIMIT 1"))
        assertTrue(lookup.contains("search events using"))
        assertTrue(lookup.contains("scan events"))
        assertFalse(lookup.contains("Executors.new"))
        assertFalse(lookup.contains("CirqaSqliteWriteGate.withWrite"))
        assertFalse(lookup.contains("INSERT "))
        assertFalse(lookup.contains("UPDATE "))
        assertFalse(lookup.contains("DELETE "))
        assertTrue(lookup.contains("CirqaSqliteWriteGate.activeOwner()"))
        assertTrue(lookup.contains("PRAGMA data_version"))
        assertTrue(lookup.contains("RestoreQuiescenceGate.isExclusive()"))
        assertTrue(lookup.contains("DatabaseRestoreJournal.isPending(context)"))

        val collector = File(src, "DiagnosticsCollector.kt").readText()
        val lookupMethod = collector.substringAfter("fun lookupEventPersistence(")
            .substringBefore("private fun cancelSignalQuietly")
        assertTrue(lookupMethod.contains("databaseReadBusy.compareAndSet(false, true)"))
        assertTrue(lookupMethod.contains("databaseReadExecutor.execute"))
        assertTrue(lookupMethod.contains("future.cancel(false)"))
        assertTrue(lookupMethod.contains("cancelSignalQuietly(signal)"))
        assertTrue(lookupMethod.contains("databaseReadBusy.set(false)"))
        assertTrue("busy release must be ownership-guarded against a stale wrapper finally",
            lookupMethod.contains("databaseReadOwner.compareAndSet(token, null)"))
        assertEquals("only one diagnostic worker executor", 1, Regex("Executors\\.newSingleThreadExecutor").findAll(collector).count())

        val tracker = File(src, "RecorderPersistenceReferenceTracker.kt").readText()
        assertTrue(tracker.contains("MAX_REFERENCES = 16"))
        assertTrue(tracker.contains("REFERENCE_TTL_MS = 5 * 60_000L"))
        assertTrue(tracker.contains("onPersistedLine"))
        assertFalse(tracker.contains("android.util.Log"))
        assertFalse(tracker.contains("SharedPreferences"))
        assertFalse(tracker.contains("java.io"))
        assertFalse(tracker.contains("Executors"))
        assertFalse(tracker.contains("SQLiteDatabase"))
        assertFalse(tracker.contains("android.database"))
        assertFalse(tracker.contains("Log."))
    }
}
