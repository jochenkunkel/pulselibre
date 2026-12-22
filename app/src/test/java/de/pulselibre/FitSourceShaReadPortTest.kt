package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitSourceShaReadPortTest {
    @Test fun helperReturnsPortSources() {
        val expected = setOf("a".repeat(64), "b".repeat(64))
        val actual = readFitSourceShasOrNull(FitSourceShaReadPort { expected })
        assertEquals(expected, actual)
    }

    @Test fun helperReturnsNullWhenPortFails() {
        val actual = readFitSourceShasOrNull(FitSourceShaReadPort { error("busy") })
        assertNull(actual)
    }
}
