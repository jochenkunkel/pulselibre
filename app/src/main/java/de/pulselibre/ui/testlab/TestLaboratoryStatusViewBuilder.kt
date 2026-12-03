package de.pulselibre.ui.testlab

import android.content.Context
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.CirqaTestLaboratory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Builds and refreshes the accessible result row shared by the test-laboratory cards. */
internal class TestLaboratoryStatusViewBuilder(private val context: Context) {
    private val mutedColor = AppPalette.of(context).muted

    fun create(): TextView = TextView(context).apply {
        textSize = 12f
        setTextColor(mutedColor)
        setPadding(0, 12, 0, 0)
        isFocusable = true
    }

    fun render(view: TextView, record: CirqaTestLaboratory.Record) {
        val time = record.checkedAtEpochMillis?.let {
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
        } ?: "–"
        view.text = "Status: ${record.verdict.label} · ${record.evidence.label}\nZeit: $time\n${record.safeSummary}"
        view.contentDescription = "${record.test.label}. ${view.text}"
    }
}
