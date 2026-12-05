package de.pulselibre.ui.main

import android.content.Context
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.DailyHistoryFreshness
import de.pulselibre.Strings
import java.time.ZoneId
import java.util.Locale

/** Owns the daily-history freshness label and its bounded, asynchronous refresh. */
internal class DailyHistoryFreshnessViewController(
    context: Context,
    palette: AppPalette,
    mutedColor: Int,
    dp: (Int) -> Int,
    private val isDestroyed: () -> Boolean,
    private val loadLatest: () -> Long? = { DailyHistoryFreshness.latest(context.applicationContext) },
    private val executeInBackground: (() -> Unit) -> Unit = { action -> Thread(action).start() },
    private val dispatchToMain: (() -> Unit) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val locale: () -> Locale = { context.resources.configuration.locales[0] },
    private val strings: () -> Strings = { Strings.of(context) },
) {
    val view: TextView = MainScreenViewFactory(context, palette, dp)
        .text(context.getString(de.pulselibre.R.string.daily_fresh_checking), 13f, mutedColor)
        .apply {
            setPadding(0, dp(8), 0, dp(8)) // The group tile provides the side padding.
        }

    fun refresh() {
        executeInBackground {
            val latest = runCatching { loadLatest() }
            dispatchToMain {
                if (!isDestroyed()) {
                    view.text = DailyHistoryFreshness.text(
                        strings(),
                        latest,
                        nowMs(),
                        zoneId(),
                        locale(),
                    )
                }
            }
        }
    }
}
