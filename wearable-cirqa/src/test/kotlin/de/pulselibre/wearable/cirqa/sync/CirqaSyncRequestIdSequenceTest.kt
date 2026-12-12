package de.pulselibre.wearable.cirqa.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class CirqaSyncRequestIdSequenceTest {
    @Test fun startsAtConfiguredIdAndWrapsWithoutZero() {
        val sequence = CirqaSyncRequestIdSequence(0xfffe)
        assertEquals(0xfffe, sequence.next())
        assertEquals(0xffff, sequence.next())
        assertEquals(1, sequence.next())
        assertEquals(2, sequence.next())
    }

    @Test fun resetsForANewSyncRun() {
        val sequence = CirqaSyncRequestIdSequence(3)
        assertEquals(3, sequence.next())
        sequence.reset(3)
        assertEquals(3, sequence.next())
    }
}
