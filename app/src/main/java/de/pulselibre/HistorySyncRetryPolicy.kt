package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaPullRejectionPolicy

/**
 * #637 (S10, 27.11.2026): with the band next to the phone, runs repeatedly failed at connection setup – GATT 133 right
 * after Bluetooth was enabled and on a follow-up run, CCCD error 129 when enabling notifications. The same run in a
 * fresh attempt succeeded. These failures happen BEFORE the band accepted the sync, so nothing was listed, pulled or
 * stored and a repeat cannot duplicate or lose data. Exactly one repeat after a pause; any other outcome is final.
 */
internal object HistorySyncRetryPolicy {
    const val MAX_ATTEMPTS = 2
    const val DELAY_MS = 8_000L

    /**
     * S10 28.11.2026: shortly after an activity ended on the band, every pull was rejected with result=3 and the run
     * stopped after [CirqaPullRejectionPolicy.MAX_CONSECUTIVE] rejections; the same download ~15 minutes later moved all
     * 20 files. Nothing was transferred or changed, so one later repeat is safe.
     */
    const val BUSY_DELAY_MS = 5 * 60_000L

    /**
     * #1061 (S25 10.12.2026): pulls were refused while walking and shortly after (5/5) and accepted while sitting or
     * standing (4/4); 4 minutes after walking was still refused, 10 minutes later all files moved. One repeat after
     * 5 minutes was therefore often too early. Nothing is transferred or changed by a refused pull, so the repeat is
     * staggered (5, 10, 15 minutes, 30 minutes in total) and stops as soon as files move or another outcome arrives.
     */
    val BUSY_DELAYS_MS = listOf(BUSY_DELAY_MS, 10 * 60_000L, 15 * 60_000L)

    /**
     * #791 (S10 28.11.2026, 20:16): the run that sent "save" got no file list and ran into the 120-s limit; the band
     * released the activity file shortly after. Nothing was transferred, so one earlier repeat is safe.
     */
    const val AFTER_SAVE_DELAY_MS = 60_000L

    /**
     * Only the quick setup retry (8 s) keeps the recording paused and the History BLE reservation.
     * Long waits (band busy 5/10/15 min, saved-without-files 60 s) resume live collection and release
     * the reservation so live reconnect is not blocked; the retry re-enters normal History admission.
     */
    fun keepsPausedAndReservation(delayMs: Long?): Boolean = delayMs != null && delayMs <= DELAY_MS

    /** Progress lines the probe reports before its final report; never an end of the run. */
    fun isProgressMessage(message: String): Boolean =
        message.startsWith("ML-Test: Verbinde") || message.startsWith("5024-Hostdaten")

    fun shouldRetry(report: String, attempt: Int): Boolean = delayFor(report, attempt) != null

    /** Pause before the next repeat, or null when the outcome is final. */
    fun delayFor(report: String, attempt: Int): Long? = when {
        bandBusy(report) -> BUSY_DELAYS_MS.getOrNull(attempt - 1)
        attempt >= MAX_ATTEMPTS -> null
        report.contains("incompleteReason=sync-not-accepted") && report.contains("itemListSent=false") &&
            (report.contains("(GATT 133") || report.contains("CCCD-Fehler")) -> DELAY_MS
        savedWithoutFiles(report) -> AFTER_SAVE_DELAY_MS
        else -> null
    }

    /** The activity was saved in this run but no file arrived (the band still closes the activity file). */
    fun savedWithoutFiles(report: String): Boolean =
        report.contains("activityEnd=save-sent") && !report.contains("files=[successful=") ||
            report.contains("activityEnd=save-sent") && report.contains("files=[successful=0,")

    /** Every requested pull was refused with result=3 and nothing was transferred (band not ready, e.g. after an activity). */
    fun bandBusy(report: String): Boolean {
        if (!report.contains("files=[successful=0,")) return false
        if (report.contains("pull-rejected(result=3)") && report.contains("Ablehnungen in Folge")) return true

        // A short final ItemList page can contain fewer than MAX_CONSECUTIVE files. If every queued pull was
        // refused with NO_AVAILABLE_RESOURCES (result=3), the final empty transaction follow-up must not turn that
        // temporary busy response into a terminal no-retry result. SyncReportStore prioritizes and repeats pull
        // diagnostics, so deduplicate request IDs before comparing them with the terminal ledger.
        val terminal = report.substringAfter("terminal=[", "").substringBefore("]")
        val queued = Regex("(?:^|,)pullRequestsQueued=(\\d+)(?:,|$)").find(terminal)?.groupValues?.get(1)?.toIntOrNull()
            ?: return false
        val completed = Regex("(?:^|,)completed=(\\d+)(?:,|$)").find(terminal)?.groupValues?.get(1)?.toIntOrNull()
            ?: return false
        val failed = Regex("(?:^|,)failed=(\\d+)(?:,|$)").find(terminal)?.groupValues?.get(1)?.toIntOrNull()
            ?: return false
        if (queued <= 0 || completed != 0 || failed < queued) return false
        val pulls = SyncReportStore.pullResults(report).distinctBy { pull ->
            Regex("pull#(\\d+):").find(pull)?.groupValues?.get(1)
        }
        return pulls.size == queued && pulls.all { it.contains("|result=3,") }
    }

    /**
     * #1061 (S25 10.12.2026): a retry that comes due in the background must not stop the recording, because the restart
     * from the background failed twice and left the recording off. Only a quick retry that keeps the recording paused
     * anyway may run in the background.
     */
    /** A refused recording restart in the background waits for the next app open instead of a toast nobody can act on. */
    fun deferRestart(appInForeground: Boolean): Boolean = !appInForeground

    fun waitForForeground(appInForeground: Boolean, recordingStaysPaused: Boolean): Boolean =
        !appInForeground && !recordingStaysPaused
}
