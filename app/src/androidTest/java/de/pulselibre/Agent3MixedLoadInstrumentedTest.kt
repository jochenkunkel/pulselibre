package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.Choreographer
import android.os.Debug
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.ChallengesActivity
import de.pulselibre.gamification.DatabaseGamificationReadPort
import de.pulselibre.gamification.GamificationController
import de.pulselibre.gamification.GamificationOutcome
import de.pulselibre.gamification.GamificationReadPort
import de.pulselibre.gamification.GamificationReadSpec
import de.pulselibre.gamification.GamificationSourceData
import de.pulselibre.gamification.GamificationStore
import de.pulselibre.gamification.StreakGoalSettings
import de.pulselibre.gamification.StreakMetric
import de.pulselibre.gamification.StreakSummaryView
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Agent 3 AP4 synthetic mixed-load benchmark (test-only; no production data or schema changes).
 *
 * Uses an isolated SQLite fixture with a persistent DashboardOverviewView in a host Activity, synthetic 10 Hz
 * recorder writes, parallel synthetic FIT history commit, a home streak card refresh, a trend/chart load, a step-goal
 * change, scrolling and foreground/background lifecycle cycles. Counters and timings are at public product/port
 * boundaries; SQLite statement callbacks are not available through the public API 35 SQLiteDatabase API.
 */
@RunWith(AndroidJUnit4::class)
class Agent3MixedLoadInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private class CountingGamificationReadPort(private val delegate: GamificationReadPort) : GamificationReadPort {
        @Volatile var calls = 0
        @Volatile var totalNs = 0L
        @Volatile var rows = 0

        fun reset() { calls = 0; totalNs = 0L; rows = 0 }

        override fun read(
            from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
        ): GamificationSourceData = readFor(GamificationReadSpec(from, to, zone, today, deviceToday))

        override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
            val started = System.nanoTime()
            val data = try { delegate.readFor(spec) } finally { totalNs += System.nanoTime() - started }
            calls++
            rows += data.activities.size + data.dailySteps.size + data.dailyActiveCalories.size +
                data.dailyActiveMinutes.size + data.dailyStepGoals.size + data.energyLevelTargets.size
            return data
        }
    }

    private class CountingTrendReadPort(private val delegate: TrendCardReadPort) : TrendCardReadPort {
        @Volatile var calls = 0
        @Volatile var totalNs = 0L
        @Volatile var rows = 0

        fun reset() { calls = 0; totalNs = 0L; rows = 0 }

        override fun read(request: TrendCardReadRequest): TrendCardReadResult {
            val started = System.nanoTime()
            val result = try { delegate.read(request) } finally { totalNs += System.nanoTime() - started }
            calls++
            rows += result.restingPulseRows.size + result.stepsRows.size + result.stepsWithTodayRows.size +
                result.stressRows.size + result.activeCalories.size + result.moderateMinutes.size +
                result.vigorousMinutes.size + result.stepGoals.size
            return result
        }
    }

    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val zone: ZoneId = ZoneId.systemDefault()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val tag = "AGENT3_MIXED_LOAD"

    private fun log(message: String) {
        android.util.Log.i(tag, message)
        println("$tag $message")
    }

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "agent3-mixed-$label-").toFile()
        val ctx = IsolatedContext(base, root, "agent3mixed-${System.nanoTime()}-${UUID.randomUUID()}")
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    private data class FixtureCounts(val events: Long, val observations: Long)

    private fun seedSyntheticData(ctx: IsolatedContext, now: Instant, days: Int = 365): FixtureCounts {
        val today = now.atZone(zone).toLocalDate()
        val dayStart = today.atStartOfDay(zone).toInstant()
        val elapsed = (now.toEpochMilli() - dayStart.toEpochMilli()).coerceAtLeast(120_000L)
        fun todayAt(fraction: Double): Instant = Instant.ofEpochMilli(dayStart.toEpochMilli() + (elapsed * fraction).toLong())
        val specs = listOf(
            Triple(6, "bpm", 70L), Triple(6, "resting_bpm", 58L),
            Triple(7, "steps", 13_000L), Triple(7, "goal", 12_000L),
            Triple(19, "spo2_percent", 97L), Triple(12, "rr_ms", 850L),
            Triple(13, "stress", 34L), Triple(20, "body_battery", 72L),
            Triple(21, "breaths_per_min", 15L), Triple(8, "total", 1_850L),
            Triple(8, "active", 640L), Triple(10, "moderate", 23L), Triple(10, "vigorous", 8L),
        )
        var eventIndex = 0L
        var observationIndex = 0L
        // Run the legacy historical-copy migration before inserting direct synthetic observations; otherwise the
        // next commitFitFile() verification would compare source=0 against the synthetic target count.
        CirqaDatabase(ctx).use { it.ensureHistoricalStoreCopied() }
        CirqaDatabase(ctx).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                for (offset in (days - 1).toLong() downTo 0L) {
                    val day = today.minusDays(offset)
                    val pastAt = day.atTime(10, 0).atZone(zone).toInstant()
                    for ((service, key, baseValue) in specs) {
                        if (offset == 0L) {
                            val values = when (key) {
                                "steps" -> listOf(5_000L, 9_000L, 13_000L)
                                "total" -> listOf(500L, 1_000L, 1_850L)
                                "active" -> listOf(150L, 350L, 640L)
                                "moderate" -> listOf(5L, 12L, 23L)
                                "vigorous" -> listOf(1L, 4L, 8L)
                                else -> listOf(baseValue, baseValue + 1L, baseValue + 2L)
                            }
                            values.forEachIndexed { index, value ->
                                val at = todayAt(0.2 + index * 0.3)
                                db.execSQL(
                                    "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES(?,?,?,'reading',?,?)",
                                    arrayOf("agent3-mixed-$eventIndex-$key", at.toString(), CirqaDatabase.timeKey(at), service.toString(), line(service, key, value, at)),
                                )
                                eventIndex++
                            }
                        } else {
                            db.execSQL(
                                "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES(?,?,?,'reading',?,?)",
                                arrayOf("agent3-mixed-$eventIndex-$key", pastAt.toString(), CirqaDatabase.timeKey(pastAt), service.toString(), line(service, key, baseValue, pastAt)),
                            )
                            eventIndex++
                        }
                    }
                }
                // Unprovenanced observation rows exercise UnifiedMeasurements historical projection + Trend/Insight paths.
                val obsSpecs = listOf("heart_rate" to "bpm", "stress" to "device_scale",
                    "active_calories" to "kcal", "moderate_activity_minutes" to "min", "vigorous_activity_minutes" to "min")
                for (offset in (days - 1).toLong() downTo 0L) {
                    val targetDay = today.minusDays(offset)
                    val at = targetDay.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
                    for ((metric, unit) in obsSpecs) {
                        val value = when (metric) {
                            "heart_rate" -> 70.0 + (offset % 8)
                            "stress" -> 30.0 + (offset % 6)
                            "active_calories" -> 500.0 + (offset % 40)
                            "moderate_activity_minutes" -> 20.0 + (offset % 10)
                            else -> 8.0 + (offset % 6)
                        }
                        db.execSQL(
                            "INSERT OR REPLACE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) VALUES('bench-band',?,?,?,?,?,?)",
                            arrayOf(metric, at.toString(), value.toString(), unit, "agent3-mixed-obs-$offset-$metric", (at + 100L).toString()),
                        )
                        observationIndex++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return FixtureCounts(eventIndex, observationIndex)
    }

    private fun dashboardMetrics(now: Instant, iteration: Int): List<DashboardMetric> {
        val pulse = 70 + iteration % 12
        val stepValue = "13.000"
        val values = mapOf(
            DashboardMeasurement.PULSE to "$pulse bpm",
            DashboardMeasurement.RESTING_PULSE to "58 bpm",
            DashboardMeasurement.STEPS to stepValue,
            DashboardMeasurement.GOAL to "10000",
            DashboardMeasurement.OXYGEN to "97 %",
            DashboardMeasurement.RR to "850 ms",
            DashboardMeasurement.STRESS to "34 / 100",
            DashboardMeasurement.BODY_BATTERY to "68 / 100",
            DashboardMeasurement.RESPIRATION to "15 / min",
            DashboardMeasurement.CALORIES_TOTAL to "1850 kcal",
            DashboardMeasurement.CALORIES_ACTIVE to "640 kcal",
            DashboardMeasurement.MODERATE to "23 min",
            DashboardMeasurement.VIGOROUS to "8 min",
        )
        val defaultReceived = now
        val pulseReceived = now.plusSeconds(iteration.toLong())
        return DashboardMeasurement.entries.map { metric ->
            val title = if (metric == DashboardMeasurement.STEPS) "Schritte (Tageszähler)"
            else if (metric == DashboardMeasurement.GOAL) "Schrittziel"
            else metric.title
            val received = if (metric == DashboardMeasurement.PULSE) pulseReceived else defaultReceived
            DashboardMetric(title, values.getValue(metric), "Quelle: synthetisch", received)
        } + listOf(
            DashboardMetric("Schlaf", "7 h 20 min", "Quelle: synthetisch", defaultReceived),
            DashboardMetric("Ground Rules", "Quellen & Grenzen", "Quelle: synthetisch", defaultReceived),
        )
    }

    private fun commitFit(
        context: Context, sha: String, firstSampleMs: Long, samples: Int, spacingMs: Long,
    ): Int {
        val observations = (0 until samples).map { i ->
            FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = firstSampleMs + i * spacingMs,
                value = 60.0 + (i % 17),
                unit = "bpm",
                sourceFileSha256 = sha,
                recordOrdinal = i + 1,
                globalMessageNumber = 55,
                fieldNumber = 27,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "$sha-$i",
                duplicateFingerprint = "$sha-fp-$i",
            )
        }
        return CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 4096,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = System.currentTimeMillis(),
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                reviewCandidates = emptyList(),
                decodedFields = listOf(
                    FitHistoricalObservations.DecodedField(
                        sourceFileSha256 = sha, recordOrdinal = 1, globalMessageNumber = 0, fieldNumber = 0,
                        fieldKind = "STANDARD", baseTypeCode = 0, fieldSize = 1, developerDataIndex = null,
                        bigEndian = false, rawBytes = byteArrayOf(32), timestampEpochMillis = null,
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN,
                    )
                ),
            )
        }
    }

    private fun medianMs(samples: List<Double>): Double =
        samples.sorted().let { if (it.isEmpty()) Double.NaN else it[it.size / 2] }

    private fun p95Ms(samples: List<Double>): Double {
        if (samples.isEmpty()) return Double.NaN
        val sorted = samples.sorted()
        val index = Math.ceil(0.95 * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index]
    }

    private fun cardMap(root: View): Map<String, View> {
        val result = HashMap<String, View>()
        fun walk(v: View) {
            val t = v.tag as? String
            if (t != null && t.startsWith("dashboard_metric_") && !t.startsWith("dashboard_metric_title_") && !t.startsWith("dashboard_metric_icon_")) result[t] = v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return result
    }

    private fun waitFor(label: String, timeoutMs: Long = 20_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            Thread.sleep(20)
        }
        throw AssertionError("$label not reached within ${timeoutMs}ms")
    }

    @Test
    fun syntheticMixedLoadWithPersistentDashboardAndRecorder() {
        val ctx = isolated("mixed")
        val now = Instant.now()
        val fixture = seedSyntheticData(ctx, now)
        val store = GamificationStore(ctx)
        val streakCounting = CountingGamificationReadPort(DatabaseGamificationReadPort(ctx))
        val controller = GamificationController(store, streakCounting, { zone }, { now.toEpochMilli() })
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = now.atZone(zone).toLocalDate().minusDays(400),
        ) is GamificationOutcome.Success)

        val liveStore = CirqaDatabaseEventLineStore(ctx)
        val liveLog = CirqaLocalLog(liveStore)
        val liveExecutor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = 64)
        val appendCount = AtomicInteger(0)
        val appendSqliteNs = AtomicLong(0L)
        val appendBusyRetries = AtomicInteger(0)
        liveLog.onAppendMetrics = { metrics ->
            appendCount.incrementAndGet()
            appendSqliteNs.addAndGet(metrics.sqliteCallNs)
            appendBusyRetries.addAndGet(metrics.busyRetries)
            queue.recordStoreMetrics(metrics.sqliteCallNs, metrics.busyRetryWaitNs, metrics.busyRetries)
        }
        val running = AtomicBoolean(true)
        val recorderOffers = 80
        val uiIterations = 20
        val fitObservations = 240
        val recorderDone = CountDownLatch(1)
        val writerOffers = AtomicInteger(0)
        val writerAccepted = AtomicInteger(0)
        val writerRejected = AtomicInteger(0)
        val writerPersisted = AtomicInteger(0)
        val writerFailed = AtomicInteger(0)
        val writerWaitsNs = ConcurrentLinkedQueue<Long>()
        val writerWritesNs = ConcurrentLinkedQueue<Long>()
        val firstPersisted = CountDownLatch(1)
        val writer = Thread({
            try {
                for (sequence in 0 until recorderOffers) {
                    if (!running.get()) break
                    val seq = sequence
                    val submittedNs = System.nanoTime()
                    val result = queue.submit(onComplete = { completion ->
                        when (completion) {
                            LiveWriteTaskResult.PERSISTED -> writerPersisted.incrementAndGet()
                            LiveWriteTaskResult.NOT_PERSISTED, LiveWriteTaskResult.FAILED, LiveWriteTaskResult.REJECTED ->
                                writerFailed.incrementAndGet()
                        }
                        if (completion == LiveWriteTaskResult.PERSISTED) firstPersisted.countDown()
                    }) {
                        val startedNs = System.nanoTime()
                        writerWaitsNs.add(startedNs - submittedNs)
                        val ok = liveLog.append("reading", mapOf(
                            "service" to 6, "bpm" to (60 + seq % 35), "sequence" to seq,
                            "synthetic" to true, "phase" to "agent3_mixed_load",
                        ))
                        writerWritesNs.add(System.nanoTime() - startedNs)
                        if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    }
                    writerOffers.incrementAndGet()
                    if (result.accepted) writerAccepted.incrementAndGet() else writerRejected.incrementAndGet()
                    if (sequence < recorderOffers - 1) {
                        try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
                    }
                }
            } finally {
                recorderDone.countDown()
            }
        }, "agent3-mixed-recorder")
        writer.start()
        assertTrue("synthetic recorder must persist its first reading", firstPersisted.await(8, TimeUnit.SECONDS))

        val importExecutor = Executors.newSingleThreadExecutor()
        val importFuture = importExecutor.submit<Pair<Long, Int>> {
            Thread.sleep(120L)
            val started = System.nanoTime()
            val written = commitFit(ctx, "c".repeat(64), now.toEpochMilli() - 3_600_000L, fitObservations, 1_000L)
            (System.nanoTime() - started) / 1_000_000L to written
        }

        val frameDeltasNs = ConcurrentLinkedQueue<Long>()
        val frameLoop = AtomicBoolean(true)
        val frameRecord = AtomicBoolean(false)
        val pssBefore = try { Debug.getPss() } catch (_: Exception) { -1 }
        val selftest = AtomicReference<DashboardOverviewView>()
        val scrollRef = AtomicReference<ScrollView>()
        val rootRef = AtomicReference<FrameLayout>()
        val streakRef = AtomicReference<StreakSummaryView>()
        val trendRef = AtomicReference<TrendCardView>()
        val trendPortRef = AtomicReference<CountingTrendReadPort>()
        val trendLoadMs = AtomicReference<Double>(Double.NaN)
        val streakRenderMs = AtomicReference<Double>(Double.NaN)
        val uiSamplesMs = ArrayList<Double>()
        val uiCpuMs = ArrayList<Double>()
        var tilesReused = 0
        var tilesCreated = 0
        var goalReused = 0
        var goalCreated = 0
        var goalRenderMs = 0.0
        var coldRenderMs = 0.0
        val switchSamplesMs = ArrayList<Double>()
        val scrollSamplesMs = ArrayList<Double>()

        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val frameCallback = object : Choreographer.FrameCallback {
                        var lastNs = 0L
                        override fun doFrame(frameTimeNanos: Long) {
                            if (!frameLoop.get()) return
                            if (lastNs != 0L && frameRecord.get()) frameDeltasNs.add(frameTimeNanos - lastNs)
                            lastNs = frameTimeNanos
                            Choreographer.getInstance().postFrameCallback(this)
                        }
                    }
                    Choreographer.getInstance().postFrameCallback(frameCallback)
                    val root = FrameLayout(ctx)
                    val scroll = ScrollView(ctx).apply { isFillViewport = false }
                    val dashboard = DashboardOverviewView(ctx)
                    scroll.addView(dashboard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    activity.setContentView(root)
                    selftest.set(dashboard); scrollRef.set(scroll); rootRef.set(root)
                    // Warm the first render and let insight workers populate the baseline's global cache.
                    val started = System.nanoTime()
                    dashboard.render(dashboardMetrics(now, 0))
                    coldRenderMs = (System.nanoTime() - started) / 1_000_000.0
                    val streakController = GamificationController(store, streakCounting, { zone }, { now.toEpochMilli() })
                    streakRef.set(StreakSummaryView(ctx, streakController))
                    TrendCache.invalidate()
                    val trendPort = CountingTrendReadPort(DatabaseTrendCardReadPort(ctx))
                    trendPortRef.set(trendPort)
                    trendRef.set(TrendCardView(ctx, trendPort))
                }
                waitFor("initial overview insight", 20_000L) {
                    selftest.get().findViewWithTag<ViewGroup>("tile_insights_Herzfrequenz")?.visibility == View.VISIBLE
                }
                instrumentation.runOnMainSync { frameRecord.set(true) }
                for (iteration in 1..uiIterations) {
                    val metrics = dashboardMetrics(now, iteration)
                    instrumentation.runOnMainSync {
                        val view = selftest.get()
                        val before = cardMap(view)
                        val cpuStart = Debug.threadCpuTimeNanos()
                        val started = System.nanoTime()
                        view.render(metrics)
                        uiSamplesMs += (System.nanoTime() - started) / 1_000_000.0
                        uiCpuMs += (Debug.threadCpuTimeNanos() - cpuStart) / 1_000_000.0
                        val after = cardMap(view)
                        for ((key, card) in after) {
                            if (before[key] === card) tilesReused++ else tilesCreated++
                        }
                        val scroll = scrollRef.get()
                        val s0 = System.nanoTime()
                        scroll.scrollTo(0, ((iteration % 5) * 520))
                        scrollSamplesMs += (System.nanoTime() - s0) / 1_000_000.0
                    }
                    Thread.sleep(100L)
                }
                instrumentation.runOnMainSync { frameRecord.set(false) }

                // Step-goal change: only the step-related tile should be rebuilt.
                instrumentation.runOnMainSync {
                    ctx.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().putString("step_goal", "8000").commit()
                    val view = selftest.get()
                    val before = cardMap(view)
                    val started = System.nanoTime()
                    view.render(dashboardMetrics(now, uiIterations))
                    goalRenderMs = (System.nanoTime() - started) / 1_000_000.0
                    val after = cardMap(view)
                    for ((key, card) in after) {
                        if (before[key] === card) goalReused++ else goalCreated++
                    }
                }

                // View switch: overview -> streak -> trend -> overview.
                streakCounting.reset()
                val streakStartNs = System.nanoTime()
                instrumentation.runOnMainSync {
                    val switchStart = System.nanoTime()
                    val root = rootRef.get()
                    root.removeAllViews()
                    root.addView(streakRef.get(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    switchSamplesMs += (System.nanoTime() - switchStart) / 1_000_000.0
                }
                waitFor("streak card render", 20_000L) {
                    val text = streakRef.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
                    text.isNotBlank() && text != "–"
                }
                streakRenderMs.set((System.nanoTime() - streakStartNs) / 1_000_000.0)

                instrumentation.runOnMainSync {
                    val started = System.nanoTime()
                    val root = rootRef.get()
                    root.removeAllViews()
                    root.addView(trendRef.get(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    switchSamplesMs += (System.nanoTime() - started) / 1_000_000.0
                }
                val trendStart = System.currentTimeMillis()
                waitFor("trend card load", 20_000L) {
                    TrendCache.fresh(key = "") != null
                }
                trendLoadMs.set((System.currentTimeMillis() - trendStart).toDouble())

                instrumentation.runOnMainSync {
                    val started = System.nanoTime()
                    val root = rootRef.get()
                    root.removeAllViews()
                    root.addView(scrollRef.get(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    switchSamplesMs += (System.nanoTime() - started) / 1_000_000.0
                }
                // Foreground/background cycles while dashboard stays open.
                val fgStart = System.nanoTime()
                scenario.moveToState(Lifecycle.State.STARTED)
                Thread.sleep(120L)
                scenario.moveToState(Lifecycle.State.RESUMED)
                Thread.sleep(120L)
                scenario.moveToState(Lifecycle.State.STARTED)
                Thread.sleep(120L)
                scenario.moveToState(Lifecycle.State.RESUMED)
                val fgMs = (System.nanoTime() - fgStart) / 1_000_000.0
                // One resume-refresh after returning to foreground.
                instrumentation.runOnMainSync {
                    val view = selftest.get()
                    val before = cardMap(view)
                    val started = System.nanoTime()
                    view.render(dashboardMetrics(now, uiIterations + 1))
                    uiSamplesMs += (System.nanoTime() - started) / 1_000_000.0
                    val after = cardMap(view)
                    for ((key, card) in after) if (before[key] === card) tilesReused++ else tilesCreated++
                }
                log("lifecycle cycles=2 elapsedMs=${"%.2f".format(Locale.ROOT, fgMs)}")
                assertTrue("synthetic recorder must finish its fixed offer count",
                    recorderDone.await(20, TimeUnit.SECONDS))
            }
            frameLoop.set(false)
            val (importMs, importRows) = try { importFuture.get(60, TimeUnit.SECONDS) } finally { importExecutor.shutdownNow() }
            val snapshot = queue.snapshot()
            val waits = writerWaitsNs.toList()
            val writes = writerWritesNs.toList()
            val frames = frameDeltasNs.map { it / 1_000_000.0 }.filter { it > 0.0 }
            val pssAfter = try { Debug.getPss() } catch (_: Exception) { -1 }
            val dbFile = ctx.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val dbBytes = dbFile.length() + File(dbFile.path + "-wal").length()
            log("workload fixtureDays=365 events=${fixture.events} observations=${fixture.observations} dbBytes=$dbBytes uiIterations=$uiIterations recorderOffers=$recorderOffers recorderIntervalMs=100 fitObservations=$fitObservations stepGoalChanges=1 viewSwitches=3 lifecycleCycles=2")
            log("overview coldMs=${"%.2f".format(Locale.ROOT, coldRenderMs)} iterations=${uiSamplesMs.size} medianMs=${"%.2f".format(Locale.ROOT, medianMs(uiSamplesMs))} p95Ms=${"%.2f".format(Locale.ROOT, p95Ms(uiSamplesMs))} maxMs=${"%.2f".format(Locale.ROOT, uiSamplesMs.maxOrNull() ?: 0.0)} mainThreadCpuMedianMs=${"%.2f".format(Locale.ROOT, medianMs(uiCpuMs))} tilesReused=$tilesReused tilesCreated=$tilesCreated")
            log("goalChange renderMs=${"%.2f".format(Locale.ROOT, goalRenderMs)} tilesReused=$goalReused tilesCreated=$goalCreated")
            log("viewSwitch count=${switchSamplesMs.size} valuesMs=${switchSamplesMs.map { "%.2f".format(Locale.ROOT, it) }}")
            log("scroll count=${scrollSamplesMs.size} medianMs=${"%.2f".format(Locale.ROOT, medianMs(scrollSamplesMs))} maxMs=${"%.2f".format(Locale.ROOT, scrollSamplesMs.maxOrNull() ?: 0.0)}")
            log("streak renderMs=${"%.2f".format(Locale.ROOT, streakRenderMs.get())} portCalls=${streakCounting.calls} portMs=${"%.2f".format(Locale.ROOT, streakCounting.totalNs / 1_000_000.0)} rows=${streakCounting.rows}")
            log("trend portCalls=${trendPortRef.get().calls} portMs=${"%.2f".format(Locale.ROOT, trendPortRef.get().totalNs / 1_000_000.0)} rows=${trendPortRef.get().rows} attachToCacheMs=${"%.2f".format(Locale.ROOT, trendLoadMs.get())}")
            log("historyImport observations=$importRows durationMs=${"%.2f".format(Locale.ROOT, importMs.toDouble())}")
            log("frames n=${frames.size} medianMs=${"%.2f".format(Locale.ROOT, medianMs(frames))} p95Ms=${"%.2f".format(Locale.ROOT, p95Ms(frames))} maxMs=${"%.2f".format(Locale.ROOT, frames.maxOrNull() ?: 0.0)}")
            log("recorder intervalMs=100 offers=${writerOffers.get()} accepted=${writerAccepted.get()} rejected=${writerRejected.get()} persisted=${writerPersisted.get()} failed=${writerFailed.get()} appendCallbacks=${appendCount.get()} busyRetries=${snapshot.busyRetries} busyRetryWaitMs=${snapshot.totalBusyRetryWaitMs} maxBusyRetryWaitMs=${snapshot.maxBusyRetryWaitMs} peakQueue=${snapshot.peakInFlight} maxQueueWaitMs=${snapshot.maxQueueWaitMs} maxExecutionMs=${snapshot.maxExecutionMs} maxStoreCallMs=${snapshot.maxStoreCallMs} maxTaskLatencyMs=${snapshot.maxTaskLatencyMs} appendSqliteTotalMs=${"%.2f".format(Locale.ROOT, appendSqliteNs.get() / 1_000_000.0)} appendBusyRetries=${appendBusyRetries.get()} writeMsMedian=${"%.2f".format(Locale.ROOT, medianMs(writes.map { it / 1_000_000.0 }))} waitMsMedian=${"%.2f".format(Locale.ROOT, medianMs(waits.map { it / 1_000_000.0 }))} resultCode=${if (snapshot.failed == 0L && snapshot.rejected == 0L) "clean" else "dirty"}")
            log("memory pssBeforeKb=$pssBefore pssAfterKb=$pssAfter pssDeltaKb=${if (pssBefore > 0 && pssAfter > 0) pssAfter - pssBefore else -1}")
            log("limits statementCounters=unavailable projectionCounter=unavailable hardware=not-tested")
        } finally {
            frameLoop.set(false)
            importExecutor.shutdownNow()
            running.set(false)
            writer.join(5_000L)
            val drained = CountDownLatch(1)
            queue.shutdown { drained.countDown() }
            drained.await(20, TimeUnit.SECONDS)
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            ctx.cleanup()
        }
    }
}
