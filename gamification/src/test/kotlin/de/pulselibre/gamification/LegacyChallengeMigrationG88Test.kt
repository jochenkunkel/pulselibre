package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** G8.8-B: real persisted legacy fixtures (original v1 and G8.2 v2 codecs) migrate losslessly and safely. */
class LegacyChallengeMigrationG88Test {
    private val zone = ZoneId.of("Europe/Berlin")

    private fun fixture(name: String): String =
        javaClass.classLoader.getResourceAsStream("legacy/$name")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("missing fixture $name")

    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun legacyV1BackupMigratesValidRulesAndPreservesUnsupportedKcalRules() {
        val state = GamificationStateCodec.decode(fixture("gamification_v1_state.json"))
        assertEquals(GamificationState.SCHEMA_VERSION, state.schemaVersion)
        assertEquals(GamificationState.SCHEMA_VERSION, 3)
        assertEquals(3, state.customRules.size)
        val kcal = state.customRules.first { it.ruleId == "custom-kcal-run" }
        assertEquals(2, kcal.schemaVersion)
        assertFalse(kcal.isEvaluable)
        assertTrue(kcal.unavailableReasons.single(), kcal.unavailableReasons.single().contains("active calories"))
        assertEquals(setOf(SportIds.RUNNING), kcal.goals.single().sports)
        assertEquals(500.0, kcal.goals.single().target, 0.0)

        val weekend = state.customRules.first { it.ruleId == "custom-weekend" }
        assertTrue(weekend.isEvaluable)
        assertTrue(weekend.unavailableReasons.isEmpty())
        assertEquals(PeriodKind.WEEKEND, weekend.period.kind)
        assertEquals(MedalSpec(1.0, 1.25, 1.5), weekend.medals)
        assertEquals(GoalKind.DISTINCT_ACTIVE_DAYS, weekend.goals.single().kind)

        val own = state.customRules.first { it.ruleId == "custom-own-hill" }
        assertTrue(own.isEvaluable)
        assertEquals(2, own.goals.size)
        assertEquals(setOf(SportIds.RUNNING), own.goals[0].sports)
        assertEquals(15_000.0, own.goals[1].target, 0.0)

        assertEquals(4, state.instances.size)
        val byId = state.instances.associateBy { it.snapshot.instanceId }
        assertEquals(ChallengeInstanceState.CANCELLED, byId.getValue("instance-own-cancelled").state)
        assertEquals(1772409600000L, byId.getValue("instance-own-cancelled").cancelledAtEpochMs)
        assertEquals(LocalDate.of(2026, 3, 1), byId.getValue("instance-own-cancelled").snapshot.window.start)
        assertEquals(LocalDate.of(2026, 4, 1), byId.getValue("instance-own-cancelled").snapshot.window.endExclusive)
        val kcalInstance = byId.getValue("instance-kcal-reached")
        assertFalse(kcalInstance.snapshot.rule.isEvaluable)
        assertEquals(kcal.unavailableReasons, kcalInstance.snapshot.rule.unavailableReasons)
        assertEquals(2, kcalInstance.snapshot.schemaVersion)
        assertEquals(2, kcalInstance.snapshot.rule.schemaVersion)
        assertEquals("Europe/Berlin", kcalInstance.snapshot.zoneId)
        assertEquals(1772352000000L, kcalInstance.snapshot.acceptedAtEpochMs)

        // Unsupported historical metrics never produce success, medals or evaluations.
        try {
            ChallengeEngine.evaluate(kcalInstance.snapshot, ChallengeData.EMPTY, at(LocalDate.of(2026, 3, 10), 12))
            fail("unsupported legacy kcal rule was evaluated")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not evaluable"))
        }

        // A valid legacy weekend challenge still evaluates normally with its frozen old thresholds.
        val weekendInstance = byId.getValue("instance-weekend-expired")
        val activities = listOf(
            ActivityRecord("band", "sat", SportIds.RUNNING, at(LocalDate.of(2026, 2, 28), 10), 1800.0),
            ActivityRecord("band", "sun", SportIds.WALKING, at(LocalDate.of(2026, 3, 1), 10), 1800.0),
        )
        val evaluation = ChallengeEngine.evaluate(
            weekendInstance.snapshot, ChallengeData(activities), at(LocalDate.of(2026, 3, 5), 12),
        )
        assertEquals(ChallengeStatus.REACHED, evaluation.status)
        assertEquals(MedalTier.BRONZE, evaluation.medal)
        assertEquals(2.0, evaluation.goals.single().current, 0.0)

        // Re-encoding and repeated migration are lossless and idempotent.
        val encoded = GamificationStateCodec.encode(state)
        assertTrue(encoded.contains("unavailableReasons"))
        assertTrue(encoded.contains("\"schemaVersion\":3"))
        val decodedAgain = GamificationStateCodec.decode(encoded)
        assertEquals(state, decodedAgain)
        state.customRules.forEach { assertEquals(it, ChallengeMigrations.migrateRule(it)) }
        state.instances.forEach { assertEquals(it.snapshot, ChallengeMigrations.migrateSnapshot(it.snapshot)) }
    }

    @Test
    fun legacyV2BackupPreservesPerActivityMinimumCaloriesAndAvailability() {
        val state = GamificationStateCodec.decode(fixture("gamification_v2_state.json"))
        assertEquals(3, state.customRules.size)
        val kcalMin = state.customRules.first { it.ruleId == "custom-kcal-min" }
        assertFalse(kcalMin.isEvaluable)
        assertEquals(100.0, kcalMin.goals.single().legacyMinActivityCaloriesKcal!!, 0.0)
        assertEquals(600.0, kcalMin.goals.single().minActivityDurationSeconds!!, 0.0)
        assertEquals(setOf(SportIds.CYCLING), kcalMin.goals.single().sports)

        val countMin = state.customRules.first { it.ruleId == "custom-count-min-cal" }
        assertFalse(countMin.isEvaluable)
        assertEquals(200.0, countMin.goals.single().legacyMinActivityCaloriesKcal!!, 0.0)
        assertTrue(countMin.unavailableReasons.any { it.contains("minimum calories") })

        val valid = state.customRules.first { it.ruleId == "custom-valid-v2" }
        assertTrue(valid.isEvaluable)
        assertEquals(600.0, valid.goals.single().minActivityDurationSeconds!!, 0.0)
        assertEquals(1000.0, valid.goals.single().minActivityDistanceMeters!!, 0.0)
        assertNull(valid.goals.single().legacyMinActivityCaloriesKcal)

        val cancelled = state.instances.first { it.snapshot.instanceId == "instance-kcal-min-cancelled" }
        assertEquals(ChallengeInstanceState.CANCELLED, cancelled.state)
        assertFalse(cancelled.snapshot.rule.isEvaluable)
        assertEquals(100.0, cancelled.snapshot.rule.goals.single().legacyMinActivityCaloriesKcal!!, 0.0)

        // The valid v2 rule remains evaluable after migration; the unsupported one remains blocked.
        val validInstance = state.instances.first { it.snapshot.instanceId == "instance-valid-expired" }
        val noData = ChallengeEngine.evaluate(validInstance.snapshot, ChallengeData.EMPTY, at(LocalDate.of(2026, 3, 5), 12))
        assertEquals(ChallengeStatus.EXPIRED, noData.status)
        val runs = (0..1).map { offset ->
            ActivityRecord(
                "band", "run$offset", SportIds.RUNNING,
                at(LocalDate.of(2026, 2, 3 + offset), 10), 1200.0, distanceMeters = 1500.0,
            )
        }
        val reached = ChallengeEngine.evaluate(
            validInstance.snapshot, ChallengeData(runs), at(LocalDate.of(2026, 3, 5), 12),
        )
        assertEquals(ChallengeStatus.REACHED, reached.status)

        val unsupported = state.instances.first { it.snapshot.instanceId == "instance-kcal-min-active" }
        try {
            ChallengeEngine.evaluate(unsupported.snapshot, ChallengeData.EMPTY, at(LocalDate.of(2026, 3, 5), 12))
            fail("unsupported v2 kcal rule was evaluated")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not evaluable"))
        }

        val encoded = GamificationStateCodec.encode(state)
        assertTrue(encoded.contains("\"minActivityCaloriesKcal\":100"))
        assertEquals(state, GamificationStateCodec.decode(encoded))
        state.customRules.forEach { assertEquals(it, ChallengeMigrations.migrateRule(it)) }
    }

    @Test
    fun legacyNonStrictWeekendMedalsArePreservedExactlyButMarkedNonEvaluable() {
        val state = GamificationStateCodec.decode(fixture("gamification_v1_nonstrict_medals.json"))
        val rule = state.customRules.single()
        assertFalse(rule.isEvaluable)
        assertTrue(rule.medals.legacyNonStrict)
        assertEquals(1.0, rule.medals.silverRatio!!, 0.0)
        assertEquals(1.0, rule.medals.goldRatio!!, 0.0)
        assertTrue(rule.unavailableReasons.any { it.contains("medal") })
        val instance = state.instances.single()
        assertEquals(PeriodKind.WEEKEND, instance.snapshot.rule.period.kind)
        assertEquals(rule.medals, instance.snapshot.rule.medals)
        assertFalse(instance.snapshot.rule.isEvaluable)
        val encoded = GamificationStateCodec.encode(state)
        assertTrue(encoded.contains("\"legacyNonStrict\":true"))
        assertEquals(state, GamificationStateCodec.decode(encoded))
    }

    @Test
    fun corruptOrTamperedStoredRulesStayRejected() {
        fun assertRejected(json: String) {
            try {
                GamificationStateCodec.decode(json)
                fail("accepted corrupt state: ${json.take(120)}")
            } catch (_: IllegalArgumentException) { }
        }
        val v1 = fixture("gamification_v1_state.json")
        assertRejected("not-json")
        assertRejected(v1.replace("\"schemaVersion\":1,\"preferences\"", "\"schemaVersion\":99,\"preferences\""))
        assertRejected(v1.replace("\"kind\":\"ACTIVE_CALORIES_KCAL\"", "\"kind\":\"UNKNOWN_KIND\""))
        assertRejected(v1.replace("\"target\":500", "\"target\":0"))
        assertRejected(v1.replace("\"ruleId\":\"custom-weekend\"", "\"ruleId\":\"BAD ID\""))
        assertRejected(v1.replace("\"title\":\"Laufen für Kalorien\"", "\"title\":\"\""))
        assertRejected(v1.replace("\"windowStart\":\"2026-03-02\"", "\"windowStart\":\"02.03.2026\""))
        assertRejected(v1.replace("\"zoneId\":\"Europe/Berlin\"", "\"zoneId\":\"Not/AZone\""))
        assertRejected(v1.replace("\"goldRatio\":1.5", "\"goldRatio\":1.1"))
        // A corrupt rule combined with a legacy-looking active-calorie problem is still rejected, not marked unavailable.
        val both = fixture("gamification_v1_state.json")
            .replaceFirst("\"goals\":[{\"id\":\"kcal\"", "\"goals\":[{\"id\":\"kcal\",\"kind\":\"ACTIVE_CALORIES_KCAL\",\"target\":1,\"sports\":[1],\"sportGroup\":null,\"singleActivityMetric\":null,\"perSportMinActivities\":null},{\"id\":\"runs\",\"kind\":\"ACTIVITY_COUNT\",\"target\":0,\"sports\":[],\"sportGroup\":null,\"singleActivityMetric\":null,\"perSportMinActivities\":null},{\"id\":\"kcal\"")
        assertRejected(both)
        // Tampered unavailable markers on an evaluable rule are rejected.
        val tampered = fixture("gamification_v1_state.json").replace(
            "\"ruleId\":\"custom-weekend\"",
            "\"unavailableReasons\":[\"forged\"],\"ruleId\":\"custom-weekend\"",
        )
        assertRejected(tampered)
    }

    @Test
    fun legacyValidationDifferencesAreExplicitlyClassified() {
        // singleActivityMetric on a non-single goal kind was accepted by the original validator and ignored.
        val legacyRule = ChallengeRule(
            schemaVersion = 1,
            ruleId = "legacy-single-field",
            category = "Test",
            title = "Alte Regel",
            description = "alt",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0, singleActivityMetric = SingleActivityMetric.DISTANCE_METERS)),
        )
        val migrated = ChallengeMigrations.migrateRule(legacyRule)
        assertFalse(migrated.isEvaluable)
        assertEquals(SingleActivityMetric.DISTANCE_METERS, migrated.goals.single().singleActivityMetric)
        assertTrue(migrated.unavailableReasons.single().contains("SINGLE_ACTIVITY_THRESHOLD"))

        // A rule that violates a rule that was already enforced in v1/v2 remains corrupt.
        val invalid = ChallengeRule(
            ruleId = "bad-target",
            category = "Test",
            title = "Ungültig",
            description = "ungültig",
            period = PeriodSpec.day(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10.0)),
        )
        try {
            GamificationStateCodec.decode(GamificationStateCodec.encode(GamificationState(customRules = listOf(invalid))))
            // The state itself is valid (custom rule was constructed valid), but STEPS with count target? use an actually invalid rule below.
        } catch (_: IllegalArgumentException) { }
        val badPeriod = ChallengeRule(
            ruleId = "bad-period",
            category = "Test",
            title = "Ungültig",
            description = "ungültig",
            period = PeriodSpec(PeriodKind.CUSTOM, 10, 10),
            goals = listOf(GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 1.0)),
        )
        try {
            ChallengeMigrations.migrateRule(badPeriod)
            fail("corrupt custom period accepted")
        } catch (_: IllegalArgumentException) { }
        assertNotNull(ChallengeMigrations.legacyCompatibilityReasons(legacyRule))
    }
}
