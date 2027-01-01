package de.pulselibre.gamification

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ActivitySourceSignatureCacheInstrumentedTest
import de.pulselibre.FileProviderTestIsolation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * P0 investigation for the FULL-only failure of
 * StreakSummaryViewInstrumentedTest.cardShareSettingsAndDetailsActionsRemainFunctional.
 *
 * AndroidX FileProvider keeps a process-global cache of path strategies keyed only by authority. The #1460
 * ActivitySourceSignatureCacheInstrumentedTest initializes that cache from the real app cache directory, while
 * this test recreates the gamification share test's isolated cache context afterwards. This class instruments the
 * synthetic share path with data-sparing step/exception-class observations only.
 */
@RunWith(AndroidJUnit4::class)
class ShareFileProviderIsolationReviewInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val started = CopyOnWriteArrayList<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startActivity(intent: Intent) {
            started += intent
        }
    }

    private fun resetFileProviderCache() = FileProviderTestIsolation.resetCacheForTest()

    private fun content() = GamificationShareImage.StreakContent(
        eyebrow = "Synthetic",
        heroNumber = "1",
        heroUnit = "Tag",
        headline = "Synthetic streak share",
        metricText = "Synthetic metric",
        periodText = "01.01.2027 – 01.01.2027",
        recordText = null,
        badgeText = null,
        qualifierText = null,
        nextMilestoneText = null,
        dateText = "Synthetic date",
    )

    @Test
    fun baseContextFileProviderRootRejectsIsolatedShareAndResetRestoresFullAsyncSharePath() {
        resetFileProviderCache()
        val authority = base.packageName + ".share"
        val baseFile = File(File(base.cacheDir, "activity_share").apply { mkdirs() }, "p0_probe.jpg")
        baseFile.writeBytes(byteArrayOf(1, 2, 3))
        val isolated = GamificationTestContext(base)
        var shareFile: File? = null
        try {
            // Step 1: the #1460 export-picker test resolves a URI from the real app cache root.
            assertNotNull(FileProvider.getUriForFile(base, authority, baseFile))

            val recording = RecordingContext(isolated)
            val renderStart = System.nanoTime()
            var bitmap: Bitmap? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                bitmap = GamificationShareImage.renderStreak(recording, content())
            }
            val renderMs = (System.nanoTime() - renderStart) / 1_000_000
            val createStart = System.nanoTime()
            shareFile = GamificationShareImage.createShareFile(recording, bitmap!!, "streak")
            val createMs = (System.nanoTime() - createStart) / 1_000_000
            bitmap?.recycle()
            val providerStart = System.nanoTime()
            val failure = try {
                FileProvider.getUriForFile(recording, authority, shareFile)
                null
            } catch (t: Throwable) {
                t
            }
            val providerMs = (System.nanoTime() - providerStart) / 1_000_000
            assertNotNull("isolated share file must be rejected while strategy is rooted at base cache", failure)
            assertEquals("unexpected exception class: ${failure!!.javaClass.name}", IllegalArgumentException::class.java, failure.javaClass)
            assertTrue("unexpected exception message: ${failure.message}",
                failure.message?.contains("Failed to find configured root") == true)

            // Step 2: production share collapses that FileProvider failure into onFailure and starts no chooser.
            val failureLatch = CountDownLatch(1)
            val failedRecording = RecordingContext(isolated)
            val asyncFailureStart = System.nanoTime()
            GamificationShareImage.shareStreak(failedRecording, content()) { failureLatch.countDown() }
            assertTrue("async share must report failure callback", failureLatch.await(10, TimeUnit.SECONDS))
            val asyncFailureMs = (System.nanoTime() - asyncFailureStart) / 1_000_000
            assertTrue("no chooser may be started for failed share",
                failedRecording.started.none { it.action == Intent.ACTION_CHOOSER })

            // Step 3: clearing the process-global FileProvider strategy restores the exact same async share path.
            resetFileProviderCache()
            val uri = FileProvider.getUriForFile(recording, authority, shareFile)
            assertEquals(authority, uri.authority)
            val failedAfterReset = AtomicBoolean(false)
            val successRecording = RecordingContext(isolated)
            val successStart = System.nanoTime()
            GamificationShareImage.shareStreak(successRecording, content()) { failedAfterReset.set(true) }
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline && !failedAfterReset.get() &&
                successRecording.started.none { it.action == Intent.ACTION_CHOOSER }) {
                Thread.sleep(30)
            }
            val successMs = (System.nanoTime() - successStart) / 1_000_000
            assertFalse("share failed after FileProvider cache reset", failedAfterReset.get())
            assertTrue("ACTION_CHOOSER expected after FileProvider cache reset",
                successRecording.started.any { it.action == Intent.ACTION_CHOOSER })
            assertTrue("failure callback must not fire on successful share", !failedAfterReset.get())
            println("P0_SHARE_ISOLATION_PROBE errorClass=${failure.javaClass.name} renderMs=$renderMs " +
                "createFileMs=$createMs providerRejectMs=$providerMs asyncFailureMs=$asyncFailureMs " +
                "resetAsyncShareMs=$successMs chooserStarted=true")
        } finally {
            shareFile?.delete()
            baseFile.delete()
            resetFileProviderCache()
            isolated.clear()
        }
    }

    /** Deterministic replay of the FULL order: #1460 export-picker test, then the failing streak share test. */
    @Test
    fun cardShareTestPassesAfterExportPickerFileProviderUseInSameProcess() {
        ActivitySourceSignatureCacheInstrumentedTest().exportTrackPickerWritesSyntheticTrackGeoJsonOffMainThread()
        val shareTest = StreakSummaryViewInstrumentedTest()
        shareTest.setUp()
        try {
            shareTest.cardShareSettingsAndDetailsActionsRemainFunctional()
        } finally {
            shareTest.tearDown()
        }
    }
}
