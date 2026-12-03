package de.pulselibre

import de.pulselibre.ObservationRollups.Value
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** #810 step 3: local buckets incl. DST, weighted means, only complete buckets. */
class ObservationRollupsTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, berlin).toInstant().toEpochMilli()

    @Test fun dstDaysHave23And25Hours() {
        val spring = ObservationRollups.bucketStart(ms(2026, 3, 29, 12), 24, berlin)
        assertEquals(23L * 3_600_000, ObservationRollups.bucketEnd(spring, 24, berlin) - spring)
        val autumn = ObservationRollups.bucketStart(ms(2026, 10, 25, 12), 24, berlin)
        assertEquals(25L * 3_600_000, ObservationRollups.bucketEnd(autumn, 24, berlin) - autumn)
    }

    @Test fun threeHourBucketsFollowTheLocalClock() {
        val start = ObservationRollups.bucketStart(ms(2026, 11, 29, 17, 28), 3, berlin)
        assertEquals(ms(2026, 11, 29, 15), start)
        assertEquals(ms(2026, 11, 29, 18), ObservationRollups.bucketEnd(start, 3, berlin))
        // spring forward: 00–03 local is only 2 real hours
        val night = ObservationRollups.bucketStart(ms(2026, 3, 29, 1), 3, berlin)
        assertEquals(2L * 3_600_000, ObservationRollups.bucketEnd(night, 3, berlin) - night)
    }

    @Test fun meanIsWeightedAndIncompleteBucketsAreSkipped() {
        val v = listOf(Value(ms(2026, 11, 29, 10, 5), 60.0), Value(ms(2026, 11, 29, 10, 50), 90.0), Value(ms(2026, 11, 29, 10, 55), 90.0),
            Value(ms(2026, 11, 29, 11, 10), 70.0))
        val r = ObservationRollups.aggregate("d", "heart_rate", "bpm", v, 1, berlin, ms(2026, 11, 29, 11, 30))
        assertEquals(1, r.size) // 11–12 is not complete yet
        assertEquals(3L, r[0].count); assertEquals(80.0, r[0].mean, 1e-9)
        assertEquals(60.0, r[0].min, 0.0); assertEquals(90.0, r[0].max, 0.0); assertEquals(90.0, r[0].lastValue, 0.0)
        assertEquals(ms(2026, 11, 29, 10, 5), r[0].firstMs)
        // a mean of hour means would be wrong: two buckets with 3 and 1 values
        val day = ObservationRollups.aggregate("d", "heart_rate", "bpm", v, 24, berlin, ms(2026, 11, 30, 1))
        assertEquals(77.5, day[0].mean, 1e-9)
    }

    @Test fun sameTimestampTiesAreResolvedBySampleId() {
        val t = ms(2026, 11, 20, 10, 0)
        val v = listOf(Value(t, 5.0, "b"), Value(t, 9.0, "a"), Value(t, 7.0, "c"))
        val r = ObservationRollups.aggregate("d", "active_calories", "kcal", v, 1, berlin, ms(2026, 11, 21, 0))
        assertEquals(7.0, r[0].lastValue, 0.0) // highest sample id at the latest time, as in verify()
        assertEquals(t, r[0].firstMs)
    }

    @Test fun partialFineCoverageDoesNotHideCoarseHistory() {
        val coarse = ObservationRollups.Rollup("d", "heart_rate", "bpm", 1, 0, 3600000,
            2, 150.0, 70.0, 80.0, 1000, 400000, 80.0)
        val a = ObservationRollups.Rollup("d", "heart_rate", "bpm", 0, 0, 300000,
            1, 70.0, 70.0, 70.0, 1000, 1000, 70.0, 5)
        val b = a.copy(startMs = 300000, endMs = 600000, sum = 80.0, min = 80.0,
            max = 80.0, firstMs = 400000, lastMs = 400000, lastValue = 80.0)
        assertEquals(listOf(coarse), ObservationRollups.selectDisplay(listOf(coarse, a), 0, 3600000))
        assertEquals(listOf(a,b), ObservationRollups.selectDisplay(listOf(coarse, a,b), 0, 3600000))
    }
}
