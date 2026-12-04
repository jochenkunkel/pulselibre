package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreGenerationTest {
    @Test fun aScreenBuiltBeforeARestoreSeesTheChange() {
        val seen = RestoreGeneration.current()
        assertFalse(RestoreGeneration.changedSince(seen))
        RestoreGeneration.completed()
        assertTrue(RestoreGeneration.changedSince(seen))
        assertFalse(RestoreGeneration.changedSince(RestoreGeneration.current()))
    }
}
