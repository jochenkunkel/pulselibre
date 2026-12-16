package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition

/** Owner request 26.11.2026: personal settings travel with the backup (v12) and come back on restore. */
@RunWith(AndroidJUnit4::class)
class AppSettingsBackupTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "settings-test-${UUID.randomUUID()}-"

    /** Own files, databases and preference names, so the test never touches the app's real settings. */
    private fun isolated(root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(prefix + name, mode)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun cleanup() = AppSettingsBackup.STORES.forEach { base.deleteSharedPreferences(prefix + it) }

    @Test fun legacyRetentionAndIndependentTierSettingsSurviveBackup() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "aggregation-settings-").toFile()
        val context = isolated(root)
        try {
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit()
                .putInt("rollup_raw_days",0).putInt("rollup_hour_days",90).putInt("rollup_3h_days",730).commit()
            val migrated = AggregationPreferences.read(context)
            assertEquals(0, migrated.rawDays)
            assertEquals(90L, requireNotNull(migrated.tiers.getValue(de.pulselibre.datenaggregation.Resolution.HOUR).keepFor).toDays())
            val day = de.pulselibre.datenaggregation.Resolution.DAY
            val changed = migrated.copy(tiers = migrated.tiers + (day to de.pulselibre.datenaggregation.Retention(false, null)))
            AggregationPreferences.save(context, changed)
            val lines = mutableListOf<String>()
            AppSettingsBackup.export(context, lines::add)
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().clear().commit()
            AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
            assertEquals(changed, AggregationPreferences.read(context))
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun userOptionsAndStringSetsRoundTripButDeviceSessionIdsDoNot() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "portable-settings-").toFile()
        val context = isolated(root)
        try {
            context.getSharedPreferences(SpO2DisplaySettings.STORE, 0).edit()
                .putBoolean("spo2_device_validation_recorded", false)
                .putBoolean(EnergyLevelPreferences.DISPLAY, true)
                .putBoolean(EnergyLevelPreferences.GOAL, true)
                .putInt(EnergyLevelPreferences.DEFICIT, 300)
                .putString(EnergyLevelPreferences.ACTIVITY, EnergyLevelForecast.ActivityLevel.LIGHT.name)
                .putString(EnergyLevelPreferences.FORMULA, "FEMALE")
                .putBoolean(EnergyLevelPreferences.CALIBRATION, false)
                .putString(EnergyLevelPreferences.INTAKE, "2200").commit()
            context.getSharedPreferences("position_tracking", 0).edit()
                .putBoolean("enabled", true).putLong("active_session", 987654321L)
                .putBoolean("bg_location_asked", true).commit()
            context.getSharedPreferences("sport_recognition", 0).edit().putBoolean("learning_enabled", true).commit()
            context.getSharedPreferences("activity_multi_profile", 0).edit()
                .putStringSet("band:123456", setOf("heart_rate", "speed")).commit()

            val lines = mutableListOf<String>()
            AppSettingsBackup.export(context, lines::add)
            assertTrue(lines.any { it.contains("\"store\":\"position_tracking\"") && it.contains("\"key\":\"enabled\"") })
            assertTrue(lines.any { it.contains("\"key\":\"${EnergyLevelPreferences.DEFICIT}\"") })
            assertTrue(lines.any { it.contains("\"store\":\"sport_recognition\"") && it.contains("\"key\":\"learning_enabled\"") })
            assertTrue(lines.any { it.contains("\"type\":\"string_set\"") })
            assertFalse(lines.any { it.contains("active_session") || it.contains("bg_location_asked") ||
                it.contains("spo2_device_validation_recorded") })

            context.getSharedPreferences("position_tracking", 0).edit()
                .putBoolean("enabled", false).putLong("active_session", 2468L)
                .putBoolean("bg_location_asked", true).commit()
            context.getSharedPreferences(SpO2DisplaySettings.STORE, 0).edit()
                .putInt(EnergyLevelPreferences.DEFICIT, 0)
                .putString(EnergyLevelPreferences.ACTIVITY, EnergyLevelForecast.ActivityLevel.HIGH.name)
                .putString(EnergyLevelPreferences.INTAKE, "").commit()
            context.getSharedPreferences("activity_multi_profile", 0).edit().clear().commit()
            AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
            assertTrue(context.getSharedPreferences("position_tracking", 0).getBoolean("enabled", false))
            assertEquals(2468L, context.getSharedPreferences("position_tracking", 0).getLong("active_session", -1L))
            assertTrue(context.getSharedPreferences("position_tracking", 0).getBoolean("bg_location_asked", false))
            val restoredEnergy = EnergyLevelPreferences.read(context)
            assertEquals(300, restoredEnergy.targetDeficitKcal)
            assertEquals(EnergyLevelForecast.ActivityLevel.LIGHT, restoredEnergy.activityLevel)
            assertEquals("FEMALE", EnergyLevelPreferences.profile(context).formulaParameter)
            assertFalse(restoredEnergy.autoCalibration)
            assertEquals(2_200, restoredEnergy.intakeKcal)
            assertTrue(restoredEnergy.enabled)
            assertTrue(restoredEnergy.goalEnabled)
            assertEquals(setOf("heart_rate", "speed"), context.getSharedPreferences("activity_multi_profile", 0)
                .getStringSet("band:123456", emptySet()))
        } finally {
            cleanup()
            listOf("position_tracking", "sport_recognition", "activity_multi_profile").forEach { base.deleteSharedPreferences(prefix + it) }
            root.deleteRecursively()
        }
    }

    @Test fun documentedPreferenceCoverageIsPortableAndDeviceValidationIsExcluded() {
        val portable = listOf(
            listOf("local_personal_profile", "display_name", "string", "\"Ada\""),
            listOf("local_personal_profile", "birth_date", "string", "\"1990-01-02\""),
            listOf("local_personal_profile", "aggregation_859_5m_enabled", "boolean", "true"),
            listOf("local_personal_profile", "aggregation_859_day_days", "int", "0"),
            listOf("local_personal_profile", "diagnostic_event_days", "int", "7"),
            listOf("activity_detection", "detect_when_app_not_visible", "boolean", "true"),
            listOf("recording_settings", "auto_start_on_app_launch", "boolean", "true"),
            listOf("position_tracking", "enabled", "boolean", "true"),
            listOf("sport_recognition", "learning_enabled", "boolean", "true"),
            listOf("history_charts", "history_layout_v1", "string", "\"layout\""),
            listOf("activity_groups", "week_2026-W49", "boolean", "true"),
            listOf("device_groups", "band_status", "boolean", "true")
        )
        portable.forEach { (store, key, type, value) ->
            val line = """{"store":"$store","key":"$key","type":"$type","value":$value}"""
            assertEquals("$store/$key", key, AppSettingsBackup.parse(line).key)
        }
        try {
            AppSettingsBackup.parse("""{"store":"local_personal_profile","key":"display_name","type":"boolean","value":true}""")
            fail("wrong SharedPreferences value type accepted")
        } catch (_: IllegalArgumentException) { }
        try {
            AppSettingsBackup.parse("""{"store":"local_personal_profile","key":"spo2_device_validation_recorded","type":"boolean","value":true}""")
            fail("device validation state must not travel between phones")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun dailyBackupChoicesRoundTripButDeviceDocumentIdsStayLocal() {
        val context = isolated(Files.createTempDirectory(base.cacheDir.toPath(), "daily-backup-settings-").toFile())
        try {
            context.getSharedPreferences("daily_backup", 0).edit()
                .putBoolean("enabled", true).putString("tree_uri", "content://provider/tree/primary%3APulseLibre")
                .putInt("hour", 3).putInt("minute", 15).putString("mode", "CONTINUOUS").putInt("keep_count", 12)
                .putStringSet("managed_uris", setOf("content://private/document/123"))
                .putString("managed_tree_uri", "content://provider/tree/primary%3APulseLibre")
                .putString("pending_uri", "content://private/document/pending")
                .putLong("last_success_ms", 123L).putString("last_error_code", "storage").putLong("next_run_ms", 456L).commit()
            val lines = mutableListOf<String>()
            AppSettingsBackup.export(context, lines::add)
            assertTrue(lines.any { it.contains("\"store\":\"daily_backup\"") && it.contains("\"key\":\"tree_uri\"") })
            assertFalse(lines.any { it.contains("managed_uris") || it.contains("managed_tree_uri") || it.contains("pending_uri") ||
                it.contains("last_success_ms") || it.contains("last_error_code") || it.contains("next_run_ms") || it.contains("document/123") })
            context.getSharedPreferences("daily_backup", 0).edit().clear().commit()
            AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
            val restored = context.getSharedPreferences("daily_backup", 0)
            assertTrue(restored.getBoolean("enabled", false))
            assertEquals(3, restored.getInt("hour", -1))
            assertEquals(15, restored.getInt("minute", -1))
            assertEquals("CONTINUOUS", restored.getString("mode", null))
            assertEquals(12, restored.getInt("keep_count", -1))
            assertFalse(restored.contains("managed_uris"))
            assertFalse(restored.contains("pending_uri"))
        } finally { cleanup(); context.filesDir.deleteRecursively() }
    }

    /** #918 (S10): a retired key left by an older build must neither block export nor reject older backups. */
    @Test fun retiredFitRawFieldsKeyNeitherBlocksExportNorRestore() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "retired-settings-").toFile()
        val context = isolated(root)
        try {
            val profile = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
            profile.edit().putBoolean("fit_raw_fields_keep", true).putString("display_name", "Test").commit()
            val lines = mutableListOf<String>()
            AppSettingsBackup.export(context, lines::add)
            assertFalse(lines.any { it.contains("fit_raw_fields_keep") })
            assertTrue(lines.any { it.contains("display_name") })

            val older = lines + """{"store":"local_personal_profile","key":"fit_raw_fields_keep","type":"boolean","value":true}"""
            // The archive validator checks every line on its own before validateAll; both must accept the retired entry.
            older.forEach(AppSettingsBackup::validateLine)
            val values = AppSettingsBackup.validateAll(older.asSequence())
            assertFalse(values.any { it.key == "fit_raw_fields_keep" })
            AppSettingsBackup.restore(context, values)
            assertFalse(profile.contains("fit_raw_fields_keep"))
            assertEquals("Test", profile.getString("display_name", null))

            listOf(
                """{"store":"local_personal_profile","key":"fit_raw_fields_keep","type":"string","value":"true"}""",
                """{"store":"local_personal_profile","key":"fit_raw_fields_keep","type":"boolean","value":1}"""
            ).forEach { line ->
                try { AppSettingsBackup.validateAll(sequenceOf(line)); fail("accepted malformed retired setting: $line") }
                catch (_: IllegalArgumentException) { }
                try { AppSettingsBackup.validateLine(line); fail("line check accepted malformed retired setting: $line") }
                catch (_: IllegalArgumentException) { }
            }
            try {
                AppSettingsBackup.validateAll(sequenceOf(older.last(), older.last()))
                fail("accepted duplicate retired setting")
            } catch (_: IllegalArgumentException) { }
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun dailyBackupSettingsRejectInvalidValues() {
        val invalid = listOf(
            """{"store":"daily_backup","key":"hour","type":"int","value":24}""",
            """{"store":"daily_backup","key":"minute","type":"int","value":-1}""",
            """{"store":"daily_backup","key":"mode","type":"string","value":"unknown"}""",
            """{"store":"daily_backup","key":"keep_count","type":"int","value":0}""",
            """{"store":"daily_backup","key":"managed_uris","type":"string_set","value":[]}"""
        )
        invalid.forEach { line ->
            try { AppSettingsBackup.parse(line); fail("accepted daily backup setting: $line") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun deviceLocalPositionSessionSurvivesSettingsRestoreWithoutBecomingPortable() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "local-position-settings-").toFile()
        val context = isolated(root)
        try {
            val position = context.getSharedPreferences("position_tracking", 0)
            position.edit().putBoolean("enabled", true).commit()
            val lines = mutableListOf<String>()
            AppSettingsBackup.export(context, lines::add)
            assertFalse(lines.any { it.contains("active_session") || it.contains("bg_location_asked") })

            position.edit().putLong("active_session", 123L).putBoolean("bg_location_asked", true).commit()
            AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
            assertTrue(position.getBoolean("enabled", false))
            assertEquals(123L, position.getLong("active_session", -1L))
            assertTrue(position.getBoolean("bg_location_asked", false))
        } finally { cleanup(); base.deleteSharedPreferences(prefix + "position_tracking"); root.deleteRecursively() }
    }

    @Test fun sportLearningModelAndSwitchSurviveFullBackupRoundTrip() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sport-model-backup-").toFile()
        val context = isolated(root)
        val modelFile = File(context.noBackupFilesDir, "sport_model_v5.bin")
        try {
            val vector = SportRecognition.Vector()
                .put(SportRecognition.Feature.SPEED_MEDIAN, 2.2)
                .put(SportRecognition.Feature.STEP_RATE, 82.0)
                .put(SportRecognition.Feature.HR_ABOVE_REST, 45.0)
                .put(SportRecognition.Feature.LOG_DURATION, 7.0)
            val learner = SportRecognition.Learner()
            learner.confirm("band:123456", 1, vector)
            SportRecognition.save(modelFile.toPath(), learner)
            context.getSharedPreferences("sport_recognition", 0).edit().putBoolean("learning_enabled", true).commit()

            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive))
            plan.use {
                assertTrue(it.sportModelBytes > 0)
                modelFile.delete()
                SportRecognizer.restoreModelBytes(context, null)
                DatabaseBackup.restore(context, it)
            }
            assertTrue(modelFile.isFile)
            assertTrue(SportRecognizer.isEnabled(context))
            assertEquals(1, SportRecognizer.referenceCount(context))
        } finally {
            try { SportRecognizer.restoreModelBytes(context, null) } catch (_: Exception) { }
            cleanup()
            base.deleteSharedPreferences(prefix + "sport_recognition")
            root.deleteRecursively()
        }
    }

    @Test fun absentModelIsExplicitAndRestoreRollbackPreservesTheCurrentModel() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sport-model-absence-").toFile()
        val context = isolated(root)
        val modelFile = File(context.noBackupFilesDir, "sport_model_v5.bin")
        try {
            SportRecognizer.restoreModelBytes(context, null)
            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive))
            plan.use {
                assertEquals(0L, it.sportModelBytes)
                val learner = SportRecognition.Learner().apply {
                    confirm("band:123456", 2, SportRecognition.Vector()
                        .put(SportRecognition.Feature.SPEED_MEDIAN, 4.1)
                        .put(SportRecognition.Feature.STEP_RATE, 91.0)
                        .put(SportRecognition.Feature.HR_ABOVE_REST, 52.0)
                        .put(SportRecognition.Feature.LOG_DURATION, 7.5))
                }
                val staged = File(context.cacheDir, "replacement-sport-model.bin")
                try {
                    SportRecognition.save(staged.toPath(), learner)
                    SportRecognizer.restoreModelBytes(context, staged.readBytes())
                } finally { staged.delete() }

                DatabaseBackup.restore(context, it, includeData = false)
                assertFalse(modelFile.exists())
                assertEquals(0, SportRecognizer.referenceCount(context))

                val current = SportRecognition.Learner().apply {
                    confirm("gps:123456", 1, SportRecognition.Vector()
                        .put(SportRecognition.Feature.SPEED_MEDIAN, 1.5)
                        .put(SportRecognition.Feature.STEP_RATE, 72.0)
                        .put(SportRecognition.Feature.HR_ABOVE_REST, 30.0)
                        .put(SportRecognition.Feature.LOG_DURATION, 6.5))
                }
                val currentFile = File(context.cacheDir, "current-sport-model.bin")
                try {
                    SportRecognition.save(currentFile.toPath(), current)
                    SportRecognizer.restoreModelBytes(context, currentFile.readBytes())
                } finally { currentFile.delete() }
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, it, DatabaseBackup.RestorePhase.SETTINGS,
                        includeData = false)
                    fail("injected failure should roll the model replacement back")
                } catch (_: IllegalStateException) { }
                assertTrue(modelFile.isFile)
                assertEquals(1, SportRecognizer.referenceCount(context))
            }
        } finally {
            try { SportRecognizer.restoreModelBytes(context, null) } catch (_: Exception) { }
            cleanup()
            base.deleteSharedPreferences(prefix + "sport_recognition")
            root.deleteRecursively()
        }
    }

    @Test fun corruptPersistedModelCannotBeSilentlyBackedUpAsEmpty() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "sport-model-corrupt-").toFile()
        val context = isolated(root)
        val modelFile = File(context.noBackupFilesDir, "sport_model_v5.bin")
        try {
            SportRecognizer.restoreModelBytes(context, null)
            modelFile.writeBytes(byteArrayOf(0x50, 0x4c, 0x53, 0x52, 0x00))
            // This simulates the runtime's fail-closed in-memory fallback after a corrupt model is encountered.
            assertEquals(0, SportRecognizer.referenceCount(context))
            try {
                DatabaseBackup.write(context, ByteArrayOutputStream())
                fail("corrupt saved references must not be reported as a successful empty-model backup")
            } catch (_: Exception) { }
        } finally {
            try { SportRecognizer.restoreModelBytes(context, null) } catch (_: Exception) { }
            cleanup()
            base.deleteSharedPreferences(prefix + "sport_recognition")
            root.deleteRecursively()
        }
    }

    @Test fun profileThemeLanguageAndLayoutSurviveBackupAndRestore() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-backup-").toFile()
        val context = isolated(root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            context.getSharedPreferences("local_personal_profile", 0).edit()
                .putString("display_name", "Testperson").putString("birth_date", "1980-05-04")
                .putString("weight_kg", "81.5").putString("height_cm", "180").putInt("spo2_display_green_from", 94)
                .putBoolean("spo2_device_validation_recorded", true).commit()
            context.getSharedPreferences("app_appearance", 0).edit().putString("theme", "dark").putString("language", "fr").commit()
            context.getSharedPreferences("activity_detection", 0).edit().putInt("window_minutes", 7).commit()
            context.getSharedPreferences("recording_settings", 0).edit().putBoolean("auto_start_on_app_launch", true).commit()
            context.getSharedPreferences("dashboard_display", 0).edit().putString("layout_v1", "pulse,spo2").commit()
            // Technical state is not personal configuration and must not travel with the backup.
            context.getSharedPreferences(CirqaSyncAttemptGate.PREFS_NAME, 0).edit().putBoolean("attempted", true).commit()

            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

            // Change everything afterwards, including a key the backup does not have.
            context.getSharedPreferences("local_personal_profile", 0).edit().clear().putString("display_name", "Andere")
                .putString("profile_note", "neu").commit()
            context.getSharedPreferences("app_appearance", 0).edit().putString("theme", "light").remove("language").commit()
            context.getSharedPreferences("dashboard_display", 0).edit().clear().commit()

            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup))
            assertTrue(plan.containsSettings)
            assertEquals(10L, plan.appSettings)
            plan.use { DatabaseBackup.restore(context, it) }

            val profile = context.getSharedPreferences("local_personal_profile", 0)
            assertEquals("Testperson", profile.getString("display_name", null))
            assertEquals("1980-05-04", profile.getString("birth_date", null))
            assertEquals("81.5", profile.getString("weight_kg", null))
            assertEquals(94, profile.getInt("spo2_display_green_from", 0))
            assertFalse(profile.contains("spo2_device_validation_recorded"))
            assertNull("key added after the backup is gone", profile.getString("profile_note", null))
            assertEquals("dark", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
            assertEquals(AppLanguage.FRENCH, AppLanguageSettings.preference(context))
            assertEquals(7, context.getSharedPreferences("activity_detection", 0).getInt("window_minutes", 0))
            assertTrue(context.getSharedPreferences("recording_settings", 0).getBoolean("auto_start_on_app_launch", false))
            val layout = context.getSharedPreferences("dashboard_display", 0)
            assertEquals("pulse,spo2", layout.getString("layout_v1", null))
        } finally {
            cleanup(); base.deleteSharedPreferences(prefix + CirqaSyncAttemptGate.PREFS_NAME); root.deleteRecursively()
        }
    }

    @Test fun settingsOnlyRestoreLeavesTheHealthDataAlone() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-only-").toFile()
        val context = isolated(root)
        fun events() = CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM events", null).use { it.moveToFirst(); it.getLong(0) }
        }
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                assertTrue(db.insertLine("""{"schema":1,"type":"attempt","received_at_utc":"2026-11-23T00:00:00Z"}"""))
            }
            context.getSharedPreferences("local_personal_profile", 0).edit().putString("display_name", "Aus Backup").commit()
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            CirqaDatabase(context).use { db ->
                assertTrue(db.insertLine("""{"schema":1,"type":"attempt","received_at_utc":"2026-11-24T00:00:00Z"}"""))
            }
            context.getSharedPreferences("local_personal_profile", 0).edit().putString("display_name", "Neu").commit()
            assertEquals(2L, events())

            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use {
                DatabaseBackup.restore(context, it, includeData = false)
            }
            assertEquals("health data untouched", 2L, events())
            assertEquals("Aus Backup", context.getSharedPreferences("local_personal_profile", 0).getString("display_name", null))

            // The full restore replaces both.
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            assertEquals(1L, events())
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun strictParserRejectsForeignStoresTypesAndOversizedValues() {
        val ok = AppSettingsBackup.parse("""{"store":"app_appearance","key":"theme","type":"string","value":"dark"}""")
        assertEquals("dark", ok.value)
        // 29.11.2026: an unknown/foreign store is parsed but never written back (restore() only touches STORES)
        val foreign = AppSettingsBackup.parse("""{"store":"cirqa_sync_attempt","key":"x","type":"boolean","value":true}""")
        assertTrue(foreign.store !in AppSettingsBackup.STORES)
        listOf(
            """{"store":"bad store!","key":"x","type":"boolean","value":true}""",
            """{"store":"app_appearance","key":"bad key!","type":"string","value":"x"}""",
            """{"store":"app_appearance","key":"theme","type":"set","value":[]}""",
            """{"store":"app_appearance","key":"theme","type":"int","value":"7"}""",
            """{"store":"app_appearance","key":"theme","type":"string","value":"${"x".repeat(16 * 1024 + 1)}"}""",
            """{"store":"app_appearance","key":"theme","type":"string","value":"x","extra":1}"""
        ).forEach { line ->
            try { AppSettingsBackup.parse(line); fail("accepted: ${line.take(80)}") } catch (_: Exception) { }
        }
        try {
            AppSettingsBackup.parse("""{"store":"dashboard_display","key":"scale","type":"float","value":1.0E100}""")
            fail("float outside SharedPreferences range accepted")
        } catch (_: IllegalArgumentException) { }
        try {
            AppSettingsBackup.validateAll(sequenceOf(
                """{"store":"app_appearance","key":"theme","type":"string","value":"dark"}""",
                """{"store":"app_appearance","key":"theme","type":"string","value":"light"}"""))
            fail("duplicate accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun longActivityHistoryAboveFormerLimitSurvivesBackupRoundTrip() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-long-history-").toFile()
        val context = isolated(root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val activityPreferences = context.getSharedPreferences("activity_types", Context.MODE_PRIVATE)
            val edit = activityPreferences.edit()
            repeat(650) { index -> edit.putString("band:${1_700_000_000_000L + index}", "type-$index") }
            assertTrue(edit.commit())

            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            activityPreferences.edit().clear().commit()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { plan ->
                assertEquals(650L, plan.appSettings)
                DatabaseBackup.restore(context, plan)
            }

            val restored = activityPreferences.all
            assertEquals(650, restored.size)
            assertEquals("type-0", restored["band:1700000000000"])
            assertEquals("type-649", restored["band:1700000000649"])
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun settingsImportEnforcesFiniteRecordLimitWithoutTruncating() {
        val lines = generateSequence(0) { it + 1 }.map { index ->
            """{"store":"activity_types","key":"band:$index","type":"string","value":"walk"}"""
        }
        try {
            AppSettingsBackup.validateAll(lines.take(AppSettingsBackup.MAX_VALUES + 1))
            fail("settings above the documented limit were accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun exportRejectsUnsupportedPreferenceValuesInsteadOfSilentlyDroppingThem() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-unsupported-").toFile()
        val context = isolated(root)
        try {
            assertTrue(context.getSharedPreferences("activity_saved", Context.MODE_PRIVATE).edit()
                .putStringSet("band:123456", setOf("value")).commit())
            val emitted = mutableListOf<String>()
            try {
                AppSettingsBackup.export(context, emitted::add)
                fail("unsupported preferences were silently omitted")
            } catch (failure: AppSettingsBackup.ExportException) {
                assertEquals(AppSettingsBackup.ExportFailure.INVALID_VALUE, failure.failure)
                assertNull(failure.message)
            }
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun invalidSettingsExportIdentifiesKeyWithoutExposingValue() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-diagnostics-").toFile()
        val context = isolated(root)
        try {
            context.getSharedPreferences("app_appearance", 0).edit()
                .putString("legacy_secret_key", "PRIVATE_VALUE_DO_NOT_DISPLAY").commit()
            try {
                AppSettingsBackup.export(context) { }
                fail("unknown key must fail the backup")
            } catch (failure: AppSettingsBackup.ExportException) {
                assertEquals(AppSettingsBackup.ExportFailure.INVALID_VALUE, failure.failure)
                assertEquals("app_appearance", failure.store)
                assertEquals("legacy_secret_key", failure.key)
                assertFalse(failure.diagnostic().contains("PRIVATE_VALUE_DO_NOT_DISPLAY"))
            }
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun invalidDailyBackupHourIdentifiesItsKey() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-daily-diagnostics-").toFile()
        val context = isolated(root)
        try {
            context.getSharedPreferences("daily_backup", 0).edit().putInt("hour", 99).commit()
            try {
                AppSettingsBackup.export(context) { }
                fail("invalid hour must fail the backup")
            } catch (failure: AppSettingsBackup.ExportException) {
                assertEquals(AppSettingsBackup.ExportFailure.INVALID_VALUE, failure.failure)
                assertEquals("daily_backup", failure.store)
                assertEquals("hour", failure.key)
            }
        } finally { cleanup(); root.deleteRecursively() }
    }

    @Test fun failedPreferencesCommitIsReportedAndDoesNotClaimSuccess() {
        val name = prefix + "app_appearance"
        val real = base.getSharedPreferences(name, Context.MODE_PRIVATE)
        real.edit().putString("theme", "dark").commit()
        val failing = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java), InvocationHandler { _, method, args ->
                if (method.name != "edit") return@InvocationHandler method.invoke(real, *(args ?: emptyArray()))
                val delegate = real.edit()
                var editorProxy: SharedPreferences.Editor? = null
                editorProxy = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java), InvocationHandler { _, editorMethod, editorArgs ->
                        when (editorMethod.name) {
                            "commit" -> false
                            "apply" -> null
                            else -> {
                                val result = editorMethod.invoke(delegate, *(editorArgs ?: emptyArray()))
                                if (editorMethod.returnType == SharedPreferences.Editor::class.java) editorProxy else result
                            }
                        }
                    }) as SharedPreferences.Editor
                editorProxy
            }) as SharedPreferences
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(prefName: String, mode: Int): SharedPreferences =
                if (prefName == "app_appearance") failing else base.getSharedPreferences(prefix + prefName, mode)
        }
        try {
            try {
                AppSettingsBackup.restore(context, listOf(AppSettingsBackup.Value("app_appearance", "theme", "light")))
                fail("failed commit was reported as success")
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("app_appearance"))
            }
            assertEquals("dark", real.getString("theme", null))
        } finally { base.deleteSharedPreferences(name) }
    }

    @Test fun aBackupWithoutSettingValuesRestoresDefaults() {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "settings-backup-old-").toFile()
        val context = isolated(root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            context.getSharedPreferences("local_personal_profile", 0).edit().putString("display_name", "Bleibt").commit()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup))
            // A v12 backup without values means defaults: everything in the five stores is cleared.
            assertTrue(plan.containsSettings); assertEquals(0L, plan.appSettings)
            plan.use { DatabaseBackup.restore(context, it) }
            assertFalse(context.getSharedPreferences("local_personal_profile", 0).contains("display_name"))
        } finally { cleanup(); root.deleteRecursively() }
    }
}

/** Owner feedback 25.11.2026: every long backup step reports progress, ending at 100 %. */
@RunWith(AndroidJUnit4::class)
class BackupProgressReportTest {
    @Test fun backupCheckAndRestoreReportTheirSteps() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "progress-").toFile()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences("progress-test-$name", mode)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                              errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val seen = mutableListOf<Triple<BackupProgress.Phase, Int, Int>>()
            val sink = BackupProgress { p, d, t -> seen += Triple(p, d, t) }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it, sink) }.toByteArray()
            val writes = seen.filter { it.first == BackupProgress.Phase.WRITE }
            assertTrue(seen.first().first == BackupProgress.Phase.SNAPSHOT)
            assertEquals(writes.last().third, writes.last().second) // all entries written
            assertEquals(Triple(BackupProgress.Phase.COPY, 100, 100), seen.last())
            val percents = seen.mapNotNull { BackupProgressText.percent(it.first, it.second, it.third) }
            assertEquals(percents, percents.sorted())

            seen.clear()
            val plan = DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup), sink)
            assertEquals(listOf(BackupProgress.Phase.EXTRACT, BackupProgress.Phase.VALIDATE, BackupProgress.Phase.REFERENCES),
                seen.map { it.first }.distinct())
            seen.clear()
            plan.use { DatabaseBackup.restore(context, it, sink) }
            assertEquals(
                listOf(BackupProgress.Phase.RESTORE, BackupProgress.Phase.GPS, BackupProgress.Phase.SETTINGS),
                seen.map { it.first }.distinct()
            )
        } finally {
            AppSettingsBackup.STORES.forEach { base.deleteSharedPreferences("progress-test-$it") }
            root.deleteRecursively()
        }
    }
}
