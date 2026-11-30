package de.pulselibre

/** #791: the few report fields that explain a sync run in logcat; no measured values, names or addresses. */
internal object SyncLogLine {
    private val KEYS = listOf("terminal", "reason", "incompleteReason", "runDrained", "bandActivity", "activityEnd", "listed", "selected", "successful", "notSuccessful")

    fun of(report: String): String {
        val fields = KEYS.mapNotNull { key ->
            Regex("""(?<![A-Za-z])$key=([^,;\s\]]+)""").find(report)?.groupValues?.get(1)?.let { "$key=$it" }
        }
        val timeout = if (report.contains("120-s-Zeitlimit")) " timeout=120s" else ""
        return fields.joinToString(" ").ifEmpty { report.take(80) } + timeout
    }
}
