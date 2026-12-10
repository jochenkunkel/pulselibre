package de.pulselibre

/**
 * #1061: the reason of a failed file from its redacted detail (`reason=…`), complete and bounded, so the sync report
 * can show it up front. The per-file details are cut at 1800 characters; on the S25 (10.12.2026) that left only
 * "IllegalArgumen" of a SQLite commit failure. Text only; the reason is already redacted by [ImportAuditRecorder].
 */
internal object SyncFailureReasons {
    const val MAX_ENTRIES = 4
    const val MAX_CHARS = 240

    fun of(detail: String): String? {
        val start = detail.indexOf("reason=").takeIf { it >= 0 } ?: return null
        val raw = detail.substring(start + "reason=".length).substringBefore(';').trim()
        if (raw.isEmpty()) return null
        return raw.replace('[', '(').replace(']', ')').replace('|', '/').take(MAX_CHARS)
    }
}
