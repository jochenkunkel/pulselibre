#!/usr/bin/env bash
set -euo pipefail

scope="${CI_SCOPE:-}"
instrumentation_class="${INSTRUMENTATION_CLASS:-ALL}"
history_benchmark="${RUN_HISTORY_SUMMARY_LOOKUP_BENCHMARK:-false}"

GAMIFICATION_SCREENSHOT_PUBLIC_DIR="/sdcard/Download/PulseLibreGamificationScreenshots"
DASHBOARD_REVIEW_SCREENSHOT_DIR="dashboard_review_screenshots"
DASHBOARD_REVIEW_PUBLIC_DIR="/sdcard/Download/PulseLibreDashboardReviewScreenshots"
ACTIVITY_EDITOR_SCREENSHOT_DIR="activity_editor_screenshots"
ACTIVITY_EDITOR_SCREENSHOT_PUBLIC_DIR="/sdcard/Download/PulseLibreActivityEditorScreenshots"

pull_dashboard_review_screenshots() {
  command -v adb >/dev/null 2>&1 || return 0
  local out="app/build/reports/dashboard-review-screenshots"
  local tmp
  mkdir -p "$out"
  tmp="$(mktemp -d)"
  if adb pull "$DASHBOARD_REVIEW_PUBLIC_DIR/." "$out/" >/dev/null 2>&1 \
      && compgen -G "$out/*.png" >/dev/null 2>&1; then
    rm -rf "$tmp"
    return 0
  fi
  if adb exec-out run-as de.pulselibre sh -c 'cd files && tar -cf - dashboard_review_screenshots' 2>/dev/null \
      | tar -xf - -C "$tmp" 2>/dev/null; then
    cp "$tmp/dashboard_review_screenshots/"* "$out/" 2>/dev/null || true
  fi
  if ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    local names
    names="$(adb shell run-as de.pulselibre ls "files/$DASHBOARD_REVIEW_SCREENSHOT_DIR" 2>/dev/null | tr -d '\r' || true)"
    if [[ -n "$names" ]]; then
      while IFS= read -r name; do
        [[ "$name" == *.png || "$name" == manifest.txt ]] || continue
        adb exec-out run-as de.pulselibre cat "files/$DASHBOARD_REVIEW_SCREENSHOT_DIR/$name" > "$out/$name" 2>/dev/null || true
      done <<< "$names"
    fi
  fi
  rm -rf "$tmp"
  if [[ -z "${GRADLE_ARGS_FILE:-}" && "$instrumentation_class" == *Dashboard1418L3ReviewScreenshotInstrumentedTest* ]] \
      && ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    echo "::error::Dashboard review screenshot export found no PNG files in app files/$DASHBOARD_REVIEW_SCREENSHOT_DIR"
    return 1
  fi
}

pull_gamification_screenshots() {
  local out="app/build/reports/gamification-screenshots"
  local tmp
  mkdir -p "$out"
  tmp="$(mktemp -d)"
  if adb pull "$GAMIFICATION_SCREENSHOT_PUBLIC_DIR/." "$out/" >/dev/null 2>&1 \
      && compgen -G "$out/*.png" >/dev/null 2>&1; then
    rm -rf "$tmp"
    return 0
  fi
  if adb exec-out run-as de.pulselibre sh -c 'cd files && tar -cf - gamification_screenshots' 2>/dev/null \
      | tar -xf - -C "$tmp" 2>/dev/null; then
    cp "$tmp/gamification_screenshots/"* "$out/" 2>/dev/null || true
  fi
  if ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    local names
    names="$(adb shell run-as de.pulselibre ls files/gamification_screenshots 2>/dev/null | tr -d '\r' || true)"
    if [[ -n "$names" ]]; then
      while IFS= read -r name; do
        [[ "$name" == *.png || "$name" == manifest.txt ]] || continue
        adb exec-out run-as de.pulselibre cat "files/gamification_screenshots/$name" > "$out/$name" 2>/dev/null || true
      done <<< "$names"
    fi
  fi
  rm -rf "$tmp"
  if command -v adb >/dev/null 2>&1 \
      && [[ "$scope" == "FULL" || "$instrumentation_class" == *GamificationScreenshotsInstrumentedTest* ]] \
      && ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    echo "::error::G8.6 screenshot export found no PNG files in app files/gamification_screenshots or public Downloads"
    return 1
  fi
}

pull_activity_editor_screenshots() {
  local out="app/build/reports/activity-editor-screenshots"
  local tmp
  mkdir -p "$out"
  tmp="$(mktemp -d)"
  if adb pull "$ACTIVITY_EDITOR_SCREENSHOT_PUBLIC_DIR/." "$out/" >/dev/null 2>&1 \
      && compgen -G "$out/*.png" >/dev/null 2>&1; then
    rm -rf "$tmp"
    return 0
  fi
  if adb exec-out run-as de.pulselibre sh -c "cd files && tar -cf - $ACTIVITY_EDITOR_SCREENSHOT_DIR" 2>/dev/null \
      | tar -xf - -C "$tmp" 2>/dev/null; then
    cp "$tmp/$ACTIVITY_EDITOR_SCREENSHOT_DIR/"* "$out/" 2>/dev/null || true
  fi
  if ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    local names
    names="$(adb shell run-as de.pulselibre ls "files/$ACTIVITY_EDITOR_SCREENSHOT_DIR" 2>/dev/null | tr -d '\r' || true)"
    if [[ -n "$names" ]]; then
      while IFS= read -r name; do
        [[ "$name" == *.png || "$name" == manifest.txt ]] || continue
        adb exec-out run-as de.pulselibre cat "files/$ACTIVITY_EDITOR_SCREENSHOT_DIR/$name" > "$out/$name" 2>/dev/null || true
      done <<< "$names"
    fi
  fi
  rm -rf "$tmp"
  if command -v adb >/dev/null 2>&1 \
      && [[ "$instrumentation_class" == *ActivityEditorScreenshotInstrumentedTest* ]] \
      && ! compgen -G "$out/*.png" >/dev/null 2>&1; then
    echo "::error::Activity editor screenshot export found no PNG files in app files/$ACTIVITY_EDITOR_SCREENSHOT_DIR"
    return 1
  fi
}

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
    de.pulselibre.RecorderDashboardPipelineInstrumentedTest|de.pulselibre.CirqaRecorderQueueIntegrationTest|de.pulselibre.CirqaRecorderControlsViewTest|de.pulselibre.MainDashboardPollingControllerTest|de.pulselibre.FitImportLiveWriteIsolationTest|de.pulselibre.WriteGateMixedLoadInstrumentedTest|de.pulselibre.RecorderQueueStabilitySoakInstrumentedTest|de.pulselibre.RecorderWriteEfficiencyInstrumentedTest|de.pulselibre.RecorderHelperReuseBenchmarkInstrumentedTest|de.pulselibre.RecorderProcessCrashInstrumentedTest|de.pulselibre.ActivityProfileMetricTest|de.pulselibre.DatabaseDayTimelineStripsReadPortTest|de.pulselibre.DatabaseDeviceBatteryReadPortTest|de.pulselibre.DatabaseBandProjectionReadPortTest|de.pulselibre.DatabaseCommunicationTraceReadPortTest|de.pulselibre.DatabaseTileActiveCaloriesReadPortTest|de.pulselibre.DatabaseHrvSummaryProjectionReadPortTest|de.pulselibre.DatabaseFitSourceShaReadPortTest|de.pulselibre.DatabaseFitStorageSizesReadPortTest|de.pulselibre.DatabaseBandSleepAssessmentReadPortTest|de.pulselibre.CirqaDashboardReaderTest|de.pulselibre.DatabaseUnknownFieldsInventoryReadPortTest|de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPortTest|de.pulselibre.DatabaseSleepStageReadPortTest|de.pulselibre.DatabaseDashboardSummaryReadPortTest|de.pulselibre.DatabaseHistoryReadPortTest|de.pulselibre.DatabaseDashboardPollingReadPortTest|de.pulselibre.DatabaseFitHistoryReadPortTest|de.pulselibre.DatabaseWearableStatusReadPortTest|de.pulselibre.DatabaseSqliteDiagnosticsReadPortTest|de.pulselibre.FitImportDiagnosticsInstrumentedTest|de.pulselibre.DiagnosticsSheetTest|de.pulselibre.HistoricalObservationRepositoryTest|de.pulselibre.CanonicalObservationStoreInstrumentedTest|de.pulselibre.VirtualTrackerEndToEndInstrumentedTest|de.pulselibre.VirtualTrackerUiPathInstrumentedTest|de.pulselibre.GenericObservationProvenanceInstrumentedTest|de.pulselibre.GenericObservationProvenanceMeasurementInstrumentedTest|de.pulselibre.GenericDeviceUiIntegrationInstrumentedTest|de.pulselibre.TrendCardRetentionMeasurementInstrumentedTest|de.pulselibre.BackupRestoreParityInstrumentedTest|de.pulselibre.FitHistoryTypedPagerMeasurementInstrumentedTest|de.pulselibre.PersonalSettingsDialogTest|de.pulselibre.DashboardOverviewViewTest|de.pulselibre.gamification.StreakSummaryViewInstrumentedTest|de.pulselibre.gamification.StreakControlReviewInstrumentedTest|de.pulselibre.gamification.ReviewFollowup1462InstrumentedTest|de.pulselibre.WearableCanonicalIntegrationInstrumentedTest|de.pulselibre.WearableProductiveEndToEndInstrumentedTest|de.pulselibre.Wave16aDiagnosticsInstrumentedTest|de.pulselibre.Wave16aHistoryPerformanceInstrumentedTest|de.pulselibre.Wave16aLockMatrixInstrumentedTest|de.pulselibre.Wave16bCanonicalStoreLifecycleInstrumentedTest|de.pulselibre.Wave16bCanonicalStoreBenchmarkInstrumentedTest|de.pulselibre.Wave16bShadowParityInstrumentedTest|de.pulselibre.L3Wave16cLive10kBenchmarkInstrumentedTest|de.pulselibre.Wave16dMappingReaderContractInstrumentedTest|de.pulselibre.L3Wave16cExtendedShadowParityInstrumentedTest|de.pulselibre.Wave16dDashboardDayBoundaryInstrumentedTest|de.pulselibre.Wave16f1LifecycleContractInstrumentedTest|de.pulselibre.Wave16f1OwnerContractInstrumentedTest|de.pulselibre.Wave16f2GenerationRetentionInstrumentedTest|de.pulselibre.Wave16f2TerminalQuiescenceInstrumentedTest|de.pulselibre.Wave16f3OutcomeDiagnosticsInstrumentedTest|de.pulselibre.Wave16f4ReaderContractMatrixInstrumentedTest|de.pulselibre.Wave16dLifecycleRaceInstrumentedTest|de.pulselibre.Wave16f1ReentrantLifecycleInstrumentedTest|de.pulselibre.Wave16dDiagnosticsPersistenceInstrumentedTest|de.pulselibre.Wave16h1OutcomeIntegrityInstrumentedTest|de.pulselibre.gamification.GamificationG85BenchmarkInstrumentedTest|de.pulselibre.gamification.GamificationG85InstrumentedTest|de.pulselibre.gamification.GamificationG86InstrumentedTest|de.pulselibre.gamification.GamificationScreenshotsInstrumentedTest|de.pulselibre.gamification.GamificationG87InstrumentedTest|de.pulselibre.ActivityKeyBackupInstrumentedTest|de.pulselibre.gamification.GamificationG88InstrumentedTest|de.pulselibre.Wave16h2TerminalAdmissionInstrumentedTest|de.pulselibre.Wave16h2QuiescenceLifecycleInstrumentedTest|de.pulselibre.gamification.GamificationG810Q1InstrumentedTest|de.pulselibre.gamification.GamificationG810Q2InstrumentedTest|de.pulselibre.gamification.GamificationG810Q4SettingsLocaleInstrumentedTest|de.pulselibre.gamification.GamificationG810Q7InstrumentedTest|de.pulselibre.RetentionSafetyInstrumentedTest|de.pulselibre.ActivityDatabaseInstrumentedTest|de.pulselibre.ActivityRetentionReviewInstrumentedTest|de.pulselibre.ActivityRetentionReviewFixInstrumentedTest|de.pulselibre.GarminDeviceBoundaryInstrumentedTest|de.pulselibre.Dashboard1418L3ReviewInstrumentedTest|de.pulselibre.Dashboard1418L3ReviewScreenshotInstrumentedTest|de.pulselibre.Dashboard1418FollowupInstrumentedTest|de.pulselibre.Dashboard1418RereviewInstrumentedTest|de.pulselibre.Dashboard1418Followup2InstrumentedTest|de.pulselibre.Dashboard1418Review2InstrumentedTest|de.pulselibre.Dashboard1418Followup3InstrumentedTest|de.pulselibre.Dashboard1418ControlReviewInstrumentedTest|de.pulselibre.DashboardIdentityContractInstrumentedTest|de.pulselibre.Dashboard1465ControlReviewInstrumentedTest|de.pulselibre.ReviewFollowup1436InstrumentedTest|de.pulselibre.Dashboard1418CrossFileIdentityFollowupInstrumentedTest|de.pulselibre.ReviewFollowup1465InstrumentedTest|de.pulselibre.activities.ActivityEditorInstrumentedTest|de.pulselibre.activities.ActivityEditorScreenshotInstrumentedTest|de.pulselibre.activities.ActivityEditorIndependentReviewInstrumentedTest|de.pulselibre.activities.ActivityEditorReviewFixesInstrumentedTest|de.pulselibre.activities.ActivityTrackExportInstrumentedTest|de.pulselibre.activities.ActivityEditBackupRobustnessInstrumentedTest|de.pulselibre.activities.MapTrackViewRenderInstrumentedTest|de.pulselibre.ActivitySourceSignatureCacheInstrumentedTest|de.pulselibre.gamification.ShareFileProviderIsolationReviewInstrumentedTest|de.pulselibre.UnifiedMeasurementsTest|de.pulselibre.UnifiedRefreshWriteGateInstrumentedTest|de.pulselibre.FitImportQueueWorkerRequeueInstrumentedTest) ;;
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
  if command -v adb >/dev/null 2>&1; then
    adb shell rm -rf "$GAMIFICATION_SCREENSHOT_PUBLIC_DIR" "$DASHBOARD_REVIEW_PUBLIC_DIR" "$ACTIVITY_EDITOR_SCREENSHOT_PUBLIC_DIR" >/dev/null 2>&1 || true
  fi
  gradle :app:assembleDebug :app:assembleDebugAndroidTest --stacktrace
  gradle :app:connectedDebugAndroidTest --stacktrace \
    "-Pandroid.testInstrumentationRunnerArguments.class=$instrumentation_class"
  pull_gamification_screenshots
  pull_dashboard_review_screenshots
  pull_activity_editor_screenshots
  exit 0
fi

if [[ "$scope" != "FULL" ]]; then
  echo "::error::The complete emulator suite requires FULL scope."
  exit 1
fi

if command -v adb >/dev/null 2>&1; then
  adb shell rm -rf "$GAMIFICATION_SCREENSHOT_PUBLIC_DIR" "$DASHBOARD_REVIEW_PUBLIC_DIR" "$ACTIVITY_EDITOR_SCREENSHOT_PUBLIC_DIR" >/dev/null 2>&1 || true
fi
bash tools/ci/run-ci.sh emulator --scope FULL
pull_gamification_screenshots
pull_dashboard_review_screenshots
pull_activity_editor_screenshots
pull_activity_editor_screenshots

if [[ "$history_benchmark" == "true" ]]; then
  gradle :app:connectedDebugAndroidTest --stacktrace \
    -Pandroid.testInstrumentationRunnerArguments.class=de.pulselibre.HistoryReadBenchmarkTest \
    -Pandroid.testInstrumentationRunnerArguments.perfBenchmark=true \
    -Pandroid.testInstrumentationRunnerArguments.perfHistoryDays=365 \
    -Pandroid.testInstrumentationRunnerArguments.perfRepetitions=5 \
    "-Pandroid.testInstrumentationRunnerArguments.perfCommit=${GITHUB_SHA:-local}" \
    -Pandroid.testInstrumentationRunnerArguments.perfDeviceAlias=api35-cloud
fi
