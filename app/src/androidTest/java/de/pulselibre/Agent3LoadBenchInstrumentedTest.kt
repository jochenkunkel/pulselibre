package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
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
 * Agent 3 synthetic load benchmark: runs isolated SQLite fixtures with a synthetic recorder write pipeline active
 * while measuring the overview UI read path and the home streak card path. No hardware, production DB or schema
 * changes; query/port counts are measured at the public product-port boundary (SQLite statement callbacks are not
 * exposed by the public API 35 SQLiteDatabase API).
 */
@RunWith(AndroidJUnit4::class)
class Agent3LoadBenchInstrumentedTest {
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

    private class CountingReadPort(private val delegate: GamificationReadPort) : GamificationReadPort {
        @Volatile var calls = 0
        @Volatile var totalNs = 0L
        @Volatile var rows = 0
        @Volatile var lastSpec: GamificationReadSpec? = null

        fun reset() { calls = 0; totalNs = 0L; rows = 0; lastSpec = null }

        override fun read(
            from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
        ): GamificationSourceData = readFor(GamificationReadSpec(from, to, zone, today, deviceToday))

        override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
            val started = System.nanoTime()
            val data = try { delegate.readFor(spec) } finally { totalNs += System.nanoTime() - started }
            calls++
            rows += data.activities.size + data.dailySteps.size + data.dailyActiveCalories.size +
                data.dailyActiveMinutes.size + data.dailyStepGoals.size + data.energyLevelTargets.size
            lastSpec = spec
            return data
        }
    }

    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val zone: ZoneId = ZoneId.systemDefault()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val tag = "AGENT3_LOAD_BENCH"

    private fun log(message: String) {
        android.util.Log.i(tag, message)
        println("$tag $message")
    }

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "agent3-load-$label-").toFile()
        val ctx = IsolatedContext(base, root, "agent3load-${System.nanoTime()}")
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    private fun seedSyntheticData(ctx: IsolatedContext, now: Instant): Pair<Long, Long> {
        val today = now.atZone(zone).toLocalDate()
        val dayStart = today.atStartOfDay(zone).toInstant()
        val elapsed = (now.toEpochMilli() - dayStart.toEpochMilli()).coerceAtLeast(120_000L)
        fun todayAt(fraction: Double): Instant = Instant.ofEpochMilli(dayStart.toEpochMilli() + (elapsed * fraction).toLong())
        val specs = listOf(
            Triple(6, "bpm", 70L),
            Triple(6, "resting_bpm", 58L),
            Triple(7, "steps", 13_000L),
            Triple(7, "goal", 12_000L),
            Triple(19, "spo2_percent", 97L),
            Triple(12, "rr_ms", 850L),
            Triple(13, "stress", 34L),
            Triple(20, "body_battery", 72L),
            Triple(21, "breaths_per_min", 15L),
            Triple(8, "total", 1_850L),
            Triple(8, "active", 640L),
            Triple(10, "moderate", 23L),
            Triple(10, "vigorous", 8L),
        )
        var eventIndex = 0
        var observationIndex = 0
        val insertEvent = { db: SQLiteDatabase, service: Int, key: String, value: Long, at: Instant ->
            val line = line(service, key, value, at)
            db.execSQL(
                "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES(?,?,?,'reading',?,?)",
                arrayOf("agent3-$eventIndex-$key", at.toString(), CirqaDatabase.timeKey(at), service.toString(), line),
            )
            eventIndex++
            Unit
        }
        CirqaDatabase(ctx).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                for (offset in 64L downTo 0L) {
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
                                insertEvent(db, service, key, value, todayAt(0.2 + index * 0.3))
                            }
                        } else {
                            insertEvent(db, service, key, baseValue, pastAt)
                        }
                    }
                }
                // FIT band observations exercise the unified projection read on both heads.
                for (offset in 20L downTo 0L) {
                    val day = today.minusDays(offset)
                    val at = day.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
                    db.execSQL(
                        "INSERT OR REPLACE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms) VALUES('bench-band','heart_rate',?,?, 'bpm', ?, ?)",
                        arrayOf(at.toString(), (70.0 + (offset % 8)).toString(), "agent3-obs-$offset", (at + 100L).toString()),
                    )
                    observationIndex++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        // Seed the existing gamification state/goal history for the home streak card.
        val controller = GamificationController(ctx)
        val configured = controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        )
        assertTrue("synthetic fixed step goal must configure", configured is GamificationOutcome.Success)
        return eventIndex.toLong() to observationIndex.toLong()
    }

    private fun dashboardMetrics(now: Instant, stampOffsetSeconds: Long): List<DashboardMetric> {
        val values = mapOf(
            DashboardMeasurement.PULSE to "72 bpm",
            DashboardMeasurement.RESTING_PULSE to "58 bpm",
            DashboardMeasurement.STEPS to "13.000",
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
        val received = now.minusSeconds(stampOffsetSeconds)
        return DashboardMeasurement.entries.map { metric ->
            val title = if (metric == DashboardMeasurement.STEPS) "Schritte (Tageszähler)"
            else if (metric == DashboardMeasurement.GOAL) "Schrittziel"
            else metric.title
            DashboardMetric(title, values.getValue(metric), "Quelle: synthetisch", received)
        } + listOf(
            DashboardMetric("Schlaf", "7 h 20 min", "Quelle: synthetisch", received),
            DashboardMetric("Ground Rules", "Quellen & Grenzen", "Quelle: synthetisch", received),
        )
    }

    private fun medianMs(samples: List<Double>): Double =
        samples.sorted().let { if (it.isEmpty()) Double.NaN else it[it.size / 2] }

    private fun batchDiagnostic(): String = try {
        val clazz = Class.forName("de.pulselibre.DashboardTileBatchDiagnostics")
        val instance = clazz.getField("INSTANCE").get(null)
        val calls = clazz.getMethod("batchCalls").invoke(instance)
        val size = clazz.getMethod("getLastBatchSize").invoke(instance)
        val sessions = clazz.getMethod("getLastDatabaseSessions").invoke(instance)
        "batchDiag=batchCalls:$calls,batchSize:$size,dbSessions:$sessions"
    } catch (_: Throwable) {
        "batchDiag=unavailable"
    }

    @Test
    fun syntheticRecorderWithOverviewAndStreakReads() {
        val ctx = isolated("main")
        val now = Instant.now()
        val (eventCount, observationCount) = seedSyntheticData(ctx, now)
        val store = GamificationStore(ctx)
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
        val writerOffers = AtomicInteger(0)
        val writerAccepted = AtomicInteger(0)
        val writerRejected = AtomicInteger(0)
        val writerPersisted = AtomicInteger(0)
        val writerFailed = AtomicInteger(0)
        val writerWaitsNs = ConcurrentLinkedQueue<Long>()
        val writerWritesNs = ConcurrentLinkedQueue<Long>()
        val firstPersisted = CountDownLatch(1)
        val writer = Thread({
            var sequence = 0
            while (running.get()) {
                val seq = sequence++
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
                        "synthetic" to true, "phase" to "agent3_continuous_load",
                    ))
                    writerWritesNs.add(System.nanoTime() - startedNs)
                    if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                }
                writerOffers.incrementAndGet()
                if (result.accepted) writerAccepted.incrementAndGet() else writerRejected.incrementAndGet()
                try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
            }
        }, "agent3-synthetic-recorder")
        writer.start()
        assertTrue("synthetic recorder must persist its first reading", firstPersisted.await(8, TimeUnit.SECONDS))

        val overviewSamples = ArrayList<Double>()
        val overviewDiag = ArrayList<String>()
        val streakSamples = ArrayList<Double>()
        val streakCalls = ArrayList<Int>()
        val streakPortMs = ArrayList<Double>()
        val streakRows = ArrayList<Int>()
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                for (iteration in 0 until 5) {
                    val metrics = dashboardMetrics(now, stampOffsetSeconds = iteration.toLong() * 10L)
                    val viewRef = AtomicReference<DashboardOverviewView>()
                    var startedNs = 0L
                    scenario.onActivity { activity ->
                        val frame = FrameLayout(activity)
                        val view = DashboardOverviewView(ctx)
                        frame.addView(view, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                        ))
                        activity.setContentView(frame)
                        viewRef.set(view)
                        startedNs = System.nanoTime()
                        view.render(metrics)
                    }
                    val deadline = System.currentTimeMillis() + 20_000L
                    var ready = false
                    while (System.currentTimeMillis() < deadline && !ready) {
                        instrumentation.runOnMainSync {
                            val view = viewRef.get()
                            ready = TILE_TITLES.all { title ->
                                val box = view.findViewWithTag<ViewGroup>("tile_insights_$title")
                                box != null && box.visibility == View.VISIBLE && box.childCount > 0
                            }
                        }
                        if (!ready) Thread.sleep(10)
                    }
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000.0
                    assertTrue("overview tiles must render within 20s (iteration $iteration)", ready)
                    overviewSamples += elapsedMs
                    overviewDiag += batchDiagnostic()
                    log("overview iter=$iteration ms=${"%.2f".format(Locale.ROOT, elapsedMs)} ${overviewDiag.last()}")
                }
            }

            val countingPort = CountingReadPort(DatabaseGamificationReadPort(ctx))
            for (iteration in 0 until 5) {
                val controller = GamificationController(
                    store = store,
                    readPort = countingPort,
                    zoneProvider = { zone },
                    nowProvider = { now.toEpochMilli() },
                )
                countingPort.reset()
                val viewRef = AtomicReference<StreakSummaryView>()
                var startedNs = 0L
                instrumentation.runOnMainSync {
                    val view = StreakSummaryView(ctx, controller)
                    viewRef.set(view)
                    startedNs = System.nanoTime()
                    view.refresh()
                }
                val deadline = System.currentTimeMillis() + 20_000L
                var rendered = false
                while (System.currentTimeMillis() < deadline && !rendered) {
                    instrumentation.runOnMainSync {
                        val view = viewRef.get()
                        val text = view.findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
                        rendered = view.visibility == View.VISIBLE && text.isNotBlank() && text != "–"
                    }
                    if (!rendered) Thread.sleep(10)
                }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000.0
                assertTrue("home streak card must render within 20s (iteration $iteration)", rendered)
                val portMs = countingPort.totalNs / 1_000_000.0
                streakSamples += elapsedMs
                streakCalls += countingPort.calls
                streakPortMs += portMs
                streakRows += countingPort.rows
                log(
                    "streak iter=$iteration ms=${"%.2f".format(Locale.ROOT, elapsedMs)} " +
                        "portCalls=${countingPort.calls} portMs=${"%.2f".format(Locale.ROOT, portMs)} rows=${countingPort.rows} " +
                        "spec=${countingPort.lastSpec?.let { "from=${it.from},to=${it.to},steps=${it.includeSteps},goals=${it.includeStepGoals},activities=${it.includeActivities},cal=${it.includeActiveCalories},min=${it.includeActiveMinutes}" } ?: "none"}"
                )
            }
        } finally {
            running.set(false)
            writer.join(5_000L)
            val drained = CountDownLatch(1)
            queue.shutdown { drained.countDown() }
            drained.await(20, TimeUnit.SECONDS)
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
        }
        val snapshot = queue.snapshot()
        val waits = writerWaitsNs.toList()
        val writes = writerWritesNs.toList()
        log(
            "summary fixture_days=65 events=$eventCount observations=$observationCount " +
                "overviewN=${overviewSamples.size} overviewMedianMs=${"%.2f".format(Locale.ROOT, medianMs(overviewSamples))} " +
                "streakN=${streakSamples.size} streakMedianMs=${"%.2f".format(Locale.ROOT, medianMs(streakSamples))} " +
                "streakPortCalls=${streakCalls} streakPortMs=${streakPortMs.map { "%.2f".format(Locale.ROOT, it) }} " +
                "streakRows=${streakRows}"
        )
        log(
            "recorder intervalMs=100 offers=${writerOffers.get()} accepted=${writerAccepted.get()} rejected=${writerRejected.get()} " +
                "persisted=${writerPersisted.get()} failed=${writerFailed.get()} appendCallbacks=${appendCount.get()} " +
                "busyRetries=${snapshot.busyRetries} busyRetryWaitMs=${snapshot.totalBusyRetryWaitMs} " +
                "maxBusyRetryWaitMs=${snapshot.maxBusyRetryWaitMs} peakQueue=${snapshot.peakInFlight} " +
                "maxQueueWaitMs=${snapshot.maxQueueWaitMs} maxExecutionMs=${snapshot.maxExecutionMs} " +
                "maxStoreCallMs=${snapshot.maxStoreCallMs} maxTaskLatencyMs=${snapshot.maxTaskLatencyMs} " +
                "appendSqliteTotalMs=${"%.2f".format(Locale.ROOT, appendSqliteNs.get() / 1_000_000.0)} " +
                "appendBusyRetries=${appendBusyRetries.get()} " +
                "writeMsMedian=${"%.2f".format(Locale.ROOT, medianMs(writes.map { it / 1_000_000.0 }))} " +
                "waitMsMedian=${"%.2f".format(Locale.ROOT, medianMs(waits.map { it / 1_000_000.0 }))} " +
                "resultCode=${if (snapshot.failed == 0L && snapshot.rejected == 0L) "clean" else "dirty"}"
        )
        ctx.cleanup()
    }

    private companion object {
        val TILE_TITLES = listOf(
            "Herzfrequenz", "Ruhepuls", "Sauerstoffsättigung · SpO₂", "RR-Intervall (kein RMSSD)",
            "Stress (Geräteskala)", "Body Battery (Geräteskala)", "Atemfrequenz",
            "Kalorien gesamt (Gerätewert)", "Kalorien aktiv (Gerätewert)",
            "Moderate Intensitätsminuten", "Intensive Intensitätsminuten",
        )
    }
}
