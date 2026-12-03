package de.pulselibre

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #942: emulator-only checks. No real BLE connection or position recording is started.
 * Device validation is still required for asynchronous GATT close and notification removal.
 */
@RunWith(AndroidJUnit4::class)
class ExplicitAppExitInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val exitPrefs = context.getSharedPreferences("explicit_app_exit", Context.MODE_PRIVATE)
    private val recorderPrefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)

    @After fun reset() {
        exitPrefs.edit().clear().commit()
        context.stopService(Intent(context, CirqaContinuousRecordingService::class.java))
        recorderPrefs.edit().clear().commit()
    }

    @Test fun explicitExitPersistsUntilFreshLauncherEntry() {
        assertTrue(ExplicitAppExit.request(context))
        assertTrue(ExplicitAppExit.isRequested(context))
        ExplicitAppExit.resumeFromLauncher(context, Intent(Intent.ACTION_VIEW), null)
        assertTrue(ExplicitAppExit.isRequested(context))
        ExplicitAppExit.resumeFromLauncher(
            context, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            android.os.Bundle()
        )
        assertTrue(ExplicitAppExit.isRequested(context))
        ExplicitAppExit.resumeFromLauncher(
            context, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), null
        )
        assertFalse(ExplicitAppExit.isRequested(context))
    }

    @Test fun recorderExitClearsResumeFlagsAndPreventsStickyRestart() {
        assertTrue(ExplicitAppExit.request(context))
        recorderPrefs.edit()
            .putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true)
            .putBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, true)
            .commit()
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_EXIT))
        val deadline = System.currentTimeMillis() + 5_000L
        while (recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true) &&
            System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true))
        assertFalse(recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, true))
        assertTrue(recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false))
    }
}
