package de.pulselibre

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** AP07.04 cache matrix: only sleep-card metrics/messages invalidate SleepCardCache. */
class InvalidationMatrixTest {
    private val night = SleepStages.Night(listOf(SleepStages.Event(1L, SleepStages.LIGHT)))

    @After fun clean() = SleepCardCache.invalidate()

    private fun publishNight() {
        SleepCardCache.invalidate()
        val version = SleepCardCache.snapshot().version
        assertEquals(true, SleepCardCache.publish(
            version, listOf(night) to 1_000L, emptyList(), emptyMap()
        ))
        assertNotNull(SleepCardCache.snapshot().nights)
    }

    @Test fun everySleepCardMetricInvalidatesTheSleepCache() {
        for (metric in listOf(
            "sleep_level", "heart_rate", "spo2", "respiration",
            "hrv_last_night_average", "skin_temperature_deviation"
        )) {
            publishNight()
            SleepStageInvalidation.invalidateIfChanged(listOf(metric))
            assertNull("metric $metric must invalidate sleep cache", SleepCardCache.snapshot().nights)
            assertEquals(emptyMap<Long, NightStatsCore.Stats>(), SleepCardCache.snapshot().nightStats)
        }
    }

    @Test fun unrelatedMetricsDoNotInvalidateTheSleepCache() {
        for (metric in listOf("active_calories", "steps", "bpm", "stress", "body_battery")) {
            publishNight()
            SleepStageInvalidation.invalidateIfChanged(listOf(metric))
            assertNotNull("metric $metric must not invalidate", SleepCardCache.snapshot().nights)
        }
    }

    @Test fun sleepAssessmentMessagesInvalidateAndOtherMessagesDoNot() {
        for (message in listOf(
            BandSleepAssessment.MSG_ASSESSMENT, BandSleepAssessment.MSG_WINDOW, BandSleepAssessment.MSG_RESTLESS
        )) {
            publishNight()
            SleepStageInvalidation.invalidateIfChanged(emptyList(), listOf(message))
            assertNull("message $message must invalidate sleep cache", SleepCardCache.snapshot().nights)
        }
        publishNight()
        SleepStageInvalidation.invalidateIfChanged(emptyList(), listOf(55, 20, 999))
        assertNotNull("unrelated FIT messages must not invalidate", SleepCardCache.snapshot().nights)
    }

    @Test fun explicitInvalidationAlwaysClearsNightAndStats() {
        publishNight()
        SleepStageInvalidation.invalidate()
        assertNull(SleepCardCache.snapshot().nights)
        assertEquals(emptyList<BandSleepAssessment.Night>(), SleepCardCache.snapshot().assessments)
        assertEquals(emptyMap<Long, NightStatsCore.Stats>(), SleepCardCache.snapshot().nightStats)
    }
}
