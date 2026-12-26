package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityHiddenStore
import de.pulselibre.activities.ActivitySavedStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.BandSession
import de.pulselibre.activities.PlaceNameLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * G8.8-A regression: activity-bound preferences use a versioned portable key contract and survive the real
 * settings/full database backup path even for FIT provenance identities (source device + source file hash + record).
 */
@RunWith(AndroidJUnit4::class)
class ActivityKeyBackupInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "activity-key-test-${UUID.randomUUID()}-"

    private inner class TestContext(root: File, private val namespace: String) : ContextWrapper(base) {
        private val tag = UUID.randomUUID().toString()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files-$namespace-$tag").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache-$namespace-$tag").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup-$namespace-$tag").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, "db-$namespace-$name")
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            base.getSharedPreferences(prefix + namespace + "_" + name, mode)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun context(root: File, name: String): Context = TestContext(root, name)

    private fun cleanup() {
        AppSettingsBackup.STORES.forEach { store ->
            base.deleteSharedPreferences(prefix + "source_" + store)
            base.deleteSharedPreferences(prefix + "target_" + store)
        }
    }

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val start = 1_767_000_000_000L
    private val startB = 1_767_000_100_000L

    private fun session(startMs: Long = start, device: String = "CIRQA-A", sha: String = shaA, ordinal: Int = 18) =
        BandSession(startMs, 1800.0, sourceDeviceId = device, sourceRecordId = "$sha:$ordinal")

    private fun rawKey(startMs: Long, device: String, sha: String, ordinal: Int) =
        "band:$startMs:$device:$sha:$ordinal"

    private fun export(context: Context): List<String> {
        val lines = ArrayList<String>()
        AppSettingsBackup.export(context) { lines += it }
        return lines
    }

    private fun fullRestore(source: Context, target: Context) {
        CirqaDatabase(source).use { it.ensureHistoricalStoreCopied() }
        val bytes = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
        CirqaDatabase(target).use { it.ensureHistoricalStoreCopied() }
        DatabaseBackup.prepareRestore(target, ByteArrayInputStream(bytes)).use { plan ->
            DatabaseBackup.restore(target, plan)
        }
    }

    @Test fun sourceIdentityPreferencesRoundTripThroughRealFullBackupAndProcessRestart() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-key-parity-").toFile()
        val source = context(root, "source")
        val target = context(root, "target")
        try {
            val a = session()
            ActivityTypeStore.set(source, a.sessionKey, 17)
            ActivityHiddenStore.hide(source, a.sessionKey)
            ActivitySavedStore.save(source, a.sessionKey, """{"saved":true}""")
            source.getSharedPreferences("activity_places_v2", Context.MODE_PRIVATE).edit()
                .putString(a.sessionKey, """{"area":"Forstenrieder Park","from":"","to":""}""").commit()
            source.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE).edit()
                .putStringSet(a.sessionKey, setOf("heart_rate", "speed")).commit()
            source.getSharedPreferences("activity_groups", Context.MODE_PRIVATE).edit()
                .putBoolean("entry_${a.sessionKey}", true)
                .putBoolean("activity_header_${a.sessionKey}", true)
                .putBoolean("activity_pace_${a.sessionKey}", true)
                .putBoolean("activity_elevation_${a.sessionKey}", true).commit()

            fullRestore(source, target)
            // New ContextWrapper over the same persisted preferences simulates a process restart.
            val restarted = context(root, "target")

            assertEquals(17, ActivityTypeStore.get(restarted, a.sessionKey, a.legacyKey))
            assertTrue(ActivityHiddenStore.isHidden(restarted, a))
            assertTrue(ActivitySavedStore.isSaved(restarted, a.sessionKey))
            assertEquals("Forstenrieder Park", PlaceNameLookup.cached(restarted, a.sessionKey)?.area)
            assertEquals(setOf("heart_rate", "speed"), restarted.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
                .getStringSet(a.sessionKey, emptySet()))
            val folds = restarted.getSharedPreferences("activity_groups", Context.MODE_PRIVATE)
            assertTrue(folds.getBoolean("entry_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_header_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_pace_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_elevation_${a.sessionKey}", false))
        } finally {
            cleanup(); root.deleteRecursively()
        }
    }

    @Test fun twoActivitiesWithIdenticalStartOnDifferentDevicesStaySeparateThroughBackup() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-key-collision-").toFile()
        val source = context(root, "source")
        val target = context(root, "target")
        try {
            val a = session(device = "CIRQA-A", sha = shaA)
            val b = session(device = "CIRQA-B", sha = shaB)
            assertNotEquals(a.sessionKey, b.sessionKey)
            assertNotEquals(a.sessionKey, a.legacyKey)
            ActivityTypeStore.set(source, a.sessionKey, 1)
            ActivityTypeStore.set(source, b.sessionKey, 2)
            ActivityHiddenStore.hide(source, b.sessionKey)
            ActivitySavedStore.save(source, a.sessionKey, """{"saved":"a"}""")
            source.getSharedPreferences("activity_places_v2", Context.MODE_PRIVATE).edit()
                .putString(a.sessionKey, """{"area":"Park A","from":"","to":""}""")
                .putString(b.sessionKey, """{"area":"Park B","from":"","to":""}""").commit()
            source.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE).edit()
                .putStringSet(a.sessionKey, setOf("heart_rate"))
                .putStringSet(b.sessionKey, setOf("speed")).commit()

            fullRestore(source, target)
            val restarted = context(root, "target")

            assertEquals(1, ActivityTypeStore.get(restarted, a.sessionKey, a.legacyKey))
            assertEquals(2, ActivityTypeStore.get(restarted, b.sessionKey, b.legacyKey))
            assertFalse(ActivityHiddenStore.isHidden(restarted, a))
            assertTrue(ActivityHiddenStore.isHidden(restarted, b))
            assertTrue(ActivitySavedStore.isSaved(restarted, a.sessionKey))
            assertFalse(ActivitySavedStore.isSaved(restarted, b.sessionKey))
            assertEquals("Park A", PlaceNameLookup.cached(restarted, a.sessionKey)?.area)
            assertEquals("Park B", PlaceNameLookup.cached(restarted, b.sessionKey)?.area)
            val multi = restarted.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
            assertEquals(setOf("heart_rate"), multi.getStringSet(a.sessionKey, emptySet()))
            assertEquals(setOf("speed"), multi.getStringSet(b.sessionKey, emptySet()))
        } finally {
            cleanup(); root.deleteRecursively()
        }
    }

    @Test fun legacyBandAndGpsKeysRemainPortableAndUsableAsFallback() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-key-legacy-").toFile()
        val source = context(root, "source")
        val target = context(root, "target")
        try {
            source.getSharedPreferences("activity_types", Context.MODE_PRIVATE).edit()
                .putString("band:$start", "sport:5")
                .putString("gps:$startB", "sport:11").commit()
            source.getSharedPreferences("activity_hidden", Context.MODE_PRIVATE).edit()
                .putBoolean("band:$start", true)
                .putBoolean("gps:$startB", true).commit()
            source.getSharedPreferences("activity_saved", Context.MODE_PRIVATE).edit()
                .putString("band:$start", """{"legacy":true}""")
                .putString("gps:$startB", """{"legacyGps":true}""").commit()
            source.getSharedPreferences("activity_places_v2", Context.MODE_PRIVATE).edit()
                .putString("band:$start", """{"area":"Legacy Park","from":"","to":""}""").commit()
            source.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE).edit()
                .putStringSet("band:$start", setOf("heart_rate")).commit()
            source.getSharedPreferences("activity_groups", Context.MODE_PRIVATE).edit()
                .putBoolean("entry_band:$start", true).commit()

            val lines = export(source)
            assertTrue(lines.any { it.contains("\"key\":\"band:$start\"") })
            assertTrue(lines.any { it.contains("\"key\":\"gps:$startB\"") })
            AppSettingsBackup.restore(target, AppSettingsBackup.validateAll(lines.asSequence()))
            val restarted = context(root, "target")

            val newIdentity = session(startMs = start)
            assertEquals(5, ActivityTypeStore.get(restarted, newIdentity.sessionKey, newIdentity.legacyKey))
            assertTrue(ActivityHiddenStore.isHidden(restarted, newIdentity))
            assertTrue(ActivitySavedStore.isSaved(restarted, newIdentity.legacyKey))
            assertEquals("Legacy Park", PlaceNameLookup.cached(restarted, newIdentity.legacyKey)?.area)
            assertEquals(11, ActivityTypeStore.get(restarted, "gps:$startB"))
            assertTrue(ActivityHiddenStore.isHidden(restarted, "gps:$startB"))
            assertTrue(ActivitySavedStore.isSaved(restarted, "gps:$startB"))
            assertTrue(restarted.getSharedPreferences("activity_groups", Context.MODE_PRIVATE)
                .getBoolean("entry_band:$start", false))
        } finally {
            cleanup(); root.deleteRecursively()
        }
    }

    @Test fun rawPreV2SourceKeysAreMigratedLosslesslyBeforeExportAndRestore() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-key-migration-").toFile()
        val source = context(root, "source")
        val target = context(root, "target")
        try {
            val a = session(device = "CIRQA-A", sha = shaA)
            val b = session(device = "CIRQA-B", sha = shaB)
            val rawA = rawKey(start, "CIRQA-A", shaA, 18)
            val rawB = rawKey(start, "CIRQA-B", shaB, 18)
            source.getSharedPreferences("activity_types", Context.MODE_PRIVATE).edit()
                .putString(rawA, "sport:17").putString(rawB, "sport:2").commit()
            source.getSharedPreferences("activity_hidden", Context.MODE_PRIVATE).edit()
                .putBoolean(rawB, true).commit()
            source.getSharedPreferences("activity_saved", Context.MODE_PRIVATE).edit()
                .putString(rawA, """{"saved":"a"}""").commit()
            source.getSharedPreferences("activity_places_v2", Context.MODE_PRIVATE).edit()
                .putString(rawA, """{"area":"Migrated Park","from":"","to":""}""").commit()
            source.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE).edit()
                .putStringSet(rawA, setOf("heart_rate", "speed")).commit()
            source.getSharedPreferences("activity_groups", Context.MODE_PRIVATE).edit()
                .putBoolean("entry_$rawA", true)
                .putBoolean("activity_header_$rawA", true)
                .putBoolean("activity_pace_$rawA", true)
                .putBoolean("activity_elevation_$rawA", true).commit()

            val lines = export(source)
            val rawKeys = listOf(rawA, rawB)
            for (store in listOf("activity_types", "activity_hidden", "activity_saved", "activity_places_v2", "activity_multi_profile", "activity_groups")) {
                val keys = source.getSharedPreferences(store, Context.MODE_PRIVATE).all.keys
                val prefixes = listOf("entry_", "activity_header_", "activity_pace_", "activity_elevation_")
                rawKeys.forEach { raw ->
                    assertFalse("$store still contains raw key $raw", keys.any { it == raw || prefixes.any { p -> it == p + raw } })
                }
            }
            assertTrue(lines.filter { it.contains("\"store\":\"activity_types\"") }.none { it.contains(shaA) || it.contains(shaB) })

            assertEquals(17, ActivityTypeStore.get(source, a.sessionKey, a.legacyKey))
            assertEquals(2, ActivityTypeStore.get(source, b.sessionKey, b.legacyKey))
            assertTrue(ActivityHiddenStore.isHidden(source, b))
            assertTrue(ActivitySavedStore.isSaved(source, a.sessionKey))
            assertEquals("Migrated Park", PlaceNameLookup.cached(source, a.sessionKey)?.area)
            assertEquals(setOf("heart_rate", "speed"), source.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
                .getStringSet(a.sessionKey, emptySet()))
            val folds = source.getSharedPreferences("activity_groups", Context.MODE_PRIVATE)
            assertTrue(folds.getBoolean("entry_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_header_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_pace_${a.sessionKey}", false))
            assertTrue(folds.getBoolean("activity_elevation_${a.sessionKey}", false))

            AppSettingsBackup.restore(target, AppSettingsBackup.validateAll(lines.asSequence()))
            val restarted = context(root, "target")
            assertEquals(17, ActivityTypeStore.get(restarted, a.sessionKey, a.legacyKey))
            assertEquals(2, ActivityTypeStore.get(restarted, b.sessionKey, b.legacyKey))
            assertTrue(ActivityHiddenStore.isHidden(restarted, b))
            assertTrue(ActivitySavedStore.isSaved(restarted, a.sessionKey))
            assertEquals("Migrated Park", PlaceNameLookup.cached(restarted, a.sessionKey)?.area)
            assertEquals(setOf("heart_rate", "speed"), restarted.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
                .getStringSet(a.sessionKey, emptySet()))
        } finally {
            cleanup(); root.deleteRecursively()
        }
    }

    @Test fun backupKeyContractAcceptsOnlyVersionedAndLegacyActivityKeys() {
        val stores = listOf(
            "activity_types" to "string",
            "activity_hidden" to "boolean",
            "activity_saved" to "string",
            "activity_places_v2" to "string",
            "activity_multi_profile" to "string_set"
        )
        fun line(store: String, key: String, type: String): String {
            val value = when (type) {
                "string" -> "\"v\""
                "boolean" -> "true"
                else -> "[\"heart_rate\"]"
            }
            return """{"store":"$store","key":"$key","type":"$type","value":$value}"""
        }
        val accepted = listOf("band:$start", "band:1234567890123456", "gps:7", "band:v2:$start:ABCDEFGHIJKLMNOPQRST")
        stores.forEach { (store, type) ->
            accepted.forEach { key ->
                assertEquals(key, AppSettingsBackup.parse(line(store, key, type)).key)
            }
        }
        val rejected = listOf(
            rawKey(start, "CIRQA-A", shaA, 18),
            "$rawKey(start, \"CIRQA-A\", shaA, 18):extra",
            "band:v2:$start:${"A".repeat(21)}",
            "band:v2:$start:${"A".repeat(19)}",
            "band:v2:$start:short",
            "band:v2:$start:AAAAAAAAAAAAAAAAAAAA!",
            "band:v3:$start:AAAAAAAAAAAAAAAAAAAA",
            "band2:$start:AAAAAAAAAAAAAAAAAAAA",
            "band:v2:abc:AAAAAAAAAAAAAAAAAAAA",
            "band:v2:-1:AAAAAAAAAAAAAAAAAAAA",
            "band:",
            "band:12345678901234567",
            "gps:abc",
            "$rawKey(start, "CIRQA-A", shaA, 18)${"x".repeat(80)}"
        )
        stores.forEach { (store, type) ->
            rejected.forEach { key ->
                try {
                    AppSettingsBackup.parse(line(store, key, type))
                    fail("accepted invalid $store key: $key")
                } catch (_: IllegalArgumentException) { }
            }
        }
    }
}
