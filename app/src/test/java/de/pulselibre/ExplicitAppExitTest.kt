package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitAppExitTest {
    private val launcher = setOf("android.intent.category.LAUNCHER")

    @Test fun deliberateFreshLauncherEntryCanClearExitGate() {
        assertTrue(ExplicitAppExit.isDeliberateLauncherEntry(
            "android.intent.action.MAIN", launcher, recreated = false))
    }

    @Test fun activityRecreationCannotClearExitGate() {
        assertFalse(ExplicitAppExit.isDeliberateLauncherEntry(
            "android.intent.action.MAIN", launcher, recreated = true))
    }

    @Test fun backgroundOrInternalActivityLaunchCannotClearExitGate() {
        assertFalse(ExplicitAppExit.isDeliberateLauncherEntry(
            "android.intent.action.VIEW", launcher, recreated = false))
        assertFalse(ExplicitAppExit.isDeliberateLauncherEntry(
            "android.intent.action.MAIN", emptySet(), recreated = false))
        assertFalse(ExplicitAppExit.isDeliberateLauncherEntry(
            null, null, recreated = false))
    }
}
