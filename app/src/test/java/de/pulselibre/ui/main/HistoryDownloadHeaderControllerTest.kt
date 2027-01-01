package de.pulselibre.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryDownloadHeaderControllerTest {
    @Test fun retryAttemptsStayInGenerationAndOnlyCurrentAttemptOwnsHeader() {
        val controller = HistoryDownloadHeaderController()
        val firstGeneration = controller.beginAttempt(1)

        assertTrue(controller.beginHeader(firstGeneration, 1))
        assertTrue(controller.accepts(firstGeneration, 1))

        val retryGeneration = controller.beginAttempt(2)
        assertEquals(firstGeneration, retryGeneration)
        assertTrue(controller.beginHeader(retryGeneration, 2))
        assertFalse(controller.accepts(firstGeneration, 1))
        assertFalse(controller.finishHeader(firstGeneration, 1))
        assertTrue(controller.accepts(retryGeneration, 2))
        assertTrue(controller.finishHeader(retryGeneration, 2))
        assertFalse(controller.accepts(retryGeneration, 2))
    }

    @Test fun newerDownloadRejectsOlderProgressAndRetry() {
        val controller = HistoryDownloadHeaderController()
        val oldGeneration = controller.beginAttempt(1)
        assertTrue(controller.beginHeader(oldGeneration, 1))

        val newGeneration = controller.beginAttempt(1)
        assertTrue(newGeneration > oldGeneration)
        assertFalse(controller.isCurrent(oldGeneration))
        assertFalse(controller.beginHeader(oldGeneration, 2))
        assertFalse(controller.accepts(oldGeneration, 1))
        assertTrue(controller.beginHeader(newGeneration, 1))
        assertFalse(controller.finishHeader(oldGeneration, 1))
        assertTrue(controller.accepts(newGeneration, 1))
    }

    @Test fun resetDropsHeaderOwnershipWithoutChangingLogicalGeneration() {
        val controller = HistoryDownloadHeaderController()
        val generation = controller.beginAttempt(1)
        assertTrue(controller.beginHeader(generation, 1))

        controller.resetHeader()

        assertFalse(controller.accepts(generation, 1))
        assertTrue(controller.isCurrent(generation))
    }

    @Test fun newLogicalRequestInvalidatesLongRetryWhileRetryKeepsItsGeneration() {
        val controller = HistoryDownloadHeaderController()
        val firstRun = controller.beginAttempt(1)
        assertTrue(controller.isCurrent(firstRun))
        // A retry of the same logical run does not create a new generation.
        assertEquals(firstRun, controller.beginAttempt(2))
        // A new logical request claims a fresh generation immediately, invalidating the old retry.
        val newerRun = controller.beginAttempt(1)
        assertTrue(newerRun > firstRun)
        assertTrue(controller.isCurrent(newerRun))
        assertFalse(controller.isCurrent(firstRun))
    }
}
