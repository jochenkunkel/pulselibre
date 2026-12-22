package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

/** #334: FIT history appears in its own card with its own time basis and never mixes with live readings. */
@RunWith(AndroidJUnit4::class)
class FitHistoryViewTest {
    private fun observation(
        sha: String,
        id: String,
        timestamp: Long,
        value: Double,
        ordinal: Int,
        metric: FitHistoricalObservations.Metric = FitHistoricalObservations.Metric.HEART_RATE,
        globalMessageNumber: Int = 20,
        timestampOrigin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
    ) =
        FitHistoricalObservations.Observation(
            metric = metric, timestampEpochMillis = timestamp, value = value,
            unit = metric.unit, sourceFileSha256 = sha, recordOrdinal = ordinal, globalMessageNumber = globalMessageNumber, fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID, idempotencyKey = id,
            duplicateFingerprint = "fingerprint-$id", timestampOrigin = timestampOrigin)

    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun texts(view: View): List<String> =
        (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()

    @Test fun readerReturnsOnlyWindowedFitPointsAndAvailability() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-history-reader-").toFile()
        val context = isolatedContext(base, root)
        val sha = "b".repeat(64)
        try {
            assertFalse(FitHistoryReader(context).read(Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000)).available)
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 128, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(observation(sha, "a", 1_000, 70.0, 1), observation(sha, "b", 2_000, 72.0, 2),
                        observation(sha, "c", 9_000, 75.0, 3)),
                    deviceKey = "history-test-device")
            }
            val window = FitHistoryReader(context).read(Instant.ofEpochMilli(1_000), Instant.ofEpochMilli(3_000))
            assertTrue(window.available)
            assertFalse(window.truncated)
            assertEquals(listOf(1_000L, 2_000L), window.points.map { it.receivedAt.toEpochMilli() }) // half-open window
            assertEquals(listOf(70, 72), window.points.map { it.value })
            assertEquals(Instant.ofEpochMilli(9_000), window.newest)
            val reader = FitHistoryReader(context)
            assertEquals(Instant.ofEpochMilli(9_000), reader.latestMeasuredAt(Instant.ofEpochMilli(20_000)))
            assertEquals(Instant.ofEpochMilli(2_000), reader.latestMeasuredAt(Instant.ofEpochMilli(8_000)))
            assertEquals(null, reader.latestMeasuredAt(Instant.ofEpochMilli(500)))
        } finally { root.deleteRecursively() }
    }

    /** #477: after a product download only the active-generation tables are filled; the legacy provenance table is empty. */
    @Test fun availabilityAndLatestWorkWhenOnlyTheActiveGenerationHoldsTheImport() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-history-generation-only-").toFile()
        val context = isolatedContext(base, root)
        val sha = "c".repeat(64)
        try {
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 128, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(observation(sha, "a", 1_000, 70.0, 1), observation(sha, "b", 5_000, 75.0, 2)),
                    deviceKey = "history-test-device")
                db.writableDatabase.execSQL("DELETE FROM fit_observation_provenance") // reproduce the S10 state
            }
            val reader = FitHistoryReader(context)
            val window = reader.read(Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000))
            assertEquals(listOf(70, 75), window.points.map { it.value })
            assertTrue("the FIT card must be offered", window.available)
            assertEquals(Instant.ofEpochMilli(5_000), reader.latestMeasuredAt(Instant.ofEpochMilli(20_000)))
            // An empty window still reports the newest band measurement, so the card can explain itself.
            val empty = reader.read(Instant.ofEpochMilli(6_000), Instant.ofEpochMilli(9_000))
            assertTrue(empty.points.isEmpty())
            assertTrue(empty.available)
            assertEquals(Instant.ofEpochMilli(5_000), empty.newest)
        } finally { root.deleteRecursively() }
    }

    @Test fun latestMeasuredAtIgnoresLaterUnattributedObservations() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-history-latest-source-").toFile()
        val context = isolatedContext(base, root)
        val sha = "d".repeat(64)
        try {
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 128, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 20_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(observation(sha, "fit-heart-rate", 9_000, 75.0, 1)),
                    deviceKey = "latest-source-device"
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("latest-source-device", "heart_rate", 19_000L, 82.0, "bpm", "unattributed-later")
                )
            }

            val repository = HistoricalObservationRepository(context)
            assertEquals("unattributed-later", repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "latest-source-device"
            ))?.sampleId)
            assertEquals("unattributed-later", repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "latest-source-device",
                source = HistoricalObservationSource.UNATTRIBUTED
            ))?.sampleId)
            assertEquals("fit-heart-rate", repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "latest-source-device",
                source = HistoricalObservationSource.FIT
            ))?.sampleId)
            assertEquals(Instant.ofEpochMilli(9_000), FitHistoryReader(context).latestMeasuredAt(
                Instant.ofEpochMilli(20_000)
            ))
            assertEquals(Instant.ofEpochMilli(9_000), FitHistoryReader(context).read(
                BandSeries.HEART_RATE, Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000)
            ).newest)
            val summary = CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refreshForRead()
                FitHistoryReader(context).summary(unified, Instant.ofEpochMilli(0), Instant.ofEpochMilli(10_000))
            }
            assertEquals(Instant.ofEpochMilli(9_000), summary.newest)
            assertEquals(Instant.ofEpochMilli(9_000), FitHistoryReader(context).latestMeasuredAt(
                Instant.ofEpochMilli(9_000)
            ))
            assertEquals(null, FitHistoryReader(context).latestMeasuredAt(Instant.ofEpochMilli(8_999)))
        } finally { root.deleteRecursively() }
    }

    @Test fun dailyFreshnessUsesLatestActiveFitAcrossMetricsAndHonorsInclusiveCutoff() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "daily-freshness-latest-").toFile()
        val context = isolatedContext(base, root)
        val sha = "e".repeat(64)
        try {
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 128, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 12_000, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        observation(sha, "daily-stress", 10_000, 40.0, 1,
                            FitHistoricalObservations.Metric.STRESS, globalMessageNumber = 55),
                        observation(sha, "daily-spo2", 9_000, 97.0, 2,
                            FitHistoricalObservations.Metric.SPO2, globalMessageNumber = 55),
                        observation(sha, "daily-respiration", 11_000, 15.0, 3,
                            FitHistoricalObservations.Metric.RESPIRATION, globalMessageNumber = 55)
                    ),
                    deviceKey = "daily-freshness-test-device"
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("daily-freshness-test-device", "stress", 10_500L, 80.0, "device_scale", "unattributed-stress")
                )
                db.writableDatabase.execSQL("DELETE FROM fit_observation_provenance")
            }

            assertEquals(10_000L, DailyHistoryFreshness.latest(context, now = 10_500L))
            assertEquals(11_000L, DailyHistoryFreshness.latest(context, now = 11_000L))
        } finally { root.deleteRecursively() }
    }

    @Test fun nightOxygenFitQueryMatchesProjectionDuplicateAndSourceRules() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "night-oxygen-fit-query-").toFile()
        val context = isolatedContext(base, root)
        val sourceA = "a".repeat(64)
        val sourceB = "b".repeat(64)
        val now = Instant.parse("2026-12-20T12:00:00Z")
        val zone = ZoneId.of("UTC")
        val metric = FitHistoricalObservations.Metric.SPO2
        try {
            fun obs(source: String, id: String, at: Long, value: Double, ordinal: Int,
                    origin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT) =
                observation(source, id, at, value, ordinal, metric, globalMessageNumber = 55, timestampOrigin = origin)

            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sourceA, fileBytes = 128, relativePath = "verified_fit/$sourceA.fit",
                    validatedAtEpochMillis = now.toEpochMilli(), decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(sourceA, "a-duplicate", now.minusSeconds(11 * 3_600L).toEpochMilli(), 97.0, 1),
                        obs(sourceA, "a-unknown", now.minusSeconds(9 * 3_600L).toEpochMilli(), 95.0, 2,
                            FitHistoricalObservations.TimestampOrigin.UNKNOWN)
                    ), deviceKey = "night-oxygen-device")
                db.commitFitFile(
                    sourceSha256 = sourceB, fileBytes = 128, relativePath = "verified_fit/$sourceB.fit",
                    validatedAtEpochMillis = now.toEpochMilli(), decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(sourceB, "b-duplicate", now.minusSeconds(11 * 3_600L).toEpochMilli(), 97.0, 1),
                        obs(sourceB, "b-unique", now.minusSeconds(10 * 3_600L).toEpochMilli(), 96.0, 2),
                        obs(sourceB, "b-unknown", now.minusSeconds(9 * 3_600L).toEpochMilli(), 95.0, 3,
                            FitHistoricalObservations.TimestampOrigin.UNKNOWN)
                    ), deviceKey = "night-oxygen-device")
                // Unattributed legacy rows are part of the import origin, never the band's FIT series.
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("night-oxygen-device", "spo2", now.minusSeconds(8 * 3_600L).toEpochMilli(), 99.0, "%", "legacy-spo2")
                )
            }

            val (start, end) = NightOxygenReader(context).lastNightWindow(now, zone)
            val projection = CirqaDatabase(context).use { db ->
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refreshForRead()
                unified.points(MeasurementOrigin.BAND, "spo2", start.toEpochMilli(), end.toEpochMilli())
                    .map { row -> NocturnalOxygen.Sample(Instant.ofEpochMilli(row.measuredAtMs), row.value.toInt()) }
            }
            assertEquals(projection, NightOxygenReader(context).read(now, zone).samples)
            assertEquals(1, projection.count { it.percent == 97 }) // duplicate FIT source uses one display winner
            assertEquals(2, projection.count { it.percent == 95 }) // unknown-time rows are deliberately not deduped
            assertFalse(projection.any { it.percent == 99 }) // unattributed import is not a band FIT sample
        } finally { root.deleteRecursively() }
    }

    @Test fun nightStatsRepositoryReadMatchesActiveBandProjectionAcrossMetrics() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "night-stats-query-port-").toFile()
        val context = isolatedContext(base, root)
        val sourceA = "a".repeat(64)
        val sourceB = "b".repeat(64)
        val start = Instant.parse("2026-12-20T00:00:00Z").toEpochMilli()
        val end = start + 8 * 3_600_000L
        fun at(hours: Int) = start + hours * 3_600_000L
        fun obs(source: String, id: String, metric: FitHistoricalObservations.Metric, timestamp: Long, value: Double,
                ordinal: Int, origin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT) =
            observation(source, id, timestamp, value, ordinal, metric, globalMessageNumber = 55, timestampOrigin = origin)

        try {
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sourceA, fileBytes = 128, relativePath = "verified_fit/$sourceA.fit",
                    validatedAtEpochMillis = end, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(sourceA, "a-hr", FitHistoricalObservations.Metric.HEART_RATE, at(1), 60.0, 1),
                        obs(sourceA, "a-o2", FitHistoricalObservations.Metric.SPO2, at(1), 95.0, 2),
                        obs(sourceA, "a-resp", FitHistoricalObservations.Metric.RESPIRATION, at(1), 14.0, 3),
                        obs(sourceA, "a-hrv", FitHistoricalObservations.Metric.HRV_LAST_NIGHT_AVERAGE, at(7), 50.0, 4),
                        obs(sourceA, "a-skin", FitHistoricalObservations.Metric.SKIN_TEMPERATURE_DEVIATION, at(7), -0.5, 5),
                        obs(sourceA, "a-unknown-resp", FitHistoricalObservations.Metric.RESPIRATION, at(3), 16.0, 6,
                            FitHistoricalObservations.TimestampOrigin.UNKNOWN)
                    ), deviceKey = "night-stats-device")
                db.commitFitFile(
                    sourceSha256 = sourceB, fileBytes = 128, relativePath = "verified_fit/$sourceB.fit",
                    validatedAtEpochMillis = end, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(sourceB, "b-hr", FitHistoricalObservations.Metric.HEART_RATE, at(1), 60.0, 1),
                        obs(sourceB, "b-hr-unique", FitHistoricalObservations.Metric.HEART_RATE, at(2), 62.0, 2),
                        obs(sourceB, "b-o2", FitHistoricalObservations.Metric.SPO2, at(1), 95.0, 3),
                        obs(sourceB, "b-o2-unique", FitHistoricalObservations.Metric.SPO2, at(2), 96.0, 4),
                        obs(sourceB, "b-resp", FitHistoricalObservations.Metric.RESPIRATION, at(1), 14.0, 5),
                        obs(sourceB, "b-resp-unique", FitHistoricalObservations.Metric.RESPIRATION, at(2), 15.0, 6),
                        obs(sourceB, "b-hrv", FitHistoricalObservations.Metric.HRV_LAST_NIGHT_AVERAGE, at(7), 50.0, 7),
                        obs(sourceB, "b-skin", FitHistoricalObservations.Metric.SKIN_TEMPERATURE_DEVIATION, at(7), -0.5, 8),
                        obs(sourceB, "b-unknown-resp", FitHistoricalObservations.Metric.RESPIRATION, at(3), 16.0, 9,
                            FitHistoricalObservations.TimestampOrigin.UNKNOWN),
                        obs(sourceB, "unrelated-stress", FitHistoricalObservations.Metric.STRESS, at(4), 80.0, 10)
                    ), deviceKey = "night-stats-device")
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("night-stats-device", "heart_rate", at(3), 220.0, "bpm", "unattributed-hr")
                )
            }
            val night = BandSleepAssessment.Night(
                startMs = start, endMs = end, score = null, quality = null, durationScore = null,
                deepScore = null, lightScore = null, remScore = null, awakeScore = null,
                awakenings = null, avgStress = null, restlessMoments = null
            )
            val expected = CirqaDatabase(context).use { db ->
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refreshForRead()
                fun series(metric: String) = unified.points(MeasurementOrigin.BAND, metric, start, end + NightStats.SUMMARY_GRACE_MS)
                    .map { it.measuredAtMs to it.value }
                NightStats.compute(start, end, series("heart_rate"), series("spo2"), series("respiration"),
                    series("hrv_last_night_average"), series("skin_temperature_deviation"))
            }
            assertEquals(expected, NightStats.read(context, listOf(night))[start])
        } finally { root.deleteRecursively() }
    }

    @Test fun hrvBandSummaryRepositoryReadMatchesActiveBandProjectionAtNewestRecordTime() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "hrv-summary-query-port-").toFile()
        val context = isolatedContext(base, root)
        val sourceA = "c".repeat(64)
        val sourceB = "d".repeat(64)
        val now = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()
        val oldSummary = now - 2 * 3_600_000L
        val latestValue = now - 3_600_000L
        fun hrvObservation(source: String, id: String, metric: String, timestamp: Long, value: Double, ordinal: Int) =
            observation(source, id, timestamp, value, ordinal, when (metric) {
                HrvBandSummary.LAST_NIGHT -> FitHistoricalObservations.Metric.HRV_LAST_NIGHT_AVERAGE
                HrvBandSummary.WEEKLY -> FitHistoricalObservations.Metric.HRV_WEEKLY_AVERAGE
                HrvBandSummary.STATUS -> FitHistoricalObservations.Metric.HRV_STATUS
                HrvBandSummary.BALANCED_LOWER -> FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_LOWER
                else -> FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_UPPER
            }).copy(duplicateFingerprint = "$metric-$timestamp")
        try {
            CirqaDatabase(context).use { db ->
                val oldRows = listOf(
                    hrvObservation(sourceA, "a-night", HrvBandSummary.LAST_NIGHT, oldSummary, 50.0, 1),
                    hrvObservation(sourceA, "a-weekly", HrvBandSummary.WEEKLY, oldSummary, 45.0, 2),
                    hrvObservation(sourceA, "a-status", HrvBandSummary.STATUS, oldSummary, 4.0, 3),
                    hrvObservation(sourceA, "a-lower", HrvBandSummary.BALANCED_LOWER, oldSummary, 30.0, 4),
                    hrvObservation(sourceA, "a-upper", HrvBandSummary.BALANCED_UPPER, oldSummary, 60.0, 5)
                )
                val duplicateRows = oldRows.mapIndexed { index, row ->
                    row.copy(sourceFileSha256 = sourceB, recordOrdinal = index + 10, idempotencyKey = "b-${index + 10}")
                }
                db.commitFitFile(
                    sourceSha256 = sourceA, fileBytes = 128, relativePath = "verified_fit/$sourceA.fit",
                    validatedAtEpochMillis = now, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = oldRows + listOf(
                        hrvObservation(sourceA, "a-newest", HrvBandSummary.LAST_NIGHT, latestValue, 51.0, 6)
                    ), deviceKey = "hrv-summary-device"
                )
                db.commitFitFile(
                    sourceSha256 = sourceB, fileBytes = 128, relativePath = "verified_fit/$sourceB.fit",
                    validatedAtEpochMillis = now, decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = duplicateRows, deviceKey = "hrv-summary-device"
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>("hrv-summary-device", HrvBandSummary.LAST_NIGHT, now, 99.0, "ms", "unattributed-hrv")
                )
            }
            val queryRows = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(now - HrvBandSummary.MAX_AGE_MS),
                endExclusive = Instant.ofEpochMilli(now + 1), limit = 5_000, metrics = HrvBandSummary.METRICS
            ))
            assertEquals(null, queryRows.next)
            assertEquals(setOf(HistoricalObservationSource.FIT, HistoricalObservationSource.UNATTRIBUTED),
                queryRows.observations.map { it.source }.toSet())
            assertTrue(queryRows.observations.any {
                it.sampleId == "unattributed-hrv" && it.source == HistoricalObservationSource.UNATTRIBUTED && it.value == 99.0
            })
            val expected = CirqaDatabase(context).use { db ->
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refreshForRead()
                HrvBandSummary.newest(unified.seriesRows(HrvBandSummary.METRICS, now - HrvBandSummary.MAX_AGE_MS, now + 1), now)
            }
            val actual = requireNotNull(HrvBandSummary.read(context, now))
            assertEquals(expected, actual)
            assertEquals(now, actual.measuredAtMs)
            assertEquals(99.0, actual.lastNightMs!!, 0.0)
            assertEquals(null, actual.weeklyMs)
        } finally { root.deleteRecursively() }
    }

    @Test fun liveAndBandHeartRateShareOneChart() {
        val context = ContextThemeWrapper(AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>()), androidx.appcompat.R.style.Theme_AppCompat)
        context.getSharedPreferences("history_charts", Context.MODE_PRIVATE).edit().clear().commit()
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val live = listOf(HistoryPoint(end.minusSeconds(600), 80))
        val fit = listOf(HistoryPoint(end.minusSeconds(7_200), 61), HistoryPoint(end.minusSeconds(7_140), 63))
        lateinit var view: HistoryOverviewView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, range.startAt(end), end, live, emptyList(), fit, true)
            }
            view.refreshSynchronously()
            val all = texts(view)
            // #763: no separate band and live heart-rate diagrams any more
            assertFalse(all.any { it == "Herzfrequenz · Band-Verlauf (FIT)" })
            assertEquals(1, all.count { it == "Herzfrequenz" })
            assertTrue(all.any { it.contains("Band-Werte zur Messzeit, Live-Werte zur Empfangszeit") })
            assertTrue(all.any { it.startsWith("3 Werte") })                 // one chart: 2 band + 1 live
        }
    }

    @Test fun fitCardSaysWhetherValuesAreAllDayHistoryOrActivity() {
        val context = ContextThemeWrapper(AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>()), androidx.appcompat.R.style.Theme_AppCompat)
        val end = Instant.parse("2026-11-17T12:00:00Z")
        val fit = listOf(HistoryPoint(end.minusSeconds(7_200), 141), HistoryPoint(end.minusSeconds(7_140), 143))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HistoryOverviewView(context) { range ->
                HistorySnapshot(range, range.startAt(end), end, emptyList(), emptyList(), fit, true,
                    fitKinds = mapOf(BandRecordKind.ACTIVITY to 2))
            }
            view.refreshSynchronously()
            val all = texts(view)
            assertTrue(all.toString(), all.any { it.contains("normale Tageshistorie 0") && it.contains("Aktivitätsaufzeichnungen 2") })
            assertTrue(all.toString(), all.any { it.contains("keine normale Tageshistorie gespeichert") })
        }
    }

    @Test fun cardIsHiddenWithoutFitDataAndHonestWhenWindowIsEmpty() {
        val context = ContextThemeWrapper(AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>()), androidx.appcompat.R.style.Theme_AppCompat)
        val end = Instant.parse("2026-11-17T12:00:00Z")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val none = HistoryOverviewView(context) { r -> HistorySnapshot(r, r.startAt(end), end, emptyList(), emptyList()) }
            none.refreshSynchronously()
            assertFalse(texts(none).any { it.contains("Band-Verlauf") })
            val empty = HistoryOverviewView(context) { r -> HistorySnapshot(r, r.startAt(end), end, emptyList(), emptyList(), emptyList(), true) }
            empty.refreshSynchronously()
            assertTrue(texts(empty).any { it == "Keine Band-Verlaufsdaten in diesem Zeitraum" })
        }
    }
}
