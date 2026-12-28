package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPort
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportRecognition.Feature
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableValue
import de.pulselibre.wearable.virtual.VirtualClock
import de.pulselibre.wearable.virtual.VirtualWearableAdapter
import de.pulselibre.wearable.virtual.VirtualWearableSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated end-to-end backup/restore parity for canonical read ports, metadata, analyses and learned references.
 * No production database or device is touched.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreParityInstrumentedTest {
    private val base = 1_780_000_000_000L
    private val sourceSha = "c".repeat(64)
    private val sleepBase = base + 3 * 3_600_000L

    private class InMemoryPreferences : SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()
        private val listeners = LinkedHashMap<SharedPreferences.OnSharedPreferenceChangeListener, Boolean>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { changes[key] = values?.toSet() }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { changes[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals += key; changes.remove(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; changes.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                values.putAll(changes)
                listeners.keys.forEach { it.onSharedPreferenceChanged(this@InMemoryPreferences, changes.keys.firstOrNull()) }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners[listener] = true
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners.remove(listener)
        }
    }

    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        private val prefs = ConcurrentHashMap<String, InMemoryPreferences>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.getOrPut(name) { InMemoryPreferences() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun fitObservation(
        metric: FitHistoricalObservations.Metric,
        at: Long,
        value: Double,
        ordinal: Int,
        globalMessage: Int,
        field: Int,
        unit: String = metric.unit,
        quality: FitHistoricalObservations.Quality = FitHistoricalObservations.Quality.PROFILE_VALID,
        origin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
        key: String = "parity-$ordinal-${metric.name.lowercase()}"
    ) = FitHistoricalObservations.Observation(
        metric = metric,
        timestampEpochMillis = at,
        value = value,
        unit = unit,
        sourceFileSha256 = sourceSha,
        recordOrdinal = ordinal,
        globalMessageNumber = globalMessage,
        fieldNumber = field,
        quality = quality,
        timestampOrigin = origin,
        idempotencyKey = key,
        duplicateFingerprint = "fingerprint-$key"
    )

    private fun liveLine(service: Int, receivedAt: Long, fields: Map<String, Any>): String =
        JSONObject()
            .put("schema", 1)
            .put("type", "reading")
            .put("service", service)
            .put("received_at_utc", Instant.ofEpochMilli(receivedAt).toString())
            .apply { fields.forEach { (key, value) -> put(key, value) } }
            .toString()

    private fun seed(context: Context) {
        val observations = listOf(
            fitObservation(FitHistoricalObservations.Metric.HEART_RATE, base + 5_000L, 70.0, 1, 20, 3),
            fitObservation(FitHistoricalObservations.Metric.HEART_RATE, base + 25_000L, 72.0, 2, 20, 3),
            fitObservation(FitHistoricalObservations.Metric.SPEED, base + 5_000L, 2.0, 3, 20, 6),
            fitObservation(FitHistoricalObservations.Metric.SPEED, base + 25_000L, 2.5, 4, 20, 6),
            fitObservation(FitHistoricalObservations.Metric.RESTING_HEART_RATE, base - 10_000L, 58.0, 5, 211, 0),
            fitObservation(FitHistoricalObservations.Metric.CURRENT_DAY_RESTING_HEART_RATE, base, 60.0, 6, 211, 1),
            fitObservation(FitHistoricalObservations.Metric.SLEEP_LEVEL, sleepBase, 2.0, 7, 275, 0, unit = "profile_code", key = "sleep-0"),
            fitObservation(FitHistoricalObservations.Metric.SLEEP_LEVEL, sleepBase + 30 * 60_000L, 3.0, 8, 275, 0, unit = "profile_code", key = "sleep-1"),
            fitObservation(FitHistoricalObservations.Metric.SLEEP_LEVEL, sleepBase + 60 * 60_000L, 4.0, 9, 275, 0, unit = "profile_code", key = "sleep-2"),
            fitObservation(FitHistoricalObservations.Metric.SLEEP_LEVEL, sleepBase + 90 * 60_000L, 1.0, 10, 275, 0, unit = "profile_code", key = "sleep-3")
        )
        CirqaDatabase(context).use { database ->
            assertTrue(database.commitFitFile(
                sourceSha256 = sourceSha,
                fileBytes = 4_096,
                relativePath = "verified_fit/$sourceSha.fit",
                validatedAtEpochMillis = base + 200_000L,
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceKey = "parity-band"
            ) > 0)
            val events = listOf(
                liveLine(6, base + 10_000L, mapOf("bpm" to 75, "resting_bpm" to 61)),
                liveLine(7, base, mapOf("steps" to 100, "goal" to 10_000)),
                liveLine(7, base + 10_000L, mapOf("steps" to 120)),
                liveLine(7, base + 20_000L, mapOf("steps" to 140)),
                liveLine(7, base + 30_000L, mapOf("steps" to 5)),
                liveLine(7, base + 40_000L, mapOf("steps" to 25)),
                liveLine(7, base + 50_000L, mapOf("steps" to 40)),
                liveLine(13, base + 15_000L, mapOf("stress" to 35)),
                liveLine(19, base + 25_000L, mapOf("spo2_percent" to 97)),
                liveLine(20, base + 35_000L, mapOf("body_battery" to 80)),
                liveLine(21, base + 45_000L, mapOf("breaths_per_min" to 15)),
                liveLine(8, base + 55_000L, mapOf("total" to 500, "active" to 200)),
                liveLine(10, base + 65_000L, mapOf("moderate" to 20, "vigorous" to 5))
            )
            events.forEach { assertTrue("event insert failed", database.insertLine(it)) }
        }
        // Persist learned references in the production model format and enable learning in settings.
        val learner = SportRecognition.Learner()
        for (i in 0 until 3) {
            learner.confirm("parity-reference-$i", 2, referenceVector(i * 0.05))
        }
        val model = File(context.noBackupFilesDir, "sport_model_v5.bin")
        model.parentFile?.mkdirs()
        SportRecognition.save(model.toPath(), learner)
        SportRecognizer.setEnabled(context, true)
    }

    private fun referenceVector(jitter: Double) = SportRecognition.Vector()
        .put(Feature.LOG_DURATION, 4.0)
        .put(Feature.STEP_RATE, 100.0 + jitter * 20)
        .put(Feature.SPEED_MEDIAN, 1.3 + jitter)
        .put(Feature.HR_ABOVE_REST, 30.0)
        .put(Feature.MOVING_FRACTION, 0.9)

    private fun featureSnapshot(vector: SportRecognition.Vector): Map<Feature, Pair<Double?, Double>> =
        Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    private fun matchSnapshot(result: SportRecognition.Result): String =
        buildString {
            append(result.assigned?.toString() ?: "null").append('|').append(result.source).append('|').append(result.decision)
            for (c in result.candidates) append('|').append(c.sport).append(':').append(c.score).append(':').append(c.source)
        }

    private fun modelSnapshot(context: Context): List<Pair<String, Map<Feature, Pair<Double?, Double>>>> {
        val file = File(context.noBackupFilesDir, "sport_model_v5.bin")
        assertTrue("model file missing", file.isFile)
        val loaded = SportRecognition.Learner()
        SportRecognition.load(file.toPath(), loaded)
        return loaded.snapshot().map { it.key to featureSnapshot(it.vector) }
    }

    private data class Snapshot(
        val observations: List<HistoricalObservation>,
        val points: Map<String, List<ProjectionPoint>>,
        val fitHistory: FitHistoryWindowSnapshot,
        val fitHistoryTyped: FitHistoryTypedWindowSnapshot,
        val fitLatest: Instant?,
        val sleepPoints: List<ProjectionPoint>,
        val sleepSegments: List<SleepStages.Segment>,
        val sleepDurations: Map<Int, Long>,
        val resting: RestingPulseDaily.Result,
        val signals: SportRecognitionSignals,
        val sportFeatures: Map<Feature, Pair<Double?, Double>>,
        val model: List<Pair<String, Map<Feature, Pair<Double?, Double>>>>,
        val modelMatch: String
    )

    private fun capture(context: Context): Snapshot {
        val start = base - 60_000L
        val end = base + 180_000L
        val observations = HistoricalObservationRepository(context).read(
            HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(base - 1_000_000L),
                endExclusive = Instant.ofEpochMilli(base + 10_000_000L),
                limit = 5_000
            )
        ).observations
        val points = HashMap<String, List<ProjectionPoint>>()
        val candidates = ArrayList<RestingPulseDaily.Candidate>()
        CirqaDatabase(context).use { database ->
            val unified = UnifiedMeasurements(database.writableDatabase)
            unified.refreshForRead()
            for ((origin, metric) in listOf(
                MeasurementOrigin.BAND to "heart_rate",
                MeasurementOrigin.BAND to "speed",
                MeasurementOrigin.BAND to "sleep_level",
                MeasurementOrigin.BAND to "current_day_resting_heart_rate",
                MeasurementOrigin.BAND to "resting_heart_rate",
                MeasurementOrigin.LIVE to "bpm",
                MeasurementOrigin.LIVE to "resting_bpm",
                MeasurementOrigin.LIVE to "steps",
                MeasurementOrigin.LIVE to "stress",
                MeasurementOrigin.LIVE to "spo2_percent",
                MeasurementOrigin.LIVE to "breaths_per_min"
            )) {
                points["${origin.code}:$metric"] = unified.points(origin, metric, start, end)
            }
            unified.points(MeasurementOrigin.BAND, RestingPulseSources.BAND_DAY_METRIC, start, end).forEach {
                candidates += RestingPulseDaily.Candidate(it.measuredAtMs, it.value, true)
            }
            unified.points(MeasurementOrigin.LIVE, RestingPulseSources.LIVE_METRIC, start, end).forEach {
                candidates += RestingPulseDaily.Candidate(it.measuredAtMs, it.value, false)
            }
        }
        val resting = RestingPulseDaily.pick(candidates, java.time.ZoneOffset.UTC)
        val fitPort = DatabaseFitHistoryReadPort(context)
        val fitHistory = fitPort.read(FitHistorySeriesReadRequest(
            BandSeries.HEART_RATE, Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 120_000L)
        ))
        val fitHistoryTyped = fitPort.readTyped(FitHistorySeriesReadRequest(
            BandSeries.HEART_RATE, Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 120_000L)
        ))
        val fitLatest = fitPort.latest(FitHistoryLatestRequest("heart_rate", Instant.ofEpochMilli(base + 120_000L)))
        val sleepPort = DatabaseSleepStageReadPort(context)
        val sleepPoints = sleepPort.read(SleepStageReadRequest(sleepBase - 1_000L, sleepBase + 4 * 3_600_000L))
        val sleepNight = SleepStages.of(sleepPoints)
        val signalsPort = DatabaseSportRecognitionSignalsReadPort(context)
        val signals = signalsPort.read(SportRecognitionSignalsRequest(base, base + 120_000L))
        val vector = SportRecognizer.vector(context, base, base + 120_000L, emptyList())
        assertNotNull("synthetic fixture must produce a sport vector", vector)
        val loaded = SportRecognition.Learner()
        SportRecognition.load(File(context.noBackupFilesDir, "sport_model_v5.bin").toPath(), loaded)
        val match = loaded.match("parity-held-out", null, null, referenceVector(0.01))
        assertTrue("learned references must yield a candidate", match.candidates.isNotEmpty())
        return Snapshot(
            observations = observations,
            points = points,
            fitHistory = fitHistory,
            fitHistoryTyped = fitHistoryTyped,
            fitLatest = fitLatest,
            sleepPoints = sleepPoints,
            sleepSegments = SleepStages.segments(sleepNight.events),
            sleepDurations = SleepStages.durationsMs(sleepNight),
            resting = resting,
            signals = signals,
            sportFeatures = featureSnapshot(vector!!),
            model = modelSnapshot(context),
            modelMatch = matchSnapshot(match)
        )
    }

    private class DiskPrefsContext(
        base: Context,
        private val root: File,
        val prefsPrefix: String,
    ) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val names = LinkedHashSet<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val diskName = "${prefsPrefix}_$name"
            synchronized(names) { names += diskName }
            return baseContext.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun clearPersistentPrefs() {
            val base = baseContext
            val namesSnapshot = synchronized(names) { names.toList() }
            for (diskName in namesSnapshot) {
                base.getSharedPreferences(diskName, Context.MODE_PRIVATE).edit().clear().commit()
                File(base.applicationInfo.dataDir, "shared_prefs/$diskName.xml").delete()
            }
        }
    }

    private fun putPrefs(
        context: Context,
        store: String,
        block: SharedPreferences.Editor.() -> Unit,
    ) {
        check(context.getSharedPreferences(store, Context.MODE_PRIVATE).edit().apply(block).commit())
    }

    private fun seedPortableConfiguration(context: Context) {
        putPrefs(context, "local_personal_profile") {
            putString("display_name", "Parity Profil")
            putString("gender", "unspecified")
            putString("birth_date", "1990-05-17")
            putString("height_cm", "178")
            putString("weight_kg", "74")
            putString("step_goal", "12345")
            putString("wrist", "left")
            putString("units", "metric")
            putString("sleep_goal_hours", "8")
            putString("resting_hr", "54")
            putString("profile_note", "config parity")
            putBoolean("fit_parser_fields_store", true)
            putBoolean("fit_originals_keep", true)
            putBoolean("place_names_enabled", true)
            putInt("rollup_raw_days", 14)
            putInt("rollup_hour_days", 60)
            putInt("rollup_3h_days", 365)
            putInt("sleep_diagram_retention_days", 90)
            putInt("aggregation_859_raw_days", 30)
            putBoolean("aggregation_859_initialized", true)
            putBoolean("aggregation_859_5m_enabled", true)
            putInt("aggregation_859_5m_days", 7)
            putInt("diagnostic_event_days", 21)
            putBoolean("energy_level_enabled", true)
            putBoolean("energy_goal_enabled", true)
            putInt("energy_target_deficit_kcal", 350)
            putString("energy_activity_level", "moderate")
            putBoolean("energy_auto_calibration", true)
            putString("energy_intake_kcal", "2200")
            putString("energy_formula_parameter", "balanced")
            putInt("history_refresh_new_data_min", 5)
            putInt("history_refresh_idle_min", 15)
        }
        putPrefs(context, "app_appearance") {
            putString("theme", "dark")
            putString("language", "de")
        }
        putPrefs(context, "activity_detection") {
            putInt("rest_below", 48)
            putInt("sport_above", 135)
            putInt("window_minutes", 30)
            putBoolean("detect_when_app_not_visible", true)
        }
        putPrefs(context, "recording_settings") { putBoolean("auto_start_on_app_launch", true) }
        putPrefs(context, "dashboard_display") { putString("layout_v1", "custom-layout-token") }
        putPrefs(context, "history_charts") {
            putString("history_layout_v1", "history-layout-token")
            putBoolean("expanded_hr_zone", true)
        }
        putPrefs(context, "activity_types") { putString("band:1", "Laufen") }
        putPrefs(context, "activity_hidden") { putBoolean("gps:7", true) }
        putPrefs(context, "activity_saved") { putString("band:2", "saved-filter") }
        putPrefs(context, "activity_places_v2") { putString("band:3", "home-place") }
        putPrefs(context, "activity_multi_profile") { putStringSet("band:4", setOf("alpha", "beta")) }
        putPrefs(context, "activity_groups") { putBoolean("group_a", true) }
        putPrefs(context, "analysis_groups") { putBoolean("analysis_b", true) }
        putPrefs(context, "device_groups") { putBoolean("device_c", true) }
        putPrefs(context, "position_tracking") {
            putBoolean("enabled", true)
            putString("active_session", "device-local-marker") // excluded: must not be restored/exported
        }
        putPrefs(context, "sport_recognition") { putBoolean("learning_enabled", true) }
        putPrefs(context, "daily_backup") {
            putBoolean("enabled", true)
            putString("tree_uri", "content://de.pulselibre.test/tree/parity")
            putInt("hour", 3)
            putInt("minute", 30)
            putString("mode", DailyBackupPolicy.Mode.CONTINUOUS.name)
            putInt("keep_count", 14)
            putString("last_error_code", "device-local-error") // excluded from backup/export
        }
    }

    private fun exportSettings(context: Context): List<String> {
        val lines = ArrayList<String>()
        AppSettingsBackup.export(context) { lines += it }
        return lines
    }

    @Test fun pocketConfigurationParityUsesRealDiskBackedPrefsAndKeepsExcludedDeviceState() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val token = "paritycfg_${System.nanoTime()}"
        val sourceRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-cfg-source-").toFile()
        val targetRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-cfg-target-").toFile()
        val source = DiskPrefsContext(baseContext, sourceRoot, "${token}_src")
        val target = DiskPrefsContext(baseContext, targetRoot, "${token}_tgt")
        try {
            seedPortableConfiguration(source)
            CirqaDatabase(source).use { db ->
                assertTrue(db.insertLine(liveLine(6, base, mapOf("bpm" to 71))))
                assertTrue(db.insertLine(liveLine(7, base, mapOf("steps" to 100))))
            }
            val beforeLines = exportSettings(source)
            assertTrue("all seeded portable stores must be exported", beforeLines.size >= 35)
            assertEquals("excluded device marker is never exported",
                null, beforeLines.firstOrNull { it.contains("device-local") })

            // Target has stale portable values and a device-local excluded marker that must survive restore.
            seedPortableConfiguration(target)
            putPrefs(target, "position_tracking") {
                putBoolean("enabled", false)
                putBoolean("bg_location_asked", true)
                putString("active_session", "target-local-only")
            }
            putPrefs(target, "daily_backup") {
                putString("last_error_code", "target-local-error")
                putInt("hour", 1)
            }

            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals("backup version includes configuration/model/generic provenance", BACKUP_VERSION, plan.version)
                DatabaseBackup.restore(target, plan)
            }
            assertEquals("configuration parity is exact", beforeLines, exportSettings(target))
            assertEquals("restored data event parity", 2L, CirqaDatabase(target).use { it.eventCount() })
            assertEquals("target-excluded device-local prompt marker survives settings restore", true,
                target.getSharedPreferences("position_tracking", Context.MODE_PRIVATE).getBoolean("bg_location_asked", false))
            assertNull("excluded active tracking session is cleared by existing PositionTrackBackup.restore",
                target.getSharedPreferences("position_tracking", Context.MODE_PRIVATE).getString("active_session", null))
            assertEquals("target-excluded backup diagnostic survives settings restore", "target-local-error",
                target.getSharedPreferences("daily_backup", Context.MODE_PRIVATE).getString("last_error_code", null))

            // Real persistent backing: XML file exists with committed values, and a fresh context wrapper sees them.
            val prefsFile = File(baseContext.applicationInfo.dataDir,
                "shared_prefs/${target.prefsPrefix}_local_personal_profile.xml")
            assertTrue("real disk SharedPreferences file must exist after restore", prefsFile.isFile)
            assertTrue("committed config value must be physically persisted", prefsFile.readText().contains("Parity Profil"))
            val fresh = DiskPrefsContext(baseContext, targetRoot, target.prefsPrefix)
            assertEquals("fresh context wrapper reads restored configuration from disk", beforeLines, exportSettings(fresh))
        } finally {
            source.clearPersistentPrefs()
            target.clearPersistentPrefs()
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    @Test fun virtualDevicesBackupRestorePreservesBothIdentitiesConfigurationAndFreshInstances() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val token = "parityvirtual_${System.nanoTime()}"
        val sourceRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-virtual-src-").toFile()
        val targetRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-virtual-tgt-").toFile()
        val source = DiskPrefsContext(baseContext, sourceRoot, "${token}_src")
        val target = DiskPrefsContext(baseContext, targetRoot, "${token}_tgt")
        try {
            seedPortableConfiguration(source)
            // Generate canonical observations for two synthetic devices through the common adapter contract.
            val clock = VirtualClock(VirtualWearableAdapter.BASE_MS)
            val adapter = VirtualWearableAdapter(clock = clock)
            val alpha = adapter.openSession(de.pulselibre.wearable.core.WearableIdentity(VirtualWearableAdapter.ALPHA_ID)) as VirtualWearableSession
            val beta = adapter.openSession(de.pulselibre.wearable.core.WearableIdentity(VirtualWearableAdapter.BETA_ID)) as VirtualWearableSession
            val alphaEvents = ArrayList<WearableEvent>()
            val betaEvents = ArrayList<WearableEvent>()
            val alphaListener = WearableEventListener { alphaEvents += it }
            val betaListener = WearableEventListener { betaEvents += it }
            alpha.startCollection(WearableCollectionMode.FULL_RECORDING, alphaListener)
            beta.startCollection(WearableCollectionMode.FULL_RECORDING, betaListener)
            clock.advance(100)
            assertTrue(alpha.emitLive("heart_rate", WearableValue.Integer(72), "bpm"))
            assertTrue(alpha.emitLive("steps", WearableValue.Integer(120), "count"))
            assertTrue(beta.emitLive("heart_rate", WearableValue.Integer(85), "bpm"))
            assertTrue(beta.emitLive("speed", WearableValue.Scalar(3.5), "m/s"))
            alpha.syncHistory(WearableSyncReason.MANUAL, alphaListener)
            alpha.pumpHistory()
            beta.syncHistory(WearableSyncReason.MANUAL, betaListener)
            beta.pumpHistory()
            val records = (alphaEvents + betaEvents).filterIsInstance<WearableEvent.Measurement>()
                .mapNotNull { it.observation.toCanonicalObservationRecord() }
            assertEquals(23, records.size)
            val initialImport = DatabaseCanonicalObservationStore(source).use { it.appendAtomic(records) }
            assertTrue(initialImport.committed)
            assertEquals(23, initialImport.persistedCount)
            val start = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS - 1_000L)
            val end = Instant.ofEpochMilli(VirtualWearableAdapter.BASE_MS + 4 * 3_600_000L)
            val query = HistoricalObservationQuery(start, end, limit = 5_000)
            val sourceRepository = HistoricalObservationRepository(source)
            val beforeObservations = sourceRepository.read(query).observations
            assertEquals(23, beforeObservations.size)
            assertEquals(setOf(VirtualWearableAdapter.ALPHA_ID, VirtualWearableAdapter.BETA_ID),
                beforeObservations.map { it.deviceId }.toSet())
            assertTrue(beforeObservations.all {
                it.source == HistoricalObservationSource.GENERIC && it.provenance == null &&
                    it.genericProvenance != null &&
                    it.genericProvenance!!.vendor == "virtual-synthetic" &&
                    it.genericProvenance!!.protocol == "virtual-synthetic-protocol" &&
                    it.genericProvenance!!.decoderVersion == "virtual-1" &&
                    it.genericProvenance!!.qualityCode == "UNATTESTED" &&
                    it.genericProvenance!!.timeBasis == "SYNTHETIC_CLOCK" &&
                    it.genericProvenance!!.schemaVersion == 1 &&
                    it.qualityKind == HistoricalObservationQuality.UNKNOWN
            })
            val beforeSettings = exportSettings(source)
            val window = SportRecognitionSignalsRequest(VirtualWearableAdapter.BASE_MS, VirtualWearableAdapter.BASE_MS + 60_000L)
            val beforeAlphaSignals = HistoricalObservationSportSignalsReadPort(sourceRepository, de.pulselibre.activities.SportSignalDeviceSelection.Single(VirtualWearableAdapter.ALPHA_ID)).read(window)
            val beforeBetaSignals = HistoricalObservationSportSignalsReadPort(sourceRepository, de.pulselibre.activities.SportSignalDeviceSelection.Single(VirtualWearableAdapter.BETA_ID)).read(window)
            assertEquals(7, beforeAlphaSignals.heartRate.size)
            assertEquals(5, beforeBetaSignals.speed.size)

            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                DatabaseBackup.restore(target, plan)
            }

            // Fresh context, database helper, repository and port instances in the same instrumentation process.
            // This is NOT a real OS process restart (in-memory statics/process state are not reset here).
            val restarted = DiskPrefsContext(baseContext, targetRoot, target.prefsPrefix)
            val restoredRepository = HistoricalObservationRepository(restarted)
            val afterObservations = restoredRepository.read(query).observations
            assertEquals("all virtual device rows survive backup/restore exactly", beforeObservations, afterObservations)
            assertEquals("23".toLong(), restoredRepository.count(HistoricalObservationCountQuery(start, end)))
            assertEquals("configuration parity is exact", beforeSettings, exportSettings(restarted))
            val afterAlphaSignals = HistoricalObservationSportSignalsReadPort(restoredRepository, de.pulselibre.activities.SportSignalDeviceSelection.Single(VirtualWearableAdapter.ALPHA_ID)).read(window)
            val afterBetaSignals = HistoricalObservationSportSignalsReadPort(restoredRepository, de.pulselibre.activities.SportSignalDeviceSelection.Single(VirtualWearableAdapter.BETA_ID)).read(window)
            assertEquals(beforeAlphaSignals, afterAlphaSignals)
            assertEquals(beforeBetaSignals, afterBetaSignals)
            val repeated = DatabaseCanonicalObservationStore(restarted).use { it.appendAtomic(records) }
            assertTrue(repeated.committed)
            assertEquals("idempotent re-import after fresh instances sees existing rows", 0, repeated.persistedCount)
            assertEquals(23, repeated.identicalDuplicateCount)
            val conflicting = records.first().copy(value = records.first().value + 1.0)
            val conflictImport = DatabaseCanonicalObservationStore(restarted).use { it.appendAtomic(listOf(conflicting)) }
            assertFalse(conflictImport.committed)
            assertEquals(0, conflictImport.persistedCount)
            assertEquals(1, conflictImport.conflictCount)
            assertEquals(0, conflictImport.insertedCount)
            assertEquals(0, conflictImport.rolledBackCount)
            assertTrue(conflictImport.outcomes.single() is CanonicalObservationWriteOutcome.IdentityConflict)
            assertEquals("conflicting re-import did not overwrite restored value", beforeObservations,
                HistoricalObservationRepository(restarted).read(query).observations)

            // Supported vs unsupported: canonical rows/unit/time, generic provenance and settings are restored; FIT
            // provenance stays absent for generic rows and no FIT metadata is invented.
            assertTrue("restored generic rows keep generic provenance and never become FIT",
                afterObservations.none { it.provenance != null || it.source != HistoricalObservationSource.GENERIC })
            assertTrue("generic provenance is exact after restore", afterObservations.all {
                it.genericProvenance != null &&
                    it.genericProvenance!!.vendor == "virtual-synthetic" &&
                    it.genericProvenance!!.protocol == "virtual-synthetic-protocol" &&
                    it.genericProvenance!!.sourceKind in setOf(
                        GenericObservationSourceKind.LIVE, GenericObservationSourceKind.HISTORY
                    )
            })
            assertNull(afterObservations.firstOrNull { it.metric == "sleep_level" }?.provenance)
        } finally {
            source.clearPersistentPrefs()
            target.clearPersistentPrefs()
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    private fun isolatedRoot(prefix: String): File = Files.createTempDirectory(
        ApplicationProvider.getApplicationContext<Context>().cacheDir.toPath(), prefix
    ).toFile()

    private fun versionThreeModelFile(source: Context): File {
        val learner = SportRecognition.Learner()
        for (i in 0 until 3) learner.confirm("old-v3-$i", 2, referenceVector(i * 0.03))
        val model = File(source.noBackupFilesDir, "sport_model_v5.bin")
        model.parentFile?.mkdirs()
        SportRecognition.save(model.toPath(), learner)
        val bytes = model.readBytes()
        // Header: magic int, version int big-endian; keep all v3-compatible vector/reliability fields.
        bytes[4] = 0; bytes[5] = 0; bytes[6] = 0; bytes[7] = 3
        model.writeBytes(bytes)
        return model
    }

    @Test fun olderDiskModelIsNormalizedByBackupAndRestoredAsCurrentModel() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = isolatedRoot("parity-old-model-src-")
        val targetRoot = isolatedRoot("parity-old-model-tgt-")
        val source = IsolatedContext(baseContext, sourceRoot)
        val target = IsolatedContext(baseContext, targetRoot)
        try {
            SportRecognizer.restoreModelBytes(source, null) // clear process-global learner before isolated backup
            versionThreeModelFile(source)
            CirqaDatabase(source).use { assertTrue(it.insertLine(liveLine(6, base, mapOf("bpm" to 70)))) }
            val beforeModel = modelSnapshot(source)
            assertEquals(3, beforeModel.size)

            val archive = ByteArrayOutputStream()
            val report = DatabaseBackup.write(source, archive)
            assertTrue("older model must be exported in current wire version", report.sportModelBytes > 0)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertTrue(plan.sportModelBytes > 0)
                DatabaseBackup.restore(target, plan)
            }
            assertEquals("model references/features survive older-version normalization", beforeModel, modelSnapshot(target))
            val targetBytes = File(target.noBackupFilesDir, "sport_model_v5.bin").readBytes()
            assertEquals("restored model uses current version header", 5,
                (targetBytes[4].toInt() shl 24) or (targetBytes[5].toInt() shl 16) or
                    (targetBytes[6].toInt() shl 8) or targetBytes[7].toInt())
        } finally {
            SportRecognizer.restoreModelBytes(source, null)
            SportRecognizer.restoreModelBytes(target, null)
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    @Test fun missingModelClearsStaleTargetAndDamagedModelFailsBackup() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = isolatedRoot("parity-model-src-")
        val targetRoot = isolatedRoot("parity-model-tgt-")
        val source = IsolatedContext(baseContext, sourceRoot)
        val target = IsolatedContext(baseContext, targetRoot)
        try {
            SportRecognizer.restoreModelBytes(source, null)
            // Missing model: backup carries the explicit absent marker; restore removes a stale target model.
            SportRecognizer.restoreModelBytes(target, null)
            val stale = SportRecognition.Learner()
            stale.confirm("stale-target", 2, referenceVector(0.0))
            val targetModel = File(target.noBackupFilesDir, "sport_model_v5.bin")
            targetModel.parentFile?.mkdirs()
            SportRecognition.save(targetModel.toPath(), stale)
            CirqaDatabase(source).use { assertTrue(it.insertLine(liveLine(6, base, mapOf("bpm" to 70)))) }
            val missingArchive = ByteArrayOutputStream()
            val missingReport = DatabaseBackup.write(source, missingArchive)
            assertEquals("missing model yields zero model bytes", 0L, missingReport.sportModelBytes)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(missingArchive.toByteArray())).use { plan ->
                assertEquals(0L, plan.sportModelBytes)
                DatabaseBackup.restore(target, plan)
            }
            assertTrue("absent model marker removes stale target model file", !targetModel.exists())
            assertEquals("restored missing model has no references", 0, SportRecognizer.referenceCount(target))

            // Damaged model file: export validation fails the backup instead of silently treating it as empty.
            SportRecognizer.restoreModelBytes(source, null)
            val damaged = File(source.noBackupFilesDir, "sport_model_v5.bin")
            damaged.parentFile?.mkdirs()
            damaged.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7))
            var failed = false
            try {
                DatabaseBackup.write(source, ByteArrayOutputStream())
            } catch (_: Exception) {
                failed = true
            }
            assertTrue("damaged persisted sport model must reject the backup", failed)
            assertEquals("damaged source model remains untouched", 7L, damaged.length())
        } finally {
            SportRecognizer.restoreModelBytes(source, null)
            SportRecognizer.restoreModelBytes(target, null)
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    @Test fun backupRestoresCanonicalSnapshotsAnalysesAndLearnedReferences() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-source-").toFile()
        val targetRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "parity-target-").toFile()
        val source = IsolatedContext(baseContext, sourceRoot)
        val target = IsolatedContext(baseContext, targetRoot)
        try {
            seed(source)
            val before = capture(source)
            assertEquals("FIT day value must win over later live resting pulse", 60.0, before.resting.picks.single().value, 0.0)
            assertEquals(0, before.resting.liveDays)
            assertTrue(before.model.isNotEmpty())
            assertEquals(3, before.model.size)
            assertNotNull(before.fitLatest)
            assertEquals("typed rows preserve the reduced chart rows for unique FIT source data",
                before.fitHistory.rows, before.fitHistoryTyped.rows)
            assertEquals(2, before.fitHistoryTyped.observations.size)
            assertTrue(before.fitHistoryTyped.observations.all { it.deviceId == "parity-band" })
            assertTrue(before.fitHistoryTyped.observations.all { it.sampleId.isNotBlank() })
            assertTrue(before.fitHistoryTyped.observations.all { it.provenance?.sourceFileSha256 == sourceSha })
            assertTrue(before.fitHistoryTyped.observations.all { it.provenance?.quality == "PROFILE_VALID" })
            assertTrue(before.fitHistoryTyped.observations.all { it.provenance?.decoderVersion == FitHistoricalObservations.DECODER_VERSION })
            assertEquals(FitHistoryWindowCompleteness.COMPLETE_UNPINNED, before.fitHistoryTyped.completeness)
            assertTrue(before.sleepSegments.isNotEmpty())
            assertNotNull(before.sportFeatures[Feature.STEP_RATE])
            assertTrue(before.signals.steps.size >= 5)

            val archive = ByteArrayOutputStream()
            val report = DatabaseBackup.write(source, archive)
            assertTrue("sport model must be included in the backup", report.sportModelBytes > 0)

            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                assertTrue(plan.sportModelBytes > 0)
                DatabaseBackup.restore(target, plan)
            }
            val after = capture(target)

            assertEquals(before, after)
            assertTrue("learning setting must survive backup", SportRecognizer.isEnabled(target))
        } finally {
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }
}
