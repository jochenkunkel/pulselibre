package de.pulselibre.ui.main

import org.junit.Assert.assertEquals
import org.junit.Test

class MainHeaderScrollPolicyTest {
    @Test fun fadeStartsAfterBackdropAndReachesOpaqueAtFortyDp() {
        val start = policy(scrollY = 100)
        assertEquals(0f, start.fade)
        assertEquals(0, start.backgroundColor ushr 24)

        val middle = policy(scrollY = 120)
        assertEquals(0.5f, middle.fade)
        assertEquals(127, middle.backgroundColor ushr 24) // threshold begins strictly above 0.5

        val opaque = policy(scrollY = 140)
        assertEquals(1f, opaque.fade)
        assertEquals(255, opaque.backgroundColor ushr 24)
        assertEquals(2, opaque.elevationDp)
        assertEquals(true, opaque.onPage)
    }

    @Test fun darkThemeKeepsBrandOffPageAndElevationUsesSameThreshold() {
        val threshold = policy(scrollY = 120, darkTheme = true)
        assertEquals(0, threshold.elevationDp)
        assertEquals(false, threshold.onPage)

        val pastThreshold = policy(scrollY = 121, darkTheme = true)
        assertEquals(2, pastThreshold.elevationDp)
        assertEquals(false, pastThreshold.onPage)
    }

    @Test fun downloadRowPinsBelowHeaderAndUsesBackdropOnlyWhenCovered() {
        val moving = policy(scrollY = 20, downloadSpaceTop = 100)
        assertEquals(80f, moving.downloadTranslationY)
        assertEquals(0, moving.downloadBackgroundColor)

        val pinned = policy(scrollY = 70, downloadSpaceTop = 100)
        assertEquals(40f, pinned.downloadTranslationY)
        assertEquals(0xFF20142F.toInt(), pinned.downloadBackgroundColor)

        val atStart = policy(scrollY = 0, downloadSpaceTop = 20)
        assertEquals(0, atStart.downloadBackgroundColor)
    }

    private fun policy(
        scrollY: Int,
        downloadSpaceTop: Int = 200,
        darkTheme: Boolean = false,
    ) = MainHeaderScrollPolicy.state(
        scrollY = scrollY,
        headerHeight = 200,
        headerRowHeight = 60,
        headerRowBottom = 40,
        downloadSpaceTop = downloadSpaceTop,
        backgroundColor = 0xFF0A141E.toInt(),
        darkTheme = darkTheme,
        dp = { it },
    )
}
