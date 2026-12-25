package de.pulselibre.gamification

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.GamificationShareImage.ChallengeContent
import de.pulselibre.gamification.GamificationShareImage.GoalLine
import de.pulselibre.gamification.GamificationShareImage.StreakContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic only: renders the dynamic challenge/streak share posters offline with the real Android Canvas. */
@RunWith(AndroidJUnit4::class)
class GamificationShareImageInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun challengeContent(tier: MedalTier, tierLabel: String?) = ChallengeContent(
        eyebrow = "PulseLibre Challenge",
        title = "2 Läufe + 3 Wanderungen/Monat",
        sportLabel = "Laufen · Wandern",
        resultText = "2 Läufe · 3 Wanderungen",
        targetText = "Ziel: 2 Läufe und 3 Wanderungen im Monat",
        periodText = "01.03.2026 – 31.03.2026",
        tier = tier,
        tierLabel = tierLabel,
        goalLines = listOf(
            GoalLine("2 Läufe · erreicht (2/2)", true),
            GoalLine("3 Wanderungen · erreicht (3/3)", true),
        ),
        dateText = "Synthetische Testkarte · 25.12.2026",
        footerNote = "Persönliche Leistungsstufe, keine Platzierung",
    )

    private fun assertPosterHasContent(bitmap: android.graphics.Bitmap) {
        assertEquals(1080, bitmap.width)
        assertEquals(1350, bitmap.height)
        val colours = HashSet<Int>()
        for (y in 20 until 1300 step 11) for (x in 20 until 1060 step 11) colours += bitmap.getPixel(x, y)
        assertTrue("poster must not be blank (colours=${colours.size})", colours.size > 25)
        assertTrue("mint accent missing", colours.any { (it and 0x00FFFFFF) == 0x0065F5AC })
        assertTrue("background missing", colours.any { (it and 0x00FFFFFF) == 0x00170D2B })
        assertTrue("ink text missing", colours.any { (it and 0x00FFFFFF) == 0x00F7F5FF || (it and 0x00FFFFFF) == 0x00C0B5D5 })
    }

    @Test fun challengePostersRenderForAllTiersWithoutPlacements() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for ((tier, label) in listOf(MedalTier.GOLD to "Gold", MedalTier.SILVER to "Silber", MedalTier.BRONZE to "Bronze")) {
                val bitmap = GamificationShareImage.renderChallenge(context, challengeContent(tier, label))
                assertPosterHasContent(bitmap)
                val medalColours = HashSet<Int>()
                for (y in 230 until 410 step 5) for (x in 450 until 630 step 5) medalColours += bitmap.getPixel(x, y)
                assertTrue("medal for $tier must be visible (colours=${medalColours.size})", medalColours.size > 12)
            }
            val none = GamificationShareImage.renderChallenge(context, challengeContent(MedalTier.NONE, null))
            assertPosterHasContent(none)
        }
    }

    @Test fun longTitleAndManyGoalsNeverCrashAndStayOnCanvas() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val content = challengeContent(MedalTier.GOLD, "Gold").copy(
                title = "Sehr lange persönliche Challenge über mehrere Monate mit vielen Sportarten und ausführlicher Beschreibung",
                goalLines = (1..12).map { GoalLine("Teilziel $it · erreicht", true) },
            )
            assertPosterHasContent(GamificationShareImage.renderChallenge(context, content))
        }
    }

    @Test fun streakPosterDistinguishesUnbrokenPausedAndRetroactiveRuns() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val unbroken = StreakContent(
                eyebrow = "PulseLibre Erfolgsserie",
                heroNumber = "370",
                heroUnit = "Tage in Folge",
                headline = "Jeden Tag mindestens 12.000 Schritte",
                metricText = "370 Tage in Folge – jeden Tag mindestens 12.000 Schritte",
                periodText = "01.01.2026 – 06.01.2027",
                recordText = "Persönlicher Rekord: 370 Tage",
                badgeText = "Abzeichen: 365 Tage",
                qualifierText = null,
                nextMilestoneText = "Nächstes Abzeichen: 500 Tage",
                dateText = "Synthetische Testkarte · 25.12.2026",
            )
            assertPosterHasContent(GamificationShareImage.renderStreak(context, unbroken))

            val paused = unbroken.copy(
                metricText = "370 erfolgreiche Tage mit freiwilliger Erholungspause",
                qualifierText = "Enthält freiwillige Erholungspausen – keine lückenlose Serie",
            )
            assertPosterHasContent(GamificationShareImage.renderStreak(context, paused))

            val retro = unbroken.copy(
                heroNumber = "120",
                metricText = "120 erfolgreiche Tage rückwirkend mit festem Ziel 12.000 Schritte",
                qualifierText = "Rückwirkende Auswertung mit gewähltem festen Ziel",
            )
            assertPosterHasContent(GamificationShareImage.renderStreak(context, retro))

            val unknown = StreakContent(
                eyebrow = "PulseLibre Erfolgsserie",
                heroNumber = "0",
                heroUnit = "Tage",
                headline = "Keine nachweislich lückenlose Serie",
                metricText = "Unbekannte Tage werden weder als Erfolg noch als Null gewertet",
                periodText = "Synthetischer Zeitraum",
                recordText = null,
                badgeText = null,
                qualifierText = "Synchronisation ausstehend",
                nextMilestoneText = "Nächstes Abzeichen: 7 Tage",
                dateText = "Synthetische Testkarte",
            )
            assertPosterHasContent(GamificationShareImage.renderStreak(context, unknown))
        }
    }

    @Test fun medalViewDrawsSelectedTierAndNothingForNone() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = ChallengeMedalView(context)
            view.setMedal(MedalTier.GOLD)
            val bitmap = android.graphics.Bitmap.createBitmap(240, 240, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            ChallengeMedalRenderer.draw(canvas, MedalTier.GOLD, 0f, 0f, 240f)
            var nonTransparent = 0
            for (y in 0 until 240 step 4) for (x in 0 until 240 step 4) if (bitmap.getPixel(x, y) != 0) nonTransparent++
            assertTrue("gold medal must render pixels", nonTransparent > 500)

            val none = android.graphics.Bitmap.createBitmap(240, 240, android.graphics.Bitmap.Config.ARGB_8888)
            ChallengeMedalRenderer.draw(android.graphics.Canvas(none), MedalTier.NONE, 0f, 0f, 240f)
            for (y in 0 until 240 step 8) for (x in 0 until 240 step 8) assertEquals(0, none.getPixel(x, y))
            assertEquals(MedalTier.GOLD, view.medal())
        }
    }
}
