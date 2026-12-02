package de.pulselibre.ui.main

/** Values derived from scroll/layout state for the pinned main header. */
internal object MainHeaderScrollPolicy {
    data class State(
        val fade: Float,
        val backgroundColor: Int,
        val elevationDp: Int,
        val onPage: Boolean,
        val downloadTranslationY: Float,
        val downloadBackgroundColor: Int,
    )

    fun state(
        scrollY: Int,
        headerHeight: Int,
        headerRowHeight: Int,
        headerRowBottom: Int,
        downloadSpaceTop: Int,
        backgroundColor: Int,
        darkTheme: Boolean,
        dp: (Int) -> Int,
    ): State {
        val start = (headerHeight - headerRowHeight - dp(40)).coerceAtLeast(0)
        val fade = ((scrollY - start).toFloat() / dp(40)).coerceIn(0f, 1f)
        val naturalTop = downloadSpaceTop - scrollY
        return State(
            fade = fade,
            backgroundColor = ((255 * fade).toInt() shl 24) or (backgroundColor and 0x00FFFFFF),
            elevationDp = if (fade > 0.5f) 2 else 0,
            onPage = fade > 0.5f && !darkTheme,
            downloadTranslationY = maxOf(headerRowBottom, naturalTop).toFloat(),
            downloadBackgroundColor = if (scrollY > 0 && naturalTop <= headerRowBottom) {
                0xFF20142F.toInt()
            } else {
                0
            },
        )
    }
}
