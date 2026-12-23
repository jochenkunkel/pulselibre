from pathlib import Path
import re
import unittest


REPO_ROOT = Path(__file__).resolve().parents[1]


class WearableModuleBoundaryTests(unittest.TestCase):
    def test_pure_analysis_objects_live_in_wearable_core(self):
        core = REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre"
        app = REPO_ROOT / "app/src/main/java/de/pulselibre"
        for name in ("SleepStages.kt", "RestingPulseDaily.kt"):
            text = (core / name).read_text()
            self.assertNotIn("import android", text)
            self.assertFalse((app / name).exists())
        sleep = (core / "SleepStages.kt").read_text()
        for token in ("object SleepStages", "fun segments(", "fun durationsMs(", "fun nights(", "fun dates(", "fun of(points: List<ProjectionPoint>)"):
            self.assertIn(token, sleep)
        resting = (core / "RestingPulseDaily.kt").read_text()
        self.assertIn("object RestingPulseDaily", resting)
        self.assertNotIn("HistoryMetricCatalog", resting)
        self.assertTrue((app / "SleepStageInvalidation.kt").exists())
        self.assertTrue((app / "SleepStageStripView.kt").exists())
        self.assertTrue((REPO_ROOT / "wearable-core/src/test/kotlin/de/pulselibre/SleepStagesCoreTest.kt").exists())
        self.assertTrue((REPO_ROOT / "wearable-core/src/test/kotlin/de/pulselibre/RestingPulseDailyCoreTest.kt").exists())

    def test_canonical_projection_point_and_pure_signal_contracts_live_in_wearable_core(self):
        core = REPO_ROOT / "wearable-core/src/main/kotlin"
        point = (core / "de/pulselibre/ProjectionPoint.kt").read_text()
        self.assertIn("data class ProjectionPoint(", point)
        self.assertIn("val measuredAtMs: Long", point)
        self.assertIn("val value: Double", point)
        self.assertIn("val unit: String", point)
        self.assertNotIn("import android", point)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/ProjectionPoint.kt").exists())
        for rel in ("de/pulselibre/SleepStageReadPort.kt", "de/pulselibre/activities/SportRecognitionSignals.kt"):
            contract = (core / rel).read_text()
            self.assertNotIn("import android", contract)
            self.assertIn("ProjectionPoint", contract)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/SleepStageReadPort.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/activities/SportRecognitionSignals.kt").exists())
        unified = (REPO_ROOT / "app/src/main/java/de/pulselibre/UnifiedMeasurements.kt").read_text()
        self.assertRegex(unified, r"fun points\([^\n]*\): List<ProjectionPoint>")
        self.assertIn("ProjectionPoint(c.getLong(0), c.getDouble(1), c.getString(2))", unified)
        for rel in (
            "app/src/main/java/de/pulselibre/DatabaseFitHistoryReadPort.kt",
            "app/src/main/java/de/pulselibre/DatabaseSleepStageReadPort.kt",
            "app/src/main/java/de/pulselibre/DayTimelineStripsReadPort.kt",
            "app/src/main/java/de/pulselibre/activities/DatabaseSportRecognitionSignalsReadPort.kt",
        ):
            text = (REPO_ROOT / rel).read_text()
            self.assertNotIn("Triple<Long, Double, String>", text)
            self.assertNotIn("SportSignalPoint", text)
            self.assertNotIn("SleepStagePoint", text)
        for name in ("SportSignalPoint", "SleepStagePoint"):
            for path in (REPO_ROOT / "app/src").rglob("*.kt"):
                self.assertNotIn(f"data class {name}", path.read_text(), str(path))

    def test_synthetic_wearable_provider_stays_hardware_and_storage_free(self):
        source = (REPO_ROOT / "wearable-core/src/testFixtures/kotlin/de/pulselibre/SyntheticWearableData.kt").read_text()
        imports = re.findall(r"^import\s+([^\n]+)", source, re.MULTILINE)
        self.assertTrue(imports)
        for imported in imports:
            self.assertRegex(imported, r"^(java\.time\.Instant|de\.pulselibre\.)")
        self.assertIn("object SyntheticWearableData", source)
        self.assertIn("class SyntheticSportSignalsReadPort", source)
        self.assertIn(": SportRecognitionSignalsReadPort", source)
        self.assertIn("class SyntheticHistoricalSportSignalsReadPort", source)
        for scenario in ("sportSamples", "sleepStages", "unknownQualityObservations", "multiSourceObservations", "MetricCatalog.identityOf"):
            self.assertIn(scenario, source)
        self.assertFalse((REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre/SyntheticWearableData.kt").exists())
        core_build = (REPO_ROOT / "wearable-core/build.gradle.kts").read_text()
        app_build = (REPO_ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('id("java-test-fixtures")', core_build)
        self.assertIn('testImplementation(testFixtures(project(":wearable-core")))', app_build)
        self.assertIn('androidTestImplementation(testFixtures(project(":wearable-core")))', app_build)
        test = (REPO_ROOT / "app/src/test/java/de/pulselibre/SyntheticWearableDataTest.kt").read_text()
        self.assertIn("directAndHistoricalProvidersMatchExactWindowBoundarySnapshots", test)
        self.assertIn("historicalProviderSelectsMetricIdentityAndSourceRatherThanUnit", test)
        self.assertIn("directHistoricalAndNumericAnalysisResultsStayIdentical", test)
        self.assertIn("sleepStagesMatchAcrossDirectAndPortProviders", test)
        self.assertIn("unknownQualityAndMissingProvenanceRemainExplicit", test)
        android_test = (REPO_ROOT / "app/src/androidTest/java/de/pulselibre/activities/DatabaseSportRecognitionSignalsReadPortTest.kt").read_text()
        self.assertIn("syntheticFixtureMatchesFakeProvidersAndIsolatedSqliteAdapterForSnapshotsAndNumericAnalysis", android_test)

    def test_fit_history_contracts_live_in_cirqa_module_not_core_or_app(self):
        cirqa = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre"
        for name in ("BandSeries.kt", "BandRecordKind.kt", "FitHistoryReadPort.kt"):
            text = (cirqa / name).read_text()
            self.assertNotIn("import android", text)
            self.assertFalse((REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre" / name).exists())
        for name in ("BandSeries.kt", "BandRecordKind.kt", "FitHistoryReadPort.kt"):
            self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre" / name).exists())
        record_kind = (cirqa / "BandRecordKind.kt").read_text()
        self.assertIn("MONITORING(55)", record_kind)
        self.assertIn("ACTIVITY(20)", record_kind)
        series = (cirqa / "BandSeries.kt").read_text()
        self.assertIn('RESTING_HEART_RATE(MetricCatalog.RESTING_HEART_RATE_DAY)', series)
        port = (cirqa / "FitHistoryReadPort.kt").read_text()
        self.assertIn("data class FitHistorySeriesReadRequest", port)
        self.assertIn("data class FitHistoryWindowSnapshot", port)
        self.assertIn("interface FitHistoryReadPort", port)
        mapping = (REPO_ROOT / "app/src/main/java/de/pulselibre/BandSeriesMapping.kt").read_text()
        self.assertIn("fun BandSeries.Companion.of(measurement: DashboardMeasurement)", mapping)
        adapter = (REPO_ROOT / "app/src/main/java/de/pulselibre/DatabaseFitHistoryReadPort.kt").read_text()
        self.assertIn("internal class DatabaseFitHistoryReadPort", adapter)
        self.assertNotIn("data class FitHistoryWindowSnapshot", adapter)

    def test_band_series_derives_its_identity_from_metric_catalog(self):
        series = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/BandSeries.kt").read_text()
        self.assertIn("MetricCatalog.HEART_RATE", series)
        self.assertIn("MetricCatalog.RESTING_HEART_RATE_DAY", series)
        self.assertIn("MetricCatalog.Use.FIT_HISTORY_DISPLAY", series)
        self.assertIn("MetricSource.FIT", series)
        self.assertNotIn('HEART_RATE("heart_rate"', series)
        self.assertNotIn("1..240", series)
        cirqa_build = (REPO_ROOT / "wearable-cirqa/build.gradle.kts").read_text()
        self.assertIn('implementation(project(":datenaggregation"))', cirqa_build)

    def test_sport_analysis_core_is_android_free_and_owns_recognition_algorithm(self):
        module = REPO_ROOT / "sportanalysis"
        sources = list((module / "src/main").rglob("*.kt")) + list((module / "src/main").rglob("*.java"))
        self.assertTrue(sources)
        for path in sources:
            text = path.read_text()
            self.assertNotRegex(text, r"^\s*import\s+android\.", str(path))
            self.assertNotRegex(text, r"^\s*import\s+de\.pulselibre\.wearable\.cirqa", str(path))
            self.assertNotIn("SQLite", text, str(path))
            self.assertNotIn("CirqaDatabase", text, str(path))
        for name in ("SportRecognition.java", "SportFeatureExtractor.java", "BandStepPatterns.java", "PhoneGpsContext.java", "SportIntelligence.java"):
            self.assertTrue((module / "src/main/java/de/pulselibre/activities/recognition" / name).exists(), name)
            self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/activities/recognition" / name).exists(), name)
        analyzer = (module / "src/main/kotlin/de/pulselibre/activities/recognition/SportSignalAnalyzer.kt").read_text()
        self.assertIn("object SportSignalAnalyzer", analyzer)
        self.assertIn("fun vector(", analyzer)
        self.assertIn("BandStepPatterns.increments", analyzer)
        self.assertNotIn("import android", analyzer)
        self.assertTrue((module / "src/test/java/de/pulselibre/activities/recognition/SportRecognitionSelfTest.java").exists())
        self.assertTrue((module / "src/test/kotlin/de/pulselibre/activities/recognition/SportSignalAnalyzerGoldenTest.kt").exists())
        app_build = (REPO_ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('implementation(project(":sportanalysis"))', app_build)
        module_build = (module / "build.gradle.kts").read_text()
        self.assertIn('id("org.jetbrains.kotlin.jvm")', module_build)
        self.assertNotIn("com.android.application", module_build)
        self.assertIn('project(":wearable-core")', module_build)
        self.assertNotIn('project(":app")', module_build)
        point = (REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre/positiontracking/PositionPoint.kt").read_text()
        self.assertNotIn("import android", point)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/positiontracking/PositionPoint.kt").exists())
        self.assertTrue((REPO_ROOT / "sportanalysis/src/test/kotlin/de/pulselibre/activities/recognition/SportRecognitionSelfTestRunner.kt").exists())
    def test_historical_observation_paging_and_projection_merge_are_pure_core(self):
        core = REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre"
        paging = (core / "HistoricalObservationPaging.kt").read_text()
        self.assertIn("fun historicalObservationPage(", paging)
        self.assertNotIn("import android", paging)
        self.assertNotIn("SQLite", paging)
        merge = (core / "HistoricalObservationProjectionMerge.kt").read_text()
        self.assertIn("fun mergeProjectionBuckets(", merge)
        self.assertNotIn("import android", merge)
        repository = (REPO_ROOT / "app/src/main/java/de/pulselibre/HistoricalObservationRepository.kt").read_text()
        self.assertIn("historicalObservationPage(rows, query.limit)", repository)
        self.assertNotIn("fun mergeProjectionBuckets(", repository)
        self.assertNotIn("val page = rows.take(query.limit)", repository)
        self.assertTrue((REPO_ROOT / "wearable-core/src/test/kotlin/de/pulselibre/HistoricalObservationPagingTest.kt").exists())
    def test_metric_catalog_has_no_global_range_and_callers_use_context_rules(self):
        production_roots = (
            REPO_ROOT / "app/src/main/java",
            REPO_ROOT / "datenaggregation/src/main/kotlin",
            REPO_ROOT / "wearable-core/src/main/kotlin",
            REPO_ROOT / "wearable-cirqa/src/main/kotlin",
        )
        for root in production_roots:
            for path in root.rglob("*.kt"):
                text = path.read_text()
                self.assertNotRegex(text, r"\.validRange\b|val validRange\b", str(path))
        catalog = (REPO_ROOT / "datenaggregation/src/main/kotlin/de/pulselibre/datenaggregation/MetricCatalog.kt").read_text()
        self.assertIn("enum class Use { RAW_VALIDATION, FIT_HISTORY_DISPLAY, HISTORY_DISPLAY, DASHBOARD_DISPLAY, SCIENCE_ANALYSIS }", catalog)
        self.assertIn("rawValidationRanges", catalog)
        for rel in (
            "app/src/main/java/de/pulselibre/HistoryMetricCatalog.kt",
            "app/src/main/java/de/pulselibre/DashboardMeasurement.kt",
            "app/src/main/java/de/pulselibre/ScienceSeriesLoader.kt",
            "wearable-cirqa/src/main/kotlin/de/pulselibre/BandSeries.kt",
        ):
            text = (REPO_ROOT / rel).read_text()
            self.assertIn("MetricCatalog.contextRule(", text, rel)
            self.assertIn("MetricCatalog.Use.", text, rel)

    def test_core_and_cirqa_sources_have_no_android_imports(self):
        source_roots = (
            REPO_ROOT / "wearable-core/src/main/kotlin",
            REPO_ROOT / "wearable-cirqa/src/main/kotlin",
        )
        files = [path for root in source_roots for path in root.rglob("*.kt")]
        self.assertTrue(files, "wearable modules must contain source files")
        offenders = [
            str(path.relative_to(REPO_ROOT))
            for path in files
            if re.search(r"^\s*import\s+android\.", path.read_text(), re.MULTILINE)
        ]
        self.assertEqual([], offenders, "Android APIs must stay outside the JVM wearable modules")

    def test_dependency_direction_stays_core_then_protocol_then_app(self):
        core_build = (REPO_ROOT / "wearable-core/build.gradle.kts").read_text()
        cirqa_build = (REPO_ROOT / "wearable-cirqa/build.gradle.kts").read_text()
        android_build = (REPO_ROOT / "wearable-android/build.gradle.kts").read_text()
        app_build = (REPO_ROOT / "app/build.gradle.kts").read_text()

        self.assertNotIn("project(\":app\")", core_build)
        self.assertNotIn("project(\":app\")", cirqa_build)
        self.assertIn('project(":wearable-core")', cirqa_build)
        self.assertIn('project(":wearable-core")', app_build)
        self.assertIn('project(":wearable-cirqa")', app_build)
        self.assertIn('project(":wearable-android")', app_build)
        self.assertIn('project(":wearable-cirqa-android")', app_build)
        self.assertNotIn('project(":app")', android_build)

    def test_cirqa_android_adapter_depends_on_protocol_and_generic_transport(self):
        adapter = (REPO_ROOT / "wearable-cirqa-android/build.gradle.kts").read_text()
        app = (REPO_ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('api(project(":wearable-android"))', adapter)
        self.assertIn('api(project(":wearable-core"))', adapter)
        self.assertIn('project(":wearable-cirqa")', adapter)
        self.assertNotIn('project(":app")', adapter)
        self.assertIn('project(":wearable-cirqa-android")', app)

    def test_wearable_modules_use_jvm_plugin_only(self):
        for module in ("wearable-core", "wearable-cirqa", "sportanalysis"):
            build_file = (REPO_ROOT / module / "build.gradle.kts").read_text()
            self.assertIn('id("org.jetbrains.kotlin.jvm")', build_file)
            self.assertNotIn("com.android.application", build_file)
            self.assertNotIn("com.android.library", build_file)

    def test_metadata_probe_uses_android_transport_boundary(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/DeviceMetadataProbe.kt").read_text()
        session = (REPO_ROOT / "wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble/CirqaDeviceMetadataGattSession.kt").read_text()
        transport = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/AndroidGattTransport.kt").read_text()
        read_policy = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/StandardGattMetadataReadPlanner.kt").read_text()
        read_queue = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/SerialGattReadQueue.kt").read_text()
        fallback_policy = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaDeviceStatusFallbackPolicy.kt").read_text()
        self.assertIn("CirqaDeviceMetadataGattSession", probe)
        self.assertIn("CirqaMetadataSessionOwnership", probe)
        self.assertIn("CirqaMetadataDiagnostics", probe)
        self.assertIn("AndroidGattTransport.connect", session)
        self.assertIn("StandardGattMetadataReadPlanner.plan(characteristics)", session)
        self.assertIn("SerialGattReadQueue", session)
        self.assertIn("readQueue.beginNext()", session)
        self.assertIn("class SerialGattReadQueue", read_queue)
        self.assertNotIn("readInFlight", session)
        self.assertIn("CirqaDeviceStatusFallbackPolicy.decide(gattBatterySeen, capabilities)", session)
        self.assertNotIn("private fun known(uuid: String)", session)
        self.assertNotIn("MAX_GATT_READS", session)
        self.assertNotIn("de.pulselibre.BleCapture", session)
        self.assertNotIn("CirqaBleSessionGate", session)
        self.assertNotRegex(session, r"import de\.pulselibre\.(?!wearable\.)")
        self.assertIn("object StandardGattMetadataReadPlanner", read_policy)
        self.assertIn("MAX_READS = 32", read_policy)
        self.assertIn("object CirqaDeviceStatusFallbackPolicy", fallback_policy)
        self.assertIn("data class CirqaDeviceStatusChannelCapabilities", fallback_policy)
        self.assertNotIn("GattProperties", fallback_policy)
        self.assertNotIn("CirqaMlGattChannel", fallback_policy)
        self.assertNotIn("BluetoothGattCallback", session)
        self.assertNotIn("BluetoothGattCharacteristic", session)
        self.assertIn("BluetoothGattCallback", transport)
        self.assertIn('id("com.android.library")', (REPO_ROOT / "wearable-android/build.gradle.kts").read_text())

    def test_discovery_probe_uses_android_transport_boundary(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaGattProbe.kt").read_text()
        transport = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/AndroidGattTransport.kt").read_text()
        self.assertIn("AndroidGattTransport.connect", probe)
        self.assertNotIn("BluetoothGattCallback", probe)
        self.assertNotIn("BluetoothGattService", probe)
        self.assertIn("serviceUuids: List<String>", transport)

    def test_passive_scan_lifecycle_is_owned_by_android_wearable_module(self):
        controller = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/PassiveBleScanController.kt").read_text()
        main_activity = (REPO_ROOT / "app/src/main/java/de/pulselibre/MainActivity.kt").read_text()
        self.assertIn("class PassiveBleScanController", controller)
        self.assertIn("MAX_SCAN_DURATION_MILLIS = 60_000L", controller)
        app_policy = (REPO_ROOT / "app/src/main/java/de/pulselibre/BleSafetyPolicy.kt").read_text()
        self.assertIn("PassiveBleScanController.MAX_SCAN_DURATION_MILLIS", app_policy)
        self.assertIn("interface Observer", controller)
        self.assertNotIn("de.pulselibre.BleCapture", controller)
        self.assertNotIn("de.pulselibre.BleSessionState", controller)
        self.assertIn("PassiveBleScanController(", main_activity)
        self.assertNotIn("BleSessionState", main_activity)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/BleSessionState.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/ble/scan/CirqaPassiveScanController.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/test/java/de/pulselibre/ble/scan/BleScanLifecycleTest.kt").exists())

    def test_ml_handshake_probe_uses_cirqa_android_adapter_boundary(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        adapter = (REPO_ROOT / "wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble/CirqaMlGattClient.kt").read_text()
        self.assertIn("CirqaMlGattClient.connect", probe)
        self.assertIn("GattConnection.Listener", adapter)
        self.assertNotIn("AndroidGattTransport.connect", probe)
        self.assertNotIn("BluetoothGattCallback", probe)
        self.assertNotIn("BluetoothGattCharacteristic", probe)
        self.assertNotIn("BluetoothGattDescriptor", probe)
        self.assertIn("AndroidGattTransport.connect", adapter)
        self.assertNotRegex(probe, r"\bGattConnection\b")
        self.assertNotIn("writeCharacteristic(", probe)
        self.assertNotIn("requestConnectionPriority(", probe)
        self.assertNotIn("disconnectAndClose(", probe)
        self.assertIn("fun writeTx(", adapter)
        self.assertIn("fun requestLowPowerPriority(", adapter)
        self.assertIn("fun closeSession(", adapter)
        self.assertIn("disconnectAndClose()", adapter)

    def test_realtime_registration_order_is_owned_by_cirqa_protocol_session(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        session = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminMlServiceRegistrationSession.kt").read_text()
        self.assertIn("GarminMlServiceRegistrationSession", probe)
        self.assertIn("realtimeRegistrationSession?.accept(bytes)", probe)
        self.assertNotIn("registrationIndex", probe)
        self.assertNotIn("nextRealtimeService(", probe)
        self.assertIn("continueAfterRejectedService", session)

    def test_history_continuation_state_is_owned_by_cirqa_protocol_module(self):
        session = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncContinuationRequest.kt").read_text()
        self.assertIn("class CirqaSyncContinuationRequest", session)
        self.assertIn("fun observeResponse", session)
        self.assertIn("fun timeout", session)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncContinuationRequest.kt").exists())

    def test_historical_sync_v1_state_machine_is_owned_by_cirqa_protocol_module(self):
        root = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol"
        for name in ("CirqaHistoricalSyncV1MultiPhaseSession", "CirqaHistoricalSyncV1Wire",
                     "CirqaLegacy5030OnlySession", "CirqaLegacy5030Response",
                     "CirqaConnect531SystemEvent", "CirqaLegacy5030RequestCandidate"):
            self.assertTrue((root / f"{name}.kt").exists(), name)
            self.assertFalse((REPO_ROOT / f"app/src/main/java/de/pulselibre/{name}.kt").exists(), name)

    def test_item_list_continuation_policy_is_owned_by_cirqa_protocol_module(self):
        policy = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaItemListContinuationPolicy.kt").read_text()
        self.assertIn("class CirqaItemListContinuationPolicy", policy)
        self.assertIn("CONSECUTIVE_EMPTY_TRANSACTION_RESPONSES", policy)
        self.assertIn("MAX_TRANSACTION_FOLLOWUPS", policy)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaItemListContinuationPolicy.kt").exists())

    def test_pull_rejection_threshold_is_owned_by_cirqa_protocol_module(self):
        policy = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaPullRejectionPolicy.kt").read_text()
        self.assertIn("object CirqaPullRejectionPolicy", policy)
        self.assertIn("MAX_CONSECUTIVE", policy)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaPullRejectionPolicy.kt").exists())

    def test_history_sync_deadline_state_is_owned_by_cirqa_protocol_module(self):
        session = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncSessionDeadline.kt").read_text()
        self.assertIn("class CirqaSyncSessionDeadline", session)
        self.assertIn("fun check(signature: String, nowMs: Long)", session)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncSessionDeadline.kt").exists())

    def test_sync_terminal_finalization_state_is_owned_by_cirqa_protocol_module(self):
        finalizer = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncTerminalFinalizer.kt").read_text()
        self.assertIn("class CirqaSyncTerminalFinalizer", finalizer)
        self.assertIn("fun finish(build: () -> String", finalizer)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncTerminalFinalizer.kt").exists())

    def test_file_import_outcome_contract_is_owned_by_cirqa_sync_module(self):
        contract = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaSyncFileCompletion.kt").read_text()
        self.assertIn("object CirqaSyncFileCompletion", contract)
        self.assertIn("val successfulForSync", contract)
        self.assertIn("class StageCounts", contract)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncFileCompletion.kt").exists())

    def test_ble_transfer_queues_verified_fit_and_defers_decoder_and_sqlite_import(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        start = probe.index("private fun mlrValidation()")
        body_start = probe.index("{", start)
        depth = 0
        end = None
        for index in range(body_start, len(probe)):
            if probe[index] == "{":
                depth += 1
            elif probe[index] == "}":
                depth -= 1
                if depth == 0:
                    end = index + 1
                    break
        self.assertIsNotNone(end, "mlrValidation must remain a complete function")
        transfer = probe[start:end]
        self.assertIn("FitImportQueue(", transfer)
        self.assertIn(".saveAndEnqueue(fitData)", transfer)
        self.assertNotIn("FitHistoricalObservations.decode(", transfer)
        self.assertNotIn("importDecodedVerifiedFile(", transfer)
        self.assertIn("private fun schedulePendingFitImports(",
                      (REPO_ROOT / "app/src/main/java/de/pulselibre/MainActivity.kt").read_text())

    def test_fileaccess_request_id_sequence_is_owned_by_cirqa_sync_module(self):
        sequence = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaSyncRequestIdSequence.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("class CirqaSyncRequestIdSequence", sequence)
        self.assertIn("syncRequestIds.next()", probe)
        self.assertNotIn("syncNextRequestId", probe)

    def test_sync_bootstrap_request_order_is_planned_by_cirqa_sync_module(self):
        workflow = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaSyncBootstrapWorkflow.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("class CirqaSyncBootstrapWorkflow", workflow)
        self.assertIn("fun planIfReady(", workflow)
        self.assertIn("syncBootstrapWorkflow.planIfReady(", probe)

    def test_sync_listing_limits_and_followup_decision_are_owned_by_cirqa_sync_module(self):
        workflow = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaSyncListingWorkflow.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("class CirqaSyncListingWorkflow", workflow)
        self.assertIn("fun next(", workflow)
        self.assertIn("syncListingWorkflow.next(", probe)
        self.assertNotIn("MAX_SYNC_ITEM_LIST_PAGES", probe)
        self.assertNotIn("CirqaItemListContinuationPolicy", probe)

    def test_mlr_registration_configure_and_transfer_state_is_owned_by_cirqa_sync_module(self):
        workflow = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaMlrTransferWorkflow.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("class CirqaMlrTransferWorkflow", workflow)
        self.assertIn("fun beginPull(transferHandle: Long)", workflow)
        self.assertIn("fun observeRegistration(", workflow)
        self.assertIn("fun observeConfigureResponse(", workflow)
        self.assertIn("mlrTransferWorkflow.beginPull(pull.transferHandle)", probe)
        self.assertNotIn("mlrRegisterSent", probe)
        self.assertNotIn("mlrConfigureResponseSeen", probe)

    def test_fileaccess_session_download_budget_is_owned_by_cirqa_protocol_module(self):
        budget = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyntheticDownloadLimits.kt").read_text()
        queue = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync/CirqaSyncFileQueuePolicy.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("fun acceptFile(fileBytes: Long, elapsedMillis: Long, maxFileBytes: Long)", budget)
        self.assertIn("class CirqaSyncFileQueuePolicy", queue)
        self.assertIn("fun admit(item: CirqaFileAccessItemListParser.Item", queue)
        self.assertIn("fun admitPage(", queue)
        self.assertIn("fun pollNext()", queue)
        self.assertIn("fun nextPull(", queue)
        self.assertIn("syncFileQueuePolicy.admitPage(page.items", probe)
        self.assertIn("syncFileQueuePolicy.nextPull(syncRequestIds)", probe)
        self.assertNotIn("syncPendingItems", probe)
        self.assertNotIn("syncSeenItemReferences", probe)
        self.assertNotIn("syncQueuedFiles", probe)
        self.assertNotIn("syncQueuedBytes", probe)

    def test_fileaccess_protobuf_parser_is_owned_by_cirqa_protocol_module(self):
        parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaFileAccessItemListParser.kt").read_text()
        self.assertIn("object CirqaFileAccessItemListParser", parser)
        self.assertIn("fun parsePage", parser)
        self.assertIn("fun parsePullResult", parser)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaFileAccessItemListParser.kt").exists())

    def test_sync_response_shape_validator_is_owned_by_cirqa_protocol_module(self):
        parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncResponseParser.kt").read_text()
        self.assertIn("object CirqaSyncResponseParser", parser)
        self.assertIn("CirqaFileAccessItemListParser.fields", parser)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncResponseParser.kt").exists())

    def test_item_list_page_progress_classifier_is_owned_by_cirqa_protocol_module(self):
        progress = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaItemListProgress.kt").read_text()
        self.assertIn("object CirqaItemListProgress", progress)
        self.assertIn("SESSION_PAGE", progress)
        self.assertIn("TRANSACTION_PENDING", progress)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaItemListProgress.kt").exists())

    def test_item_list_fingerprint_is_owned_by_cirqa_protocol_module(self):
        fingerprint = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaItemListFingerprint.kt").read_text()
        self.assertIn("object CirqaItemListFingerprint", fingerprint)
        self.assertIn("fun create(items:", fingerprint)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaItemListFingerprint.kt").exists())

    def test_item_list_repeatability_comparison_is_owned_by_cirqa_protocol_module(self):
        comparison = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaItemListRepeatability.kt").read_text()
        self.assertIn("object CirqaItemListRepeatability", comparison)
        self.assertIn("duplicateUidsFirst", comparison)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaItemListRepeatability.kt").exists())

    def test_item_list_request_smart_payload_is_owned_by_cirqa_protocol_module(self):
        app_request = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaFileAccessListRequest.kt").read_text()
        payload = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaFileAccessListRequestPayload.kt").read_text()
        self.assertIn("CirqaFileAccessListRequestPayload.smart", app_request)
        self.assertIn("fun smart(", payload)
        self.assertIn("GarminGfdiFrameEncoder.encode", app_request)

    def test_pull_item_smart_payload_is_owned_by_cirqa_protocol_module(self):
        app_request = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaFileAccessPullRequest.kt").read_text()
        payload = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaFileAccessPullRequestPayload.kt").read_text()
        self.assertIn("CirqaFileAccessPullRequestPayload.smart", app_request)
        self.assertIn("fun smart(", payload)
        self.assertIn("GarminGfdiFrameEncoder.encode", app_request)

    def test_monitoring_flush_smart_payload_and_response_shape_are_owned_by_protocol_module(self):
        app_request = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaMonitoringFlushRequest.kt").read_text()
        payload = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaMonitoringFlushPayload.kt").read_text()
        self.assertIn("CirqaMonitoringFlushPayload.smart()", app_request)
        self.assertIn("CirqaMonitoringFlushPayload.isResponse(smart)", app_request)
        self.assertIn("fun isResponse(smart: ByteArray)", payload)
        self.assertNotIn("CirqaFileAccessItemListParser.fields(smart)", app_request)

    def test_smart13_acknowledgement_payload_is_owned_by_protocol_module(self):
        app_ack = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSmart13Acknowledgement.kt").read_text()
        payload = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSmart13AcknowledgementPayload.kt").read_text()
        self.assertIn("CirqaSmart13AcknowledgementPayload.responseSmart(requestSmart)", app_ack)
        self.assertIn("fun responseSmart(requestSmart: ByteArray)", payload)
        self.assertIn("GarminGfdiFrameEncoder.encode", app_ack)
        self.assertNotIn("CirqaFileAccessItemListParser", app_ack)

    def test_device_information_body_parser_is_owned_by_protocol_module(self):
        app_parser = (REPO_ROOT / "app/src/main/java/de/pulselibre/Cirqa5024DeviceInformationParser.kt").read_text()
        module_parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaDeviceInformationParser.kt").read_text()
        self.assertIn("CirqaDeviceInformationParser.parse(body)", app_parser)
        self.assertIn("fun parse(body: ByteArray)", module_parser)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/Cirqa5024DeviceInformationParserImpl.kt").exists())

    def test_supported_file_types_body_parser_is_owned_by_protocol_module(self):
        module_parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSupportedFileTypesParser.kt").read_text()
        self.assertIn("fun parse(body: ByteArray)", module_parser)

    def test_legacy_5007_and_5031_response_observers_are_owned_by_protocol_module(self):
        root = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol"
        for name in ("CirqaLegacy5004ResponseObserver", "CirqaLegacy5007ResponseObserver",
                     "CirqaLegacy5031ResponseObserver", "CirqaLegacyDirectoryObserver"):
            self.assertTrue((root / f"{name}.kt").exists(), name)
            self.assertFalse((REPO_ROOT / f"app/src/main/java/de/pulselibre/{name}.kt").exists(), name)

    def test_5050_bounded_body_parser_is_owned_by_protocol_module(self):
        app_parser = (REPO_ROOT / "app/src/main/java/de/pulselibre/Cirqa5050BodyParser.kt").read_text()
        module_parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/Cirqa5050BodyParser.kt").read_text()
        self.assertIn("ProtocolCirqa5050BodyParser.parse(body)", app_parser)
        self.assertIn("fun parse(body: ByteArray)", module_parser)
        self.assertNotIn("body.copyOfRange", app_parser)

    def test_legacy_directory_structural_parser_is_owned_by_protocol_module(self):
        module_parser = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaLegacyDirectoryParser.kt").read_text()
        self.assertIn("fun parseForDownload(bytes: ByteArray)", module_parser)
        self.assertIn("fun u16(i: Int)", module_parser)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaLegacyDirectoryParser.kt").exists())
        self.assertIn("fun parseForDownload(bytes: ByteArray)", module_parser)

    def test_legacy_directory_reader_state_is_owned_by_protocol_module(self):
        root = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol"
        for name in ("CirqaDirectoryReadV2Session", "CirqaLegacyTransferDecoder", "CirqaLegacyCrc16",
                     "CirqaLegacyDownloadLimits", "CirqaProtobufShapeInspector", "CirqaLegacy5002Codec",
                     "CirqaLegacy5002ResponseObserver", "CirqaSyntheticDownloadLimits"):
            self.assertTrue((root / f"{name}.kt").exists(), name)
            self.assertFalse((REPO_ROOT / f"app/src/main/java/de/pulselibre/{name}.kt").exists(), name)

    def test_garmin_ml_cobs_codec_is_owned_by_protocol_module(self):
        candidate = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaLegacy5007RequestCandidate.kt").read_text()
        protocol_decoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusResponseDecoder.kt").read_text()
        self.assertIn("GarminMlCobsCodec.encodeDelimited(frame)", candidate)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFileListRequest.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminCompactTransport.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFileListPagination.kt").exists())
        self.assertIn("GarminMlCobsCodec.decodeDelimitedStream(stream)", protocol_decoder)
        self.assertIn("GarminDeviceStatusResponseDecoder.stripHandle(payload)",
                      (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusMetadataDecoder.kt").read_text())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminDeviceStatusResponseDecoder.kt").exists())
        self.assertNotIn("while (i < stream.size)", protocol_decoder)

    def test_crc16_arc_calculation_is_owned_by_protocol_module(self):
        app_validator = (REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFrameValidator.kt").read_text()
        module_crc = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminCrc16Arc.kt").read_text()
        self.assertIn("GarminCrc16Arc.compute(bytes, offset, length)", app_validator)
        self.assertIn("fun compute(bytes: ByteArray", module_crc)
        self.assertNotIn("repeat(8)", app_validator)

    def test_gfdi_frame_header_parser_is_owned_by_protocol_module(self):
        app_header = (REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFrameHeader.kt").read_text()
        module_header = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminGfdiFrameHeader.kt").read_text()
        self.assertIn("GarminGfdiFrameHeader.inspect(packet)", app_header)
        self.assertIn("fun inspect(packet: ByteArray)", module_header)
        self.assertNotIn("private fun u16", app_header)

    def test_complete_gfdi_frame_validation_is_owned_by_protocol_module(self):
        app_validator = (REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFrameValidator.kt").read_text()
        module_validator = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminGfdiFrameValidator.kt").read_text()
        self.assertIn("GarminGfdiFrameValidator.inspectVerified(packet)", app_validator)
        self.assertIn("GarminGfdiFrameHeader.inspect(packet)", module_validator)
        self.assertIn("GarminCrc16Arc.compute(packet, 0, crcOffset)", module_validator)
        self.assertNotIn("crcOffset = packet.size - 2", app_validator)

    def test_verified_gfdi_message_header_parser_is_owned_by_protocol_module(self):
        app_header = (REPO_ROOT / "app/src/main/java/de/pulselibre/GarminGfdiHeader.kt").read_text()
        module_header = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminGfdiMessageHeader.kt").read_text()
        self.assertIn("GarminGfdiMessageHeader.inspect(frame)", app_header)
        self.assertIn("GarminGfdiFrameValidator.inspectVerified(frame)", module_header)
        self.assertNotIn("val compact =", app_header)

    def test_incremental_cobs_stream_framer_is_owned_by_protocol_module(self):
        app_framer = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaRfcommStreamFramer.kt").read_text()
        module_framer = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminCobsStreamFramer.kt").read_text()
        self.assertIn("GarminCobsStreamFramer(maxFrameBytes)", app_framer)
        self.assertIn("fun accept(bytes: ByteArray)", module_framer)
        self.assertNotIn("private fun decodeCobs", app_framer)

    def test_standard_gfdi_frame_encoding_is_owned_by_protocol_module(self):
        module_encoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminGfdiFrameEncoder.kt").read_text()
        app_frame_builders = (
            "CirqaLegacy5002RequestCandidate.kt",
            "Cirqa5050OfflineResponse.kt",
            "CirqaLegacy5007RequestCandidate.kt",
            "CirqaOfflineGfdiStatusCandidate.kt",
            "GarminDeviceInformationAckCandidate.kt",
            "CirqaLegacy5004AckCandidate.kt",
            "CirqaLegacy5031RequestCandidate.kt",
        )
        self.assertIn("GarminCrc16Arc.compute(prefix)", module_encoder)
        for filename in app_frame_builders:
            source = (REPO_ROOT / "app/src/main/java/de/pulselibre" / filename).read_text()
            self.assertIn("GarminGfdiFrameEncoder.encode", source, filename)
            self.assertNotIn("crc16Arc(prefix)", source, filename)
            self.assertNotIn("body.size + 6", source, filename)
        candidate = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaLegacy5030RequestCandidate.kt").read_text()
        wire = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaHistoricalSyncV1Wire.kt").read_text()
        self.assertIn("GarminGfdiFrameEncoder.encode", candidate)
        self.assertIn("GarminGfdiFrameEncoder.encode", wire)

    def test_compact_gfdi_transport_is_owned_by_protocol_module(self):
        module_transport = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminCompactTransport.kt").read_text()
        self.assertIn("GarminCrc16Arc.compute(prefix)", module_transport)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminCompactTransport.kt").exists())

    def test_gfdi_protobuf_reassembly_is_owned_by_protocol_module(self):
        app_reassembler = (REPO_ROOT / "app/src/main/java/de/pulselibre/GarminProtobufReassembler.kt").read_text()
        module_reassembler = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminProtobufReassembler.kt").read_text()
        self.assertIn("ProtocolGarminProtobufReassembler(maxBytes)", app_reassembler)
        self.assertIn("fun acceptMessage(frame: ByteArray)", module_reassembler)
        self.assertIn("GarminGfdiFrameValidator.inspectVerified(frame)", module_reassembler)
        self.assertNotIn("private fun u16", app_reassembler)

    def test_filelist_pagination_encoder_is_owned_by_protocol_module(self):
        module_encoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminFileListPagination.kt").read_text()
        self.assertIn("GarminCompactTransport.frame", module_encoder)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminFileListPagination.kt").exists())

    def test_sync_request_smart_and_gfdi_encoding_is_owned_by_protocol_module(self):
        module_request = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncRequest.kt").read_text()
        app_candidate = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncRequestCandidate.kt").read_text()
        self.assertIn("fun smart()", module_request)
        self.assertIn("fun gfdiFrame(requestId: Int)", module_request)
        self.assertIn("CirqaSyncRequest.gfdiFrame(requestId)", app_candidate)
        self.assertNotIn("GarminGfdiFrameEncoder", app_candidate)
        self.assertNotIn("fun smart()", app_candidate)
        self.assertNotIn("fun gfdiFrame(", app_candidate)

    def test_device_status_protobuf_codec_is_owned_by_protocol_module(self):
        module_codec = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusProtobuf.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminDeviceStatusProtobuf.kt").exists())
        response_decoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncSmartResponseDecoder.kt").read_text()
        self.assertIn("CirqaSyncSmartResponseDecoder.decode(msg)", probe)
        self.assertIn("GarminDeviceStatusProtobuf.parseBatteryResponse(smart)", response_decoder)
        self.assertIn("LiveDeviceMetadata", module_codec)
        self.assertIn("fun toLiveMetadata(parsed: BatteryResponse", module_codec)
        self.assertIn("fun containsBatteryResponse(smart: ByteArray)", module_codec)

    def test_completed_sync_smart_response_classification_is_owned_by_protocol_module(self):
        module_decoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSyncSmartResponseDecoder.kt").read_text()
        module_set_flags = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/CirqaSetFlagsResponseParser.kt").read_text()
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        self.assertIn("sealed interface Event", module_decoder)
        self.assertIn("data class ItemListPage", module_decoder)
        self.assertIn("CirqaSetFlagsResponseParser.parse(smart)", module_decoder)
        self.assertIn("CirqaSyncSmartResponseDecoder.decode(msg)", probe)
        self.assertIn("CirqaSetFlagsResponseParser.parse(smart)", (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaFileAccessFlags.kt").read_text())
        self.assertIn("fun parse(smart: ByteArray)", module_set_flags)
        sync_response_branch = probe[probe.index("CirqaSyncSmartResponseDecoder.decode(msg)"):]
        self.assertNotIn("CirqaFileAccessItemListParser.parsePullResult(msg)", sync_response_branch)
        self.assertNotIn("CirqaFileAccessItemListParser.parsePage(msg)", sync_response_branch)
        self.assertNotIn("CirqaSyncResponseParser.isSyncResponse(msg)", sync_response_branch)

    def test_device_status_request_encoding_is_owned_by_protocol_module(self):
        encoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusRequestEncoder.kt").read_text()
        session = (REPO_ROOT / "wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/ble/CirqaDeviceMetadataGattSession.kt").read_text()
        self.assertIn("GarminDeviceStatusRequestEncoder.encode(handle)", session)
        self.assertIn("GarminCompactTransport.frame", encoder)
        self.assertIn("GarminMlCobsCodec.encodeDelimited", encoder)
        self.assertNotIn("GarminCompactTransport.frame", session)
        self.assertNotIn("GarminMlCobsCodec.encodeDelimited", session)
        self.assertNotIn("batteryStatusRequest()", session)

    def test_device_status_notification_decoder_is_owned_by_protocol_module(self):
        module_decoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusResponseDecoder.kt").read_text()
        metadata_decoder = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol/GarminDeviceStatusMetadataDecoder.kt").read_text()
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/GarminDeviceStatusResponseDecoder.kt").exists())
        self.assertIn("fun decode(payloads: List<ByteArray>)", module_decoder)
        self.assertIn("fun extraTextValues", metadata_decoder)
        self.assertIn("LiveDeviceMetadata", metadata_decoder)

    def test_cirqa_sync_write_policy_is_owned_by_protocol_module(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        module_root = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/sync"
        observer = (module_root / "CirqaSyncWriteObserver.kt").read_text()
        ledger = (module_root / "CirqaSyncPipelineLedger.kt").read_text()
        timing = (module_root / "CirqaSyncTiming.kt").read_text()
        self.assertIn("de.pulselibre.wearable.cirqa.sync.CirqaSyncWriteObserver", probe)
        self.assertIn("class CirqaSyncWriteObserver", observer)
        self.assertIn("class CirqaSyncPipelineLedger", ledger)
        self.assertIn("class CirqaSyncTiming", timing)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncPipelineLedger.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaSyncTiming.kt").exists())
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/ble/sync/CirqaSyncWriteObserver.kt").exists())

    def test_deferred_gatt_write_queue_is_owned_by_android_transport_module(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        queue = (REPO_ROOT / "wearable-android/src/main/java/de/pulselibre/wearable/android/ble/CirqaDeferredWriteQueue.kt").read_text()
        self.assertIn("de.pulselibre.wearable.android.ble.CirqaDeferredWriteQueue", probe)
        self.assertIn("class CirqaDeferredWriteQueue", queue)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/ble/transport/CirqaDeferredWriteQueue.kt").exists())

    def test_device_metadata_model_and_gatt_decoder_are_owned_by_core_module(self):
        core = REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre/wearable/core/metadata"
        model = (core / "DeviceMetadata.kt").read_text()
        decoder = (core / "DeviceMetadataGattDecoder.kt").read_text()
        self.assertIn("data class LiveDeviceMetadata", model)
        self.assertIn("object DeviceMetadataSources", model)
        self.assertIn("object DeviceMetadataGattDecoder", decoder)
        self.assertNotIn("import android", decoder)
        self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre/DeviceMetadataGattDecoder.kt").exists())
        app_model = (REPO_ROOT / "app/src/main/java/de/pulselibre/DeviceMetadata.kt").read_text()
        self.assertNotIn("data class LiveDeviceMetadata", app_model)

    def test_activity_channel_and_request_builders_are_owned_by_cirqa_module(self):
        probe = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaMlHandshakeProbe.kt").read_text()
        module_root = REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/protocol"
        for name in (
            "CirqaActivityStatus", "CirqaLiveActivityChannel", "CirqaFileAccessListRequest",
            "CirqaFileAccessPullRequest", "CirqaLegacy5043AckCandidate",
            "CirqaLegacy5043AckObservation", "CirqaMonitoringFlushRequest", "CirqaSmart13Acknowledgement",
        ):
            self.assertTrue((module_root / f"{name}.kt").exists(), name)
            self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre" / f"{name}.kt").exists(), name)
        self.assertIn("de.pulselibre.wearable.cirqa.protocol.CirqaLiveActivityChannel", probe)
        self.assertIn("de.pulselibre.wearable.cirqa.protocol.CirqaActivityStatus", probe)

    def test_trend_analysis_core_is_android_free_and_app_has_no_duplicates(self):
        core = REPO_ROOT / "wearable-core/src/main/kotlin/de/pulselibre"
        for name in ("TrendAnalysis", "PairedCorrelation", "FitnessOverview", "RelationshipHypotheses"):
            text = (core / f"{name}.kt").read_text()
            self.assertIn(f"object {name}", text)
            self.assertNotIn("import android", text)
            self.assertNotIn("import androidx", text)
            self.assertFalse((REPO_ROOT / "app/src/main/java/de/pulselibre" / f"{name}.kt").exists(), name)
        self.assertTrue((core / "TrendAnalysis.kt").exists())
        loader = (REPO_ROOT / "app/src/main/java/de/pulselibre/TrendCardDataLoader.kt").read_text()
        self.assertIn("TrendAnalysis.analyze", loader)
        self.assertIn("RelationshipHypotheses.evaluate", loader)
        self.assertIn("PairedCorrelation.sensitivity", loader)
        for test_name in ("TrendAnalysisTest", "PairedCorrelationTest", "FitnessOverviewTest", "RelationshipHypothesesTest"):
            self.assertTrue((REPO_ROOT / "wearable-core/src/test/kotlin/de/pulselibre" / f"{test_name}.kt").exists(), test_name)
            self.assertFalse((REPO_ROOT / "app/src/test/java/de/pulselibre" / f"{test_name}.kt").exists(), test_name)

    def test_device_metadata_gui_uses_the_wearable_session_contract(self):
        activity = (REPO_ROOT / "app/src/main/java/de/pulselibre/MainActivity.kt").read_text()
        adapter = (REPO_ROOT / "app/src/main/java/de/pulselibre/CirqaWearableComposition.kt").read_text()
        android_adapter = (REPO_ROOT / "wearable-cirqa-android/src/main/java/de/pulselibre/wearable/cirqa/android/CirqaWearableAdapter.kt").read_text()
        profile = (REPO_ROOT / "wearable-cirqa/src/main/kotlin/de/pulselibre/wearable/cirqa/CirqaWearableProfile.kt").read_text()
        self.assertNotIn("DeviceMetadataProbe", activity)
        self.assertIn("session.refreshMetadata(events)", activity)
        self.assertNotIn("internal class CirqaWearableAdapter", adapter)
        self.assertIn("CirqaAndroidWearableAdapter(context)", adapter)
        self.assertIn("WearableCapability.DEVICE_METADATA", profile)
        self.assertIn("CirqaWearableProfile.profile(identity)", android_adapter)


if __name__ == "__main__":
    unittest.main()
