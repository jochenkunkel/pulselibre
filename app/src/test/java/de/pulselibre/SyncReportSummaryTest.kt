package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner 26.11.2026: the Gerät page must say in words what the technical sync report means. Excerpts from S10 runs. */
class SyncReportSummaryTest {
    private val rejected = "Sync-Beobachtung: runId=49d2005da20a; Pull-Antwort nicht erfolgreich; weitere Abrufe gestoppt.; " +
        "runDrained=false; coverage=device-history-unverified incompleteReason=file-processing-failed; accepted=true; " +
        "files=[successful=0,notSuccessful=1,queued=37,selected=38]; terminal=[cause=file-processing-failed,listResponses=1," +
        "listed=38,selected=38,pendingQueue=37]; |pull#3:size=4841|result=3,transport=0,handle=0,path=false]"
    private val followupEmpty = "Sync-Beobachtung: runId=57379931f46b; Die letzte nextTransaction-Folgeantwort enthielt 0 Einträge; " +
        "runDrained=false; coverage=device-history-unverified incompleteReason=next-transaction-followup-empty; " +
        "files=[successful=38,notSuccessful=0,selected=38]; terminal=[listed=38,selected=38,pendingQueue=0]"

    @Test fun rejectedPullNamesCodeOfferedAndUnrequestedFiles() {
        assertEquals("Das Band hat Dateiabrufe mit Code 3 abgelehnt: Es meldete keine freien Ressourcen für eine " +
            "Übertragung. Es hatte 38 Dateien angeboten; 37 weitere wurden nicht angefragt. Ein späterer Versuch kann " +
            "gelingen.", SyncReportSummary.explain(GermanStrings, rejected))
    }

    @Test fun otherRejectionCodesKeepTheGenericText() {
        assertEquals("Das Band hat Dateiabrufe abgelehnt (Code 8). Es hatte 38 Dateien angeboten; " +
            "37 weitere wurden nicht angefragt.", SyncReportSummary.explain(GermanStrings, rejected.replace("result=3", "result=8")))
    }

    @Test fun emptyFollowupSaysTransferredButCompletenessUnproven() {
        val text = SyncReportSummary.explain(GermanStrings, followupEmpty)!!
        assertTrue(text, text.startsWith("38 von 38 angebotenen Dateien übertragen") && text.contains("nicht nachgewiesen"))
    }

    @Test fun drainedRunIsComplete() {
        val report = "Sync-Beobachtung: runId=x; ok; runDrained=true; incompleteReason=none; files=[successful=5,notSuccessful=0]"
        assertEquals("Abruf vollständig: 5 Dateien übertragen.", SyncReportSummary.explain(GermanStrings, report))
    }

    @Test fun unknownTextStaysAsItIsAndTheReportIsAlwaysKept() {
        assertNull(SyncReportSummary.explain(GermanStrings, "Abbruch durch Nutzer"))
        assertEquals("Abbruch durch Nutzer", SyncReportSummary.display(GermanStrings, "Abbruch durch Nutzer"))
        val shown = SyncReportSummary.display(GermanStrings, rejected)
        assertTrue(shown.endsWith(rejected))
        assertTrue(shown.contains("Technische Details (antippen zum Aufklappen):"))
    }

    // The band offered activity/workout/device files but no daily-history items.
    private val onlyActivity = followupEmpty + "; items=[page=1,status=0,items=29;items=29; " +
        "types=FIT_TYPE_4:20,FIT_TYPE_5:4,FIT_TYPE_1:1,format_3:1,FIT_TYPE_72:1,format_0:1,FIT_TYPE_74:1; sizes=1|page=2,status=0,items=0; types=; sizes=]"

    @Test fun offeredTypesAreParsedFromAllPages() {
        assertEquals(setOf(4, 5, 1, 72, 74), SyncReportSummary.offeredFitTypes(onlyActivity))
    }

    @Test fun onlyActivityFilesShowTheDailyHistoryHint() {
        assertTrue(SyncReportSummary.lacksDailyHistory(onlyActivity))
        val shown = SyncReportSummary.display(GermanStrings, onlyActivity)
        assertTrue(shown, shown.contains("keine Tageshistorie") && shown.contains("Sync-App"))
        assertTrue(shown.endsWith(onlyActivity))
    }

    @Test fun monitoringOrSleepFilesOrNoTypeInfoShowNoHint() {
        assertTrue(!SyncReportSummary.lacksDailyHistory(onlyActivity.replace("FIT_TYPE_74:1", "FIT_TYPE_32:2")))
        assertTrue(!SyncReportSummary.lacksDailyHistory(onlyActivity.replace("FIT_TYPE_74:1", "FIT_TYPE_49:1")))
        assertTrue(!SyncReportSummary.lacksDailyHistory(followupEmpty))
        assertTrue(!SyncReportSummary.display(GermanStrings, followupEmpty).contains("Tageshistorie"))
    }

    // #637/#752: say in words what the new report fields mean.
    @Test fun skippedFilesAndUnansweredFlushAreExplained() {
        val report = followupEmpty + "; files=[selected=6,skipped=43,pushed=0,monitoringFlush=sent,pages=4]"
        val shown = SyncReportSummary.display(GermanStrings, report)
        assertTrue(shown, shown.contains("43 bereits gespeicherte Dateien wurden nicht erneut übertragen"))
        assertTrue(shown, shown.contains("nicht bestätigt"))
        val answered = SyncReportSummary.display(GermanStrings, report.replace("monitoringFlush=sent", "monitoringFlush=answered"))
        assertTrue(!answered.contains("nicht bestätigt"))
        assertTrue(!SyncReportSummary.display(GermanStrings, followupEmpty).contains("nicht erneut übertragen"))
    }
}
