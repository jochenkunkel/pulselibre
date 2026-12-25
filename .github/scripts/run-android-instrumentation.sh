#!/usr/bin/env bash
set -euo pipefail

scope="${CI_SCOPE:-}"
instrumentation_class="${INSTRUMENTATION_CLASS:-ALL}"
history_benchmark="${RUN_HISTORY_SUMMARY_LOOKUP_BENCHMARK:-false}"

if [[ "$instrumentation_class" != "ALL" ]]; then
  if [[ "$scope" != "QUICK" ]]; then
    echo "::error::A targeted instrumentation class requires QUICK scope; it cannot claim FULL/RELEASE validation."
    exit 1
  fi
  if [[ "$history_benchmark" == "true" ]]; then
    echo "::error::The separate history benchmark cannot be combined with a targeted instrumentation run."
    exit 1
  fi
  case "$instrumentation_class" in
<<<<<<< HEAD
    de.pulselibre.RecorderDashboardPipelineInstrumentedTest|de.pulselibre.CirqaRecorderQueueIntegrationTest|de.pulselibre.CirqaRecorderControlsViewTest|de.pulselibre.MainDashboardPollingControllerTest|de.pulselibre.FitImportLiveWriteIsolationTest|de.pulselibre.WriteGateMixedLoadInstrumentedTest|de.pulselibre.RecorderWriteEfficiencyInstrumentedTest|de.pulselibre.RecorderHelperReuseBenchmarkInstrumentedTest|de.pulselibre.RecorderProcessCrashInstrumentedTest|de.pulselibre.ActivityProfileMetricTest|de.pulselibre.DatabaseDayTimelineStripsReadPortTest|de.pulselibre.DatabaseDeviceBatteryReadPortTest|de.pulselibre.DatabaseBandProjectionReadPortTest|de.pulselibre.DatabaseCommunicationTraceReadPortTest|de.pulselibre.DatabaseTileActiveCaloriesReadPortTest|de.pulselibre.DatabaseHrvSummaryProjectionReadPortTest|de.pulselibre.DatabaseFitSourceShaReadPortTest|de.pulselibre.DatabaseFitStorageSizesReadPortTest|de.pulselibre.DatabaseBandSleepAssessmentReadPortTest|de.pulselibre.CirqaDashboardReaderTest|de.pulselibre.DatabaseUnknownFieldsInventoryReadPortTest|de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPortTest|de.pulselibre.DatabaseSleepStageReadPortTest|de.pulselibre.DatabaseDashboardSummaryReadPortTest|de.pulselibre.DatabaseHistoryReadPortTest|de.pulselibre.DatabaseDashboardPollingReadPortTest|de.pulselibre.DatabaseFitHistoryReadPortTest|de.pulselibre.DatabaseWearableStatusReadPortTest|de.pulselibre.DatabaseSqliteDiagnosticsReadPortTest|de.pulselibre.HistoricalObservationRepositoryTest|de.pulselibre.CanonicalObservationStoreInstrumentedTest|de.pulselibre.VirtualTrackerEndToEndInstrumentedTest|de.pulselibre.VirtualTrackerUiPathInstrumentedTest|de.pulselibre.GenericObservationProvenanceInstrumentedTest|de.pulselibre.GenericObservationProvenanceMeasurementInstrumentedTest|de.pulselibre.GenericDeviceUiIntegrationInstrumentedTest|de.pulselibre.TrendCardRetentionMeasurementInstrumentedTest|de.pulselibre.BackupRestoreParityInstrumentedTest|de.pulselibre.FitHistoryTypedPagerMeasurementInstrumentedTest|de.pulselibre.PersonalSettingsDialogTest|de.pulselibre.DashboardOverviewViewTest|de.pulselibre.WearableCanonicalIntegrationInstrumentedTest|de.pulselibre.WearableProductiveEndToEndInstrumentedTest|de.pulselibre.Wave16aLockMatrixInstrumentedTest) ;;
=======
    de.pulselibre.RecorderDashboardPipelineInstrumentedTest|de.pulselibre.CirqaRecorderQueueIntegrationTest|de.pulselibre.CirqaRecorderControlsViewTest|de.pulselibre.MainDashboardPollingControllerTest|de.pulselibre.FitImportLiveWriteIsolationTest|de.pulselibre.WriteGateMixedLoadInstrumentedTest|de.pulselibre.RecorderWriteEfficiencyInstrumentedTest|de.pulselibre.RecorderHelperReuseBenchmarkInstrumentedTest|de.pulselibre.RecorderProcessCrashInstrumentedTest|de.pulselibre.ActivityProfileMetricTest|de.pulselibre.DatabaseDayTimelineStripsReadPortTest|de.pulselibre.DatabaseDeviceBatteryReadPortTest|de.pulselibre.DatabaseBandProjectionReadPortTest|de.pulselibre.DatabaseCommunicationTraceReadPortTest|de.pulselibre.DatabaseTileActiveCaloriesReadPortTest|de.pulselibre.DatabaseHrvSummaryProjectionReadPortTest|de.pulselibre.DatabaseFitSourceShaReadPortTest|de.pulselibre.DatabaseFitStorageSizesReadPortTest|de.pulselibre.DatabaseBandSleepAssessmentReadPortTest|de.pulselibre.CirqaDashboardReaderTest|de.pulselibre.DatabaseUnknownFieldsInventoryReadPortTest|de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPortTest|de.pulselibre.DatabaseSleepStageReadPortTest|de.pulselibre.DatabaseDashboardSummaryReadPortTest|de.pulselibre.DatabaseHistoryReadPortTest|de.pulselibre.DatabaseDashboardPollingReadPortTest|de.pulselibre.DatabaseFitHistoryReadPortTest|de.pulselibre.DatabaseWearableStatusReadPortTest|de.pulselibre.DatabaseSqliteDiagnosticsReadPortTest|de.pulselibre.HistoricalObservationRepositoryTest|de.pulselibre.CanonicalObservationStoreInstrumentedTest|de.pulselibre.VirtualTrackerEndToEndInstrumentedTest|de.pulselibre.VirtualTrackerUiPathInstrumentedTest|de.pulselibre.GenericObservationProvenanceInstrumentedTest|de.pulselibre.GenericObservationProvenanceMeasurementInstrumentedTest|de.pulselibre.GenericDeviceUiIntegrationInstrumentedTest|de.pulselibre.TrendCardRetentionMeasurementInstrumentedTest|de.pulselibre.BackupRestoreParityInstrumentedTest|de.pulselibre.FitHistoryTypedPagerMeasurementInstrumentedTest|de.pulselibre.PersonalSettingsDialogTest|de.pulselibre.DashboardOverviewViewTest|de.pulselibre.WearableCanonicalIntegrationInstrumentedTest|de.pulselibre.WearableProductiveEndToEndInstrumentedTest|de.pulselibre.Wave16aDiagnosticsInstrumentedTest) ;;
>>>>>>> origin/main
    *)
      echo "::error::Instrumentation class is not allowlisted."
      exit 1
      ;;
  esac

  echo "API 35 targeted instrumentation: $instrumentation_class (not FULL/RELEASE validation)"
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    {
      echo "### Android API 35 — targeted instrumentation"
      echo ""
      echo "- **Scope:** TARGETED (not FULL/RELEASE validation)"
      echo "- **Class:** \`$instrumentation_class\`"
    } >>"$GITHUB_STEP_SUMMARY"
  fi
  bash .github/scripts/require-emulator-serial.sh
  gradle :app:assembleDebug :app:assembleDebugAndroidTest --stacktrace
  gradle :app:connectedDebugAndroidTest --stacktrace \
    "-Pandroid.testInstrumentationRunnerArguments.class=$instrumentation_class"
  exit 0
fi

if [[ "$scope" != "FULL" ]]; then
  echo "::error::The complete emulator suite requires FULL scope."
  exit 1
fi

bash tools/ci/run-ci.sh emulator --scope FULL

if [[ "$history_benchmark" == "true" ]]; then
  gradle :app:connectedDebugAndroidTest --stacktrace \
    -Pandroid.testInstrumentationRunnerArguments.class=de.pulselibre.HistoryReadBenchmarkTest \
    -Pandroid.testInstrumentationRunnerArguments.perfBenchmark=true \
    -Pandroid.testInstrumentationRunnerArguments.perfHistoryDays=365 \
    -Pandroid.testInstrumentationRunnerArguments.perfRepetitions=5 \
    "-Pandroid.testInstrumentationRunnerArguments.perfCommit=${GITHUB_SHA:-local}" \
    -Pandroid.testInstrumentationRunnerArguments.perfDeviceAlias=api35-cloud
fi
