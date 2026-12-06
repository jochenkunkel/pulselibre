package de.pulselibre

import kotlin.math.abs

/**
 * #1022: the #951 forecast shown as a balance trend. No second energy model: every number comes from
 * [EnergyLevelForecast.Result].
 *
 * Expected use today = resting energy + projected active energy. Supply = the entered intake, or, without one,
 * the assumption "normal diet" = resting energy + the usual active-energy baseline. Balance = supply - use:
 * negative is a deficit tendency (left), positive a surplus tendency (right). This is a planning estimate, never a
 * measured deficit or a weight result.
 */
internal object EnergyBalanceTrend {
    /** Half width of the scale: a balance of ±750 kcal (the #951 margin limit) reaches the end. */
    const val SCALE_KCAL = 750.0
    /** Balances within ±150 kcal count as "balance / maintain". */
    const val BALANCE_KCAL = 150.0

    enum class Zone { DEFICIT, BALANCE, SURPLUS }

    data class Trend(
        val balanceKcal: Int,
        /** -1 (far deficit) … 0 (balance) … +1 (far surplus). */
        val position: Float,
        val zone: Zone,
        /** True when the forecast's own uncertainty is larger than the distance to balance. */
        val uncertain: Boolean,
        val assumedNormalDiet: Boolean
    )

    fun of(r: EnergyLevelForecast.Result?): Trend? {
        if (r == null || r.status == EnergyLevelForecast.Status.UNAVAILABLE) return null
        val bmr = r.bmrKcal ?: return null
        val projected = r.projectedActiveKcal ?: return null
        val intakeMode = r.targetSource == "intake"
        val supply = if (intakeMode) {
            val target = r.targetActiveKcal ?: return null
            target + bmr - r.targetDeficitKcal
        } else {
            bmr + (r.baselineActiveKcal ?: return null)
        }
        val balance = supply - (bmr + projected)
        val zone = when {
            balance < -BALANCE_KCAL -> Zone.DEFICIT
            balance > BALANCE_KCAL -> Zone.SURPLUS
            else -> Zone.BALANCE
        }
        val uncertainty = r.uncertaintyKcal ?: return null
        return Trend(balance, (balance / SCALE_KCAL).coerceIn(-1.0, 1.0).toFloat(), zone,
            uncertain = uncertainty >= abs(balance) && zone != Zone.BALANCE || r.quality != EnergyLevelForecast.Quality.GOOD,
            assumedNormalDiet = !intakeMode)
    }
}
