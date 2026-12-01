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
            context.getSharedPreferences("recording_settings", 0).edit().putBoolean("auto_start", true).commit()
            context.getSharedPreferences("dashboard_display", 0).edit().putString("layout", "pulse,spo2").putLong("t", 1L shl 40)
                .putFloat("f", 1.25f).commit()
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
            assertEquals(13L, plan.appSettings)
            plan.use { DatabaseBackup.restore(context, it) }

            val profile = context.getSharedPreferences("local_personal_profile", 0)
            assertEquals("Testperson", profile.getString("display_name", null))
            assertEquals("1980-05-04", profile.getString("birth_date", null))
            assertEquals("81.5", profile.getString("weight_kg", null))
            assertEquals(94, profile.getInt("spo2_display_green_from", 0))
            assertTrue(profile.getBoolean("spo2_device_validation_recorded", false))
            assertNull("key added after the backup is gone", profile.getString("profile_note", null))
            assertEquals("dark", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
            assertEquals(AppLanguage.FRENCH, AppLanguageSettings.preference(context))
            assertEquals(7, context.getSharedPreferences("activity_detection", 0).getInt("window_minutes", 0))
            assertTrue(context.getSharedPreferences("recording_settings", 0).getBoolean("auto_start", false))
            val layout = context.getSharedPreferences("dashboard_display", 0)
            assertEquals("pulse,spo2", layout.getString("layout", null))
            assertEquals(1L shl 40, layout.getLong("t", 0))
            assertEquals(1.25f, layout.getFloat("f", 0f), 0f)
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
                .putStringSet("unsupported_set", setOf("value")).commit())
            val emitted = mutableListOf<String>()
            try {
                AppSettingsBackup.export(context, emitted::add)
                fail("unsupported preferences were silently omitted")
            } catch (failure: AppSettingsBackup.ExportException) {
                assertEquals(AppSettingsBackup.ExportFailure.UNSUPPORTED_VALUE, failure.failure)
                assertNull(failure.message)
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
            assertEquals(listOf(BackupProgress.Phase.RESTORE, BackupProgress.Phase.SETTINGS), seen.map { it.first }.distinct())
        } finally {
            AppSettingsBackup.STORES.forEach { base.deleteSharedPreferences("progress-test-$it") }
            root.deleteRecursively()
        }
    }
}
