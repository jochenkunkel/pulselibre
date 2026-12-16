package de.pulselibre

import org.junit.Assert.*
import org.junit.Test

class HistorySyncRetryPolicyTest {
    private val gatt133 = "Sync-Beobachtung: runId=7b3a86da27f0; ML-Verbindung beendet (GATT 133, Zustand 0). Letzte Phase: " +
        "GATT-Verbindung angefordert; runDrained=false; coverage=device-history-unverified incompleteReason=sync-not-accepted; " +
        "accepted=false; itemListSent=false; pullSent=false"
    private val cccd = "Sync-Beobachtung: runId=25288ae2990f; CCCD-Fehler: 129; runDrained=false; " +
        "incompleteReason=sync-not-accepted; accepted=false; itemListSent=false; pullSent=false"

    @Test fun connectionSetupFailuresAreRepeatedOnce() {
        assertTrue(HistorySyncRetryPolicy.shouldRetry(gatt133, 1))
        assertTrue(HistorySyncRetryPolicy.shouldRetry(cccd, 1))
        assertFalse(HistorySyncRetryPolicy.shouldRetry(gatt133, 2))
    }

    @Test fun anythingAfterTheSyncWasAcceptedIsNeverRepeated() {
        assertFalse(HistorySyncRetryPolicy.shouldRetry(gatt133.replace("itemListSent=false", "itemListSent=true"), 1))
        assertFalse(HistorySyncRetryPolicy.shouldRetry(
            "Sync-Beobachtung: x; 120-s-Zeitlimit ohne Fortschritt; incompleteReason=session-time-limit; itemListSent=true", 1))
        assertFalse(HistorySyncRetryPolicy.shouldRetry(
            "Sync-Beobachtung: x; incompleteReason=next-transaction-followup-empty; itemListSent=true", 1))
    }

    @Test fun bandBusyIsRetriedStaggeredForThirtyMinutes() {
        val busy = "details=pull-rejected(result=3);pull-rejected(result=3);pull-rejected(result=3); " +
            "Pull-Antwort nicht erfolgreich; 3 Ablehnungen in Folge, weitere Abrufe gestoppt. files=[successful=0,notSuccessful=3]"
        org.junit.Assert.assertEquals(HistorySyncRetryPolicy.BUSY_DELAY_MS, HistorySyncRetryPolicy.delayFor(busy, 1))
        org.junit.Assert.assertEquals(10 * 60_000L, HistorySyncRetryPolicy.delayFor(busy, 2))
        org.junit.Assert.assertEquals(15 * 60_000L, HistorySyncRetryPolicy.delayFor(busy, 3))
        org.junit.Assert.assertNull(HistorySyncRetryPolicy.delayFor(busy, 4))
        // some files moved: no repeat
        org.junit.Assert.assertNull(HistorySyncRetryPolicy.delayFor(busy.replace("successful=0,", "successful=4,"), 1))
    }

    @Test fun everyPullRejectedOnShortListRetriesEvenWithoutThreeConsecutiveRejections() {
        val shortBusy = "Sync-Beobachtung: runId=x; runDrained=false; " +
            "incompleteReason=next-transaction-followup-empty; terminal=[cause=next-transaction-followup-empty," +
            "selected=2,pullRequestsQueued=2,completed=0,failed=2,pendingQueue=0]; " +
            "pulls=[pull#6:size=19975|result=3,transport=0,handle=0 | pull#7:size=738|result=3,transport=0,handle=0]; " +
            "files=[successful=0,notSuccessful=2]"
        assertEquals(HistorySyncRetryPolicy.BUSY_DELAY_MS, HistorySyncRetryPolicy.delayFor(shortBusy, 1))
        assertEquals(10 * 60_000L, HistorySyncRetryPolicy.delayFor(shortBusy, 2))
    }

    @Test fun shortListIsNotRetriedWhenAnyPullMovedOrAResponseIsMissing() {
        val shortBusy = "terminal=[pullRequestsQueued=2,completed=0,failed=2]; " +
            "pulls=[pull#6:size=10|result=3,transport=0,handle=0 | pull#7:size=10|result=3,transport=0,handle=0]; " +
            "files=[successful=0,notSuccessful=2]"
        assertFalse(HistorySyncRetryPolicy.bandBusy(shortBusy.replace("pull#7:size=10|result=3", "pull#7:size=10|result=0")))
        assertFalse(HistorySyncRetryPolicy.bandBusy(shortBusy.replace("pullRequestsQueued=2", "pullRequestsQueued=3")))
        assertFalse(HistorySyncRetryPolicy.bandBusy(shortBusy.replace("completed=0", "completed=1")))
        assertFalse(HistorySyncRetryPolicy.bandBusy(shortBusy.replace("successful=0,", "successful=1,")))
    }

    @Test fun savedActivityWithoutFilesIsRetriedAfterAMinute() {
        val saved = "120-s-Zeitlimit ohne Fortschritt; bandActivity=5,activityEnd=save-sent,monitoringFlush=sent, files=[successful=0,selected=0]"
        org.junit.Assert.assertEquals(HistorySyncRetryPolicy.AFTER_SAVE_DELAY_MS, HistorySyncRetryPolicy.delayFor(saved, 1))
        org.junit.Assert.assertNull(HistorySyncRetryPolicy.delayFor(saved, 2))
        org.junit.Assert.assertNull(HistorySyncRetryPolicy.delayFor(saved.replace("successful=0,", "successful=3,"), 1))
        org.junit.Assert.assertNull(HistorySyncRetryPolicy.delayFor(saved.replace("save-sent", "no"), 1))
    }

    @Test fun progressLinesAreNotTheEndOfARun() {
        assertTrue(HistorySyncRetryPolicy.isProgressMessage("ML-Test: Verbinde und suche Garmin-Dienste …"))
        assertTrue(HistorySyncRetryPolicy.isProgressMessage("5024-Hostdaten (nur lokal): Hersteller vorhanden=true"))
        assertFalse(HistorySyncRetryPolicy.isProgressMessage("Sync-Beobachtung: runId=x; runDrained=false"))
    }

    @Test fun backgroundRetryWaitsForTheAppUnlessRecordingStaysPaused() {
        assertTrue(HistorySyncRetryPolicy.waitForForeground(appInForeground = false, recordingStaysPaused = false))
        assertFalse(HistorySyncRetryPolicy.waitForForeground(appInForeground = true, recordingStaysPaused = false))
        assertFalse(HistorySyncRetryPolicy.waitForForeground(appInForeground = false, recordingStaysPaused = true))
    }

    @Test fun refusedRestartInTheBackgroundWaitsForTheApp() {
        assertTrue(HistorySyncRetryPolicy.deferRestart(appInForeground = false))
        assertFalse(HistorySyncRetryPolicy.deferRestart(appInForeground = true))
    }
}
