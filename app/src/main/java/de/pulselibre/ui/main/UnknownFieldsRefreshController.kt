package de.pulselibre.ui.main

import android.content.Context
import android.widget.LinearLayout
import de.pulselibre.DatabaseUnknownFieldsInventoryReadPort
import de.pulselibre.Strings
import de.pulselibre.UnknownFieldsInventoryReadPort
import de.pulselibre.UnknownFieldsSummary
import de.pulselibre.UnknownFieldsView

/** Loads the stored unknown-FIT-field inventory off the UI thread and updates its hint safely. */
internal class UnknownFieldsRefreshController(
    context: Context,
    private val view: UnknownFieldsView,
    private val dp: (Int) -> Int,
    private val isDestroyed: () -> Boolean,
    private val executeInBackground: (() -> Unit) -> Unit = { action -> Thread(action).start() },
    private val dispatchToMain: (() -> Unit) -> Unit,
    private val inventoryReadPort: UnknownFieldsInventoryReadPort =
        DatabaseUnknownFieldsInventoryReadPort(context),
    private val summarize: () -> UnknownFieldsSummary.Summary = {
        try {
            UnknownFieldsSummary.summarize(Strings.of(context), inventoryReadPort.read())
        } catch (_: Exception) {
            UnknownFieldsSummary.summarize(Strings.of(context), emptyList())
        }
    },
) {
    fun refresh() {
        executeInBackground {
            val summary = summarize()
            dispatchToMain {
                if (isDestroyed()) return@dispatchToMain
                view.show(summary)
                (view.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = if (summary.isEmpty) 0 else dp(8)
            }
        }
    }
}
