package de.pulselibre

import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.settings.PersonalSettings
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableDiscoveredDevice
import de.pulselibre.wearable.core.WearableDiscovery
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableTransport
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Settings dialog: version line and the double-confirmed profile deletion. Uses [DialogProbe], not UiAutomation. */
@RunWith(AndroidJUnit4::class)
class PersonalSettingsDialogTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val prefs get() = instrumentation.targetContext.getSharedPreferences("local_personal_profile", 0)

    @Test fun backgroundLocationSetupUsesInjectedAction() {
        val context = instrumentation.targetContext
        val positionTracking = de.pulselibre.positiontracking.PositionTracking
        val trackingWasEnabled = positionTracking.isEnabled(context)
        var requested = false
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val contextWithoutBackgroundLocation = object : ContextWrapper(activity) {
                        override fun checkSelfPermission(permission: String): Int =
                            if (permission == android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                                PackageManager.PERMISSION_DENIED
                            else super.checkSelfPermission(permission)
                    }
                    PersonalSettings.show(contextWithoutBackgroundLocation, onRequestBackgroundLocation = { requested = true })
                }
                val settings = DialogTestSupport.awaitDialog("Speichern")
                DialogTestSupport.clickText(settings, "Standort „Immer erlauben“ einrichten")
                assertTrue("Einstellung muss die injizierte Berechtigungsaktion aufrufen", requested)
            }
        } finally {
            positionTracking.setEnabled(context, trackingWasEnabled)
        }
    }

    @Test fun showsVersionAndRequiresTwoConfirmationsBeforeDeleting() {
        prefs.edit().putString("display_name", "Testperson").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { PersonalSettings.show(it) }
            val settings = DialogTestSupport.awaitDialog("Build")
            assertTrue("Entwicklerangabe fehlt", DialogTestSupport.containsText(settings, "Jochen Kunkel"))
            assertTrue("Hinweis zum violetten Rand fehlt", DialogTestSupport.containsText(settings, "Violetter Rand"))
            assertTrue("Speichern fehlt", DialogTestSupport.containsText(settings, "Speichern"))
            assertTrue("Schließen fehlt", DialogTestSupport.containsText(settings, "Schließen"))
            // Step 1 of 2
            DialogTestSupport.clickText(settings, "Profil löschen …")
            val first = DialogTestSupport.awaitDialog("Profil löschen?")
            DialogTestSupport.clickButton(first, AlertDialog.BUTTON_POSITIVE)          // "Weiter"
            // Step 2 of 2: cancelling must keep the profile
            val second = DialogTestSupport.awaitDialog("Wirklich endgültig löschen?")
            DialogTestSupport.clickButton(second, AlertDialog.BUTTON_NEGATIVE)
            Thread.sleep(300)
            assertEquals("Testperson", prefs.getString("display_name", null))
        }
        prefs.edit().remove("display_name").commit()
    }

    @Test fun cancellingTheFirstConfirmationKeepsTheProfile() {
        prefs.edit().putString("display_name", "Testperson").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { PersonalSettings.show(it) }
            val settings = DialogTestSupport.awaitDialog("Profil löschen …")
            DialogTestSupport.clickText(settings, "Profil löschen …")
            val first = DialogTestSupport.awaitDialog("Profil löschen?")
            DialogTestSupport.clickButton(first, AlertDialog.BUTTON_NEGATIVE)
            Thread.sleep(500)
            assertEquals("Testperson", prefs.getString("display_name", null))
            // the second confirmation must never have appeared
            assertFalse(DialogProbe.current?.let { it.isShowing && DialogTestSupport.containsText(it, "Wirklich endgültig löschen?") } == true)
        }
        prefs.edit().remove("display_name").commit()
    }

    /** Regression (#169): deleting the profile must not wipe SpO2 thresholds / validation gate in the same store. */
    @Test fun deletingTheProfileKeepsSpo2SettingsInTheSameStore() {
        SpO2DisplaySettings.save(instrumentation.targetContext, SpO2DisplaySettings(96, 91))
        prefs.edit().putString("display_name", "Testperson").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { PersonalSettings.show(it) }
            val settings = DialogTestSupport.awaitDialog("Profil löschen …")
            DialogTestSupport.clickText(settings, "Profil löschen …")
            DialogTestSupport.clickButton(DialogTestSupport.awaitDialog("Profil löschen?"), AlertDialog.BUTTON_POSITIVE)
            DialogTestSupport.clickButton(DialogTestSupport.awaitDialog("Wirklich endgültig löschen?"), AlertDialog.BUTTON_POSITIVE)
            Thread.sleep(500)
            assertEquals(null, prefs.getString("display_name", null))
            assertEquals(96, prefs.getInt("spo2_display_green_from", -1))
            assertEquals(91, prefs.getInt("spo2_display_red_below", -1))
        }
        prefs.edit().remove("spo2_display_green_from").remove("spo2_display_red_below").commit()
    }

    /** Regression: SpO2 scale keys are stored as Int; opening Config after saving them crashed (ClassCastException). */
    @Test fun opensWithIntegerStoredSpo2ThresholdsWithoutCrashing() {
        SpO2DisplaySettings.save(instrumentation.targetContext, SpO2DisplaySettings(96, 91))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { PersonalSettings.show(it) }
            val settings = DialogTestSupport.awaitDialog("Speichern")
            assertTrue(DialogTestSupport.containsText(settings, "SpO"))
        }
        prefs.edit().remove("spo2_display_green_from").remove("spo2_display_red_below").commit()
    }

    @Test fun autoStartSwitchDefaultsToOffAndIsPersistedOnSave() {
        val store = instrumentation.targetContext.getSharedPreferences("recording_settings", 0)
        store.edit().clear().commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { PersonalSettings.show(it) }
            val settings = DialogTestSupport.awaitDialog("Speichern")
            assertTrue(DialogTestSupport.containsText(settings, "Live-Aufzeichnung beim Öffnen der App starten"))
            var sw: androidx.appcompat.widget.SwitchCompat? = null
            instrumentation.runOnMainSync { sw = settings.window!!.decorView.findViewWithTag("settings_auto_start") }
            assertFalse("Standard muss aus sein", sw!!.isChecked)
            instrumentation.runOnMainSync { checkNotNull(sw).isChecked = true }
            DialogTestSupport.clickText(settings, "Speichern")
            Thread.sleep(500)
            assertTrue(store.getBoolean("auto_start_on_app_launch", false))
        }
        store.edit().clear().commit()
    }

    @Test fun deviceSelectionUiShowsStoredAndDiscoveredDevicesPersistsAndCallsProductiveStore() {
        val context = instrumentation.targetContext
        val discoveredId = "ui-discovered-${System.nanoTime()}"
        val storedOnlyId = "ui-stored-${System.nanoTime()}"
        val profile = WearableProfile("ui-test-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        val adapter = object : WearableAdapter, WearableDiscovery {
            override val id = "ui-test-adapter"
            override fun supports(identity: WearableIdentity) = identity.id == discoveredId
            override fun profile(identity: WearableIdentity) = profile
            override fun openSession(identity: WearableIdentity): WearableSession = error("settings UI must not open a session")
            override fun discover() = listOf(WearableDiscoveredDevice(WearableIdentity(discoveredId), profile, available = true))
        }
        val registry = WearableAdapterRegistry(listOf(adapter))
        // Stored canonical device without registered adapter: must be visible and honestly marked stored-only.
        val seq = System.nanoTime()
        assertEquals(1, DatabaseCanonicalObservationStore(context).appendAtomic(listOf(
            CanonicalObservationRecord(storedOnlyId, "heart_rate", System.currentTimeMillis() - 60_000L,
                71.0, "bpm", "ui-device-$seq", System.currentTimeMillis() - 59_000L)
        )).persistedCount)
        assertTrue(MeasurementDeviceSelectionStore.clear(context))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    PersonalSettings.show(activity, deviceRegistry = registry)
                }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                var storedText: String? = null
                var discoveredText: String? = null
                instrumentation.runOnMainSync {
                    val decor = dialog.window!!.decorView
                    val stored = decor.findViewWithTag<android.widget.RadioButton>("settings_device_option_$storedOnlyId")
                    val discovered = decor.findViewWithTag<android.widget.RadioButton>("settings_device_option_$discoveredId")
                    assertNotNull("stored device option missing", stored)
                    assertNotNull("discovered device option missing", discovered)
                    storedText = stored!!.text.toString()
                    discoveredText = discovered!!.text.toString()
                    val default = decor.findViewWithTag<android.widget.RadioButton>("settings_device_cirqa_default")
                    assertNotNull(default)
                    assertTrue("CIRQA must remain default", default!!.isChecked)
                }
                assertTrue(storedText.orEmpty().contains("kein Adapter registriert"))
                assertTrue(storedText.orEmpty().contains("Capabilities unbekannt"))
                assertTrue(discoveredText.orEmpty().contains("Live-Messwerte"))
                assertTrue(discoveredText.orEmpty().contains("Historienabgleich"))
                // Actual user click on the discovered device radio.
                instrumentation.runOnMainSync {
                    dialog.window!!.decorView.findViewWithTag<android.view.View>("settings_device_option_$discoveredId")!!.performClick()
                }
                assertEquals(discoveredId, MeasurementDeviceSelectionStore.selectedDeviceId(context))
                // Actual user click on the stored-only device radio.
                instrumentation.runOnMainSync {
                    dialog.window!!.decorView.findViewWithTag<android.view.View>("settings_device_option_$storedOnlyId")!!.performClick()
                }
                assertEquals(storedOnlyId, MeasurementDeviceSelectionStore.selectedDeviceId(context))
                // Reopen the dialog (fresh UI after restart): selection stays checked.
                instrumentation.runOnMainSync { dialog.dismiss() }
                scenario.onActivity { activity ->
                    PersonalSettings.show(activity, deviceRegistry = registry)
                }
                val reopened = DialogTestSupport.awaitDialog("Messgerät")
                instrumentation.runOnMainSync {
                    val selected = reopened.window!!.decorView
                        .findViewWithTag<android.widget.RadioButton>("settings_device_option_$storedOnlyId")
                    assertNotNull(selected)
                    assertTrue("persisted selection must be checked after reopening", selected!!.isChecked)
                    val status = reopened.window!!.decorView
                        .findViewWithTag<android.widget.TextView>("settings_device_selection_status")
                    assertTrue(status!!.text.toString().contains(storedOnlyId))
                    // Back to explicit CIRQA default through the radio control.
                    reopened.window!!.decorView.findViewWithTag<android.view.View>("settings_device_cirqa_default")!!.performClick()
                }
                assertNull(MeasurementDeviceSelectionStore.selectedDeviceId(context))
                instrumentation.runOnMainSync { reopened.dismiss() }
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            try {
                CirqaDatabase(context).use { helper ->
                    helper.writableDatabase.delete("observations", "device_id = ?", arrayOf(storedOnlyId))
                }
            } catch (_: Exception) {}
        }
    }
}
