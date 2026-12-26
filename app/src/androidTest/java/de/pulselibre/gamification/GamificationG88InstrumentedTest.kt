package de.pulselibre.gamification

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import de.pulselibre.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppSettingsBackup
import de.pulselibre.CirqaDatabase
import de.pulselibre.DashboardMetric
import de.pulselibre.DatabaseTrendCardReadPort
import de.pulselibre.StepGoalSettings
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivitiesReadSnapshot
import de.pulselibre.applyLocalStepGoal
import de.pulselibre.effectiveStepGoal
import de.pulselibre.stepGoalStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId

/** G8.8 instrumented checks: legacy challenge migration, real SQLite completeness and goal/cap persistence. */
@RunWith(AndroidJUnit4::class)
class GamificationG88InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private lateinit var port: FakeGamificationReadPort
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 26)
    private val yesterday = today.minusDays(1)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        context = GamificationTestContext(base)
        store = GamificationStore(context)
        port = FakeGamificationReadPort()
    }

    @After fun tearDown() {
        ChallengesActivity.controllerFactoryForTest = null
        context.clear()
    }

    private fun controller(dynamicCap: Boolean = false, providerStore: GamificationStore = store, providerPort: GamificationReadPort = port): GamificationController =
        GamificationController(
            store = providerStore,
            readPort = providerPort,
            zoneProvider = { zone },
            nowProvider = { nowMs },
            dynamicCapProvider = if (dynamicCap) ({ StepGoalSettings.dynamicCap(context) }) else null,
        )

    private fun stepsSource(values: Map<LocalDate, GamificationDailyValue>, deviceGoal: Int? = null) = GamificationSourceData(
        dailySteps = values,
        dailyStepGoals = if (deviceGoal == null) emptyMap() else values.keys.associateWith { DailyStepGoalInfo(deviceDynamicSteps = deviceGoal) },
    )

    private fun legacyGoalJson(id: String, kind: String, target: Double, sports: String, version: Int): String {
        val min = if (version >= 2) ""","minActivityDurationSeconds":null,"minActivityDistanceMeters":null,"minActivityCaloriesKcal":null""" else ""
        return """{"id":"$id","kind":"$kind","target":$target,"sports":$sports,"sportGroup":null,"singleActivityMetric":null,"perSportMinActivities":null$min}"""
    }

    private fun legacyRuleJson(version: Int, id: String, title: String, goals: String): String =
        """{"schemaVersion":$version,"ruleId":"$id","templateId":null,"catalogNumber":null,"category":"Test","title":"$title","description":"$title","period":{"kind":"MONTH","customStartEpochDay":null,"customEndEpochDayExclusive":null},"goals":[$goals],"medals":{"bronzeRatio":1.0,"silverRatio":1.25,"goldRatio":1.5},"difficulty":"NORMAL","repetition":{"enabled":false,"interval":null,"maxInstances":1}}"""

    private fun legacySnapshotJson(version: Int, instanceId: String, rule: String): String =
        """{"instanceId":"$instanceId","schemaVersion":$version,"rule":$rule,"windowStart":"$yesterday","windowEndExclusive":"${today.plusDays(30)}","zoneId":"$zone","acceptedAtEpochMs":$nowMs}"""

    private fun legacyStateJson(version: Int): String {
        val validRule = legacyRuleJson(version, "custom-valid-g88", "Gültige eigene Regel",
            legacyGoalJson("runs", "ACTIVITY_COUNT", 1.0, "[1]", version))
        val kcalRule = legacyRuleJson(version, "custom-kcal-run-g88", "Alte kcal-Regel",
            legacyGoalJson("kcal", "ACTIVE_CALORIES_KCAL", 500.0, "[1]", version))
        val validSnapshot = legacySnapshotJson(version, "g88-valid-instance", validRule)
        val kcalSnapshot = legacySnapshotJson(version, "g88-kcal-instance", kcalRule)
        val historyField = ""","histories":{"STEPS":[{"effectiveFrom":"${today.minusDays(10)}","metric":"STEPS","stepRule":{"type":"fixed","steps":12000},"fixedTarget":null}]}"""
        val preferences = """"gamificationEnabled":true,"challengesEnabled":true,"streaksEnabled":true,"showOnHome":true,"enabledMetrics":["STEPS"],"stepDynamicCap":10000$historyField,"pauseDates":[]"""
        val retro = if (version >= 3) ""","retroactiveFixedGoals":{}""" else ""
        return """{"schemaVersion":$version,"preferences":{$preferences$retro},"customRules":[$validRule,$kcalRule],"instances":[{"snapshot":$validSnapshot,"state":"ACTIVE","createdAtEpochMs":$nowMs,"cancelledAtEpochMs":null},{"snapshot":$kcalSnapshot,"state":"ACTIVE","createdAtEpochMs":$nowMs,"cancelledAtEpochMs":null}],"suggestionNonce":5}"""
    }

    private fun putLegacyChunks(json: String, prefix: String) {
        val chunks = GamificationStateChunks.split(json, chunkSize = 220)
        assertTrue("expected chunked legacy fixture, got ${chunks.size}", chunks.size > 1)
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val edit = prefs.edit().clear()
        chunks.forEachIndexed { index, chunk -> edit.putString(prefix + index.toString().padStart(3, '0'), chunk) }
        assertTrue(edit.commit())
    }

    private fun exportLines(source: Context = context): List<String> {
        val lines = ArrayList<String>()
        AppSettingsBackup.export(source) { lines += it }
        return lines
    }

    private fun restoreLines(lines: List<String>) {
        AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
    }

    @Test
    fun legacyChallengesMigrateThroughChunksControllerAndBackupWithoutBlockingValidData() {
        for ((version, prefix) in listOf(1 to "state_v1_", 2 to "state_v2_")) {
            store.clear()
            putLegacyChunks(legacyStateJson(version), prefix)
            val legacyBackup = exportLines()
            assertTrue(legacyBackup.any { it.contains("\"key\":\"${prefix}000\"") })

            val loaded = store.load() as GamificationStore.Load.Loaded
            val kcal = loaded.state.customRules.first { it.ruleId == "custom-kcal-run-g88" }
            assertFalse(kcal.isEvaluable)
            assertTrue(kcal.unavailableReasons.single().contains("active calories"))
            val valid = loaded.state.customRules.first { it.ruleId == "custom-valid-g88" }
            assertTrue(valid.isEvaluable)
            assertEquals(2, loaded.state.instances.size)
            val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
            assertTrue(prefs.all.keys.any { it.startsWith(GamificationStore.KEY_PREFIX) })
            assertFalse(prefs.all.keys.any { it.startsWith(prefix) })

            val dashboard = (controller().loadChallenges() as GamificationOutcome.Success).value
            val unavailable = dashboard.unavailableChallenges().single()
            assertEquals("g88-kcal-instance", unavailable.instance.snapshot.instanceId)
            assertNull(unavailable.evaluation)
            assertTrue(unavailable.unavailableReasons.isNotEmpty())
            val validView = dashboard.challenges.first { it.instance.snapshot.instanceId == "g88-valid-instance" }
            assertNotNull(validView.evaluation)
            assertTrue(validView.unavailableReasons.isEmpty())
            assertTrue(dashboard.completedChallenges().none { it.instance.snapshot.instanceId == "g88-kcal-instance" })

            // Repeated load is idempotent and does not lose the unsupported rule.
            assertEquals(loaded.state, (store.load() as GamificationStore.Load.Loaded).state)

            // Restore the backup taken BEFORE migration: it migrates again exactly.
            store.clear()
            restoreLines(legacyBackup)
            assertEquals(loaded.state, (store.load() as GamificationStore.Load.Loaded).state)

            // Backup/restore AFTER migration keeps the explicit non-evaluable markers.
            val migratedBackup = exportLines()
            assertTrue(migratedBackup.any { it.contains("unavailableReasons") })
            store.clear()
            restoreLines(migratedBackup)
            val restored = (store.load() as GamificationStore.Load.Loaded).state
            assertEquals(loaded.state, restored)
            assertFalse(restored.customRules.first { it.ruleId == "custom-kcal-run-g88" }.isEvaluable)
            assertTrue(restored.customRules.first { it.ruleId == "custom-valid-g88" }.isEvaluable)
        }
    }

    private fun emptyActivities() = ActivitiesReadPort { ActivitiesReadSnapshot(emptyList(), emptyMap(), emptyMap()) }

    private fun readPort(trend: de.pulselibre.TrendCardReadPort = DatabaseTrendCardReadPort(context)) =
        DatabaseGamificationReadPort(context, activitiesPort = emptyActivities(), trendPort = trend)

    private fun spec(
        from: LocalDate = yesterday, to: LocalDate = today,
        steps: Boolean = false, kcal: Boolean = false, minutes: Boolean = false,
    ) = GamificationReadSpec(
        from = from, to = to, zone = zone, today = today, deviceToday = today,
        includeActivities = false, includeSteps = steps, includeStepGoals = false,
        includeActiveCalories = kcal, includeActiveMinutes = minutes,
    )

    @Test
    fun realSqliteStepsPartialConflictCorrectionAndDeletionStayDeterministic() {
        val at10 = yesterday.atTime(10, 0).atZone(zone).toInstant().toString()
        val at20 = yesterday.atTime(20, 0).atZone(zone).toInstant().toString()
        CirqaDatabase(context).use { db ->
            assertTrue(db.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at10","service":7,"steps":5000}"""))
        }
        var data = readPort().readFor(spec(steps = true))
        var day = data.dailySteps.getValue(yesterday)
        assertEquals(5_000.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness)
        val eval = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(5)),
            StreakDataMapper.fromDailyValues(StreakMetric.STEPS, data.dailySteps.mapValues { it.value.value }, today,
                completeness = data.dailySteps.mapValues { it.value.completeness }),
            today,
        )
        assertEquals(DayState.UNKNOWN, eval.days.first { it.day == yesterday }.state)

        // Late correction replaces the observed lower bound deterministically.
        CirqaDatabase(context).use { db ->
            assertTrue(db.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at20","service":7,"steps":6000}"""))
        }
        day = readPort().readFor(spec(steps = true)).dailySteps.getValue(yesterday)
        assertEquals(6_000.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness)

        // Same-timestamp contradiction is unknown, never guessed.
        CirqaDatabase(context).use { db ->
            assertTrue(db.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$at20","service":7,"steps":6500}"""))
        }
        day = readPort().readFor(spec(steps = true)).dailySteps.getValue(yesterday)
        assertNull(day.value)
        assertEquals(DayCompleteness.UNKNOWN, day.completeness)

        // Deleting the readings removes the day again (missing/unknown, never zero success).
        CirqaDatabase(context).use { db ->
            db.writableDatabase.delete("events", "kind='reading' AND service=7", null)
        }
        data = readPort().readFor(spec(steps = true))
        assertFalse(yesterday in data.dailySteps)
    }

    private fun insertCalories(
        db: android.database.sqlite.SQLiteDatabase, at: Long, type: Double, value: Double,
        ordinal: Int, sampleCounter: Int,
    ) {
        val activeSha = "a".repeat(64)
        val inactiveSha = "c".repeat(64)
        val activeGen = "1".repeat(64)
        val inactiveGen = "2".repeat(64)
        if (sampleCounter == 0) {
            for ((sha, path) in listOf(activeSha to "fit/a.fit", inactiveSha to "fit/c.fit")) {
                db.execSQL(
                    "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "1", path, "1000", "1", "1"),
                )
            }
            for ((gen, sha) in listOf(activeGen to activeSha, inactiveGen to inactiveSha)) {
                db.execSQL(
                    "INSERT OR IGNORE INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(gen, sha, "1", "1", "b".repeat(64), "4", "0", "1000"),
                )
            }
            db.execSQL("INSERT OR REPLACE INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)", arrayOf(activeSha, activeGen))
        }
        fun observation(sample: String, metric: String, value: Double, ord: Int, field: Int) {
            db.execSQL(
                """INSERT OR REPLACE INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,
                   received_at_ms,record_ordinal,global_message_number,field_number,quality,timestamp_origin)
                   VALUES(?,?,?,?,?,?,?,?,?,55,?,'PROFILE_VALID','DIRECT')""",
                arrayOf(activeGen, sample, "band-a", metric, at.toString(), value.toString(), "unit", null, ord.toString(), field.toString()),
            )
        }
        observation("cal-$sampleCounter-a", "active_calories", value, ordinal, 19)
        observation("cal-$sampleCounter-b", "monitoring_activity_type", type, ordinal + 1, 5)
    }

    @Test
    fun realSqliteActiveCaloriesNeedMidnightClosureAndLateFitImportCorrection() {
        val boundary = yesterday.atStartOfDay(zone).toInstant().toEpochMilli()
        val start = yesterday.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val close = today.atStartOfDay(zone).toInstant().toEpochMilli()
        CirqaDatabase(context).use { db ->
            // Previous-day closing record exactly at yesterday 00:00 proves the counter started on this day.
            insertCalories(db.writableDatabase, boundary, 6.0, 10.0, 90, 0)
            insertCalories(db.writableDatabase, start, 6.0, 400.0, 100, 1)
        }
        var day = readPort().readFor(spec(kcal = true)).dailyActiveCalories.getValue(yesterday)
        assertEquals(400.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness)
        val eval = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.activeCalories(500.0), today.minusDays(5)),
            StreakDataMapper.fromDailyValues(StreakMetric.ACTIVE_CALORIES_KCAL,
                readPort().readFor(spec(kcal = true)).dailyActiveCalories.mapValues { it.value.value }, today,
                completeness = readPort().readFor(spec(kcal = true)).dailyActiveCalories.mapValues { it.value.completeness }),
            today,
        )
        assertEquals(DayState.UNKNOWN, eval.days.first { it.day == yesterday }.state)

        // Late FIT import brings the local-midnight closing record carrying the finished value: now complete.
        CirqaDatabase(context).use { db ->
            insertCalories(db.writableDatabase, close, 6.0, 500.0, 110, 2)
        }
        day = readPort().readFor(spec(kcal = true)).dailyActiveCalories.getValue(yesterday)
        assertEquals(500.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, day.completeness)
        val evalComplete = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.activeCalories(500.0), today.minusDays(5)),
            StreakDataMapper.fromDailyValues(StreakMetric.ACTIVE_CALORIES_KCAL,
                mapOf(yesterday to day.value), today, completeness = mapOf(yesterday to day.completeness)),
            today,
        )
        assertEquals(DayState.REACHED, evalComplete.days.first { it.day == yesterday }.state)

        // Removing the closing record removes completeness again (partial, not failure).
        CirqaDatabase(context).use { db ->
            db.writableDatabase.delete("fit_generation_observations", "measured_at_ms=?", arrayOf(close.toString()))
        }
        day = readPort().readFor(spec(kcal = true)).dailyActiveCalories.getValue(yesterday)
        assertEquals(400.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness)
    }

    private fun insertMinutes(db: android.database.sqlite.SQLiteDatabase, metric: String, at: Long, value: Double, sample: String) {
        db.compileStatement(
            """INSERT OR REPLACE INTO observations(device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
               VALUES('test-band', ?, ?, ?, 'min', ?, ?)"""
        ).apply {
            bindString(1, metric)
            bindLong(2, at)
            bindDouble(3, value)
            bindString(4, sample)
            bindLong(5, at)
            executeInsert()
        }
    }

    @Test
    fun realSqliteActiveMinutesNeedBothCountersClosureAndConflictHandling() {
        val atMod = yesterday.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val atVig = yesterday.atTime(11, 0).atZone(zone).toInstant().toEpochMilli()
        val close = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val mod = "moderate_activity_minutes"
        val vig = "vigorous_activity_minutes"
        CirqaDatabase(context).use { db ->
            insertMinutes(db.writableDatabase, mod, atMod, 30.0, "mod-1")
        }
        var day = readPort().readFor(spec(minutes = true)).dailyActiveMinutes.getValue(yesterday)
        assertEquals(30.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness) // vigorous counter missing

        CirqaDatabase(context).use { db ->
            insertMinutes(db.writableDatabase, vig, atVig, 20.0, "vig-1")
        }
        day = readPort().readFor(spec(minutes = true)).dailyActiveMinutes.getValue(yesterday)
        assertEquals(50.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness) // no closing records yet

        CirqaDatabase(context).use { db ->
            insertMinutes(db.writableDatabase, mod, close, 0.0, "mod-close")
            insertMinutes(db.writableDatabase, vig, close, 0.0, "vig-close")
        }
        val completeData = readPort().readFor(spec(minutes = true))
        day = completeData.dailyActiveMinutes.getValue(yesterday)
        assertEquals(50.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, day.completeness)
        val reached = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.activeMinutes(50.0), today.minusDays(5)),
            StreakDataMapper.fromDailyValues(StreakMetric.ACTIVE_MINUTES,
                mapOf(yesterday to day.value), today, completeness = mapOf(yesterday to day.completeness)),
            today,
        )
        assertEquals(DayState.REACHED, reached.days.first { it.day == yesterday }.state)
        val notReached = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.activeMinutes(51.0), today.minusDays(5)),
            StreakDataMapper.fromDailyValues(StreakMetric.ACTIVE_MINUTES,
                mapOf(yesterday to day.value), today, completeness = mapOf(yesterday to day.completeness)),
            today,
        )
        assertEquals(DayState.NOT_REACHED, notReached.days.first { it.day == yesterday }.state)

        // Conflicting records at the same timestamp make the day unknown until corrected.
        CirqaDatabase(context).use { db ->
            insertMinutes(db.writableDatabase, mod, atMod, 35.0, "mod-conflict")
        }
        day = readPort().readFor(spec(minutes = true)).dailyActiveMinutes.getValue(yesterday)
        assertNull(day.value)
        assertEquals(DayCompleteness.UNKNOWN, day.completeness)
        CirqaDatabase(context).use { db ->
            db.writableDatabase.delete("observations", "device_id='test-band' AND metric=? AND sample_id='mod-conflict'", arrayOf(mod))
        }
        day = readPort().readFor(spec(minutes = true)).dailyActiveMinutes.getValue(yesterday)
        assertEquals(50.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, day.completeness)
    }

    @Test
    fun newInstallLegacy1970HistoryAndDocumentedChangesNeverInventHistoricalGoals() {
        // New installation: install-day anchored default; yesterday has no goal.
        assertTrue(StepGoalSettings.saveDynamicCap(context, 10_000))
        port.data = stepsSource(
            mapOf(
                yesterday to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE),
                today to GamificationDailyValue(12_000.0, DayCompleteness.PARTIAL),
            ),
            deviceGoal = 15_000,
        )
        val fresh = controller()
        val freshState = (fresh.loadState() as GamificationOutcome.Success).value
        val installEntry = freshState.preferences.historyFor(StreakMetric.STEPS).entries.single()
        assertEquals(today, installEntry.effectiveFrom)
        assertEquals(GoalHistoryOrigin.INSTALLATION_DEFAULT, installEntry.origin)
        val freshDash = (fresh.loadDashboard() as GamificationOutcome.Success).value
        val yesterdayEval = freshDash.primaryStreak!!.evaluation.days.first { it.day == yesterday }
        assertEquals(DayState.UNKNOWN, yesterdayEval.state)
        assertNull(yesterdayEval.goal)
        assertTrue(freshDash.primaryStreak!!.evaluation.milestones.none { it.achieved })

        // Existing installation with the old synthetic 1970 default entry: preserve it, never evaluate it as history.
        store.clear()
        val oldState = GamificationStateCodec.encode(GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS),
                histories = mapOf(StreakMetric.STEPS to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(1970, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
                ))),
            ),
            suggestionNonce = 3,
        ))
        val legacyChunks = GamificationStateChunks.split(oldState, chunkSize = 120)
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val edit = prefs.edit().clear()
        legacyChunks.forEachIndexed { index, chunk -> edit.putString(GamificationStore.key(index), chunk) }
        assertTrue(edit.commit())
        val legacyLoaded = store.load() as GamificationStore.Load.Loaded
        val migratedEntry = legacyLoaded.state.preferences.historyFor(StreakMetric.STEPS).entries.single()
        assertEquals(GoalHistoryOrigin.LEGACY_DEFAULT_1970, migratedEntry.origin)
        assertEquals(LocalDate.of(1970, 1, 1), migratedEntry.effectiveFrom)
        assertEquals(12_000, (migratedEntry.settings.stepRule as StepGoalRule.Fixed).steps)
        val legacyDash = (controller().loadDashboard() as GamificationOutcome.Success).value
        assertTrue(legacyDash.primaryStreak!!.evaluation.days.all { it.goal == null && it.state == DayState.UNKNOWN })
        assertTrue(legacyDash.primaryStreak!!.evaluation.milestones.none { it.achieved })

        // A documented later goal change is preserved exactly; days before it stay unknown, days after use the change.
        val changed = controller().configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(15_000), effectiveFrom = yesterday,
        ) as GamificationOutcome.Success
        val entries = changed.value.preferences.historyFor(StreakMetric.STEPS).entries
        assertEquals(2, entries.size)
        assertEquals(GoalHistoryOrigin.LEGACY_DEFAULT_1970, entries[0].origin)
        assertEquals(GoalHistoryOrigin.RECORDED, entries[1].origin)
        assertEquals(15_000, (entries[1].settings.stepRule as StepGoalRule.Fixed).steps)
        val changedDash = (controller().loadDashboard() as GamificationOutcome.Success).value
        val changedYesterday = changedDash.primaryStreak!!.evaluation.days.first { it.day == yesterday }
        assertEquals(15_000.0, changedYesterday.goal!!, 0.0)
        assertEquals(DayState.NOT_REACHED, changedYesterday.state)
    }

    @Test
    fun fixedGoalAndDynamicCapPersistIndependentlyAcrossRestartBackupAndInconsistentRestore() {
        assertTrue(StepGoalSettings.saveDynamicCap(context, 10_000))
        port.data = stepsSource(
            mapOf(
                yesterday to GamificationDailyValue(11_000.0, DayCompleteness.COMPLETE),
                today to GamificationDailyValue(11_000.0, DayCompleteness.PARTIAL),
            ),
            deviceGoal = 15_000,
        )
        val first = controller(dynamicCap = true)
        assertTrue(first.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(10),
        ) is GamificationOutcome.Success)
        var dash = (first.loadDashboard() as GamificationOutcome.Success).value
        var streak = dash.primaryStreak!!
        assertEquals(12_000.0, streak.evaluation.days.first { it.day == yesterday }.goal!!, 0.0)
        assertEquals(DayState.NOT_REACHED, streak.evaluation.days.first { it.day == yesterday }.state)
        assertEquals(12_000.0, streak.evaluation.todayGoal!!, 0.0)

        // Normal daily goal uses the device's 15,000 goal capped at 10,000; 11,000 reaches it, device value unchanged.
        val normal = StepGoalSettings.effectiveStepGoal(context, yesterday, 15_000, today)!!
        assertEquals(10_000, normal.steps)
        assertEquals(StepGoalSource.DEVICE_DYNAMIC, normal.source)
        assertEquals(10_000L, effectiveStepGoal(null, 15_000L, 10_000))
        val metrics = applyLocalStepGoal(
            listOf(
                DashboardMetric("Schritte (Tageszähler)", "11000", ""),
                DashboardMetric("Schrittziel", "15000", "Geräteziel"),
            ),
            localRaw = "none",
            dynamicCapSteps = 10_000,
        )
        val stepsTile = metrics.first { it.title == "Schritte (Tageszähler)" }
        val goalTile = metrics.first { it.title == "Schrittziel" }
        assertEquals("10000", goalTile.value)
        assertEquals("Tagesziel erreicht", stepGoalStatus(stepsTile, goalTile))
        assertEquals(15_000, port.data.dailyStepGoals.getValue(yesterday).deviceDynamicSteps) // device value untouched

        // Process restart: fresh store/controller objects read the same persisted independent settings.
        val restarted = controller(dynamicCap = true, providerStore = GamificationStore(context))
        dash = (restarted.loadDashboard() as GamificationOutcome.Success).value
        streak = dash.primaryStreak!!
        assertEquals(12_000.0, streak.evaluation.days.first { it.day == yesterday }.goal!!, 0.0)
        assertEquals(dash.state.preferences.stepDynamicCap, StepGoalSettings.dynamicCap(context))
        assertEquals(10_000, StepGoalSettings.dynamicCap(context))

        // Shared persistence: profile goal history + cap + streak settings all survive backup/restore.
        StepGoalSettings.recordProfileGoal(context, "13000", today.minusDays(2), today)
        val lines = exportLines()
        assertTrue(lines.any { it.contains("\"store\":\"step_goals\"") && it.contains("history_v1") })
        assertTrue(lines.any { it.contains("\"store\":\"step_goals\"") && it.contains("dynamic_cap") })
        assertTrue(lines.any { it.contains("\"store\":\"gamification\"") })
        store.clear()
        StepGoalSettings.clear(context)
        restoreLines(lines)
        assertEquals(10_000, StepGoalSettings.dynamicCap(context))
        assertEquals(13_000, StepGoalSettings.ownGoal(context, today.minusDays(2), today))
        val restored = (controller(dynamicCap = true).loadDashboard() as GamificationOutcome.Success).value
        assertEquals(12_000.0, restored.primaryStreak!!.evaluation.days.first { it.day == yesterday }.goal!!, 0.0)
        assertEquals(10_000, restored.state.preferences.stepDynamicCap)

        // Inconsistent mirror in a restored/legacy state: the canonical shared cap wins deterministically.
        val state = (store.load() as GamificationStore.Load.Loaded).state
        assertTrue(store.save(state.copy(preferences = state.preferences.copy(stepDynamicCap = 12_500))))
        val reconciled = (controller(dynamicCap = true).loadState() as GamificationOutcome.Success).value
        assertEquals(10_000, reconciled.preferences.stepDynamicCap)
        assertEquals(12_000.0, (reconciled.preferences.historyFor(StreakMetric.STEPS).resolveForEvaluation(yesterday)!!.stepRule as StepGoalRule.Fixed).steps.toDouble(), 0.0)
        assertEquals(10_000, (store.load() as GamificationStore.Load.Loaded).state.preferences.stepDynamicCap)

        // Backup without step_goals (older archive): cap migrates from the restored gamification mirror once.
        val stateWithLegacyCap = state.copy(preferences = state.preferences.copy(stepDynamicCap = 11_000))
        assertTrue(store.save(stateWithLegacyCap))
        val gamificationOnly = exportLines().filterNot { it.contains("\"store\":\"step_goals\"") }
        context.getSharedPreferences(StepGoalSettings.STORE, Context.MODE_PRIVATE).edit().clear().commit()
        restoreLines(gamificationOnly)
        assertEquals(11_000, StepGoalSettings.dynamicCap(context))
        val migrated = (controller(dynamicCap = true).loadState() as GamificationOutcome.Success).value
        assertEquals(11_000, migrated.preferences.stepDynamicCap)
    }

    private class InterruptingPrefsContext(private val delegate: Context) : ContextWrapper(delegate) {
        var failNextGamificationCommit = true
        var failedOnce = false
            private set

        private fun failingEditor(raw: SharedPreferences): SharedPreferences.Editor {
            val rawEditor = raw.edit()
            var proxy: SharedPreferences.Editor? = null
            val handler = InvocationHandler { _, method, args ->
                if (method.name == "commit" && failNextGamificationCommit) {
                    failNextGamificationCommit = false
                    failedOnce = true
                    return@InvocationHandler false
                }
                val result = if (args == null || args.isEmpty()) method.invoke(rawEditor)
                else method.invoke(rawEditor, *args)
                if (result === rawEditor) proxy else result
            }
            proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java), handler) as SharedPreferences.Editor
            return proxy
        }

        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val raw = delegate.getSharedPreferences(name, mode)
            if (name != GamificationStore.STORE) return raw
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java), InvocationHandler { _, method, args ->
                if (method.name == "edit") return@InvocationHandler failingEditor(raw)
                if (args == null || args.isEmpty()) method.invoke(raw) else method.invoke(raw, *args)
            }) as SharedPreferences
        }
    }

    @Test
    fun interruptedChunkMigrationKeepsLegacyChunksAndRetriesOnNextLoad() {
        putLegacyChunks(legacyStateJson(1), "state_v1_")
        val rawPrefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        assertTrue(rawPrefs.all.keys.any { it.startsWith("state_v1_") })
        val interrupted = InterruptingPrefsContext(context)
        val flakyStore = GamificationStore(interrupted)

        val first = flakyStore.load() as GamificationStore.Load.Loaded
        assertTrue("first migration commit must have been interrupted", interrupted.failedOnce)
        assertTrue("legacy chunks must remain valid after interrupted migration", rawPrefs.all.keys.any { it.startsWith("state_v1_") })
        assertFalse("no partial current chunks may be visible", rawPrefs.all.keys.any { it.startsWith(GamificationStore.KEY_PREFIX) })
        assertFalse(first.state.customRules.first { it.ruleId == "custom-kcal-run-g88" }.isEvaluable)

        // Next load retries; migration completes exactly once and preserves the same state/unsupported marker.
        val second = flakyStore.load() as GamificationStore.Load.Loaded
        assertEquals(first.state, second.state)
        assertTrue(rawPrefs.all.keys.any { it.startsWith(GamificationStore.KEY_PREFIX) })
        assertFalse(rawPrefs.all.keys.any { it.startsWith("state_v1_") })
        val third = flakyStore.load() as GamificationStore.Load.Loaded
        assertEquals(first.state, third.state)
    }

    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) findTag(root.getChildAt(index), tag)?.let { return it }
        return null
    }

    private fun collectTexts(root: View): List<String> = buildList {
        fun visit(view: View) {
            if (view is TextView) add(view.text?.toString().orEmpty())
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
    }

    private fun waitForTag(scenario: ActivityScenario<*>, tag: String, timeoutMs: Long = 12_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = false
            try {
                scenario.onActivity { activity -> found = findTag(activity.window.decorView, tag) != null }
            } catch (_: Exception) { }
            if (found) return true
            Thread.sleep(40)
        }
        return false
    }

    @Test
    fun unsupportedLegacyChallengeAndCustomRuleAreShownAsNotEvaluable() {
        putLegacyChunks(legacyStateJson(1), "state_v1_")
        val c = controller()
        ChallengesActivity.controllerFactoryForTest = { c }
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            assertTrue(waitForTag(scenario, "challenge_card_g88-kcal-instance"))
            Thread.sleep(150)
            scenario.onActivity { activity ->
                val card = findTag(activity.window.decorView, "challenge_card_g88-kcal-instance")!!
                val texts = collectTexts(card)
                val unavailable = activity.getString(R.string.gm_status_unavailable)
                assertTrue("status missing: $texts", texts.any { it.contains(unavailable) })
                assertTrue("note missing: $texts", texts.any { it.contains(activity.getString(R.string.gm_unavailable_note)) })
                assertTrue("legacy reason missing: $texts", texts.any { it.contains("active calories") })
                assertFalse("unsupported must not claim success: $texts",
                    texts.any { it == activity.getString(R.string.gm_status_reached) })
            }
            scenario.onActivity { activity -> findTag(activity.window.decorView, "challenge_tab_custom")!!.performClick() }
            assertTrue(waitForTag(scenario, "custom_rule_unavailable_custom-kcal-run-g88"))
            Thread.sleep(150)
            scenario.onActivity { activity ->
                val card = findTag(activity.window.decorView, "custom_rule_unavailable_custom-kcal-run-g88")!!
                val texts = collectTexts(card)
                assertTrue(texts.any { it.contains(activity.getString(R.string.gm_status_unavailable)) })
                assertTrue(texts.any { it.contains(activity.getString(R.string.gm_unavailable_note)) })
            }
        }
    }
}
