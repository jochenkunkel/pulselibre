package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
        try {
            SpO2DisplaySettings.save(instrumentation.targetContext, SpO2DisplaySettings(96, 91))
            prefs.edit().putString("display_name", "Testperson").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { PersonalSettings.show(it) }
                val settings = DialogTestSupport.awaitDialog("Profil löschen …")
                DialogTestSupport.clickText(settings, "Profil löschen …")
                DialogTestSupport.clickButton(DialogTestSupport.awaitDialog("Profil löschen?"), AlertDialog.BUTTON_POSITIVE)
                val finalConfirmation = DialogTestSupport.awaitDialog("Wirklich endgültig löschen?")
                DialogTestSupport.clickButtonAndAwaitDismissed(finalConfirmation, AlertDialog.BUTTON_POSITIVE)
                assertNull("profile deletion must clear the display name", prefs.getString("display_name", null))
                assertEquals(96, prefs.getInt("spo2_display_green_from", -1))
                assertEquals(91, prefs.getInt("spo2_display_red_below", -1))
            }
        } finally {
            prefs.edit().remove("display_name").remove("spo2_display_green_from")
                .remove("spo2_display_red_below").commit()
        }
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
        assertEquals(1, DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
            CanonicalObservationRecord(storedOnlyId, "heart_rate", System.currentTimeMillis() - 60_000L,
                71.0, "bpm", "ui-device-$seq", System.currentTimeMillis() - 59_000L)
        )) }.persistedCount)
        assertTrue(MeasurementDeviceSelectionStore.clear(context))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    PersonalSettings.show(activity, deviceRegistry = registry)
                }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                val stored = awaitDeviceView(dialog, "settings_device_option_$storedOnlyId") as android.widget.RadioButton
                val discovered = awaitDeviceView(dialog, "settings_device_option_$discoveredId") as android.widget.RadioButton
                val storedText = stored.text.toString()
                val discoveredText = discovered.text.toString()
                instrumentation.runOnMainSync {
                    val default = dialog.window!!.decorView.findViewWithTag<android.widget.RadioButton>("settings_device_cirqa_default")
                    assertNotNull(default)
                    assertTrue("CIRQA must remain default", default!!.isChecked)
                }
                assertTrue(storedText, storedText.contains("kein Adapter registriert"))
                assertTrue(storedText, storedText.contains("Capabilities unbekannt"))
                assertTrue(discoveredText, discoveredText.contains("Live-Messwerte"))
                assertTrue(discoveredText, discoveredText.contains("Historienabgleich"))
                // Actual user click on the discovered device radio.
                instrumentation.runOnMainSync { discovered.performClick() }
                awaitSelection(context, discoveredId)
                // Actual user click on the stored-only device radio.
                instrumentation.runOnMainSync { stored.performClick() }
                awaitSelection(context, storedOnlyId)
                // Reopen the dialog (fresh UI after restart): selection stays checked.
                instrumentation.runOnMainSync { dialog.dismiss() }
                scenario.onActivity { activity ->
                    PersonalSettings.show(activity, deviceRegistry = registry)
                }
                val reopened = DialogTestSupport.awaitDialog("Messgerät")
                val selected = awaitDeviceView(reopened, "settings_device_option_$storedOnlyId") as android.widget.RadioButton
                instrumentation.runOnMainSync {
                    assertTrue("persisted selection must be checked after reopening", selected.isChecked)
                    val status = reopened.window!!.decorView
                        .findViewWithTag<android.widget.TextView>("settings_device_selection_status")
                    assertTrue(status!!.text.toString().contains(storedOnlyId))
                    // Back to explicit CIRQA default through the radio control.
                    reopened.window!!.decorView.findViewWithTag<android.view.View>("settings_device_cirqa_default")!!.performClick()
                }
                awaitSelection(context, null)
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

    private fun awaitSelection(context: android.content.Context, expected: String?, timeoutMs: Long = 8_000L) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (MeasurementDeviceSelectionStore.selectedDeviceId(context) == expected) return
            Thread.sleep(25)
        }
        assertEquals(expected, MeasurementDeviceSelectionStore.selectedDeviceId(context))
    }

    private fun awaitDeviceView(dialog: AlertDialog, tag: String, timeoutMs: Long = 8_000L): android.view.View {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var found: android.view.View? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync {
                found = dialog.window?.decorView?.findViewWithTag(tag)
            }
            if (found != null) return found!!
            Thread.sleep(25)
        }
        throw AssertionError("device view $tag not found within ${timeoutMs}ms")
    }

    private class IsolatedDeviceContext(
        private val base: Context,
        private val root: java.io.File,
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): java.io.File = java.io.File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): java.io.File = java.io.File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): java.io.File = java.io.File(root, "cache").apply { mkdirs() }
        var databasePathFailure: Throwable? = null
        override fun getDatabasePath(name: String): java.io.File {
            databasePathFailure?.let { throw it }
            return java.io.File(root, name).also { it.parentFile?.mkdirs() }
        }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val disk = "q5dev_${root.name}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolatedDeviceContext(): Pair<Context, IsolatedDeviceContext> {
        val base = instrumentation.targetContext
        val root = java.nio.file.Files.createTempDirectory(base.cacheDir.toPath(), "q5-device-").toFile()
        return base to IsolatedDeviceContext(base, root)
    }

    @Test fun measurementDeviceDirectorySeparatesRegistrationDiscoveryAvailabilityCapabilitiesAndFailures() {
        val (base, context) = isolatedDeviceContext()
        try {
            val now = System.currentTimeMillis()
            val storedId = "q5-stored-${System.nanoTime()}"
            val registeredOnlyId = "q5-registered-${System.nanoTime()}"
            val staleId = "q5-stale-${System.nanoTime()}"
            assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
                CanonicalObservationRecord(storedId, "heart_rate", now - 2_000L, 71.0, "bpm", "q5-s1", now)
            )) }.committed)

            // Stored device with a registered adapter that is not found by discovery: availability stays UNKNOWN.
            val profile = WearableProfile("q5-registered-adapter", setOf(WearableTransport.SYNTHETIC),
                setOf(WearableCapability.LIVE_METRICS))
            val registeredAdapter = object : WearableAdapter {
                override val id = "q5-registered-adapter"
                override fun supports(identity: WearableIdentity) = identity.id == storedId || identity.id == registeredOnlyId
                override fun profile(identity: WearableIdentity) = profile
                override fun openSession(identity: WearableIdentity): WearableSession = error("directory must not open sessions")
            }
            val snapshotRegistered = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(registeredAdapter)),
            )
            assertEquals(DeviceDirectoryLoadState.LOADED, snapshotRegistered.storedState)
            assertEquals(DeviceDirectoryLoadState.LOADED, snapshotRegistered.discoveryState)
            val storedChoice = snapshotRegistered.choices.single { it.deviceId == storedId }
            assertTrue(storedChoice.stored)
            assertTrue(storedChoice.registered)
            assertFalse(storedChoice.discovered)
            assertEquals(DeviceConnectionStatus.UNKNOWN, storedChoice.connection)
            assertFalse("registration alone must not claim availability", storedChoice.available)
            assertEquals(DeviceCapabilityState.KNOWN, storedChoice.capabilities)
            assertFalse(storedChoice.staleSelection)

            // Discovered available/unavailable devices and stored+found availability.
            val availableId = "q5-available-${System.nanoTime()}"
            val unavailableId = "q5-unavailable-${System.nanoTime()}"
            val discoveryAdapter = object : WearableAdapter, WearableDiscovery {
                override val id = "q5-discovery-adapter"
                override fun supports(identity: WearableIdentity) = false
                override fun profile(identity: WearableIdentity) = profile
                override fun openSession(identity: WearableIdentity): WearableSession = error("unused")
                override fun discover() = listOf(
                    WearableDiscoveredDevice(WearableIdentity(storedId), profile, available = true),
                    WearableDiscoveredDevice(WearableIdentity(availableId), profile, available = true),
                    WearableDiscoveredDevice(WearableIdentity(unavailableId),
                        WearableProfile("q5-no-caps", emptySet(), emptySet()), available = false),
                )
            }
            val snapshotFound = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(registeredAdapter, discoveryAdapter)),
            )
            val foundStored = snapshotFound.choices.single { it.deviceId == storedId }
            assertEquals(DeviceConnectionStatus.AVAILABLE, foundStored.connection)
            assertEquals(DeviceCapabilityState.KNOWN, foundStored.capabilities)
            val available = snapshotFound.choices.single { it.deviceId == availableId }
            assertEquals(DeviceConnectionStatus.AVAILABLE, available.connection)
            assertTrue(available.discovered)
            assertFalse(available.stored)
            val unavailable = snapshotFound.choices.single { it.deviceId == unavailableId }
            assertEquals(DeviceConnectionStatus.UNAVAILABLE, unavailable.connection)
            assertFalse(unavailable.available)
            assertEquals(DeviceCapabilityState.NONE_REPORTED, unavailable.capabilities)

            // Stale persisted selection is visible and marked only when both sources loaded successfully.
            assertTrue(MeasurementDeviceSelectionStore.select(context, staleId))
            val snapshotStale = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(registeredAdapter)),
            )
            val stale = snapshotStale.choices.single { it.deviceId == staleId }
            assertTrue(stale.staleSelection)
            assertFalse(stale.stored)
            assertFalse(stale.discovered)
            assertEquals(DeviceConnectionStatus.UNKNOWN, stale.connection)
            assertTrue(snapshotStale.selectedStale)
            assertTrue(MeasurementDeviceSelectionStore.clear(context))

            // Unknown capabilities: registered profile lookup throws -> UNKNOWN, not "none".
            val throwingProfile = object : WearableAdapter {
                override val id = "q5-throwing-profile"
                override fun supports(identity: WearableIdentity) = identity.id == storedId
                override fun profile(identity: WearableIdentity): WearableProfile = error("synthetic profile failure")
                override fun openSession(identity: WearableIdentity): WearableSession = error("unused")
            }
            val snapshotUnknownCaps = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(throwingProfile)),
            )
            val unknownCaps = snapshotUnknownCaps.choices.single { it.deviceId == storedId }
            assertTrue(unknownCaps.registered)
            assertEquals(DeviceCapabilityState.UNKNOWN, unknownCaps.capabilities)
            assertEquals(DeviceConnectionStatus.UNKNOWN, unknownCaps.connection)

            // Discovery failure is FAILED/PARTIAL, never a confirmed empty device list.
            val failingDiscovery = object : WearableAdapter, WearableDiscovery {
                override val id = "q5-failing-discovery"
                override fun supports(identity: WearableIdentity) = false
                override fun profile(identity: WearableIdentity) = profile
                override fun openSession(identity: WearableIdentity): WearableSession = error("unused")
                override fun discover(): List<WearableDiscoveredDevice> = error("synthetic discovery failure")
            }
            val failedSnapshot = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(registeredAdapter, failingDiscovery)),
            )
            assertEquals(DeviceDirectoryLoadState.FAILED, failedSnapshot.discoveryState)
            assertEquals(1, failedSnapshot.failedDiscoveryAdapters)
            assertTrue(failedSnapshot.choices.any { it.deviceId == storedId })
            val partialSnapshot = MeasurementDeviceDirectory.snapshot(
                context, WearableAdapterRegistry(listOf(discoveryAdapter, failingDiscovery)),
            )
            assertEquals(DeviceDirectoryLoadState.PARTIAL, partialSnapshot.discoveryState)
            assertEquals(2, partialSnapshot.adaptersConsulted)
            assertEquals(1, partialSnapshot.failedDiscoveryAdapters)
            assertTrue(partialSnapshot.choices.any { it.deviceId == availableId })

            // DB failure is explicit and never mislabels a selected device as confirmed stale.
            assertTrue(MeasurementDeviceSelectionStore.select(context, registeredOnlyId))
            context.databasePathFailure = IllegalStateException("synthetic database failure")
            val failedDb = MeasurementDeviceDirectory.snapshot(context, WearableAdapterRegistry(emptyList()))
            assertEquals(DeviceDirectoryLoadState.FAILED, failedDb.storedState)
            assertEquals(DeviceDirectoryLoadState.LOADED, failedDb.discoveryState)
            val selectedChoice = failedDb.choices.single { it.deviceId == registeredOnlyId }
            assertFalse("unknown DB state must not confirm a stale selection", selectedChoice.staleSelection)
            assertEquals("unknown DB state must not claim absence", DeviceConnectionStatus.UNKNOWN, selectedChoice.connection)
            assertFalse(failedDb.selectedStale)
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            context.cleanup()
        }
    }

    @Test fun deviceDirectoryLoadsAsynchronouslyAndShowsDiscoveryFailureWithoutClaimingAbsence() {
        val context = instrumentation.targetContext
        val discoveredId = "q5-async-${System.nanoTime()}"
        val discoveryEntered = CountDownLatch(1)
        val releaseDiscovery = CountDownLatch(1)
        val profile = WearableProfile("q5-slow", setOf(WearableTransport.SYNTHETIC), setOf(WearableCapability.LIVE_METRICS))
        val slowAdapter = object : WearableAdapter, WearableDiscovery {
            override val id = "q5-slow"
            override fun supports(identity: WearableIdentity) = identity.id == discoveredId
            override fun profile(identity: WearableIdentity) = profile
            override fun openSession(identity: WearableIdentity): WearableSession = error("unused")
            override fun discover(): List<WearableDiscoveredDevice> {
                discoveryEntered.countDown()
                check(releaseDiscovery.await(10, TimeUnit.SECONDS)) { "test did not release controlled discovery" }
                return listOf(WearableDiscoveredDevice(WearableIdentity(discoveredId), profile, available = true))
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var showDurationMs = 0L
                scenario.onActivity { activity ->
                    val started = android.os.SystemClock.elapsedRealtime()
                    PersonalSettings.show(activity, deviceRegistry = WearableAdapterRegistry(listOf(slowAdapter)))
                    showDurationMs = android.os.SystemClock.elapsedRealtime() - started
                }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                assertTrue("settings dialog must not block on slow discovery (took ${showDurationMs}ms)", showDurationMs < 1_200L)
                assertTrue("discovery worker did not reach its deterministic hold", discoveryEntered.await(3, TimeUnit.SECONDS))
                instrumentation.runOnMainSync {
                    val status = dialog.window!!.decorView
                        .findViewWithTag<android.widget.TextView>("settings_device_directory_status")
                    assertEquals(status!!.context.getString(R.string.device_selection_loading), status.text.toString())
                }
                releaseDiscovery.countDown()
                val discovered = awaitDeviceView(dialog, "settings_device_option_$discoveredId") as android.widget.RadioButton
                assertTrue(discovered.text.toString().contains(discovered.context.getString(R.string.device_selection_discovered_available)))
                instrumentation.runOnMainSync { dialog.dismiss() }

                // Discovery error must remain visible instead of showing an empty confirmed list.
                val failingAdapter = object : WearableAdapter, WearableDiscovery {
                    override val id = "q5-failing-ui"
                    override fun supports(identity: WearableIdentity) = false
                    override fun profile(identity: WearableIdentity) = profile
                    override fun openSession(identity: WearableIdentity): WearableSession = error("unused")
                    override fun discover(): List<WearableDiscoveredDevice> = error("synthetic discovery failure")
                }
                scenario.onActivity { activity ->
                    PersonalSettings.show(activity, deviceRegistry = WearableAdapterRegistry(listOf(failingAdapter)))
                }
                val failedDialog = DialogTestSupport.awaitDialog("Messgerät")
                val deadline = android.os.SystemClock.elapsedRealtime() + 5_000L
                var notice: String? = null
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    instrumentation.runOnMainSync {
                        val status = failedDialog.window!!.decorView
                            .findViewWithTag<android.widget.TextView>("settings_device_directory_status")
                        val text = status?.text?.toString().orEmpty()
                        val expected = status?.context?.getString(R.string.device_selection_discovery_failed).orEmpty()
                        if (expected.isNotEmpty() && text.contains(expected)) notice = text
                    }
                    if (notice != null) break
                    Thread.sleep(25)
                }
                assertNotNull("discovery failure notice missing", notice)
                instrumentation.runOnMainSync { failedDialog.dismiss() }
            }
        } finally {
            releaseDiscovery.countDown()
            MeasurementDeviceSelectionStore.clear(context)
        }
    }

    @Test fun stalePersistedSelectionIsShownInUiAndCanBeClearedBackToCirqaDefault() {
        val context = instrumentation.targetContext
        val staleId = "q5-stale-ui-${System.nanoTime()}"
        val registry = WearableAdapterRegistry(emptyList())
        assertTrue(MeasurementDeviceSelectionStore.select(context, staleId))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { PersonalSettings.show(it, deviceRegistry = registry) }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                val stale = awaitDeviceView(dialog, "settings_device_option_$staleId") as android.widget.RadioButton
                assertTrue(stale.text.toString().contains(stale.context.getString(R.string.device_selection_stale)))
                instrumentation.runOnMainSync {
                    assertTrue("stale persisted selection must stay checked", stale.isChecked)
                    val status = dialog.window!!.decorView
                        .findViewWithTag<android.widget.TextView>("settings_device_selection_status")
                    assertTrue(status!!.text.toString().contains(staleId))
                    dialog.window!!.decorView.findViewWithTag<android.view.View>("settings_device_cirqa_default")!!.performClick()
                }
                awaitSelection(context, null)
                instrumentation.runOnMainSync { dialog.dismiss() }
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
        }
    }
    private enum class ControlledCommitMode { COMMIT, RETURN_FALSE, THROW, BLOCK_THEN_COMMIT }

    private class ControlledSelectionPreferences(
        private val delegate: SharedPreferences,
        private val owner: ControlledSelectionContext,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = ControlledEditor(delegate.edit(), owner)

        private class ControlledEditor(
            private val delegate: SharedPreferences.Editor,
            private val owner: ControlledSelectionContext,
        ) : SharedPreferences.Editor by delegate {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                delegate.putString(key, value); return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                delegate.putStringSet(key, values); return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                delegate.putInt(key, value); return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                delegate.putLong(key, value); return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                delegate.putFloat(key, value); return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                delegate.putBoolean(key, value); return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                delegate.remove(key); return this
            }
            override fun clear(): SharedPreferences.Editor {
                delegate.clear(); return this
            }
            override fun commit(): Boolean {
                owner.commitAttempts.incrementAndGet()
                owner.commitThreadName.set(Thread.currentThread().name)
                return when (owner.mode) {
                    ControlledCommitMode.RETURN_FALSE -> false
                    ControlledCommitMode.THROW -> throw IllegalStateException("synthetic selection commit failure")
                    ControlledCommitMode.BLOCK_THEN_COMMIT -> {
                        owner.blockEntered?.countDown()
                        assertTrue("test did not release blocked selection commit",
                            owner.blockRelease!!.await(5, TimeUnit.SECONDS))
                        delegate.commit()
                    }
                    ControlledCommitMode.COMMIT -> delegate.commit()
                }
            }
            override fun apply() {
                if (owner.mode == ControlledCommitMode.THROW) throw IllegalStateException("synthetic selection apply failure")
                if (owner.mode == ControlledCommitMode.RETURN_FALSE) return
                delegate.apply()
            }
        }
    }

    private class ControlledSelectionContext(
        base: Context,
        val backingName: String = "w16a-${System.nanoTime()}",
    ) : ContextWrapper(base) {
        @Volatile var mode: ControlledCommitMode = ControlledCommitMode.COMMIT
        @Volatile var blockEntered: CountDownLatch? = null
        @Volatile var blockRelease: CountDownLatch? = null
        val commitAttempts = AtomicInteger(0)
        val commitThreadName = AtomicReference<String?>(null)
        private val backing = base.getSharedPreferences("w16a_sel_$backingName", Context.MODE_PRIVATE)
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name == MeasurementDeviceSelectionStore.PREFS) {
                return ControlledSelectionPreferences(backing, this)
            }
            return super.getSharedPreferences(name, mode)
        }
        fun cleanup() {
            backing.edit().clear().commit()
        }
    }

    @Test fun selectionStoreWritesOffMainThreadAndRapidSelectionsKeepNewestToken() {
        val context = ControlledSelectionContext(instrumentation.targetContext)
        try {
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16a-initial"))
            context.commitAttempts.set(0)
            context.commitThreadName.set(null)
            val trendBefore = TrendCache.currentGenerationForTest()
            val sleepBefore = SleepCardCache.snapshot().version
            context.mode = ControlledCommitMode.BLOCK_THEN_COMMIT
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            context.blockEntered = entered
            context.blockRelease = release
            val results = CopyOnWriteArrayList<MeasurementDeviceSelectionStore.SelectionWriteResult>()
            val allCallbacksOnMain = AtomicBoolean(true)
            val callbackLatch = CountDownLatch(5)
            fun callback(result: MeasurementDeviceSelectionStore.SelectionWriteResult) {
                if (android.os.Looper.myLooper() !== android.os.Looper.getMainLooper()) allCallbacksOnMain.set(false)
                results += result
                callbackLatch.countDown()
            }
            val firstTokenRef = AtomicReference<Long>()
            instrumentation.runOnMainSync {
                firstTokenRef.set(MeasurementDeviceSelectionStore.submitAsync(context, "w16a-rapid-1", ::callback))
            }
            assertTrue("first commit must reach worker", entered.await(2, TimeUnit.SECONDS))
            val laterTokens = ArrayList<Long>()
            val submitStart = android.os.SystemClock.elapsedRealtime()
            val mainDispatchWaitNs = AtomicLong(0L)
            val submitHandlerNs = AtomicLong(0L)
            for (i in 2..5) {
                val tokenRef = AtomicReference<Long>()
                val dispatchStartNs = System.nanoTime()
                val handlerStartNs = AtomicLong(0L)
                val handlerEndNs = AtomicLong(0L)
                instrumentation.runOnMainSync {
                    handlerStartNs.set(System.nanoTime())
                    tokenRef.set(MeasurementDeviceSelectionStore.submitAsync(context, "w16a-rapid-$i", ::callback))
                    handlerEndNs.set(System.nanoTime())
                }
                mainDispatchWaitNs.addAndGet(handlerStartNs.get() - dispatchStartNs)
                submitHandlerNs.addAndGet(handlerEndNs.get() - handlerStartNs.get())
                laterTokens += tokenRef.get()
            }
            val submitMs = android.os.SystemClock.elapsedRealtime() - submitStart
            val mainDispatchWaitMs = TimeUnit.NANOSECONDS.toMillis(mainDispatchWaitNs.get())
            val submitHandlerMs = TimeUnit.NANOSECONDS.toMillis(submitHandlerNs.get())
            println(
                "MAIN_DISPATCH_PROFILE rapidSubmits=4 totalMs=$submitMs " +
                    "mainDispatchWaitMs=$mainDispatchWaitMs handlerMs=$submitHandlerMs scope=held_preference_commit",
            )
            assertTrue(
                "selection submit must not block UI thread while commit is held " +
                    "(total=${submitMs}ms mainDispatchWait=${mainDispatchWaitMs}ms handler=${submitHandlerMs}ms)",
                submitMs < 500L,
            )
            assertEquals("no success callback may precede the persisted commit", 0, results.count { !it.stale && it.success == true })
            release.countDown()
            assertTrue("all callbacks must arrive", callbackLatch.await(8, TimeUnit.SECONDS))
            assertTrue("callbacks must be delivered on main looper", allCallbacksOnMain.get())
            assertEquals("w16a-rapid-5", MeasurementDeviceSelectionStore.selectedDeviceId(context))
            assertEquals("queued obsolete tokens must be skipped before commit", 2, context.commitAttempts.get())
            assertEquals("measurement-device-selection", context.commitThreadName.get())
            val byToken = results.associateBy { it.token }
            assertEquals(5, byToken.size)
            val first = byToken.getValue(firstTokenRef.get())
            assertEquals("w16a-rapid-1", first.deviceId)
            assertTrue("first result is late after newer submission", first.stale)
            assertTrue(first.success == true)
            for (token in laterTokens.dropLast(1)) {
                val skipped = byToken.getValue(token)
                assertTrue(skipped.stale)
                assertNull("skipped token must not claim success/failure", skipped.success)
            }
            val newest = byToken.getValue(laterTokens.last())
            assertFalse(newest.stale)
            assertEquals(true, newest.success)
            assertEquals("w16a-rapid-5", newest.deviceId)
            assertTrue("successful device switch invalidates trend cache", TrendCache.currentGenerationForTest() > trendBefore)
            assertTrue("successful device switch invalidates sleep cache", SleepCardCache.snapshot().version > sleepBefore)
            // A failed/stale write must not fabricate a success callback or overwrite the newer persisted choice.
            context.mode = ControlledCommitMode.RETURN_FALSE
            val failed = CountDownLatch(1)
            val failedResult = AtomicReference<MeasurementDeviceSelectionStore.SelectionWriteResult>()
            instrumentation.runOnMainSync {
                MeasurementDeviceSelectionStore.submitAsync(context, "w16a-rapid-6") { result ->
                    failedResult.set(result); failed.countDown()
                }
            }
            assertTrue(failed.await(4, TimeUnit.SECONDS))
            assertEquals(false, failedResult.get().success)
            assertEquals("w16a-rapid-5", MeasurementDeviceSelectionStore.selectedDeviceId(context))
        } finally {
            context.blockRelease?.countDown()
            context.cleanup()
            TrendCache.invalidate()
        }
    }

    @Test fun selectionUiFailureNeverReportsSuccessAndRetrySurvivesReopen() {
        val backingName = "w16a-ui-${System.nanoTime()}"
        val alpha = "w16a-ui-alpha-$backingName"
        val beta = "w16a-ui-beta-$backingName"
        val profile = WearableProfile("w16a-ui-adapter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        val adapter = object : WearableAdapter, WearableDiscovery {
            override val id = "w16a-ui-adapter"
            override fun supports(identity: WearableIdentity) = identity.id == alpha || identity.id == beta
            override fun profile(identity: WearableIdentity) = profile
            override fun openSession(identity: WearableIdentity): WearableSession = error("settings UI must not open a session")
            override fun discover() = listOf(
                WearableDiscoveredDevice(WearableIdentity(alpha), profile, available = true),
                WearableDiscoveredDevice(WearableIdentity(beta), profile, available = true),
            )
        }
        val registry = WearableAdapterRegistry(listOf(adapter))
        val savedCount = AtomicInteger(0)
        val contextRef = AtomicReference<ControlledSelectionContext>()
        var cleanupContext: ControlledSelectionContext? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val context = ControlledSelectionContext(activity, backingName)
                    cleanupContext = context
                    contextRef.set(context)
                    context.mode = ControlledCommitMode.BLOCK_THEN_COMMIT
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    context.blockEntered = entered
                    context.blockRelease = release
                    PersonalSettings.show(context, onSaved = { savedCount.incrementAndGet() }, deviceRegistry = registry)
                }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                val alphaRadio = awaitDeviceView(dialog, "settings_device_option_$alpha") as android.widget.RadioButton
                val betaRadio = awaitDeviceView(dialog, "settings_device_option_$beta") as android.widget.RadioButton
                val firstContext = contextRef.get()!!
                val clickDurationNs = AtomicReference<Long>()
                val mainDispatchWaitNs = AtomicReference<Long>()
                val dispatchStartNs = android.os.SystemClock.elapsedRealtimeNanos()
                instrumentation.runOnMainSync {
                    val clickStartNs = android.os.SystemClock.elapsedRealtimeNanos()
                    mainDispatchWaitNs.set(clickStartNs - dispatchStartNs)
                    alphaRadio.performClick()
                    clickDurationNs.set(android.os.SystemClock.elapsedRealtimeNanos() - clickStartNs)
                }
                val totalDispatchMs = TimeUnit.NANOSECONDS.toMillis(
                    android.os.SystemClock.elapsedRealtimeNanos() - dispatchStartNs,
                )
                val mainWaitMs = TimeUnit.NANOSECONDS.toMillis(checkNotNull(mainDispatchWaitNs.get()))
                val clickHandlerMs = TimeUnit.NANOSECONDS.toMillis(checkNotNull(clickDurationNs.get()))
                println(
                    "PERSONAL_SETTINGS_CLICK mainDispatchWaitMs=$mainWaitMs handlerMs=$clickHandlerMs " +
                        "totalDispatchMs=$totalDispatchMs",
                )
                assertTrue(
                    "radio click handler must enqueue commit off UI thread (took ${clickHandlerMs}ms)",
                    clickHandlerMs < 500L,
                )
                assertTrue("selection commit must reach worker", firstContext.blockEntered!!.await(2, TimeUnit.SECONDS))
                instrumentation.runOnMainSync {
                    val status = dialog.window!!.decorView
                        .findViewWithTag<android.widget.TextView>("settings_device_selection_status")
                    assertEquals(dialog.context.getString(R.string.device_selection_saving), status!!.text.toString())
                }
                assertEquals(0, savedCount.get())
                firstContext.blockRelease!!.countDown()
                awaitSelection(firstContext, alpha)
                awaitSelectionStatus(dialog, alpha)
                assertEquals(1, savedCount.get())

                // commit() == false must show failure, keep persisted Alpha, and never call onSaved.
                firstContext.mode = ControlledCommitMode.RETURN_FALSE
                instrumentation.runOnMainSync { betaRadio.performClick() }
                awaitSelectionStatusText(dialog, dialog.context.getString(R.string.device_selection_save_failed))
                assertEquals(alpha, MeasurementDeviceSelectionStore.selectedDeviceId(firstContext))
                assertEquals(1, savedCount.get())
                instrumentation.runOnMainSync {
                    assertTrue("failed choice must revert to persisted Alpha", alphaRadio.isChecked)
                    assertFalse(betaRadio.isChecked)
                }
                // Exception during commit is also a failure, never a success message.
                firstContext.mode = ControlledCommitMode.THROW
                instrumentation.runOnMainSync { betaRadio.performClick() }
                awaitSelectionStatusText(dialog, dialog.context.getString(R.string.device_selection_save_failed))
                assertEquals(alpha, MeasurementDeviceSelectionStore.selectedDeviceId(firstContext))
                assertEquals(1, savedCount.get())

                firstContext.mode = ControlledCommitMode.COMMIT
                instrumentation.runOnMainSync { betaRadio.performClick() }
                awaitSelection(firstContext, beta)
                awaitSelectionStatus(dialog, beta)
                assertEquals(2, savedCount.get())
                instrumentation.runOnMainSync { dialog.dismiss() }

                // Reopen with a fresh context wrapper over the same persisted prefs (simulated process restart).
                var reopenedContext: ControlledSelectionContext? = null
                scenario.onActivity { activity ->
                    val context = ControlledSelectionContext(activity, backingName)
                    reopenedContext = context
                    PersonalSettings.show(context, onSaved = { savedCount.incrementAndGet() }, deviceRegistry = registry)
                }
                val reopened = DialogTestSupport.awaitDialog("Messgerät")
                val betaReopened = awaitDeviceView(reopened, "settings_device_option_$beta") as android.widget.RadioButton
                instrumentation.runOnMainSync {
                    assertTrue("persisted selection must be restored after reopen", betaReopened.isChecked)
                }
                awaitSelectionStatus(reopened, beta)
                val reopenedCtx = checkNotNull(reopenedContext)
                assertEquals(beta, MeasurementDeviceSelectionStore.selectedDeviceId(reopenedCtx))
                assertEquals(2, savedCount.get())
                instrumentation.runOnMainSync { reopened.dismiss() }
            }
        } finally {
            cleanupContext?.blockRelease?.countDown()
            cleanupContext?.cleanup()
            instrumentation.targetContext.getSharedPreferences("w16a_sel_$backingName", Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    private fun awaitSelectionStatus(dialog: AlertDialog, deviceId: String, timeoutMs: Long = 8_000L) {
        awaitSelectionStatusText(dialog, dialog.context.getString(R.string.device_selection_status_device, deviceId), timeoutMs)
    }

    private fun awaitSelectionStatusText(dialog: AlertDialog, expected: String, timeoutMs: Long = 8_000L) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var last = ""
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync {
                val status = dialog.window!!.decorView
                    .findViewWithTag<android.widget.TextView>("settings_device_selection_status")
                last = status?.text?.toString().orEmpty()
            }
            if (last == expected || last.contains(expected)) return
            Thread.sleep(25)
        }
        assertEquals(expected, last)
    }

}
