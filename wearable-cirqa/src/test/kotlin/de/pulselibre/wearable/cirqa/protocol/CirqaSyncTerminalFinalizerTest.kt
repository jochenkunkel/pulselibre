package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CirqaSyncTerminalFinalizerTest {
    @Test fun repeatedFinishReturnsTheFirstImmutableReport() {
        val finalizer = CirqaSyncTerminalFinalizer()

        assertEquals("first", finalizer.finish({ "first" }, { "fallback" }))
        assertEquals("first", finalizer.finish({ error("must not rebuild") }, { "fallback" }))
    }

    @Test fun buildFailureUsesFallbackAndThenKeepsThatResult() {
        val finalizer = CirqaSyncTerminalFinalizer()

        assertEquals("fallback", finalizer.finish({ error("build failed") }, { "fallback" }))
        assertEquals("fallback", finalizer.finish({ "late" }, { "different fallback" }))
    }

    @Test fun resetAllowsANewTerminalReport() {
        val finalizer = CirqaSyncTerminalFinalizer()
        finalizer.finish({ "first run" }, { "fallback" })

        finalizer.reset()

        assertEquals("second run", finalizer.finish({ "second run" }, { "fallback" }))
    }
}
