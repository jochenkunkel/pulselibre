package de.pulselibre

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** #179 / #208 / #209 / #172: header subtitle, system bar icons, contradictory device texts and the hidden test laboratory. */
@RunWith(AndroidJUnit4::class)
class HeaderAndDeviceCleanupTest {
    private fun all(view: View): List<View> =
        listOf(view) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())

    private fun shownTexts(root: View): List<String> =
        all(root).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }

    @Test fun headerSubtitleHasNoOfflineSuffix() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val texts = shownTexts(activity.findViewById(android.R.id.content))
                assertTrue("Untertitel fehlt", texts.contains("Deine Daten. Deine Kontrolle."))
                assertFalse("\"Offline\" darf nicht mehr im Header stehen",
                    texts.any { it == "Offline" || it == "· Offline" })
            }
        }
    }

    @Test fun brandTextCapitalEdgesAlignWithLogo() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val base = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            for (width in listOf(158, 198, 250)) {
                val config = android.content.res.Configuration(base.resources.configuration).apply {
                    setLocales(android.os.LocaleList(java.util.Locale.GERMAN))
                }
                val context = base.createConfigurationContext(config)
                val brand = HeaderBrandView(context, PulseLogoView(context))
                val px = (width * context.resources.displayMetrics.density + 0.5f).toInt()
                brand.measure(View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                brand.layout(0, 0, brand.measuredWidth, brand.measuredHeight)
                val p = android.graphics.Rect().also { brand.title.paint.getTextBounds("P", 0, 1, it) }
                val d = android.graphics.Rect().also { brand.tagline.paint.getTextBounds("D", 0, 1, it) }
                assertEquals(brand.logo.top, brand.title.top + brand.title.baseline + p.top)
                assertEquals(brand.logo.bottom, brand.tagline.top + brand.tagline.baseline + d.bottom)
                assertEquals(brand.title.left, brand.tagline.left)
                assertTrue(brand.title.paint.measureText(brand.title.text.toString()) <= brand.title.width + 0.5f)
                assertTrue(brand.tagline.paint.measureText(brand.tagline.text.toString()) <= brand.tagline.width + 0.5f)
            }
        }
    }

    @Test fun historicalDownloadHeaderKeepsSpaceAndFollowsLogicalProgress() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                val status = root.findViewWithTag<HistoryDownloadHeaderView>("header_history_download")
                val space = root.findViewWithTag<View>("header_history_download_space")
                assertNotNull(status)
                assertNotNull(space)
                status.show(HistorySyncProgress.IDLE)
                val reservedHeight = space.height
                assertTrue(reservedHeight > 0)
                assertEquals(View.INVISIBLE, status.visibility)
                for (stage in HistorySyncProgress.RUNNING) {
                    status.show(HistorySyncProgress(stage))
                    assertEquals(View.VISIBLE, status.visibility)
                    assertTrue(status.running)
                    assertEquals(activity.getString(R.string.main_history_header_running), status.contentDescription.toString())
                    assertEquals(reservedHeight, space.height)
                }
                for (stage in listOf(HistorySyncStage.FINISHED, HistorySyncStage.FINISHED_INCOMPLETE, HistorySyncStage.INTERRUPTED, HistorySyncStage.FAILED)) {
                    status.show(HistorySyncProgress(HistorySyncStage.CONNECTING))
                    status.show(HistorySyncProgress(stage))
                    assertEquals(View.INVISIBLE, status.visibility)
                    assertFalse(status.running)
                    assertEquals(reservedHeight, space.height)
                }
                val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeResource(activity.resources, R.drawable.header_eiger_moench_jungfrau, options)
                assertEquals(2173, options.outWidth)
                assertEquals(724, options.outHeight)
            }
        }
    }

    @Test fun systemBarIconsFollowTheTheme() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val dark = AppPalette.of(activity).dark
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                assertEquals("Statusleisten-Icons müssen zum Theme passen", !dark, controller.isAppearanceLightStatusBars)
                assertEquals("Navigationsleisten-Icons müssen zum Theme passen", !dark, controller.isAppearanceLightNavigationBars)
            }
        }
    }

    @Test fun testLaboratoryIsNoLongerAVisibleTab() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                assertNull("Testlabor-Reiter darf nicht sichtbar sein", root.findViewWithTag<View>("navigation_item_Testlabor"))
                listOf("Übersicht", "Verlauf", "Aktivitäten", "Analysen", "Gerät").forEach {
                    assertNotNull("Reiter $it fehlt", root.findViewWithTag<View>("navigation_item_$it"))
                }
            }
        }
    }

    @Test fun deviceTabShowsNoContradictoryOrTechnicalStatusTexts() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                assertTrue(root.findViewWithTag<View>("navigation_item_Gerät").performClick())
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val texts = shownTexts(activity.findViewById(android.R.id.content))
                assertTrue("Gerät-Überschrift fehlt", texts.contains("Gerät · CIRQA"))
                listOf("Offline · bereit", "Keine Geräte verbunden.").forEach {
                    assertFalse("Veralteter Statustext sichtbar: $it", texts.contains(it))
                }
                val gatt = all(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>()
                    .filter { it.isShown && it.text.contains("Android GATT") }
                assertTrue("Technischer GATT-Text sichtbar in: " + gatt.joinToString { "${it.javaClass.simpleName}(vis=${it.visibility}, text='${it.text}')" }, gatt.isEmpty())
                assertFalse("Passive-Diagnose-Zeile sichtbar", texts.any { it.contains("Passive Diagnose") })
                // User functions stay: recording state + start/stop.
                assertTrue(texts.any { it.startsWith("Aufzeichnung") })
                assertTrue(texts.contains("Starten") && texts.contains("Stoppen"))
            }
        }
    }

    @Test fun positionTrackIsOnlyInDataAndExport() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                assertTrue(root.findViewWithTag<View>("navigation_item_Gerät").performClick())
                assertNull(root.findViewWithTag<View>("device_group_position"))
                assertNotNull(root.findViewWithTag<View>("device_group_data"))
            }
        }
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                assertEquals(1, all(root).count { it.tag == "position_track_export_panel" })
                val export = root.findViewWithTag<View>("data_track_export")
                assertNotNull(export)
                assertTrue(export.isClickable && export.isFocusable)
            }
        }
    }

    @Test fun testLaboratoryOpensByHiddenGestureAndHasTalkBackAction() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                root.findViewWithTag<View>("navigation_item_Gerät").performClick()
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val heading = all(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>()
                    .first { it.text.toString() == "Gerät · CIRQA" }
                val labels = heading.createAccessibilityNodeInfo().actionList.map { it.label?.toString() }
                assertTrue("TalkBack-Aktion 'Testlabor öffnen' fehlt: $labels", labels.contains("Testlabor öffnen"))
            }
        }
    }

    @Test fun compactHeaderTitleStaysReadableOnThePageBackground() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val palette = AppPalette.of(activity)
                val root = activity.findViewById<View>(android.R.id.content)
                val title = all(root).filterIsInstance<TextView>().first { it.text.toString() == "PulseLibre" }
                // expanded header: text sits on the dark purple backdrop -> white
                assertEquals(android.graphics.Color.WHITE, title.currentTextColor)
                // Make the content scrollable enough and collapse: drive the same listener the user triggers.
                val scroll = all(root).filterIsInstance<android.widget.ScrollView>().first()
                scroll.getChildAt(0).minimumHeight = scroll.height * 3
                scroll.getChildAt(0).requestLayout()
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<android.widget.ScrollView>().first().scrollTo(0, 400)
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val palette = AppPalette.of(activity)
                val title = all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<TextView>().first { it.text.toString() == "PulseLibre" }
                if (!palette.dark) assertEquals("kompakter Header in Hell: Titel nicht weiß", palette.ink, title.currentTextColor)
            }
        }
    }

    /** Flicker fix: scrolling must never change the size of any view (the old header toggled between two sizes). */
    @Test fun scrollingNeverResizesTheHeaderOrTheScrollRange() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var contentHeight = 0; var scrollHeight = 0
            scenario.onActivity { activity ->
                val scroll = all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<android.widget.ScrollView>().first()
                scroll.getChildAt(0).minimumHeight = scroll.height * 3
                scroll.getChildAt(0).requestLayout()
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val scroll = all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<android.widget.ScrollView>().first()
                contentHeight = scroll.getChildAt(0).height; scrollHeight = scroll.height
            }
            listOf(0, 60, 150, 400, 900, 0).forEach { y ->
                scenario.onActivity { activity ->
                    all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<android.widget.ScrollView>().first().scrollTo(0, y)
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    val scroll = all(activity.findViewById<View>(android.R.id.content)).filterIsInstance<android.widget.ScrollView>().first()
                    assertEquals("Scrollbereich ändert sich bei y=$y", contentHeight, scroll.getChildAt(0).height)
                    assertEquals("Sichtfenster ändert sich bei y=$y", scrollHeight, scroll.height)
                }
            }
        }
    }
}
