package de.pulselibre

import android.content.Context
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention
import java.time.Duration

/**
 * #859: Persisted configuration for the independent aggregation module.
 *
 * Migration safety: existing #810 installations retain their raw/1h/3h settings.
 * In particular, legacy rawDays=0 (unlimited) is NEVER silently changed to 3 days.
 * This adapter does not itself invoke thinning. The scheduler applies only
 * explicitly approved deletion paths after their source and replacement data
 * have been proven; all other source classes remain protected.
 */
object AggregationPreferences {
    private const val STORE = SpO2DisplaySettings.STORE
    private const val RAW_DAYS = "rollup_raw_days"
    private const val HOUR_DAYS = "rollup_hour_days"
    private const val THREE_HOUR_DAYS = "rollup_3h_days"
    private const val MIGRATED = "aggregation_859_initialized"
    private const val PREFIX = "aggregation_859_"

    private fun prefs(context: Context) =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    /** Null denotes unlimited retention, not a disabled tier. */
    fun read(context: Context): Settings {
        val p = prefs(context)
        // A pre-#859 installation may never have opened the old settings UI;
        // the absence of its keys does not mean the user accepted deletion.
        val upgraded = try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.lastUpdateTime > info.firstInstallTime
        } catch (_: Exception) { true }
        val oldInstallation = p.contains(RAW_DAYS) || p.contains(HOUR_DAYS) || p.contains(THREE_HOUR_DAYS) || upgraded
        val rawDays = when {
            p.contains(PREFIX + "raw_days") -> p.getInt(PREFIX + "raw_days", 3)
            oldInstallation -> p.getInt(RAW_DAYS, 0)
            else -> 3
        }
        val tiers = Resolution.entries.associateWith { tier ->
            val key = key(tier)
            val defaultDays = when (tier) {
                Resolution.FIVE_MINUTES -> 10
                Resolution.FIFTEEN_MINUTES -> 15
                Resolution.HOUR -> if (oldInstallation) p.getInt(HOUR_DAYS, 30) else 30
                Resolution.THREE_HOURS -> if (oldInstallation) p.getInt(THREE_HOUR_DAYS, 365) else 365
                Resolution.DAY -> 0
            }
            val days = p.getInt(key + "_days", defaultDays)
            Retention(p.getBoolean(key + "_enabled", true),
                if (days == 0) null else Duration.ofDays(days.toLong()))
        }
        val settings = Settings(rawDays, tiers)
        // Freeze migrated/new-install defaults before a later package upgrade
        // can change the interpretation of previously absent preference keys.
        if (!p.getBoolean(MIGRATED, false)) save(context, settings)
        return settings
    }

    data class Settings(val rawDays: Int, val tiers: Map<Resolution, Retention>) {
        init {
            require(rawDays >= 0)
            require(tiers.keys == Resolution.entries.toSet())
        }

        /** Null means raw data are retained without limit, for legacy compatibility. */
        fun rawKeepFor(): Duration? =
            if (rawDays == 0) null else Duration.ofDays(rawDays.toLong())

        fun enabledCoarseHours(): Set<Int> = listOf(Resolution.HOUR to 1, Resolution.THREE_HOURS to 3,
            Resolution.DAY to 24).filter { tiers.getValue(it.first).enabled }.map { it.second }.toSet()

        fun coarseKeepMs(): Map<Int, Long?> = listOf(Resolution.HOUR to 1, Resolution.THREE_HOURS to 3,
            Resolution.DAY to 24).associate { (tier, hours) -> hours to tiers.getValue(tier).keepFor?.toMillis() }

        fun policyForFiniteRawRetention(): AggregationPolicy? =
            rawKeepFor()?.let { AggregationPolicy(it, tiers) }
    }

    /**
     * Keep the legacy 1h/3h UI and the new independent tier policy in sync.
     * This adapter intentionally never triggers destructive thinning.
     */
    fun saveLegacyRetention(context: Context, rawDays: Int, hourDays: Int,
                            threeHourDays: Int) {
        require(rawDays >= 0 && hourDays >= 0 && threeHourDays >= 0)
        val current = read(context)
        fun keep(days: Int): Duration? =
            if (days == 0) null else Duration.ofDays(days.toLong())
        val tiers = current.tiers.toMutableMap()
        for ((tier, days) in listOf(
            Resolution.HOUR to hourDays, Resolution.THREE_HOURS to threeHourDays)) {
            val existing = tiers.getValue(tier)
            tiers[tier] = existing.copy(keepFor = keep(days))
        }
        save(context, current.copy(rawDays = rawDays, tiers = tiers))
        prefs(context).edit().putInt(RAW_DAYS, rawDays)
            .putInt(HOUR_DAYS, hourDays).putInt(THREE_HOUR_DAYS, threeHourDays).apply()
    }

    fun save(context: Context, settings: Settings) {
        val editor = prefs(context).edit().putInt(PREFIX + "raw_days", settings.rawDays)
            .putBoolean(MIGRATED, true)
        for ((tier, retention) in settings.tiers) {
            val days = retention.keepFor?.toDays()?.toInt() ?: 0
            editor.putBoolean(key(tier) + "_enabled", retention.enabled)
                .putInt(key(tier) + "_days", days)
        }
        // Preserve the established settings keys for callers that have not
        // migrated to the independent tier policy yet. Write all values in
        // the same SharedPreferences transaction to avoid divergent UI state.
        editor.putInt(RAW_DAYS, settings.rawDays)
            .putInt(HOUR_DAYS, settings.tiers.getValue(Resolution.HOUR)
                .keepFor?.toDays()?.toInt() ?: 0)
            .putInt(THREE_HOUR_DAYS, settings.tiers.getValue(Resolution.THREE_HOURS)
                .keepFor?.toDays()?.toInt() ?: 0)
        editor.apply()
    }

   s = current.tiers.toMutableMap()
        for ((tier, days) in listOf(
            Resolution.HOUR to hourDays, Resolution.THREE_HOURS to threeHourDays)) {
            val existing = tiers.getValue(tier)
            tiers[tier] = existing.copy(keepFor = keep(days))
        }
        save(context, current.copy(rawDays = rawDays, tiers = tiers))
        prefs(context).edit().putInt(RAW_DAYS, rawDays)
            .putInt(HOUR_DAYS, hourDays).putInt(THREE_HOUR_DAYS, threeHourDays).apply()
    }

    fun save(context: Context, settings: Settings) {
        val editor = prefs(context).edit().putInt(PREFIX + "raw_days", settings.rawDays)
            .putBoolean(MIGRATED, true)
        for ((tier, retention) in settings.tiers) {
            val days = retention.keepFor?.toDays()?.toInt() ?: 0
            editor.putBoolean(key(tier) + "_enabled", retention.enabled)
                .putInt(key(tier) + "_days", days)
        }
        // Preserve the established settings keys for callers that have not
        // migrated to the independent tier policy yet. Write all values in
        // the same SharedPreferences transaction to avoid divergent UI state.
        editor.putInt(RAW_DAYS, settings.rawDays)
            .putInt(HOUR_DAYS, settings.tiers.getValue(Resolution.HOUR)
                .keepFor?.toDays()?.toInt() ?: 0)
            .putInt(THREE_HOUR_DAYS, settings.tiers.getValue(Resolution.THREE_HOURS)
                .keepFor?.toDays()?.toInt() ?: 0)
        editor.apply()
    }

    private fun key(tier: Resolution): String = PREFIX + when (tier) {
        Resolution.FIVE_MINUTES -> "5m"
        Resolution.FIFTEEN_MINUTES -> "15m"
        Resolution.HOUR -> "1h"
        Resolution.THREE_HOURS -> "3h"
        Resolution.DAY -> "day"
    }
}
