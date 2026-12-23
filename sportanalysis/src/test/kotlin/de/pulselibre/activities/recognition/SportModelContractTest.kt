package de.pulselibre.activities.recognition

import de.pulselibre.activities.recognition.SportRecognition.Feature
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure learned-reference/model contracts: identical features + references give identical classification. */
class SportModelContractTest {
    private fun vector(offset: Double) = SportRecognition.Vector()
        .put(Feature.LOG_DURATION, 4.0)
        .put(Feature.STEP_RATE, 100.0 + offset)
        .put(Feature.SPEED_MEDIAN, 1.3 + offset / 20)
        .put(Feature.HR_ABOVE_REST, 30.0)
        .put(Feature.MOVING_FRACTION, 0.9)

    private fun trainedLearner(): SportRecognition.Learner = SportRecognition.Learner().also { learner ->
        for (i in 0 until 3) learner.confirm("ref-$i", 2, vector(i * 0.02))
    }

    private fun resultSnapshot(result: SportRecognition.Result): String = buildString {
        append(result.assigned?.toString() ?: "null").append('|').append(result.source).append('|').append(result.decision)
        for (candidate in result.candidates) {
            append('|').append(candidate.sport).append(':').append(candidate.score)
                .append(':').append(candidate.source).append(':').append(candidate.reason)
        }
    }

    @Test fun identicalLearnersFeaturesAndReferencesProduceIdenticalClassification() {
        val query = vector(0.01)
        val first = trainedLearner()
        val second = trainedLearner()
        val a = resultSnapshot(first.match("held-out", null, null, query))
        val b = resultSnapshot(second.match("held-out", null, null, query))
        assertEquals(a, b)
        assertEquals(3, first.snapshot().size)
        assertEquals(3, second.snapshot().size)
        assertEquals(SportRecognition.VERSION, 5)
    }

    @Test fun pureSaveLoadRoundTripPreservesReferencesAndClassification() {
        val dir = Files.createTempDirectory("sport-model-contract-test")
        try {
            val file = dir.resolve("model.bin")
            val source = trainedLearner()
            val query = vector(0.01)
            val before = resultSnapshot(source.match("held-out", null, null, query))
            SportRecognition.save(file, source)
            val restored = SportRecognition.Learner()
            SportRecognition.load(file, restored)
            assertEquals(before, resultSnapshot(restored.match("held-out", null, null, query)))
            assertEquals(source.snapshot().map { it.key to it.sport }, restored.snapshot().map { it.key to it.sport })
            for (i in 0 until 3) {
                assertEquals(
                    "step rate $i",
                    source.snapshot()[i].vector.get(Feature.STEP_RATE)!!,
                    restored.snapshot()[i].vector.get(Feature.STEP_RATE)!!,
                    1e-9
                )
            }
        } finally {
            Files.deleteIfExists(dir.resolve("model.bin"))
            Files.deleteIfExists(dir)
        }
    }
}
