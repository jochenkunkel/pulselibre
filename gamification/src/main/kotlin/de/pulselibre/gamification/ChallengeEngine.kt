package de.pulselibre.gamification

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One validated activity record as delivered by the product's activity read path. */
data class ActivityRecord(
    val sourceDeviceId: String,
    val sourceRecordId: String,
    val sportId: Int,
    /** Session start in Unix epoch milliseconds. */
    val startedAtMs: Long,
    /**
     * Explicit moving/active duration in seconds when reliably reported; null means unknown, never elapsed time.
     * An activity can still be valid for count/distance goals when only [elapsedSeconds] is known.
     */
    val durationSeconds: Double?,
    val distanceMeters: Double? = null,
    /**
     * Elapsed session span in seconds (e.g. FIT total_elapsed_time), used only to identify a valid session; never
     * interpreted as moving duration.
     */
    val elapsedSeconds: Double? = null,
)

private sealed interface ActivityIdentity
private data class CompleteSourceIdentity(val deviceId: String, val recordId: String) : ActivityIdentity
private data class IncompleteSourceIdentity(
    val deviceId: String,
    val recordId: String,
    val startedAtMs: Long,
    val sportId: Int,
    val durationSeconds: Double?,
    val elapsedSeconds: Double?,
    val distanceMeters: Double?,
) : ActivityIdentity
private data class PhysicalActivityIdentity(
    val deviceId: String,
    val startedAtMs: Long,
    val sportId: Int,
    val durationSeconds: Double?,
    val elapsedSeconds: Double?,
    val distanceMeters: Double?,
)

/** Daily step counter for one local calendar day. Null means unknown, never zero. */
data class DailyStepRecord(
    val day: LocalDate,
    val steps: Long?,
    val completeness: DayCompleteness = if (steps == null) DayCompleteness.UNKNOWN else DayCompleteness.COMPLETE,
)

/** Daily value plus the source evidence needed to distinguish a lower bound from a completed observation. */
data class ChallengeDailyValue(
    val value: Double?,
    val completeness: DayCompleteness,
)

/**
 * Daily active calories from the validated monitoring counter (FIT 55/19), keyed by local day in the snapshot's
 * frozen zone. Null/absent means unknown, never zero; session total calories are never used here.
 */
typealias DailyActiveCalories = Map<LocalDate, Double?>

/** All source data available for challenge evaluation. Entries may be unsorted or duplicated; the engine normalises. */
data class ChallengeData(
    val activities: List<ActivityRecord> = emptyList(),
    val dailySteps: Map<LocalDate, DailyStepRecord> = emptyMap(),
    val dailyActiveCalories: DailyActiveCalories = emptyMap(),
    /** Completeness for daily active-calorie values; omitted legacy entries with values remain complete. */
    val dailyActiveCaloriesCompleteness: Map<LocalDate, DayCompleteness> = emptyMap(),
) {
    companion object {
        val EMPTY = ChallengeData()
    }
}

/** A rule frozen at acceptance: immutable goals, thresholds, window and local time zone. */
data class ChallengeSnapshot(
    val instanceId: String,
    val schemaVersion: Int = ChallengeRule.SCHEMA_VERSION,
    val rule: ChallengeRule,
    val window: CalendarWindow,
    val zoneId: String,
    val acceptedAtEpochMs: Long,
) {
    val startEpochMs: Long get() = window.startMillis(ZoneId.of(zoneId))
    val endExclusiveEpochMs: Long get() = window.endExclusiveMillis(ZoneId.of(zoneId))

    init {
        require(ChallengeRule.isValidId(instanceId)) { "invalid instanceId '$instanceId'" }
        require(schemaVersion in ChallengeMigrations.LEGACY_RULE_VERSION..ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge snapshot schemaVersion $schemaVersion"
        }
        require(rule.schemaVersion == schemaVersion) {
            "snapshot and rule schema versions must match"
        }
    }
}

sealed interface AcceptanceResult {
    data class Accepted(val snapshot: ChallengeSnapshot, val series: List<ChallengeSnapshot>) : AcceptanceResult
    data class Rejected(val errors: List<String>) : AcceptanceResult
}

object ChallengeSnapshots {
    /**
     * Validates and freezes a rule. Accepted snapshots never change afterwards: later template or preference changes
     * do not alter goals, thresholds or the window.
     */
    fun accept(
        rule: ChallengeRule,
        anchor: LocalDate,
        zoneId: ZoneId,
        acceptedAtEpochMs: Long,
        instanceId: String = rule.ruleId,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(),
    ): AcceptanceResult {
        val errors = validator.validate(rule)
        val capability = validator.capability(rule)
        if (errors.isNotEmpty()) return AcceptanceResult.Rejected(errors)
        if (!capability.supported) return AcceptanceResult.Rejected(capability.reasons)
        if (!ChallengeRule.isValidId(instanceId)) return AcceptanceResult.Rejected(listOf("invalid instanceId '$instanceId'"))
        val snapshot = ChallengeSnapshot(
            instanceId = instanceId,
            rule = rule,
            window = CalendarWindows.resolve(rule.period, anchor),
            zoneId = zoneId.id,
            acceptedAtEpochMs = acceptedAtEpochMs,
        )
        val count = if (rule.repetition.enabled) rule.repetition.maxInstances else 1
        val series = buildList {
            var current = snapshot
            add(current)
            repeat(count - 1) {
                val spec = rule.period
                val next = CalendarWindows.next(spec, current.window)
                current = current.copy(
                    instanceId = "${rule.ruleId}@${next.start.toEpochDay()}",
                    window = next,
                )
                add(current)
            }
        }
        return AcceptanceResult.Accepted(snapshot, series)
    }
}

enum class GoalState { SATISFIED, OPEN, UNKNOWN }

/** Progress of one goal. [current] contains only validated known values; unknown data is flagged separately. */
data class GoalProgress(
    val goalId: String,
    val kind: GoalKind,
    val current: Double,
    val target: Double,
    val satisfied: Boolean,
    val ratio: Double,
    val hasUnknownData: Boolean,
    val qualifyingActivities: Int = 0,
) {
    val state: GoalState get() = when {
        satisfied -> GoalState.SATISFIED
        hasUnknownData -> GoalState.UNKNOWN
        else -> GoalState.OPEN
    }
}

enum class ChallengeStatus { NOT_STARTED, IN_PROGRESS, REACHED, EXPIRED }

data class ChallengeEvaluation(
    val snapshot: ChallengeSnapshot,
    val status: ChallengeStatus,
    val goals: List<GoalProgress>,
    /** Minimum completion ratio across all goals; below 1.0 unless every goal is satisfied. */
    val achievementRatio: Double,
    val medal: MedalTier,
    val hasUnknownData: Boolean,
    val countedActivities: Int,
    val countedDays: Int,
    val remainingMs: Long,
)

/** Normalised challenge inputs reusable across all instances of one zone/read pass (avoids repeated sorting). */
class PreparedChallengeData internal constructor(
    internal val activities: List<ActivityRecord>,
    internal val dailySteps: Map<LocalDate, ChallengeDailyValue>,
    internal val dailyActiveCalories: Map<LocalDate, ChallengeDailyValue>,
)

/**
 * Generic, declarative challenge engine. Every valid combination of [GoalSpec]s is evaluated by the same code; no
 * per-template evaluation classes exist. Output is deterministic for the same inputs and zone.
 */
object ChallengeEngine {
    /**
     * Normalises source data once for a batch of challenge evaluations at one evaluation time. [PreparedChallengeData]
     * is immutable and can be passed to [evaluatePrepared] for multiple snapshots in different windows/zones.
     */
    fun prepare(data: ChallengeData, nowEpochMs: Long): PreparedChallengeData {
        // Future-dated records (clock skew or pre-filled data) never count before they happened. An activity that
        // started in the past but whose reported end lies in the future is still running and is not a completed
        // activity yet; an activity starting exactly at the evaluation instant remains valid for count goals.
        val clean = normaliseActivities(data.activities).filter { completesAt(it, nowEpochMs) }
        val steps = data.dailySteps.mapValues { (_, record) ->
            ChallengeDailyValue(
                record.steps?.takeIf { it >= 0L }?.toDouble(),
                record.completeness,
            )
        }
        val activeCalories = data.dailyActiveCalories.mapValues { (day, value) ->
            ChallengeDailyValue(
                value?.takeIf { it.isFinite() && it >= 0.0 },
                data.dailyActiveCaloriesCompleteness[day]
                    ?: if (value == null) DayCompleteness.UNKNOWN else DayCompleteness.COMPLETE,
            )
        }
        return PreparedChallengeData(clean, steps, activeCalories)
    }

    fun evaluate(
        snapshot: ChallengeSnapshot,
        data: ChallengeData,
        nowEpochMs: Long,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(),
    ): ChallengeEvaluation = evaluatePrepared(snapshot, prepare(data, nowEpochMs), nowEpochMs, validator)

    fun evaluatePrepared(
        snapshot: ChallengeSnapshot,
        prepared: PreparedChallengeData,
        nowEpochMs: Long,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(),
    ): ChallengeEvaluation {
        require(snapshot.schemaVersion == ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge snapshot schemaVersion ${snapshot.schemaVersion}"
        }
        require(snapshot.rule.unavailableReasons.isEmpty()) {
            "stored challenge is not evaluable: ${snapshot.rule.unavailableReasons.joinToString("; ")}"
        }
        val validationErrors = validator.validate(snapshot.rule)
        require(validationErrors.isEmpty()) { "snapshot rule is invalid: ${validationErrors.joinToString("; ")}" }
        val capability = validator.capability(snapshot.rule)
        require(capability.supported) { "snapshot rule is unsupported: ${capability.reasons.joinToString("; ")}" }
        val zone = ZoneId.of(snapshot.zoneId)
        val window = snapshot.window
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val startEpochMs = snapshot.startEpochMs
        val endExclusiveEpochMs = snapshot.endExclusiveEpochMs
        val notStarted = nowEpochMs < startEpochMs

        // Activities are sorted by startedAtMs in prepared data; the snapshot window is a half-open epoch range.
        val inWindow = sliceByStart(prepared.activities, startEpochMs, endExclusiveEpochMs)

        val progress = snapshot.rule.goals.map { goal ->
            evaluateGoal(goal, inWindow, prepared.dailySteps, prepared.dailyActiveCalories, window, zone, today)
        }
        val allSatisfied = !notStarted && progress.isNotEmpty() && progress.all { it.satisfied }
        val minRatio = progress.minOfOrNull { it.ratio } ?: 0.0
        val medal = if (allSatisfied) snapshot.rule.medals.tierFor(minRatio) else MedalTier.NONE
        val status = when {
            notStarted -> ChallengeStatus.NOT_STARTED
            allSatisfied -> ChallengeStatus.REACHED
            nowEpochMs >= endExclusiveEpochMs -> ChallengeStatus.EXPIRED
            else -> ChallengeStatus.IN_PROGRESS
        }
        return ChallengeEvaluation(
            snapshot = snapshot,
            status = status,
            goals = progress,
            achievementRatio = minRatio,
            medal = medal,
            hasUnknownData = progress.any { it.hasUnknownData },
            countedActivities = inWindow.size,
            countedDays = inWindow.map { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() }.toSet().size,
            remainingMs = (endExclusiveEpochMs - nowEpochMs).coerceAtLeast(0L),
        )
    }

    private fun sliceByStart(activities: List<ActivityRecord>, startEpochMs: Long, endExclusiveEpochMs: Long): List<ActivityRecord> {
        if (startEpochMs >= endExclusiveEpochMs) return emptyList()
        val from = lowerBound(activities, startEpochMs)
        val to = lowerBound(activities, endExclusiveEpochMs)
        return if (from >= to) emptyList() else activities.subList(from, to)
    }

    private fun lowerBound(activities: List<ActivityRecord>, targetEpochMs: Long): Int {
        var low = 0
        var high = activities.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (activities[mid].startedAtMs < targetEpochMs) low = mid + 1 else high = mid
        }
        return low
    }

    /**
     * Removes invalid activities and deterministic duplicates. Duplicate detection uses the explicit source
     * identity ([ActivityRecord.sourceDeviceId] + [ActivityRecord.sourceRecordId]), never sport/start time alone:
     * distinct devices or session records with the same start remain distinct activities. A positive moving
     * duration or positive elapsed session span is required; a null moving duration stays unknown and is never
     * replaced by elapsed time. Metrics missing on the representative are merged from same-identity copies.
     */
    internal fun normaliseActivities(activities: List<ActivityRecord>): List<ActivityRecord> {
        val valid = activities.filter { a ->
            val durationOk = a.durationSeconds == null ||
                (a.durationSeconds.isFinite() && a.durationSeconds > 0.0)
            val elapsedOk = a.elapsedSeconds == null ||
                (a.elapsedSeconds.isFinite() && a.elapsedSeconds > 0.0)
            val hasPositiveSpan = (a.durationSeconds != null && a.durationSeconds > 0.0) ||
                (a.elapsedSeconds != null && a.elapsedSeconds > 0.0)
            a.startedAtMs >= 0L && a.sportId >= 0 && durationOk && elapsedOk && hasPositiveSpan &&
                (a.distanceMeters == null || (a.distanceMeters.isFinite() && a.distanceMeters >= 0.0))
        }
        val grouped = valid.groupBy { a ->
            if (a.sourceDeviceId.isNotBlank() && a.sourceRecordId.isNotBlank()) {
                CompleteSourceIdentity(a.sourceDeviceId, a.sourceRecordId)
            } else {
                // Incomplete source identity cannot identify every record for a device. Use only a stable
                // fingerprint of the information actually present; never a process/random surrogate.
                IncompleteSourceIdentity(
                    a.sourceDeviceId,
                    a.sourceRecordId,
                    a.startedAtMs,
                    a.sportId,
                    a.durationSeconds,
                    a.elapsedSeconds,
                    a.distanceMeters,
                )
            }
        }
        val onePerSource = grouped.values.flatMap { group ->
            val ordered = group.sortedWith(activityOrder)
            // Same source identity with contradictory record contents is not safe to merge. Keep deterministic
            // distinct records so one activity's measurements can never be borrowed by another.
            val hasConflict = ordered.indices.any { left ->
                (left + 1 until ordered.size).any { right ->
                    sourceRecordsConflict(ordered[left], ordered[right])
                }
            }
            if (hasConflict) {
                ordered.distinct()
            } else {
                val first = ordered.first()
                listOf(first.copy(
                    durationSeconds = ordered.firstNotNullOfOrNull { it.durationSeconds },
                    elapsedSeconds = ordered.firstNotNullOfOrNull { it.elapsedSeconds },
                    distanceMeters = ordered.firstNotNullOfOrNull { it.distanceMeters },
                ))
            }
        }
        // The same physical activity imported from an overlapping/re-encoded FIT file has a different source file
        // hash/record id but the same device and exactly the same content. One device cannot record two distinct
        // sessions starting at the same instant; different devices or differing values stay distinct (no guessing).
        val onePerPhysicalActivity = onePerSource.groupBy { a ->
            PhysicalActivityIdentity(
                a.sourceDeviceId,
                a.startedAtMs,
                a.sportId,
                a.durationSeconds,
                a.elapsedSeconds,
                a.distanceMeters,
            )
        }.values.map { group ->
            group.sortedWith(activityOrder).first()
        }
        return onePerPhysicalActivity.sortedWith(compareBy<ActivityRecord> { it.startedAtMs }
            .thenBy { it.sportId }.thenBy { it.sourceDeviceId }.thenBy { it.sourceRecordId })
    }

    private val activityOrder = compareBy<ActivityRecord> { it.sourceDeviceId }
        .thenBy { it.sourceRecordId }
        .thenBy { it.startedAtMs }
        .thenBy { it.sportId }
        .thenBy { it.durationSeconds }
        .thenBy { it.elapsedSeconds }
        .thenBy { it.distanceMeters }

    private fun sourceRecordsConflict(left: ActivityRecord, right: ActivityRecord): Boolean =
        left.startedAtMs != right.startedAtMs ||
            left.sportId != right.sportId ||
            (left.durationSeconds != null && right.durationSeconds != null &&
                left.durationSeconds != right.durationSeconds) ||
            (left.elapsedSeconds != null && right.elapsedSeconds != null &&
                left.elapsedSeconds != right.elapsedSeconds) ||
            (left.distanceMeters != null && right.distanceMeters != null &&
                left.distanceMeters != right.distanceMeters)

    /** True only when the activity's known session span ended no later than [nowEpochMs]. */
    private fun completesAt(activity: ActivityRecord, nowEpochMs: Long): Boolean {
        if (activity.startedAtMs > nowEpochMs) return false
        val spanMs = listOfNotNull(
            activity.durationSeconds?.takeIf { it.isFinite() && it > 0.0 }?.times(1000.0),
            activity.elapsedSeconds?.takeIf { it.isFinite() && it > 0.0 }?.times(1000.0),
        ).maxOrNull() ?: return true
        return activity.startedAtMs.toDouble() + spanMs <= nowEpochMs.toDouble()
    }

    private fun evaluateGoal(
        goal: GoalSpec,
        activities: List<ActivityRecord>,
        dailySteps: Map<LocalDate, ChallengeDailyValue>,
        dailyActiveCalories: Map<LocalDate, ChallengeDailyValue>,
        window: CalendarWindow,
        zone: ZoneId,
        today: LocalDate,
    ): GoalProgress {
        val sportMatching = activities.filter { goal.matchesSport(it.sportId) }
        var minimumUnknown = false
        val qualifying = sportMatching.filter { activity ->
            val durationOk = when (val min = goal.minActivityDurationSeconds) {
                null -> true
                else -> {
                    val actual = activity.durationSeconds
                    if (actual == null) { minimumUnknown = true; false } else actual + EPSILON >= min
                }
            }
            val distanceOk = when (val min = goal.minActivityDistanceMeters) {
                null -> true
                else -> {
                    val actual = activity.distanceMeters
                    if (actual == null) { minimumUnknown = true; false } else actual + EPSILON >= min
                }
            }
            durationOk && distanceOk
        }
        fun result(current: Double, unknown: Boolean, qualifyingCount: Int = qualifying.size): GoalProgress {
            val effectiveUnknown = unknown || minimumUnknown
            val target = goal.target
            val ratio = if (target > 0.0) current / target else 0.0
            return GoalProgress(
                goalId = goal.id,
                kind = goal.kind,
                current = current,
                target = target,
                satisfied = current + EPSILON >= target,
                ratio = ratio,
                hasUnknownData = effectiveUnknown,
                qualifyingActivities = qualifyingCount,
            )
        }
        return when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> result(qualifying.size.toDouble(), false)
            GoalKind.TOTAL_DISTANCE_METERS -> {
                val missing = qualifying.any { it.distanceMeters == null }
                result(qualifying.sumOf { it.distanceMeters ?: 0.0 }, missing)
            }
            GoalKind.TOTAL_DURATION_SECONDS -> {
                val missing = qualifying.any { it.durationSeconds == null }
                result(qualifying.sumOf { it.durationSeconds ?: 0.0 }, missing)
            }
            GoalKind.ACTIVE_CALORIES_KCAL -> {
                var sum = 0.0
                var missingOrUnknown = false
                var partial = false
                val elapsedEndExclusive = if (window.endExclusive.isBefore(today.plusDays(1))) {
                    window.endExclusive
                } else today.plusDays(1)
                var day = window.start
                while (day.isBefore(elapsedEndExclusive)) {
                    val daily = dailyActiveCalories[day]
                    val value = daily?.value?.takeIf {
                        daily.completeness == DayCompleteness.COMPLETE ||
                            daily.completeness == DayCompleteness.PARTIAL
                    }
                    if (value == null) missingOrUnknown = true else {
                        sum += value
                        if (daily.completeness == DayCompleteness.PARTIAL) partial = true
                    }
                    day = day.plusDays(1)
                }
                result(
                    sum,
                    missingOrUnknown || (partial && sum + EPSILON < goal.target),
                    qualifyingCount = 0,
                )
            }
            GoalKind.STEPS -> {
                var sum = 0.0
                var missingOrUnknown = false
                var partial = false
                // Only elapsed local days (including the running current day) may contribute; future days never count.
                val elapsedEndExclusive = if (window.endExclusive.isBefore(today.plusDays(1))) window.endExclusive else today.plusDays(1)
                var day = window.start
                while (day.isBefore(elapsedEndExclusive)) {
                    val daily = dailySteps[day]
                    val value = daily?.value?.takeIf {
                        daily.completeness == DayCompleteness.COMPLETE ||
                            daily.completeness == DayCompleteness.PARTIAL
                    }
                    if (value == null) missingOrUnknown = true else {
                        sum += value
                        if (daily.completeness == DayCompleteness.PARTIAL) partial = true
                    }
                    day = day.plusDays(1)
                }
                result(
                    sum,
                    missingOrUnknown || (partial && sum + EPSILON < goal.target),
                    qualifyingCount = 0,
                )
            }
            GoalKind.DISTINCT_SPORTS -> {
                val known = qualifying.map { it.sportId }.filter { it != SportIds.GENERIC }.toSet()
                val unknown = qualifying.any { it.sportId == SportIds.GENERIC } || known.isEmpty()
                result(known.size.toDouble(), unknown)
            }
            GoalKind.DISTINCT_ACTIVE_DAYS -> {
                val days = qualifying.map { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() }.toSet()
                result(days.size.toDouble(), false, qualifyingCount = qualifying.size)
            }
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> {
                val minPerSport = goal.perSportMinActivities ?: 1
                val bySport = qualifying.filter { it.sportId != SportIds.GENERIC }.groupBy { it.sportId }
                val enough = bySport.count { (_, list) -> list.size >= minPerSport }
                val unknown = qualifying.any { it.sportId == SportIds.GENERIC } ||
                    bySport.any { (_, list) -> list.size < minPerSport }
                result(enough.toDouble(), unknown)
            }
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                val metric = goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS
                val values = qualifying.map {
                    when (metric) {
                        SingleActivityMetric.DISTANCE_METERS -> it.distanceMeters
                        SingleActivityMetric.DURATION_SECONDS -> it.durationSeconds
                    }
                }
                val unknown = values.any { it == null }
                result(values.filterNotNull().maxOrNull() ?: 0.0, unknown)
            }
        }
    }

    private const val EPSILON = 1e-9
}
