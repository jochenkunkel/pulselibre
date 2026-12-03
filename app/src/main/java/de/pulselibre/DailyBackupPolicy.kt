package de.pulselibre

import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime

/** Local-time schedule arithmetic kept independent of Android and WorkManager. */
object DailyBackupPolicy {
    const val DEFAULT_KEEP_COUNT = 7
    const val MIN_KEEP_COUNT = 1
    const val MAX_KEEP_COUNT = 365

    enum class Mode { OVERWRITE, CONTINUOUS }

    data class Settings(
        val enabled: Boolean = false,
        val hour: Int = 2,
        val minute: Int = 0,
        val mode: Mode = Mode.CONTINUOUS,
        val keepCount: Int = DEFAULT_KEEP_COUNT
    ) {
        init {
            require(hour in 0..23)
            require(minute in 0..59)
            require(keepCount in MIN_KEEP_COUNT..MAX_KEEP_COUNT)
        }

        val localTime: LocalTime get() = LocalTime.of(hour, minute)
    }

    /**
     * Resolve the next local wall-clock occurrence. A nonexistent spring-gap
     * time is shifted forward by the zone gap; an overlap uses Java's earlier
     * offset consistently. A run exactly at the configured time schedules the
     * following day to avoid an immediate duplicate.
     */
    fun nextRunAfter(now: ZonedDateTime, settings: Settings): ZonedDateTime {
        val today = now.toLocalDate().atTime(settings.localTime).atZone(now.zone)
        return if (today.isAfter(now)) today else
            now.toLocalDate().plusDays(1).atTime(settings.localTime).atZone(now.zone)
    }

    fun delayUntilNext(now: ZonedDateTime, settings: Settings): Duration =
        Duration.between(now, nextRunAfter(now, settings)).coerceAtLeast(Duration.ofSeconds(1))
}
