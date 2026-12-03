package de.pulselibre.datenaggregation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ResolutionSelectorTest {
    private val zone = ZoneId.of("UTC")
    private val start = Instant.parse("2026-12-01T10:00:00Z")

    private fun bucket(minutes: Int, values: List<Sample>): Bucket = AggregationEngine.aggregate(
        values, if (minutes == 60) Resolution.HOUR else Resolution.FIVE_MINUTES,
        zone, start.plusSeconds(3600)
    ).single()

    @Test fun exactFinePartitionReplacesCoarseCandidate() {
        val values = listOf(Sample(start, 70.0), Sample(start.plusSeconds(300), 80.0))
        val coarse = DisplayCandidate("hour", "band/hr", Resolution.HOUR, bucket(60, values))
        val fine = values.mapIndexed { i, sample ->
            val b = AggregationEngine.aggregate(listOf(sample), Resolution.FIVE_MINUTES,
                zone, start.plusSeconds(3600)).single()
            DisplayCandidate("fine-$i", "band/hr", Resolution.FIVE_MINUTES, b)
        }

        val selected = ResolutionSelector.selectFinestComplete(
            listOf(coarse) + fine, start, start.plusSeconds(3600)
        )

        assertEquals(fine.map { it.id }, selected.map { it.id })
    }

    @Test fun incompleteFineCoverageKeepsCoarseCandidate() {
        val values = listOf(Sample(start, 70.0), Sample(start.plusSeconds(300), 80.0))
        val coarse = DisplayCandidate("hour", "band/hr", Resolution.HOUR, bucket(60, values))
        val firstFineBucket = AggregationEngine.aggregate(listOf(values.first()), Resolution.FIVE_MINUTES,
            zone, start.plusSeconds(3600)).single()
        val fine = DisplayCandidate("fine", "band/hr", Resolution.FIVE_MINUTES, firstFineBucket)

        val selected = ResolutionSelector.selectFinestComplete(
            listOf(fine, coarse), start, start.plusSeconds(3600)
        )

        assertEquals(listOf("hour"), selected.map { it.id })
    }

    @Test fun differentSeriesRemainIndependentAndCutoffIsHonored() {
        val values = listOf(Sample(start, 70.0), Sample(start.plusSeconds(300), 80.0))
        val coarse = DisplayCandidate("coarse", "band/hr", Resolution.HOUR, bucket(60, values))
        val otherSeries = DisplayCandidate("other", "band/spo2", Resolution.HOUR, bucket(60, values))
        val tooNew = coarse.copy(id = "too-new", bucket = coarse.bucket.copy(end = start.plusSeconds(3601)))

        val selected = ResolutionSelector.selectFinestComplete(
            listOf(coarse, otherSeries, tooNew), start, start.plusSeconds(3600), start.plusSeconds(3600)
        )

        assertEquals(setOf("coarse", "other"), selected.map { it.id }.toSet())
    }

    @Test fun dayResolutionIsCoarserThanHourlyResolution() {
        val dayStart = Instant.parse("2026-12-01T00:00:00Z")
        val samples = (0 until 24).map { Sample(dayStart.plusSeconds(it * 3600L), it.toDouble()) }
        val day = AggregationEngine.aggregate(samples, Resolution.DAY, zone, dayStart.plusSeconds(86400)).single()
        val hours = AggregationEngine.aggregate(samples, Resolution.HOUR, zone, dayStart.plusSeconds(86400))
        val candidates = listOf(DisplayCandidate("day", "series", Resolution.DAY, day)) +
            hours.mapIndexed { index, bucket -> DisplayCandidate("hour-$index", "series", Resolution.HOUR, bucket) }

        val selected = ResolutionSelector.selectFinestComplete(candidates,
            dayStart, dayStart.plusSeconds(86400))

        assertEquals(24, selected.size)
        assertTrue(selected.none { it.resolution == Resolution.DAY })
    }

    @Test fun candidateIdentityMustBeUnique() {
        val b = bucket(60, listOf(Sample(start, 1.0)))
        val candidate = DisplayCandidate("same", "series", Resolution.HOUR, b)
        try {
            ResolutionSelector.selectFinestComplete(listOf(candidate, candidate), start, start.plusSeconds(3600))
            throw AssertionError("duplicate identity accepted")
        } catch (_: IllegalArgumentException) {
            assertTrue(true)
        }
    }
}
