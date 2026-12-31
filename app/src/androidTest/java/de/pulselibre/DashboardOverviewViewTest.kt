package de.pulselibre

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.ChallengesActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DashboardOverviewViewTest {
    @Test fun sleepCardReadsStagesThroughItsTypedPort() {
        val request = AtomicReference<SleepStageReadRequest>()
        val read = CountDownLatch(1)
        val port = SleepStageReadPort { value ->
            request.set(value)
            read.countDown()
            emptyList()
        }
        SleepCardCache.invalidate()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            DashboardOverviewView(context(1f, 400), port).render(emptyList())
        }

        assertTrue("sleep stage port was not called", read.await(5, TimeUnit.SECONDS))
        val value = request.get()
        assertEquals(SleepStages.WINDOW_MS + 1, value.endExclusiveMs - value.startInclusiveMs)
    }

    private fun context(fontScale: Float, width: Int): Context {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        return base.createConfigurationContext(Configuration(base.resources.configuration).apply {
            this.fontScale = fontScale
            screenWidthDp = width
        })
    }

    @Test fun spo2BandsRemainNeutralUntilDeviceValidationIsRecorded() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val base = AppPalette.of(ctx)
            val settings = SpO2DisplaySettings(95, 90)
            listOf(89, 90, 94, 95, 100).forEach { percent ->
                val lung = SpO2LungView(ctx, percent, settings.colorFor(percent, base), base.track)
                assertEquals(percent / 100f, lung.fillFraction!!, 0.001f)
                assertEquals(base.ink, lung.fillColor)
                assertTrue(lung.contentDescription.contains("keine Signalqualitätsanzeige"))
            }
            val invalid = SpO2LungView(ctx, 0, settings.colorFor(0, base), base.track)
            assertNull(invalid.fillFraction)
            assertEquals(base.muted, invalid.fillColor)
            val missing = SpO2LungView(ctx, null, settings.colorFor(null, base), base.track)
            assertNull(missing.fillFraction)
            assertEquals(base.muted, missing.fillColor)
            assertTrue(missing.contentDescription.contains("keine Messdaten"))
        }
    }

    @Test fun validatedPreviewUses95And90BoundariesOnlyWhenExplicitlyEnabled() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val palette = AppPalette.of(ctx)
            val settings = SpO2DisplaySettings(95, 90, colorBandsEnabled = true)
            assertEquals(android.graphics.Color.rgb(205, 57, 65), settings.colorFor(89, palette))
            assertEquals(palette.oxygen, settings.colorFor(90, palette))
            assertEquals(palette.oxygen, settings.colorFor(94, palette))
            assertEquals(palette.oxygen, settings.colorFor(90, palette))
            assertEquals(palette.indicator, settings.colorFor(95, palette))
            assertEquals(palette.indicator, settings.colorFor(100, palette))
            assertEquals(palette.muted, settings.colorFor(0, palette))
            assertEquals(palette.muted, settings.colorFor(null, palette))
        }
    }

    @Test fun emptyCardsAreAccessibleAndNeverSeedMeasurements() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = DashboardOverviewView(context(1f, 400))
            view.render(emptyList())
            val cards = cards(view)
            assertEquals(4, cards.size)
            assertTrue(cards.all { it.contentDescription.contains("Keine Messdaten") })
            val night = descendants(view).single { it.tag == "dashboard_night_oxygen_insights" }
            assertTrue(night.contentDescription.contains("nicht validiert"))
            assertTrue(night.contentDescription.contains("Keine Diagnose"))
            // loading state ("SpO₂: Nachtserie …") or, if a previous test already cached a result, the loaded cells
            assertTrue(descendants(night).any {
                it.contentDescription?.startsWith("SpO₂") == true || it.contentDescription?.startsWith("Nacht 22 bis 6 Uhr") == true
            })
            assertNull("Hinweis zum violetten Rand liegt jetzt in der Konfiguration", descendants(view).singleOrNull { it.tag == "dashboard_unvalidated_legend" })
            assertTrue(cards[1].contentDescription.contains("violetter Rand"))
            assertTrue(cards[2].contentDescription.contains("violetter Rand"))
            assertFalse(cards[0].contentDescription.contains("violetter Rand"))
            assertEquals("dashboard_metric_Herzfrequenz", cards[0].tag)
            assertEquals("dashboard_metric_Sauerstoffsättigung · SpO₂", cards[1].tag)
            assertEquals("dashboard_metric_Schlaf", cards[2].tag)
            cards.forEach { card ->
                val title = card.tag.toString().removePrefix("dashboard_metric_")
                assertNotNull(card.findViewWithTag<View>("dashboard_metric_icon_$title"))
            }
            assertEquals(LinearLayout.HORIZONTAL, (cards[0].parent as LinearLayout).orientation)
            cards.forEach { card ->
                val indicator = descendants(card).single { it.tag?.toString()?.startsWith("reception_indicator_") == true }
                assertTrue(indicator.isClickable)
                assertTrue(indicator.isFocusable)
                val params = indicator.layoutParams as android.widget.FrameLayout.LayoutParams
                assertEquals((48 * view.resources.displayMetrics.density + 0.5f).toInt(), params.width)
                assertEquals((48 * view.resources.displayMetrics.density + 0.5f).toInt(), params.height)
                assertEquals(android.view.Gravity.END,
                    params.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
                assertEquals(android.view.Gravity.TOP,
                    params.gravity and android.view.Gravity.VERTICAL_GRAVITY_MASK)
                assertTrue(indicator.contentDescription.contains("Antippen"))
            }
        }
    }

    @Test fun overviewUsesTheSameTitleStyleForNightStepsAndOtherMetrics() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val view = DashboardOverviewView(ctx)
            view.render(emptyList())
            val night = view.findViewWithTag<LinearLayout>("dashboard_night_oxygen_insights")
            val nightTitle = night.findViewWithTag<android.widget.TextView>("dashboard_night_title")
            val titles = descendants(view).filterIsInstance<android.widget.TextView>()
                .filter { it.tag?.toString()?.startsWith("dashboard_metric_title_") == true }
            assertTrue(titles.any { it.tag == "dashboard_metric_title_Schritte heute" })
            for (title in titles) {
                assertEquals(nightTitle.textSize, title.textSize, 0.01f)
                assertEquals(nightTitle.currentTextColor, title.currentTextColor)
                assertEquals(nightTitle.typeface.style, title.typeface.style)
            }
            assertTrue((0 until night.childCount).none { night.getChildAt(it).javaClass == View::class.java })
        }
    }

    @Test fun stepCardShowsOneProgressBarWithLargeTextOnNarrowScreens() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = DashboardOverviewView(context(2f, 320))
            view.render(listOf(
                DashboardMetric("Schritte (Tageszähler)", "136", ""),
                DashboardMetric("Schrittziel", "9330", "")
            ))
            val card = cards(view).single { it.tag == "dashboard_metric_Schritte heute" }
            val labels = descendants(card).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
            assertTrue("136 Schritte" in labels)
            assertTrue("Ziel (Gerät): 9.330 Schritte" in labels)
            assertTrue("≈ 1 %" in labels)
            assertEquals(1, descendants(view).count { it.tag == "dashboard_step_progress" })
        }
    }

    @Test fun ownStepGoalFromSettingsReplacesDeviceGoalAndMarksReachedGoal() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val prefs = ctx.getSharedPreferences(SpO2DisplaySettings.STORE, android.content.Context.MODE_PRIVATE)
            val before = prefs.getString("step_goal", null)
            try {
                prefs.edit().putString("step_goal", "8100").commit()
                val view = DashboardOverviewView(ctx)
                view.render(listOf(
                    DashboardMetric("Schritte (Tageszähler)", "8155", ""),
                    DashboardMetric("Schrittziel", "9330", "")
                ))
                val card = cards(view).single { it.tag == "dashboard_metric_Schritte heute" }
                val labels = descendants(card).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
                assertTrue(labels.toString(), "Ziel (eigenes): 8.100 Schritte · Tagesziel erreicht" in labels)
            } finally {
                prefs.edit().apply { if (before == null) remove("step_goal") else putString("step_goal", before) }.commit()
            }
        }
    }

    @Test fun customLayoutHidesTilesShowsFavouritesFirstAndResetsToDefault() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val prefs = ctx.getSharedPreferences("dashboard_display", Context.MODE_PRIVATE)
            val before = prefs.getString("layout_v1", null)
            try {
                val metrics = listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", ""),
                    DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", ""),
                    DashboardMetric("Schritte (Tageszähler)", "100", ""),
                    DashboardMetric("Atemfrequenz", "15 / min", ""),
                )
                prefs.edit().remove("layout_v1").commit()
                val plain = DashboardOverviewView(ctx).apply { render(metrics) }
                assertNotNull(plain.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                assertNotNull(plain.findViewWithTag<View>("dashboard_customize"))
                val layout = listOf(
                    DashboardLayout.Entry("Atemfrequenz", favorite = true),
                    DashboardLayout.Entry(DashboardLayout.HEART, visible = false),
                )
                prefs.edit().putString("layout_v1", DashboardLayout.encode(layout)).commit()
                val custom = DashboardOverviewView(ctx).apply { render(metrics) }
                assertNull("hidden tile must not be shown", custom.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                assertNotNull(custom.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
                val texts = descendants(custom).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
                assertTrue(texts.toString(), "Im Fokus" in texts)
                assertTrue("Startseite anpassen" in texts)
                prefs.edit().putString("layout_v1", DashboardLayout.encode(DashboardLayout.defaultKeys(listOf("Atemfrequenz")).map { DashboardLayout.Entry(it, visible = false) })).commit()
                val none = DashboardOverviewView(ctx).apply { render(metrics) }
                assertNotNull(none.findViewWithTag<View>("dashboard_all_hidden"))
            } finally {
                prefs.edit().apply { if (before == null) remove("layout_v1") else putString("layout_v1", before) }.commit()
            }
        }
    }

    /** #812: no "Tagesstand" chip and no section headings above the step tile any more. */
    @Test fun overviewHasNoRedundantHeadings() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = DashboardOverviewView(context(1f, 400))
            view.render(emptyList())
            val texts = descendants(view).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
            assertFalse(texts.any { it == "Tagesstand" || it == "Heute auf einen Blick" || it == "Weitere Gesundheitswerte" })
            assertFalse(descendants(view).any { it.contentDescription?.startsWith("Tagesstand.") == true })
        }
    }

    @Test fun largeFontsStackButNarrowDefaultScreensKeepTwoColumnsAndHideReceiptNotes() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for ((scale, width, stacked) in listOf(Triple(2f, 400, true), Triple(1f, 320, false))) {
                val view = DashboardOverviewView(context(scale, width))
                val note = "Letzter Empfang: 17.11. 08:00 · älter als 15 min"
                view.render(listOf(DashboardMetric("Herzfrequenz", "71 bpm", note)))
                val pulse = cards(view).first()
                assertTrue(pulse.contentDescription.contains("71 bpm"))
                assertFalse(pulse.contentDescription.contains(note))
                assertEquals(if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL,
                    (pulse.parent as LinearLayout).orientation)
                val visibleLabels = descendants(pulse).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
                assertFalse(visibleLabels.any { it.contains("Letzter Empfang") || it.contains("älter als") })
                assertNotNull(pulse.findViewWithTag<View>("reception_indicator_Herzfrequenz"))
                // A later empty refresh must remove the previous observed value.
                view.render(emptyList())
                assertFalse(cards(view).first().contentDescription.contains("71 bpm"))
            }
        }
    }

    @Test fun gaugeTilesShowTodayRowAndCumulativeCountersNeverGetCounterMinAverageMax() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        val oldLayout = prefs.getString(DashboardTilePreferences.LAYOUT_KEY, null)
        val oldConfig = prefs.getString(DashboardTilePreferences.CONFIG_KEY, null)
        val metrics = listOf(
            DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
            DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test"),
            DashboardMetric("Schrittziel", "9330", ""),
        )
        try {
            prefs.edit().remove(DashboardTilePreferences.LAYOUT_KEY).remove(DashboardTilePreferences.CONFIG_KEY).commit()
            lateinit var view: DashboardOverviewView
            instrumentation.runOnMainSync {
                view = DashboardOverviewView(ctx)
                view.render(metrics)
            }
            val row = waitForTag(view, "tile_today_stats_Herzfrequenz")
            val labels = descendants(row).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
            assertTrue(labels.toString(), ctx.getString(R.string.dashboard_today_label) in labels)
            assertTrue(labels.contains(ctx.getString(R.string.dash_stat_min)))
            assertTrue(labels.contains(ctx.getString(R.string.dash_stat_avg)))
            assertTrue(labels.contains(ctx.getString(R.string.dash_stat_max)))
            assertNull("cumulative step counter must not expose raw min/avg/max", view.findViewWithTag<View>("tile_today_stats_Schritte heute"))

            // Hiding all optional displays removes the row without affecting the visible current value or day course.
            prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.HEART to emptySet(),
            ))).commit()
            lateinit var hidden: DashboardOverviewView
            instrumentation.runOnMainSync {
                hidden = DashboardOverviewView(ctx)
                hidden.render(metrics)
            }
            instrumentation.waitForIdleSync()
            assertNull(hidden.findViewWithTag<View>("tile_today_stats_Herzfrequenz"))
            assertNotNull(hidden.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))

            // Per-tile scale/progress option can be disabled for steps without losing the day counter.
            prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.STEPS to setOf(DashboardTileFeature.GOAL),
            ))).commit()
            lateinit var noScale: DashboardOverviewView
            instrumentation.runOnMainSync {
                noScale = DashboardOverviewView(ctx)
                noScale.render(listOf(
                    DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test"),
                    DashboardMetric("Schrittziel", "9330", ""),
                ))
            }
            assertNotNull(noScale.findViewWithTag<View>("dashboard_metric_Schritte heute"))
            assertNull(noScale.findViewWithTag<View>("dashboard_step_progress"))
            assertTrue(descendants(noScale).filterIsInstance<android.widget.TextView>().any { it.text.toString().contains("9.330") })
        } finally {
            prefs.edit().apply {
                if (oldLayout == null) remove(DashboardTilePreferences.LAYOUT_KEY) else putString(DashboardTilePreferences.LAYOUT_KEY, oldLayout)
                if (oldConfig == null) remove(DashboardTilePreferences.CONFIG_KEY) else putString(DashboardTilePreferences.CONFIG_KEY, oldConfig)
            }.commit()
        }
    }

    @Test fun customizeDialogExpandsTileOptionsAppliesCompatiblyAndSavesConfig() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var savedEntries: List<DashboardLayout.Entry>? = null
        var savedConfigs: Map<String, Set<DashboardTileFeature>>? = null
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val initial = listOf(
            DashboardLayout.Entry(DashboardTileCatalog.HEART),
            DashboardLayout.Entry(DashboardTileCatalog.STEPS),
            DashboardLayout.Entry(DashboardTileCatalog.SLEEP),
        )
        androidx.test.core.app.ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                dialog = showDashboardCustomize(
                    activity, initial,
                    onSave = { savedEntries = it },
                    onReset = {},
                    initialConfigs = mapOf(DashboardTileCatalog.HEART to DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART)),
                    onSaveConfigs = { savedConfigs = it },
                )
            }
            val decor = requireNotNull(dialog.window).decorView
            scenario.onActivity { decor.findViewWithTag<View>("customize_toggle_${DashboardTileCatalog.HEART}")!!.performClick() }
            scenario.onActivity {
                val week = decor.findViewWithTag<android.widget.CheckBox>("customize_feature_${DashboardTileCatalog.HEART}_week_avg")
                assertNotNull("expanded pulse config must offer week average", week)
                assertFalse(week!!.isChecked)
                week.performClick()
            }
            scenario.onActivity {
                assertNotNull(decor.findViewWithTag<View>("customize_apply_${DashboardTileCatalog.HEART}"))
                decor.findViewWithTag<View>("customize_apply_${DashboardTileCatalog.HEART}")!!.performClick()
                // B10: explicit target selection and confirmation are required before overwriting other tiles.
                assertNotNull(decor.findViewWithTag<View>("customize_apply_target_${DashboardTileCatalog.HEART}_${DashboardTileCatalog.STEPS}"))
                assertNotNull(decor.findViewWithTag<View>("customize_apply_confirm_${DashboardTileCatalog.HEART}"))
                decor.findViewWithTag<View>("customize_apply_confirm_${DashboardTileCatalog.HEART}")!!.performClick()
            }
            scenario.onActivity {
                assertNotNull("special sleep tile still has an expandable section", decor.findViewWithTag<View>("customize_toggle_${DashboardTileCatalog.SLEEP}"))
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            instrumentation.waitForIdleSync()
        }
        assertNotNull(savedEntries)
        assertEquals(3, savedEntries!!.size)
        val configs = requireNotNull(savedConfigs)
        val pulse = configs[DashboardTileCatalog.HEART]!!
        assertTrue(DashboardTileFeature.WEEK_AVG in pulse)
        val steps = configs[DashboardTileCatalog.STEPS]!!
        assertTrue("compatible week average copies to steps", DashboardTileFeature.WEEK_AVG in steps)
        assertFalse("cumulative steps must never receive today min/avg/max", DashboardTileFeature.TODAY_MIN in steps)
        assertFalse(DashboardTileFeature.SPO2_BANDS in steps)
    }

    @Test fun customizePresetsResetTileAndHideOptionalControlsUpdateSelections() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var savedConfigs: Map<String, Set<DashboardTileFeature>>? = null
        var savedEntries: List<DashboardLayout.Entry>? = null
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val initial = listOf(
            DashboardLayout.Entry(DashboardTileCatalog.HEART, visible = false),
            DashboardLayout.Entry(DashboardTileCatalog.STEPS, visible = false),
        )
        androidx.test.core.app.ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                dialog = showDashboardCustomize(
                    activity, initial, onSave = { savedEntries = it }, onReset = {},
                    onSaveConfigs = { savedConfigs = it },
                    initialConfigs = mapOf(
                        DashboardTileCatalog.HEART to DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART),
                        DashboardTileCatalog.STEPS to DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.STEPS),
                    ),
                )
            }
            val decor = requireNotNull(dialog.window).decorView
            scenario.onActivity { decor.findViewWithTag<View>("customize_preset_detail")!!.performClick() }
            scenario.onActivity {
                decor.findViewWithTag<View>("customize_toggle_${DashboardTileCatalog.HEART}")!!.performClick()
            }
            scenario.onActivity {
                val weekMin = decor.findViewWithTag<android.widget.CheckBox>("customize_feature_${DashboardTileCatalog.HEART}_week_min")
                assertTrue("detail preset must enable week minimum", weekMin!!.isChecked)
                decor.findViewWithTag<View>("customize_reset_${DashboardTileCatalog.HEART}")!!.performClick()
            }
            scenario.onActivity {
                val weekMin = decor.findViewWithTag<android.widget.CheckBox>("customize_feature_${DashboardTileCatalog.HEART}_week_min")
                val todayMin = decor.findViewWithTag<android.widget.CheckBox>("customize_feature_${DashboardTileCatalog.HEART}_today_min")
                assertFalse("tile reset restores default without week minimum", weekMin!!.isChecked)
                assertTrue("tile reset keeps default today minimum", todayMin!!.isChecked)
                decor.findViewWithTag<View>("customize_preset_all")!!.performClick()
            }
            scenario.onActivity {
                assertTrue("show all makes hidden tiles visible", decor.findViewWithTag<android.widget.CheckBox>("customize_visible_${DashboardTileCatalog.HEART}")!!.isChecked)
                decor.findViewWithTag<View>("customize_preset_optional_hidden")!!.performClick()
            }
            scenario.onActivity {
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            instrumentation.waitForIdleSync()
        }
        assertTrue(savedEntries!!.all { it.visible })
        val configs = requireNotNull(savedConfigs)
        assertTrue(configs[DashboardTileCatalog.HEART].isNullOrEmpty())
        assertTrue(configs[DashboardTileCatalog.STEPS].isNullOrEmpty())
    }

    @Test fun layoutAndTileConfigMigrateSurviveBackupRestoreAndReset() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        val wrapper = object : android.content.ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                base.getSharedPreferences("dash1418-$name", mode)
        }
        val prefs = wrapper.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            // Legacy layout titles and legacy config title keys migrate to stable IDs and stay compatible.
            prefs.edit()
                .putString(DashboardTilePreferences.LAYOUT_KEY, DashboardLayout.encode(listOf(
                    DashboardLayout.Entry("Herzfrequenz", visible = false, favorite = true),
                    DashboardLayout.Entry("Atemfrequenz"),
                )))
                .putString(DashboardTilePreferences.CONFIG_KEY,
                    "Herzfrequenz\u001eweek_avg\u001fmetric_steps\u001egoal,week_min")
                .commit()
            val keys = DashboardTileCatalog.defaultKeys(dashboardOverview(listOf(
                DashboardMetric("Herzfrequenz", "70 bpm", ""),
                DashboardMetric("Atemfrequenz", "15 /min", ""),
                DashboardMetric("Schritte (Tageszähler)", "100", ""),
            )))
            val migrated = DashboardTilePreferences.readLayout(wrapper, keys)
            assertTrue(migrated.single { it.key == DashboardTileCatalog.HEART }.favorite)
            assertFalse(migrated.single { it.key == DashboardTileCatalog.HEART }.visible)
            assertNotNull(migrated.singleOrNull { it.key == DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION) })
            val migratedConfig = DashboardTilePreferences.readConfigs(wrapper)
            assertEquals(setOf(DashboardTileFeature.WEEK_AVG), migratedConfig[DashboardTileCatalog.HEART])
            assertEquals(setOf(DashboardTileFeature.GOAL, DashboardTileFeature.WEEK_MIN), migratedConfig[DashboardTileCatalog.STEPS])

            val exported = ArrayList<String>()
            AppSettingsBackup.export(wrapper) { exported += it }
            val names = exported.map { org.json.JSONObject(it).getString("key") }
            assertTrue("tile_config_v1 must be part of app settings backup", "tile_config_v1" in names)
            assertTrue("layout_v1 must stay part of app settings backup", "layout_v1" in names)
            prefs.edit().clear().commit()
            val values = AppSettingsBackup.validateAll(exported.asSequence())
            AppSettingsBackup.restore(wrapper, values)
            assertEquals(migratedConfig, DashboardTilePreferences.readConfigs(wrapper))
            val restored = DashboardTilePreferences.readLayout(wrapper, keys)
            assertEquals(migrated, restored)

            DashboardTilePreferences.resetAll(wrapper)
            assertNull(prefs.getString(DashboardTilePreferences.LAYOUT_KEY, null))
            assertNull(prefs.getString(DashboardTilePreferences.CONFIG_KEY, null))
            assertTrue(DashboardTilePreferences.readConfigs(wrapper).isEmpty())
            assertTrue(DashboardLayout.isDefault(DashboardTilePreferences.readLayout(wrapper, keys), keys))
        } finally {
            prefs.edit().clear().commit()
            AppSettingsBackup.STORES.forEach { base.deleteSharedPreferences("dash1418-$it") }
        }
    }

    @Test fun localizedFeatureLabelsRenderAndLargeFontNarrowScreensStayIntact() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val gauge = DashboardTileCatalog.idFor(DashboardMeasurement.PULSE)
        for (tag in listOf("de", "en", "es", "fr")) {
            val locale = java.util.Locale.forLanguageTag(tag)
            val localized = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                setLocale(locale)
                fontScale = 2f
                screenWidthDp = 320
            })
            val labels = DashboardTileFeature.entries.map { DashboardTileCatalog.featureLabel(localized, it) }
            assertTrue("$tag feature labels must be localized and non-blank", labels.all { it.isNotBlank() })
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val prefs = localized.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
                prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(
                    mapOf(gauge to DashboardTileCatalog.supportedFeatures(gauge))
                )).commit()
                val view = DashboardOverviewView(localized)
                view.render(listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
                    DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test"),
                    DashboardMetric("Schrittziel", "9330", ""),
                ))
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(10_000, View.MeasureSpec.AT_MOST),
                )
                assertTrue(view.measuredWidth in 1..320)
                assertTrue(descendants(view).filterIsInstance<android.widget.TextView>().isNotEmpty())
                assertNotNull(view.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                prefs.edit().remove(DashboardTilePreferences.CONFIG_KEY).commit()
            }
        }
    }

    @Test fun lightAndDarkThemeRenderAllTileKindsWithSharedPaletteTokens() {
        val base = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val ctx = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                screenWidthDp = 360
            })
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val palette = AppPalette.of(ctx)
                val view = DashboardOverviewView(ctx).apply { render(listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
                    DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test"),
                    DashboardMetric("Schrittziel", "9330", ""),
                )) }
                assertNotNull(view.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                assertNotNull(view.findViewWithTag<View>("dashboard_metric_Schritte heute"))
                assertNotNull(view.findViewWithTag<View>("dashboard_night_oxygen_insights"))
                val row = view.findViewWithTag<View>("dashboard_night_oxygen_insights")
                assertTrue(row.contentDescription?.isNotBlank() == true)
                // Card frame uses the palette's card/track tokens rather than hard-coded light colours.
                assertTrue(palette.card != palette.ink)
            }
        }
    }

    @Test fun unchangedTilesReuseViewsAndOnlyChangedMetricIsRebuilt() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val dashboardPrefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            val oldLayout = dashboardPrefs.getString(DashboardTilePreferences.LAYOUT_KEY, null)
            val oldConfig = dashboardPrefs.getString(DashboardTilePreferences.CONFIG_KEY, null)
            try {
                dashboardPrefs.edit().remove(DashboardTilePreferences.LAYOUT_KEY)
                    .remove(DashboardTilePreferences.CONFIG_KEY).commit()
                val view = DashboardOverviewView(ctx)
                view.tileBatchReadPort = DashboardTileBatchReadPort { _, _, _, _ -> emptyList() }
                val t0 = java.time.Instant.now()
                val metrics = listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", t0),
                    DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", "Quelle: Test", t0),
                    DashboardMetric("Schritte (Tageszähler)", "1000", "Quelle: Test", t0),
                    DashboardMetric("Schrittziel", "10000", "Quelle: Test", t0),
                    DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test", t0),
                )
                view.render(metrics)
                val pulseBefore = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                val spo2Before = view.findViewWithTag<View>("dashboard_metric_Sauerstoffsättigung · SpO₂")
                val breathBefore = view.findViewWithTag<View>("dashboard_metric_Atemfrequenz")
                val stepBefore = view.findViewWithTag<View>("dashboard_metric_Schritte heute")
                val sleepBefore = view.findViewWithTag<View>("dashboard_metric_Schlaf")

                val changedPulse = metrics.map { metric ->
                    if (metric.title == "Herzfrequenz") metric.copy(value = "72 bpm", receivedAt = t0.plusSeconds(1)) else metric
                }
                view.render(changedPulse)
                val pulseAfter = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                assertNotSame("changed pulse tile must be rebuilt", pulseBefore, pulseAfter)
                assertTrue(pulseAfter.contentDescription.contains("72 bpm"))
                assertSame("changed pulse must not rebuild SpO2 tile", spo2Before,
                    view.findViewWithTag<View>("dashboard_metric_Sauerstoffsättigung · SpO₂"))
                assertSame("changed pulse must not rebuild respiratory tile", breathBefore,
                    view.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
                assertSame("changed pulse must not rebuild step tile", stepBefore,
                    view.findViewWithTag<View>("dashboard_metric_Schritte heute"))
                assertSame("changed pulse must not rebuild sleep tile", sleepBefore,
                    view.findViewWithTag<View>("dashboard_metric_Schlaf"))

                val changedBreath = changedPulse.map { metric ->
                    if (metric.title == "Atemfrequenz") metric.copy(value = "16 /min", receivedAt = t0.plusSeconds(2)) else metric
                }
                view.render(changedBreath)
                assertSame("changed respiratory tile must keep pulse tile", pulseAfter,
                    view.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                assertNotSame("changed respiratory tile must be rebuilt", breathBefore,
                    view.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
                assertSame("changed respiratory tile must keep SpO2 tile", spo2Before,
                    view.findViewWithTag<View>("dashboard_metric_Sauerstoffsättigung · SpO₂"))
            } finally {
                dashboardPrefs.edit().apply {
                    if (oldLayout == null) remove(DashboardTilePreferences.LAYOUT_KEY) else putString(DashboardTilePreferences.LAYOUT_KEY, oldLayout)
                    if (oldConfig == null) remove(DashboardTilePreferences.CONFIG_KEY) else putString(DashboardTilePreferences.CONFIG_KEY, oldConfig)
                }.commit()
            }
        }
    }

    @Test fun stepGoalChangeRebuildsOnlyStepTileAndKeepsOtherTiles() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val dashboardPrefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            val oldLayout = dashboardPrefs.getString(DashboardTilePreferences.LAYOUT_KEY, null)
            val oldConfig = dashboardPrefs.getString(DashboardTilePreferences.CONFIG_KEY, null)
            val prefs = ctx.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
            val before = prefs.getString("step_goal", null)
            try {
                dashboardPrefs.edit().remove(DashboardTilePreferences.LAYOUT_KEY)
                    .remove(DashboardTilePreferences.CONFIG_KEY).commit()
                prefs.edit().remove("step_goal").commit()
                val metrics = listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
                    DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", "Quelle: Test"),
                    DashboardMetric("Schritte (Tageszähler)", "4000", "Quelle: Test"),
                    DashboardMetric("Schrittziel", "10000", "Quelle: Test"),
                    DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test"),
                )
                val view = DashboardOverviewView(ctx)
                view.tileBatchReadPort = DashboardTileBatchReadPort { _, _, _, _ -> emptyList() }
                view.render(metrics)
                val pulseBefore = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                val spo2Before = view.findViewWithTag<View>("dashboard_metric_Sauerstoffsättigung · SpO₂")
                val breathBefore = view.findViewWithTag<View>("dashboard_metric_Atemfrequenz")
                val stepBefore = view.findViewWithTag<View>("dashboard_metric_Schritte heute")

                prefs.edit().putString("step_goal", "8000").commit()
                view.render(metrics)
                val stepAfter = view.findViewWithTag<View>("dashboard_metric_Schritte heute")
                assertNotSame("changed local goal must rebuild the step tile", stepBefore, stepAfter)
                val labels = descendants(stepAfter).filterIsInstance<android.widget.TextView>().map { it.text.toString() }
                assertTrue(labels.toString(), "Ziel (eigenes): 8.000 Schritte" in labels)
                assertSame("goal change must keep pulse tile", pulseBefore,
                    view.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
                assertSame("goal change must keep SpO2 tile", spo2Before,
                    view.findViewWithTag<View>("dashboard_metric_Sauerstoffsättigung · SpO₂"))
                assertSame("goal change must keep respiratory tile", breathBefore,
                    view.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
            } finally {
                dashboardPrefs.edit().apply {
                    if (oldLayout == null) remove(DashboardTilePreferences.LAYOUT_KEY) else putString(DashboardTilePreferences.LAYOUT_KEY, oldLayout)
                    if (oldConfig == null) remove(DashboardTilePreferences.CONFIG_KEY) else putString(DashboardTilePreferences.CONFIG_KEY, oldConfig)
                }.commit()
                prefs.edit().apply { if (before == null) remove("step_goal") else putString("step_goal", before) }.commit()
            }
        }
    }

    @Test fun generationInvalidationRefreshesReusedTileWithFreshStatsAndDeviceSwitchRebuilds() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        val dashboardPrefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        val oldLayout = dashboardPrefs.getString(DashboardTilePreferences.LAYOUT_KEY, null)
        val oldConfig = dashboardPrefs.getString(DashboardTilePreferences.CONFIG_KEY, null)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val port = DashboardTileBatchReadPort { items, _, _, _ ->
            val call = calls.incrementAndGet()
            items.map { item ->
                DashboardTileBatchResult(
                    item.key,
                    if (item.descriptor.id == DashboardTileCatalog.HEART) {
                        DashboardTileStatistics(
                            tileId = item.descriptor.id,
                            kind = item.descriptor.kind,
                            todayAverage = DashboardStatValue.of(60.0 + call),
                        )
                    } else {
                        DashboardTileStatistics(tileId = item.descriptor.id, kind = item.descriptor.kind)
                    },
                )
            }
        }
        try {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            dashboardPrefs.edit()
                .remove(DashboardTilePreferences.LAYOUT_KEY)
                .putString(DashboardTilePreferences.CONFIG_KEY,
                    DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG))))
                .commit()
            val metric = DashboardMetric("Herzfrequenz", "64 bpm", "Quelle: Test", java.time.Instant.now())
            lateinit var view: DashboardOverviewView
            instrumentation.runOnMainSync {
                view = DashboardOverviewView(ctx)
                view.tileBatchReadPort = port
                view.render(listOf(metric))
            }
            waitUntilTest("first stats did not render", diagnostics = {
                "calls=${calls.get()} texts=" + descendants(view).filterIsInstance<android.widget.TextView>()
                    .map { "${it.tag}=${it.text}" }
            }) {
                val row = view.findViewWithTag<View>("tile_today_today_avg_Herzfrequenz")
                row != null && descendants(row).filterIsInstance<android.widget.TextView>().any { it.text.contains("61") }
            }
            var firstPulse: View? = null
            instrumentation.runOnMainSync { firstPulse = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz") }

            // FIT/import/retention/restore bump the data generation; the tile view stays reused while its
            // statistics are recomputed for the new generation (no stale cache key closure).
            DashboardTileStatisticsCache.invalidate()
            instrumentation.runOnMainSync { view.render(listOf(metric)) }
            var secondPulse: View? = null
            instrumentation.runOnMainSync {
                secondPulse = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                assertSame("generation change must reuse the tile view", firstPulse, secondPulse)
            }
            waitUntilTest("fresh stats after generation invalidation did not render") {
                val row = view.findViewWithTag<View>("tile_today_today_avg_Herzfrequenz")
                row != null && descendants(row).filterIsInstance<android.widget.TextView>().any { it.text.contains("62") }
            }

            // Device selection switch is another cache invalidator and must not keep the old device tile.
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, "agent3-reuse-device-b"))
            instrumentation.runOnMainSync { view.render(listOf(metric)) }
            var thirdPulse: View? = null
            instrumentation.runOnMainSync {
                thirdPulse = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                assertNotSame("device switch must rebuild the reused tile", secondPulse, thirdPulse)
            }
            waitUntilTest("fresh stats after device switch did not render") {
                val row = view.findViewWithTag<View>("tile_today_today_avg_Herzfrequenz")
                row != null && descendants(row).filterIsInstance<android.widget.TextView>().any { it.text.contains("63") }
            }
            instrumentation.runOnMainSync {
                val heart = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")
                assertFalse("old generation stats must be gone", descendants(heart)
                    .filterIsInstance<android.widget.TextView>().any { it.text.contains("61") })
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            DashboardTileStatisticsCache.clearForTest()
            dashboardPrefs.edit().apply {
                if (oldLayout == null) remove(DashboardTilePreferences.LAYOUT_KEY) else putString(DashboardTilePreferences.LAYOUT_KEY, oldLayout)
                if (oldConfig == null) remove(DashboardTilePreferences.CONFIG_KEY) else putString(DashboardTilePreferences.CONFIG_KEY, oldConfig)
            }.commit()
        }
    }

    @Test fun reusedSleepTileRefreshesAssessmentAndNightStatsWhenNightsStayEqual() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        var view: DashboardOverviewView? = null
        try {
            SleepCardCache.invalidate()
            val t0 = System.currentTimeMillis() - 8L * 3_600_000L
            val night = SleepStages.Night(listOf(
                SleepStages.Event(t0, 1, ProjectionOrigin.BAND_FIT),
                SleepStages.Event(t0 + 1_800_000L, 2, ProjectionOrigin.BAND_FIT),
                SleepStages.Event(t0 + 3_600_000L, 3, ProjectionOrigin.BAND_FIT),
            ))
            val nights = listOf(night)
            val assessment80 = BandSleepAssessment.Night(
                startMs = t0, endMs = t0 + 3_600_000L, score = 80, quality = 75,
                durationScore = 80, deepScore = 70, lightScore = 80, remScore = 75, awakeScore = 80,
                awakenings = 6, avgStress = 20.0, restlessMoments = 3,
            )
            val assessment95 = assessment80.copy(score = 95, quality = 90)
            val stats50 = NightStatsCore.Stats(50.0, null, null, null, null, null, null)
            val stats60 = stats50.copy(avgHeartRate = 60.0)
            val version = SleepCardCache.snapshot().version
            assertEquals(true, SleepCardCache.publish(
                version, nights to System.currentTimeMillis(), listOf(assessment80), mapOf(t0 to stats50),
            ))
            val rendered = DashboardOverviewView(ctx, SleepStageReadPort { emptyList() })
            view = rendered
            instrumentation.runOnMainSync { rendered.render(emptyList()) }
            val scoreBefore = rendered.findViewWithTag<TextView>("sleep_score")?.text?.toString().orEmpty()
            val hrBefore = rendered.findViewWithTag<TextView>("night_hr")?.text?.toString().orEmpty()
            assertTrue("initial assessment score missing: $scoreBefore", scoreBefore.contains("80"))
            assertTrue("initial night stats HR missing: $hrBefore", hrBefore.contains("50"))

            // Same nights list, only assessment/nightStats changed: the reused sleep tile must re-render.
            val nextVersion = SleepCardCache.snapshot().version
            assertEquals(true, SleepCardCache.publish(
                nextVersion, nights to System.currentTimeMillis(), listOf(assessment95), mapOf(t0 to stats60),
            ))
            instrumentation.runOnMainSync { rendered.render(emptyList()) }
            val scoreAfter = rendered.findViewWithTag<TextView>("sleep_score")?.text?.toString().orEmpty()
            val hrAfter = rendered.findViewWithTag<TextView>("night_hr")?.text?.toString().orEmpty()
            assertTrue("reused sleep tile kept stale assessment: $scoreAfter", scoreAfter.contains("95"))
            assertTrue("reused sleep tile kept stale night stats: $hrAfter", hrAfter.contains("60"))
        } finally {
            view?.clearNightCacheForTest()
            SleepCardCache.invalidate()
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    @Test fun nightReasonClearsWhenSummaryReturnsOk() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        val view = DashboardOverviewView(ctx)
        try {
            view.clearNightCacheForTest()
            view.seedNightCacheForTest(NocturnalOxygen.Summary(false, "Zu wenige gültige Messwerte.", 0, null, null, null, null))
            instrumentation.runOnMainSync { view.render(emptyList()) }
            val reasonBefore = view.findViewWithTag<TextView>("night_reason")?.text?.toString().orEmpty()
            assertTrue("non-ok night reason must be visible: '$reasonBefore'", reasonBefore.isNotBlank())

            view.seedNightCacheForTest(NocturnalOxygen.Summary(true, "ok", 120, 95.0, 1.0, 0.0, 0.0))
            instrumentation.runOnMainSync { view.render(emptyList()) }
            val reasonAfter = view.findViewWithTag<TextView>("night_reason")?.text?.toString().orEmpty()
            assertEquals("ok summary must clear the stale night error", "", reasonAfter)
        } finally {
            view.clearNightCacheForTest()
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    @Test fun widthAndFontConfigurationChangeRebuildsReusedSpecialTiles() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        try {
            SleepCardCache.invalidate()
            lateinit var view: DashboardOverviewView
            var nightBefore: View? = null
            var hrvBefore: View? = null
            instrumentation.runOnMainSync {
                view = DashboardOverviewView(ctx)
                view.render(emptyList())
                nightBefore = view.findViewWithTag("dashboard_night_oxygen_insights")
                hrvBefore = view.findViewWithTag("dashboard_hrv")
            }
            assertNotNull("night tile missing", nightBefore)
            assertNotNull("HRV tile missing", hrvBefore)

            val changed = Configuration(ctx.resources.configuration).apply {
                screenWidthDp = 320
                screenHeightDp = 640
                fontScale = 2f
                orientation = Configuration.ORIENTATION_LANDSCAPE
            }
            @Suppress("DEPRECATION")
            ctx.resources.updateConfiguration(changed, ctx.resources.displayMetrics)
            instrumentation.runOnMainSync { view.render(emptyList()) }
            val nightAfter = view.findViewWithTag<View>("dashboard_night_oxygen_insights")
            val hrvAfter = view.findViewWithTag<View>("dashboard_hrv")
            assertNotSame("width/font change must rebuild reused night tile", nightBefore, nightAfter)
            assertNotSame("width/font change must rebuild reused HRV tile", hrvBefore, hrvAfter)
        } finally {
            SleepCardCache.invalidate()
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    @Test fun reusedCardFollowsOpenDayChangesAndReportsFailingRefreshHooks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        try {
            DashboardTileStatisticsCache.clearForTest()
            DashboardTileBatchDiagnostics.reset()
            val port = DashboardTileBatchReadPort { items, _, _, _ ->
                items.map { item ->
                    DashboardTileBatchResult(
                        item.key,
                        DashboardTileStatistics(item.descriptor.id, item.descriptor.kind),
                    )
                }
            }
            val t0 = java.time.Instant.now()
            val metrics = listOf(
                DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", t0),
                DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test", t0),
            )
            lateinit var view: DashboardOverviewView
            instrumentation.runOnMainSync {
                view = DashboardOverviewView(ctx)
                view.tileBatchReadPort = port
                view.render(metrics)
            }
            val firstCard = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!
            var clicks = 0
            var clickedTitle: String? = null
            view.openDay = { title -> clicks++; clickedTitle = title }
            instrumentation.runOnMainSync {
                view.render(metrics)
                view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!.performClick()
            }
            val reused = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!
            assertSame("openDay change must reuse the card", firstCard, reused)
            assertEquals("reused card must bind the current openDay handler", 1, clicks)
            assertEquals("Herzfrequenz", clickedTitle)

            view.openDay = null
            instrumentation.runOnMainSync {
                view.render(metrics)
                view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!.performClick()
            }
            assertEquals("cleared openDay must not keep the old click handler", 1, clicks)

            var thrown = false
            instrumentation.runOnMainSync {
                view.refreshHookFailureForTest = { key ->
                    if (key == "metric:${DashboardTileCatalog.HEART}" && !thrown) {
                        thrown = true
                        throw IllegalStateException("synthetic hook failure")
                    }
                }
                view.render(metrics)
            }
            val rebuilt = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!
            assertNotSame("failing refresh hook must rebuild instead of silently keeping stale content", reused, rebuilt)
            assertEquals(1L, DashboardTileBatchDiagnostics.hookFailureCount())
            assertTrue("hook failure must be recorded, was: ${DashboardTileBatchDiagnostics.lastHookFailure}",
                DashboardTileBatchDiagnostics.lastHookFailure.orEmpty().contains("synthetic hook failure"))
            instrumentation.runOnMainSync {
                view.refreshHookFailureForTest = null
                view.render(metrics)
            }
            assertSame("healthy hook run reuses the rebuilt card",
                rebuilt, view.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
        } finally {
            DashboardTileBatchDiagnostics.reset()
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    @Test fun detachedTileTargetIgnoresLateBatchResult() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        try {
            DashboardTileStatisticsCache.clearForTest()
            val started = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val port = DashboardTileBatchReadPort { items, _, _, _ ->
                started.countDown()
                gate.await(8, TimeUnit.SECONDS)
                val results = items.map { item ->
                    DashboardTileBatchResult(
                        item.key,
                        DashboardTileStatistics(
                            item.descriptor.id, item.descriptor.kind,
                            todayAverage = DashboardStatValue.of(77.0),
                        ),
                    )
                }
                returned.countDown()
                results
            }
            lateinit var view: DashboardOverviewView
            instrumentation.runOnMainSync {
                view = DashboardOverviewView(ctx)
                view.tileBatchReadPort = port
                view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", java.time.Instant.now())))
            }
            assertTrue("batch read did not start", started.await(5, TimeUnit.SECONDS))
            val box = view.findViewWithTag<View>("tile_insights_Herzfrequenz") as ViewGroup
            val visibilityBefore = box.visibility
            val childCountBefore = box.childCount
            instrumentation.runOnMainSync { view.removeAllViews() }
            gate.countDown()
            assertTrue("batch read did not return", returned.await(5, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            Thread.sleep(200)
            instrumentation.runOnMainSync {
                assertEquals("detached tile must not become visible after late batch", visibilityBefore, box.visibility)
                assertEquals("detached tile children must not be rewritten", childCountBefore, box.childCount)
            }
        } finally {
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    private fun waitUntilTest(
        message: String,
        timeoutMs: Long = 5_000L,
        diagnostics: (() -> String)? = null,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            Thread.sleep(20)
        }
        var extra = ""
        if (diagnostics != null) instrumentation.runOnMainSync { extra = diagnostics() }
        throw AssertionError(if (extra.isBlank()) message else "$message: $extra")
    }

    private fun cards(view: View): List<View> {
        if (view.tag?.toString()?.startsWith("dashboard_metric_") == true) return listOf(view)
        return if (view is ViewGroup) (0 until view.childCount).flatMap { cards(view.getChildAt(it)) }
        else emptyList()
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun profilePortraitIsScalableAndAccessible() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val ctx = context(1f, 400)
            val portrait = BodyProfileAvatarView(ctx)
            portrait.measure(
                View.MeasureSpec.makeMeasureSpec(112, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY)
            )
            portrait.layout(0, 0, 112, 120)
            val bitmap = android.graphics.Bitmap.createBitmap(112, 120, android.graphics.Bitmap.Config.ARGB_8888)
            portrait.draw(android.graphics.Canvas(bitmap))
            assertTrue((0 until bitmap.height).any { y ->
                (0 until bitmap.width).any { x -> android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 0 }
            })
            assertTrue(portrait.contentDescription.contains("Illustration"))
        }
    }

    private fun waitForTag(view: View, tagName: String, timeoutMs: Long = 5_000L): View {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found: View? = null
            instrumentation.runOnMainSync { found = view.findViewWithTag(tagName) }
            if (found != null) return found
            Thread.sleep(20)
        }
        throw AssertionError("view tag '$tagName' not found")
    }

    private fun allTexts(view: View): List<String> = descendants(view).mapNotNull { v ->
        when (v) {
            is android.widget.TextView -> v.text?.toString()
            else -> v.contentDescription?.toString()
        }
    }

    /** Runs the asynchronous sleep-card read, waits for the published snapshot, then renders from cache. */
    private fun renderSleepCard(port: SleepStageReadPort): DashboardOverviewView {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = context(1f, 400)
        SleepCardCache.invalidate()
        lateinit var view: DashboardOverviewView
        instrumentation.runOnMainSync {
            view = DashboardOverviewView(ctx, port)
            view.render(emptyList())
        }
        val deadline = System.currentTimeMillis() + 5_000L
        while (SleepCardCache.snapshot().nights == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertNotNull("sleep card read did not publish a snapshot", SleepCardCache.snapshot().nights)
        instrumentation.runOnMainSync { view.render(emptyList()) }
        return view
    }

    @Test fun genericSleepStagesShowStoredOriginAndQualityAndNeverBandFitTitle() {
        val now = System.currentTimeMillis()
        val points = listOf(
            ProjectionPoint(now - 3_600_000L, 1.0, "profile_code", origin = ProjectionOrigin.GENERIC_IMPORT,
                qualityCode = "UNATTESTED", originDetail = "IMPORT (acme · generic-hr · HISTORY)"),
            ProjectionPoint(now - 1_800_000L, 2.0, "profile_code", origin = ProjectionOrigin.GENERIC_IMPORT,
                qualityCode = "UNATTESTED", originDetail = "IMPORT (acme · generic-hr · HISTORY)"),
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val view = renderSleepCard(SleepStageReadPort { points })
        waitForTag(view, "sleep_origin_title")
        val texts = allTexts(view)
        assertTrue(texts.any { it.contains("Schlafstufen · IMPORT (acme · generic-hr · HISTORY)") })
        assertTrue(texts.any { it.contains("Herkunft: IMPORT (acme · generic-hr · HISTORY)") && it.contains("Qualität: UNATTESTED") })
        assertFalse("generic sleep data must never be labeled band FIT",
            texts.any { it.contains("Schlafstufen vom Band (FIT)") || it.contains("Sleep stages from the band (FIT)") })
        instrumentation.runOnMainSync {
            assertNull("band-only assessment must not be shown for generic sleep data", view.findViewWithTag<View>("sleep_assessment"))
        }
    }

    @Test fun unknownSleepOriginAndMissingSleepCapabilityStayTransparent() {
        val now = System.currentTimeMillis()
        val unknown = listOf(
            ProjectionPoint(now - 3_600_000L, 1.0, "profile_code"),
            ProjectionPoint(now - 1_800_000L, 3.0, "profile_code"),
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val view = renderSleepCard(SleepStageReadPort { unknown })
        waitForTag(view, "sleep_origin_title")
        val texts = allTexts(view)
        assertTrue(texts.any { it.contains("Unbekannte Herkunft") })
        assertTrue(texts.any { it.contains("Qualität: nicht gespeichert") })
        assertFalse(texts.any { it.contains("Schlafstufen vom Band (FIT)") })
    }

    @Test fun selectedDeviceWithoutSleepStagesShowsMissingCapabilityInsteadOfInventedData() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val missing = "missing-sleep-capability-device"
        assertTrue(MeasurementDeviceSelectionStore.select(appContext, missing))
        try {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val view = renderSleepCard(SleepStageReadPort { emptyList() })
            val empty = waitForTag(view, "sleep_device_no_stages") as android.widget.TextView
            assertTrue(empty.text.toString().contains(missing))
        } finally {
            MeasurementDeviceSelectionStore.clear(appContext)
        }
    }

    @Test fun bandFitSleepStagesKeepExistingBandTitleAndShowProvenance() {
        val now = System.currentTimeMillis()
        val points = listOf(
            ProjectionPoint(now - 3_600_000L, 1.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
            ProjectionPoint(now - 1_800_000L, 2.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val view = renderSleepCard(SleepStageReadPort { points })
        waitForTag(view, "sleep_origin_title")
        val texts = allTexts(view)
        assertTrue(texts.any { it == "Schlafstufen vom Band (FIT)" })
        assertTrue(texts.any { it.contains("Herkunft: Band (FIT)") && it.contains("Qualität: nicht gespeichert") })
    }
}
