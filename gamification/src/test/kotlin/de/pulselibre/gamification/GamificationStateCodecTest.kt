package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class GamificationStateCodecTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 12, 25)

    private fun sampleState(): GamificationState {
        val rule = ChallengeCatalog.byNumber(91)!!.rule.copy(
            repetition = RepetitionSpec(enabled = true, interval = PeriodKind.MONTH, maxInstances = 2),
        )
        val accepted = ChallengeSnapshots.accept(rule, today, zone, 1_000L, "my-combo@1") as AcceptanceResult.Accepted
        val custom = ChallengeRule(
            ruleId = "custom-rowing",
            category = "Eigene",
            title = "Rudern \"Ziel\" & mehr\nZeile",
            description = "Eigene Beschreibung mit Umlauten äöüß und Emoji \uD83D\uDE00",
            period = PeriodSpec.custom(today, today.plusDays(10)),
            goals = listOf(
                GoalSpec("rows", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.ROWING)),
                GoalSpec("dist", GoalKind.TOTAL_DISTANCE_METERS, 12_500.5, sports = setOf(SportIds.ROWING)),
                GoalSpec("each", GoalKind.SPORTS_WITH_MIN_ACTIVITIES, 2.0, perSportMinActivities = 2),
            ),
            difficulty = Difficulty.CHALLENGING,
        )
        val prefs = StreakPreferences(
            gamificationEnabled = true,
            challengesEnabled = true,
            streaksEnabled = true,
            showOnHome = false,
            enabledMetrics = setOf(StreakMetric.STEPS, StreakMetric.ACTIVE_CALORIES_KCAL),
            stepDynamicCap = 9_500,
            histories = mapOf(
                StreakMetric.STEPS to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(2026, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
                    GoalHistoryEntry(LocalDate.of(2026, 6, 1), StreakGoalSettings.stepsDynamic(11_000)),
                )),
                StreakMetric.ACTIVE_CALORIES_KCAL to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(2026, 7, 1), StreakGoalSettings.activeCalories(450.0)),
                )),
                StreakMetric.ACTIVE_MINUTES to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(2026, 1, 1), StreakGoalSettings.activeMinutes(30.0)),
                )),
                StreakMetric.ENERGY_LEVEL to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(2026, 1, 1), StreakGoalSettings.energyLevel()),
                )),
            ),
            pauseDates = setOf(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 11, 3)),
        )
        return GamificationState(
            preferences = prefs,
            customRules = listOf(rule, custom),
            instances = listOf(
                ChallengeInstance(accepted.snapshot),
                ChallengeInstance(snapshotOf(custom), ChallengeInstanceState.CANCELLED, 5_000L, 6_000L),
            ),
            suggestionNonce = 42L,
        )
    }

    private fun snapshotOf(rule: ChallengeRule): ChallengeSnapshot =
        ChallengeSnapshot("custom-instance", rule.schemaVersion, rule, CalendarWindow(today, today.plusDays(10)), zone.id, 2_000L)

    @Test fun roundTripPreservesAllFields() {
        val state = sampleState()
        val encoded = GamificationStateCodec.encode(state)
        val decoded = GamificationStateCodec.decode(encoded)
        assertEquals(state, decoded)
        assertEquals(encoded, GamificationStateCodec.encode(decoded))
        assertTrue(encoded.contains("custom-rowing"))
        assertTrue(encoded.contains("\\n"))
        assertTrue(encoded.contains("\\\"Ziel\\\""))
    }

    @Test fun decodeRejectsUnknownSchemaAndMalformedInput() {
        val encoded = GamificationStateCodec.encode(sampleState())
        fun failsWith(text: String, fragment: String? = null): Boolean = try {
            GamificationStateCodec.decode(text); false
        } catch (e: IllegalArgumentException) {
            fragment == null || (e.message ?: "").contains(fragment)
        }
        assertTrue(failsWith("not json"))
        assertTrue(failsWith("{}", "schemaVersion"))
        assertTrue(failsWith(encoded.replaceFirst("\"schemaVersion\":3", "\"schemaVersion\":99")))
        assertTrue(failsWith(encoded.dropLast(1)))
        assertTrue(failsWith(encoded.replace("\"instances\":[", "\"instances\":[{},", ignoreCase = false)))
        assertTrue(failsWith(encoded.replace("\"kind\":\"MONTH\"", "\"kind\":\"FORTNIGHT\"")))
        assertTrue(failsWith(encoded.replace("\"zoneId\":\"Europe/Berlin\"", "\"zoneId\":\"Not/AZone\"")))
        assertTrue(failsWith(encoded.replace("\"effectiveFrom\":\"2026-06-01\"", "\"effectiveFrom\":\"01.06.2026\"")))
    }

    @Test fun decodedStateStillEvaluatesChallengesAndStreaksDeterministically() {
        val state = GamificationStateCodec.decode(GamificationStateCodec.encode(sampleState()))
        val instance = state.instances.first { it.state == ChallengeInstanceState.ACTIVE }
        val runs = (0..1).map { offset ->
            val day = today.plusDays(offset.toLong())
            ActivityRecord("d", "r$offset", SportIds.RUNNING, day.atStartOfDay(zone).toInstant().toEpochMilli() + 3_600_000L, 1800.0)
        }
        val hikes = (0..2).map { offset ->
            val day = today.plusDays(offset.toLong())
            ActivityRecord("d", "h$offset", SportIds.HIKING, day.atStartOfDay(zone).toInstant().toEpochMilli() + 7_200_000L, 3600.0)
        }
        val evaluationNow = today.plusDays(3).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val evaluation = ChallengeEngine.evaluate(instance.snapshot, ChallengeData(runs + hikes), evaluationNow)
        assertEquals(ChallengeStatus.REACHED, evaluation.status)
        assertTrue(evaluation.medal != MedalTier.NONE)

        val prefs = state.preferences
        val history = prefs.historyFor(StreakMetric.STEPS)
        val streak = StreakEngine.evaluate(
            history,
            StreakDataMapper.fromDailyValues(
                StreakMetric.STEPS,
                mapOf(today.minusDays(1) to 12_000.0, today to 12_000.0),
                today,
                dynamicStepGoals = mapOf(today.minusDays(1) to 11_000, today to 11_000),
                completeness = mapOf(today.minusDays(1) to DayCompleteness.COMPLETE, today to DayCompleteness.PARTIAL),
            ),
            today,
            pauseDates = prefs.pauseDates,
        )
        // 24.12. is a stored voluntary pause (neutral), 25.12. is reached under the frozen dynamic goal.
        assertEquals(1, streak.currentStreak)
        assertEquals(1, streak.totalPausedDays)
        assertEquals(DayState.PAUSED, streak.days.first { it.day == today.minusDays(1) }.state)
    }

    @Test fun defaultStateIsSafeAndHasNoChallengesOrPauses() {
        val state = GamificationState()
        val decoded = GamificationStateCodec.decode(GamificationStateCodec.encode(state))
        assertEquals(state, decoded)
        assertTrue(decoded.instances.isEmpty())
        assertTrue(decoded.customRules.isEmpty())
        // A bare domain default does not invent any enabled metric or dated goal history; the app controller
        // initializes a fresh installation with an explicit install-day default (G8.8-D).
        assertTrue(decoded.preferences.enabledMetrics.isEmpty())
        assertTrue(decoded.preferences.histories.isEmpty())
        assertTrue(decoded.preferences.streaksEnabled)
        assertTrue(decoded.preferences.challengesEnabled)
        assertFalse(decoded.preferences.pauseDates.isNotEmpty())
        assertEquals(12_000, (StreakPreferences.defaultHistory(StreakMetric.STEPS).entries.last().settings.stepRule as StepGoalRule.Fixed).steps)
    }
}

class GamificationStateChunksTest {
    @Test fun splitAndJoinPreserveTextIncludingSurrogatePairs() {
        val text = "a".repeat(9_999) + "\uD83D\uDE00" + "b".repeat(20_000)
        val chunks = GamificationStateChunks.split(text, chunkSize = 10_000)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 10_000 })
        assertEquals(text, GamificationStateChunks.join(chunks))
        // No chunk ends with a lone high surrogate.
        for (chunk in chunks) {
            assertFalse(chunk.isNotEmpty() && Character.isHighSurrogate(chunk.last()))
        }
        assertEquals(listOf(""), GamificationStateChunks.split(""))
        assertEquals("abc", GamificationStateChunks.join(listOf("a", "bc")))
    }

    @Test fun oversizedTextIsRejected() {
        var rejected = false
        try {
            GamificationStateChunks.split("x".repeat(GamificationStateChunks.MAX_CHUNKS * 10 + 1), chunkSize = 10)
        } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }
}
