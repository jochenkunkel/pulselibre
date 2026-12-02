package de.pulselibre.ui.device

import android.content.Context
import de.pulselibre.R

/** Renders the concise connection card without exposing device identifiers or addresses. */
internal class CirqaConnectionCardTextBuilder(private val context: Context) {
    fun build(bonded: Boolean, scanMatch: Boolean, gattState: String, linkStatus: String): String = buildString {
        appendLine("CIRQA Smart Band")
        if (bonded) {
            appendLine(context.getString(R.string.main_card_bonded))
            if (scanMatch) appendLine(context.getString(R.string.main_card_scan_match))
        }
        appendLine(gattState)
        append(linkStatus)
    }
}
