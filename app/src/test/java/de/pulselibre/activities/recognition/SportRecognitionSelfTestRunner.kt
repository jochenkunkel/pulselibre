package de.pulselibre.activities.recognition

import org.junit.Assert.assertTrue
import org.junit.Test

/** #815: the prototype's own synthetic regression suite (613 checks) runs with every unit-test build. */
class SportRecognitionSelfTestRunner {
    @Test fun allSyntheticChecksPass() {
        SportRecognitionSelfTest.main(emptyArray())
        assertTrue("checks ran: ${SportRecognitionSelfTest.checks}", SportRecognitionSelfTest.checks >= 613)
    }
}
