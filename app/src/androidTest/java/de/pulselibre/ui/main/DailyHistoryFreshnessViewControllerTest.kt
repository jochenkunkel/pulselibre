package de.pulselibre.ui.main

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.DailyHistoryFreshness
import de.pulselibre.Strings
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyHistoryFreshnessViewControllerTest {
    @Test fun refreshFormatsOnMainThreadAndSkipsDestroyedActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = AppPalette.of(context)
        val fixedNow = 2_000_000_000_000L
        val latest = fixedNow - 30 * 60 * 60 * 1_000L
        val locale = Locale.GERMANY
        val zone = ZoneId.of("Europe/Berlin")

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val active = DailyHistoryFreshnessViewController(
                context = context,
                palette = palette,
                mutedColor = palette.muted,
                dp = { it },
                isDestroyed = { false },
                loadLatest = { latest },
                executeInBackground = { action -> action() },
                dispatchToMain = { action -> action() },
                nowMs = { fixedNow },
                zoneId = { zone },
                locale = { locale },
                strings = { Strings.of(context) },
            )

            assertEquals(context.getString(de.pulselibre.R.string.daily_fresh_checking), active.view.text.toString())
            active.refresh()
            assertEquals(
                DailyHistoryFreshness.text(Strings.of(context), latest, fixedNow, zone, locale),
                active.view.text.toString(),
            )

            val destroyed = DailyHistoryFreshnessViewController(
                context = context,
                palette = palette,
                mutedColor = palette.muted,
                dp = { it },
                isDestroyed = { true },
                loadLatest = { latest },
                executeInBackground = { action -> action() },
                dispatchToMain = { action -> action() },
                nowMs = { fixedNow },
                zoneId = { zone },
                locale = { locale },
                strings = { Strings.of(context) },
            )

            destroyed.refresh()
            assertEquals(context.getString(de.pulselibre.R.string.daily_fresh_checking), destroyed.view.text.toString())
        }
    }
}
