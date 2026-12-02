package de.pulselibre.ui.main

import android.graphics.Color
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.View
import de.pulselibre.AppPalette
import de.pulselibre.HeaderBrandView
import de.pulselibre.HistoryDownloadHeaderView
import de.pulselibre.WearableStatusControl

/** Coordinates the pinned brand/status header and download row as the main content scrolls. */
internal class MainHeaderScrollController(
    private val header: LinearLayout,
    private val headerRow: LinearLayout,
    private val titleSpace: View,
    private val brand: HeaderBrandView,
    private val palette: AppPalette,
    private val statusButton: WearableStatusControl,
    private val downloadSpace: View,
    private val downloadHeader: HistoryDownloadHeaderView,
    private val dp: (Int) -> Int,
) {
    fun attach(scroll: ScrollView) {
        scroll.setOnScrollChangeListener { _, _, y, _, _ -> updateTitleBar(y) }
        header.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTitleBar(scroll.scrollY) }
        headerRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val reserved = (headerRow.height - header.paddingTop).coerceAtLeast(0)
            if (titleSpace.layoutParams.height != reserved) {
                titleSpace.layoutParams = titleSpace.layoutParams.apply { height = reserved }
            }
            updateTitleBar(scroll.scrollY)
        }
    }

    fun updateTitleBar(y: Int) {
        val state = MainHeaderScrollPolicy.state(
            scrollY = y,
            headerHeight = header.height,
            headerRowHeight = headerRow.height,
            headerRowBottom = headerRow.bottom,
            downloadSpaceTop = downloadSpace.top,
            backgroundColor = palette.background,
            darkTheme = palette.dark,
            dp = dp,
        )
        headerRow.setBackgroundColor(state.backgroundColor)
        headerRow.elevation = dp(state.elevationDp).toFloat()
        brand.onPage(state.onPage, palette)
        statusButton.drawing.onPage = state.onPage
        downloadHeader.translationY = state.downloadTranslationY
        downloadHeader.setBackgroundColor(state.downloadBackgroundColor)
    }
}
