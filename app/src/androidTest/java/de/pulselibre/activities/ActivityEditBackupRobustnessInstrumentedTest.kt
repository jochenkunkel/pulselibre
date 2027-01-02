package de.pulselibre.activities

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppSettingsBackup
import de.pulselibre.CirqaDatabase
import de.pulselibre.DatabaseBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Synthetic API-35 regressions for #1419 B7 (persistence contract) and B8 (corrupt/typed backup handling). */
@RunWith(AndroidJUnit4::class)
class ActivityEditBackupRobustnessInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()

    private class IsolatedContext(
        private val baseContext: Context,
        val root: File,
        val namespace: String,
    ) : ContextWrapper(baseContext) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = namespace + name
            synchronized(stores) { stores += disk }
            return baseContext.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            synchronized(stores) {
                stores.forEach { baseContext.deleteSharedPreferences(it) }
                stores.clear()
            }
            root.deleteRecursively()
        }
        fun reopen(): IsolatedContext = IsolatedContext(baseContext, root, namespace)
    }

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "edit-backup-$label-").toFile()
        return IsolatedContext(base, root, "edit-backup-$label-${UUID.randomUUID()}-")
    }

    private fun seedActivity(
        context: IsolatedContext,
        device: String,
        startMs: Long,
        durationSeconds: Double,
        sha: String,
    ) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            db.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", startMs, "test-decoder", "test-profile"))
            fun observation(metric: String, unit: String, value: Double, suffix: String, ordinal: Int) {
                val sample = "$device-$startMs-$suffix-$sha"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, startMs, value, unit, sample))
                db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, startMs, sha, ordinal, 18, 7, "PROFILE_VALID", "test-decoder"))
            }
            mapOf(
                "activity_duration" to durationSeconds, "activity_avg_heart_rate" to 142.0,
                "activity_max_heart_rate" to 176.0, "activity_calories" to 300.0, "activity_sport" to 11.0,
                "activity_distance" to 4200.0, "activity_timer_time" to durationSeconds, "activity_avg_speed" to 2.4,
                "activity_training_effect" to 3.2, "activity_moving_time" to 540.0,
                "activity_total_ascent" to 42.0, "activity_total_descent" to 38.0,
                "activity_min_altitude" to 500.0, "activity_max_altitude" to 560.0,
            ).forEach { (metric, value) -> observation(metric, if (metric == "activity_sport") "" else "unit", value, metric, 2) }
            listOf(0, 30, 60).forEachIndexed { index, minute ->
                observation("heart_rate", "bpm", 130.0 + index, "hr-$minute", 3)
            }
        }
        assertTrue("activity migration must complete", ActivityMigration.migrateAll(context, 1000).complete)
        assertTrue(ActivityRepository.load(context).entries.isNotEmpty())
    }

    private fun window(key: String, start: Long, end: Long) =
        ActivityEditWindow(key, start, end, start + 60_000L, end - 60_000L, 1000L, 1,
            ActivityEditSummary(avgHeartRate = 131.0))

    private fun validJson(key: String, start: Long = 1_800_000_000_000L, end: Long = start + 600_000L) =
        window(key, start, end).toJson()

    @Test
    fun malformedAndWrongTypedRecordsAreClassifiedWithoutDeletingValidCorrections() {
        val ctx = isolated("classify")
        try {
            val keyA = "gps:1700000000000"
            val keyB = "gps:1700000600000"
            val keyBroken = "gps:1700001200000"
            val keyWrongType = "gps:1700001800000"
            val keyReversed = "gps:1700002400000"
            val keySchema = "gps:1700003000000"
            val keyMismatch = "gps:1700003600000"
            assertTrue(ActivityEditStore.save(ctx, window(keyA, 1_700_000_000_000L, 1_700_000_600_000L)))
            assertTrue(ActivityEditStore.save(ctx, window(keyB, 1_700_000_600_000L, 1_700_001_200_000L)))
            ctx.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit().putString("theme", "DARK").commit()
            val reversed = """{"schema":1,"activityKey":"$keyReversed","originalStartMs":2000,"originalEndMs":1000,"startMs":2100,"endMs":2200,"updatedAtMs":1,"revision":1}"""
            val mismatch = validJson(keyA)
            ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).edit()
                .putString(keyBroken, "{broken")
                .putLong(keyWrongType, 42L)
                .putString(keyReversed, reversed)
                .putString(keySchema, """{"schema":2,"activityKey":"$keySchema"}""")
                .putString(keyMismatch, mismatch)
                .commit()

            assertEquals(setOf(keyA, keyB), ActivityEditStore.all(ctx).keys)
            assertNull(ActivityEditStore.get(ctx, keyBroken))
            assertNull(ActivityEditStore.get(ctx, keyWrongType))
            val invalid = ActivityEditStore.invalidEntries(ctx)
            assertEquals(setOf(keyBroken, keyWrongType, keyReversed, keySchema, keyMismatch),
                invalid.map { it.key }.toSet())
            val byKey = invalid.associateBy { it.key }
            assertEquals(ActivityEditInvalidReason.MALFORMED_JSON, byKey.getValue(keyBroken).reason)
            assertEquals(ActivityEditInvalidReason.WRONG_TYPE, byKey.getValue(keyWrongType).reason)
            assertEquals("Long", byKey.getValue(keyWrongType).actualType)
            assertEquals(ActivityEditInvalidReason.INVALID_FIELDS, byKey.getValue(keyReversed).reason)
            assertEquals(ActivityEditInvalidReason.UNSUPPORTED_SCHEMA, byKey.getValue(keySchema).reason)
            assertEquals(ActivityEditInvalidReason.KEY_MISMATCH, byKey.getValue(keyMismatch).reason)
            assertFalse(invalid.joinToString { it.describe() }.contains("{broken"))
            assertFalse(invalid.joinToString { it.describe() }.contains("42"))

            // Raw storage was not modified by reads/diagnostics.
            val raw = ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).all
            assertEquals("{broken", raw[keyBroken])
            assertEquals(42L, raw[keyWrongType])
            assertEquals(7, raw.size)

            // Wrong SharedPreferences type reproducibly blocks export with concrete technical identifiers.
            try {
                AppSettingsBackup.export(ctx) { }
                fail("wrong-typed activity_edits value must still reject the export without silent loss")
            } catch (error: AppSettingsBackup.ExportException) {
                assertEquals(AppSettingsBackup.ExportFailure.INVALID_VALUE, error.failure)
                assertEquals(ActivityEditStore.PREFS, error.store)
                assertEquals(keyWrongType, error.key)
                assertEquals("Long", error.actualType)
                assertEquals("string", error.requiredType)
                assertTrue(error.diagnostic().contains("store=activity_edits"))
                assertTrue(error.diagnostic().contains("key=$keyWrongType"))
            }

            // Explicit quarantine preserves raw invalid records locally and removes only invalid active keys.
            val report = ActivityEditStore.quarantineInvalid(ctx)
            assertFalse(report.failed)
            assertEquals(5, report.quarantined.size)
            val activeAfter = ctx.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).all
            assertEquals(setOf(keyA, keyB), activeAfter.keys)
            val quarantine = ctx.getSharedPreferences(ActivityEditStore.QUARANTINE_PREFS, Context.MODE_PRIVATE).all
            assertEquals("string:{broken", quarantine[keyBroken])
            assertEquals("long:42", quarantine[keyWrongType])
            assertEquals(ActivityEditInvalidReason.WRONG_TYPE.code, quarantine["$keyWrongType#reason"])
            assertEquals("Long", quarantine["$keyWrongType#actualType"])
            assertTrue(quarantine.containsKey("$keyBroken#quarantinedAtMs"))
            assertEquals("DARK", ctx.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).getString("theme", null))
            assertTrue(ActivityEditStore.quarantineInvalid(ctx).quarantined.isEmpty())
            assertEquals(setOf(keyA, keyB), ActivityEditStore.all(ctx).keys)

            // After the explicit repair, the full settings export works and still carries both valid corrections.
            val lines = ArrayList<String>()
            AppSettingsBackup.export(ctx) { lines += it }
            assertTrue(lines.any { it.contains("\"store\":\"activity_edits\"") && it.contains(keyA) })
            assertTrue(lines.any { it.contains("\"store\":\"activity_edits\"") && it.contains(keyB) })
            assertFalse(lines.any { it.contains(keyBroken) || it.contains(keyWrongType) })
        } finally { ctx.cleanup() }
    }

    @Test
    fun mixedBackupRestoreMarksMalformedRecordWithoutDeletingItAndPersistsAcrossRestartAndRepeat() {
        val source = isolated("mixed-source")
        val target = isolated("mixed-target")
        val targetFull = isolated("mixed-full")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(source, "band-A", start, 600.0, "a".repeat(64))
            val key = ActivityRepository.load(source).entries.first().key
            val valid = window(key, start, end)
            assertTrue(ActivityEditStore.save(source, valid))
            val malformedKey = "gps:1800000600000"
            source.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).edit()
                .putString(malformedKey, "{broken").commit()
            source.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit()
                .putString("theme", "DARK").commit()

            val lines = ArrayList<String>()
            AppSettingsBackup.export(source) { lines += it }
            val values = AppSettingsBackup.validateAll(lines.asSequence())
            val problems = AppSettingsBackup.activityEditProblems(values)
            assertEquals(listOf(malformedKey), problems.map { it.key })
            assertEquals(ActivityEditInvalidReason.MALFORMED_JSON, problems.single().reason)

            // Target already has an old correction that restore must replace; malformed record is kept raw + marked.
            val targetOld = "gps:1600000000000"
            assertTrue(ActivityEditStore.save(target, window(targetOld, 1_600_000_000_000L, 1_600_000_600_000L)))
            for (attempt in 1..2) {
                AppSettingsBackup.restore(target, values)
                assertEquals(valid.startMs, ActivityEditStore.get(target, key)!!.startMs)
                assertNull(ActivityEditStore.get(target, malformedKey))
                assertNull("old correction removed by restore", ActivityEditStore.get(target, targetOld))
                assertEquals("{broken",
                    target.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).getString(malformedKey, null))
                assertEquals(listOf(malformedKey to ActivityEditInvalidReason.MALFORMED_JSON),
                    ActivityEditStore.invalidEntries(target).map { it.key to it.reason })
                assertEquals("DARK", target.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).getString("theme", null))
            }
            // Simulated process restart: a fresh wrapper over the same persisted files sees identical state.
            val restarted = target.reopen()
            assertEquals(valid.endMs, ActivityEditStore.get(restarted, key)!!.endMs)
            assertEquals(malformedKey, ActivityEditStore.invalidEntries(restarted).single().key)
            assertEquals("{broken",
                restarted.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).getString(malformedKey, null))
            assertEquals(ActivityEditInvalidReason.MALFORMED_JSON, ActivityEditStore.invalidEntries(restarted).single().reason)

            // Full database backup carries the same mixed state, exposes the problem in the prepared restore, and
            // restores valid corrections while keeping the malformed record visible instead of silently dropping it.
            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            CirqaDatabase(targetFull).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(targetFull, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals(listOf(malformedKey), plan.invalidActivityEdits.map { it.key })
                DatabaseBackup.restore(targetFull, plan)
            }
            assertEquals(valid.startMs, ActivityEditStore.get(targetFull, key)!!.startMs)
            assertEquals(valid.endMs, ActivityEditStore.get(targetFull, key)!!.endMs)
            assertEquals(listOf(malformedKey), ActivityEditStore.invalidEntries(targetFull).map { it.key })
            assertEquals("{broken",
                targetFull.getSharedPreferences(ActivityEditStore.PREFS, Context.MODE_PRIVATE).getString(malformedKey, null))
            assertEquals(valid.startMs, ActivityRepository.load(targetFull).entries.first { it.key == key }.startMs)
            val restartedFull = targetFull.reopen()
            assertEquals(valid.startMs, ActivityEditStore.get(restartedFull, key)!!.startMs)
            assertEquals(ActivityEditInvalidReason.MALFORMED_JSON, ActivityEditStore.invalidEntries(restartedFull).single().reason)
        } finally {
            source.cleanup()
            target.cleanup()
            targetFull.cleanup()
        }
    }

    @Test
    fun activityBackupAloneExcludesCorrectionsWhileFullBackupCarriesThem() {
        val source = isolated("contract-source")
        val settingsTarget = isolated("contract-settings-target")
        val activityTarget = isolated("contract-activity-target")
        try {
            val start = 1_800_000_000_000L
            val end = start + 600_000L
            seedActivity(source, "band-A", start, 600.0, "b".repeat(64))
            val key = ActivityRepository.load(source).entries.first().key
            val valid = window(key, start, end)
            assertTrue(ActivityEditStore.save(source, valid))

            // Standalone activity-database export contains sessions/tracks/prefs rows but never user corrections.
            val activityLines = ArrayList<String>()
            ActivityBackup.export(source) { activityLines += it }
            assertTrue("activity backup should contain rows", activityLines.isNotEmpty())
            assertFalse("standalone ActivityBackup must not contain activity_edits",
                activityLines.any { it.contains("activity_edits") || it.contains(valid.toJson()) })
            // AppSettingsBackup is the documented transport for corrections.
            val settingsLines = ArrayList<String>()
            AppSettingsBackup.export(source) { settingsLines += it }
            assertTrue(settingsLines.any { it.contains("\"store\":\"activity_edits\"") && it.contains(key) })
            // Restoring only the activity backup into a fresh device does not create a correction.
            ActivityBackup.restore(activityTarget, ActivityBackup.validateAll(activityLines.asSequence()))
            assertNull(ActivityEditStore.get(activityTarget, key))
            // Restoring the settings backup does.
            AppSettingsBackup.restore(settingsTarget, AppSettingsBackup.validateAll(settingsLines.asSequence()))
            assertNotNull(ActivityEditStore.get(settingsTarget, key))
            assertEquals(valid.startMs, ActivityEditStore.get(settingsTarget, key)!!.startMs)
            // The full backup restores both parts together.
            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            CirqaDatabase(activityTarget).use { it.ensureHistoricalStoreCopied() }
            DatabaseBackup.prepareRestore(activityTarget, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals(emptyList<Any>(), plan.invalidActivityEdits)
                DatabaseBackup.restore(activityTarget, plan)
            }
            assertEquals(valid.startMs, ActivityEditStore.get(activityTarget, key)!!.startMs)
            assertEquals(valid.endMs, ActivityRepository.load(activityTarget).entries.first { it.key == key }.endMs)
        } finally {
            source.cleanup()
            settingsTarget.cleanup()
            activityTarget.cleanup()
        }
    }
}
