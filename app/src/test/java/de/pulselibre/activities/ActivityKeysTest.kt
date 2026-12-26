package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G8.8-A contract tests for versioned activity preference keys (Android-free). */
class ActivityKeysTest {
    private val start = 1_767_000_000_000L
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val v2 = Regex("band:v2:[0-9]{1,16}:[A-Za-z0-9_-]{20}")

    @Test fun sourceKeysAreDeterministicBoundedAndPortable() {
        val a = ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:18")
        assertEquals(a, ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:18"))
        assertTrue(a, v2.matches(a))
        assertTrue(ActivityKeys.isPortable(a))
        assertTrue(a.length + "activity_elevation_".length <= 64)
        val maxStart = 9_999_999_999_999_999L
        val max = ActivityKeys.sourceKey(maxStart, "x", "y")
        assertTrue(max, v2.matches(max))
        assertEquals(45, max.length)
        assertEquals(64, ("activity_elevation_" + max).length)
        assertTrue(("activity_elevation_" + max).matches(Regex("[A-Za-z0-9_.:-]{1,64}")))
    }

    @Test fun identicalStartOnDifferentDevicesOrRecordsNeverCollides() {
        val a = ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:18")
        val b = ActivityKeys.sourceKey(start, "CIRQA-B", "$shaA:18")
        val c = ActivityKeys.sourceKey(start, "CIRQA-A", "$shaB:18")
        val d = ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:19")
        val e = ActivityKeys.sourceKey(start + 1, "CIRQA-A", "$shaA:18")
        assertEquals(5, setOf(a, b, c, d, e).size)
        assertFalse(a.contains(shaA))
        assertFalse(a.contains("CIRQA-A"))
    }

    @Test fun fieldBoundariesAreUnambiguous() {
        assertNotEquals(
            ActivityKeys.sourceKey(start, "ab", "c"),
            ActivityKeys.sourceKey(start, "a", "bc")
        )
        assertNotEquals(
            ActivityKeys.sourceKey(start, "a:legacy", "1"),
            ActivityKeys.sourceKey(start, "a", "legacy:1")
        )
    }

    @Test fun portableContractAcceptsLegacyGpsAndV2Only() {
        listOf("band:0", "band:1234567890123456", "gps:1", "gps:1234567890123456",
            "band:v2:$start:ABCDEFGHIJKLMNOPQRST").forEach { assertTrue(it, ActivityKeys.isPortable(it)) }
        listOf("band:", "band:-1", "band:12345678901234567", "gps:abc", "band:v2:$start:short",
            "band:v2:$start:${"A".repeat(21)}", "band:v2:-1:ABCDEFGHIJKLMNOPQRST",
            "band:v3:$start:ABCDEFGHIJKLMNOPQRST", "band:$start:CIRQA-A:$shaA:18",
            "band:v2:$start:AAAAAAAAAAAAAAAAAA!").forEach { assertFalse(it, ActivityKeys.isPortable(it)) }
    }

    @Test fun rawPreV2KeysMapToCanonicalKeysForBothRecordFormats() {
        val rawFit = "band:$start:CIRQA-A:$shaA:18"
        val rawLegacy = "band:$start:CIRQA-A:legacy:$start"
        assertTrue(ActivityKeys.isRawSourceKey(rawFit))
        assertTrue(ActivityKeys.isRawSourceKey(rawLegacy))
        assertEquals(ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:18"), ActivityKeys.migrateRawSourceKey(rawFit))
        assertEquals(ActivityKeys.sourceKey(start, "CIRQA-A", "legacy:$start"), ActivityKeys.migrateRawSourceKey(rawLegacy))
        // Device IDs may contain colons; the anchored record suffix stays unambiguous.
        assertEquals(ActivityKeys.sourceKey(start, "CIRQA:A", "$shaA:18"),
            ActivityKeys.migrateRawSourceKey("band:$start:CIRQA:A:$shaA:18"))
        assertNull(ActivityKeys.migrateRawSourceKey("band:$start:CIRQA-A"))
        assertNull(ActivityKeys.migrateRawSourceKey("band:$start:CIRQA-A:not-a-record"))
        assertNull(ActivityKeys.migrateRawSourceKey("gps:$start"))
    }

    @Test fun sessionsKeepLegacyKeysForProvenanceLessRowsAndExposeAllLookupAliases() {
        val legacy = BandSession(start, 600.0)
        assertEquals("band:$start", legacy.sessionKey)
        assertEquals(listOf("band:$start"), legacy.preferenceKeys)

        val sourced = BandSession(start, 600.0, sourceDeviceId = "CIRQA-A", sourceRecordId = "$shaA:18")
        val canonical = ActivityKeys.sourceKey(start, "CIRQA-A", "$shaA:18")
        assertEquals(canonical, sourced.sessionKey)
        assertEquals("band:$start", sourced.legacyKey)
        assertEquals(listOf(canonical, "band:$start:CIRQA-A:$shaA:18", "band:$start"), sourced.preferenceKeys)
        assertEquals(sourced.preferenceKeys, ActivityEntry(sourced, null).preferenceKeys)

        val track = ActivityEntry(null, de.pulselibre.positiontracking.PositionSession(1, start, null, null))
        assertEquals("gps:$start", track.key)
        assertEquals(listOf("gps:$start"), track.preferenceKeys)
    }

    @Test fun catalogKeepsTwoSameStartSessionsSeparateBySourceIdentity() {
        val a = BandSession(start, 600.0, sourceDeviceId = "CIRQA-A", sourceRecordId = "$shaA:18")
        val b = BandSession(start, 600.0, sourceDeviceId = "CIRQA-B", sourceRecordId = "$shaB:18")
        val merged = ActivityCatalog.merge(listOf(a, b), emptyList(), start + 601_000)
        assertEquals(2, merged.size)
        assertEquals(2, merged.map { it.key }.toSet().size)
        assertTrue(merged.all { v2.matches(it.key) })
    }
}
