package de.pulselibre.gamification

/**
 * Single conversion point for custom-challenge configurator inputs. User-entered target/minimum values are
 * displayed in km/minutes/counts/kcal, while [GoalSpec] stores base units (metres, seconds, kcal).
 */
object ChallengeInputUnits {
    fun targetValue(kind: GoalKind, input: Double, singleMetric: SingleActivityMetric? = null): Double {
        require(input.isFinite() && input > 0.0) { "target input must be positive and finite" }
        return when (kind) {
            GoalKind.TOTAL_DISTANCE_METERS -> input * 1000.0
            GoalKind.TOTAL_DURATION_SECONDS -> input * 60.0
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when (singleMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                SingleActivityMetric.DISTANCE_METERS -> input * 1000.0
                SingleActivityMetric.DURATION_SECONDS -> input * 60.0
            }
            else -> input
        }
    }

    fun minimumDurationSeconds(minutes: Double?): Double? =
        minutes?.let { require(it.isFinite() && it > 0.0); it * 60.0 }

    fun minimumDistanceMeters(km: Double?): Double? =
        km?.let { require(it.isFinite() && it > 0.0); it * 1000.0 }
}
