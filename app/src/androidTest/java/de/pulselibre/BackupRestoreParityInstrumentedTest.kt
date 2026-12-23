package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportRecognition.Feature
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
            assertTrue(before.sleepSegments.isNotEmpty())
            assertNotNull(before.sportFeatures[Feature.STEP_RATE])
            assertTrue(before.signals.steps.size >= 5)

            val archive = ByteArrayOutputStream()
            val report = DatabaseBackup.write(source, archive)
            assertTrue("sport model must be included in the backup", report.sportModelBytes > 0)

            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals(20, plan.version)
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
