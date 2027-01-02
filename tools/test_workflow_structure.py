"""Strukturtests für die GitHub-Actions-Workflows.

Diese Tests sichern die Fehler ab, die im hybriden CI-Umbau tatsächlich
aufgetreten sind oder die Sicherheitsregeln verletzen würden:

* ``fromJSON('ubuntu-latest')`` ist kein gültiges JSON. GitHub verwirft den
  Job dann stillschweigend (``Error when evaluating 'runs-on'``). Der
  ``prepare``-Job muss deshalb immer ein JSON-Array liefern.
* GitHub wertet ``needs`` in Job-Namen nicht aus; dort stehen sonst wörtlich
  ``${{ ... }}`` in der Oberfläche.
* Alle Actions müssen auf einen vollständigen Commit-SHA gepinnt sein.
* Pull Requests dürfen niemals auf dem Self-hosted Runner landen.

Die Tests lesen nur Dateien und benötigen kein Netzwerk.
"""

from __future__ import annotations

import pathlib
import re
import unittest
import os
import tempfile
import subprocess

import yaml

REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
WORKFLOW_DIR = REPO_ROOT / ".github" / "workflows"
ANDROID_WORKFLOW = WORKFLOW_DIR / "android.yml"

SHA_PINNED_ACTION = re.compile(r"^[^@\s]+@[0-9a-f]{40}$")
LOCAL_RUNNER_JSON = '["self-hosted","linux","x64","pulselibre"]'
CLOUD_RUNNER_JSON = '["ubuntu-latest"]'


def load_workflow(path: pathlib.Path) -> dict:
    with path.open(encoding="utf-8") as handle:
        return yaml.safe_load(handle)


def workflow_triggers(workflow: dict) -> dict:
    # PyYAML löst ``on:`` nach YAML 1.1 als Boolean True auf.
    triggers = workflow.get("on", workflow.get(True))
    if not isinstance(triggers, dict):
        raise AssertionError("Workflow hat keinen auswertbaren 'on'-Block")
    return triggers


def iter_steps(workflow: dict):
    for job_id, job in workflow["jobs"].items():
        for step in job.get("steps", []):
            yield job_id, step


class AndroidWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = load_workflow(ANDROID_WORKFLOW)

    def test_manual_inputs_are_independent(self):
        inputs = workflow_triggers(self.workflow)["workflow_dispatch"]["inputs"]

        environment = inputs["run_environment"]
        self.assertEqual(environment["type"], "choice")
        self.assertEqual(environment["options"], ["LOCAL", "CLOUD"])
        self.assertIn(environment["default"], environment["options"])

        scope = inputs["test_scope"]
        self.assertEqual(scope["type"], "choice")
        self.assertEqual(scope["options"], ["QUICK", "FULL"])
        self.assertIn(scope["default"], scope["options"])
        instrumentation = inputs["instrumentation_class"]
        self.assertEqual(instrumentation["default"], "ALL")
        self.assertEqual(
            instrumentation["options"],
            [
                "ALL",
                "de.pulselibre.RecorderDashboardPipelineInstrumentedTest",
                "de.pulselibre.CirqaRecorderQueueIntegrationTest",
                "de.pulselibre.CirqaRecorderControlsViewTest",
                "de.pulselibre.MainDashboardPollingControllerTest",
                "de.pulselibre.FitImportLiveWriteIsolationTest",
                "de.pulselibre.WriteGateMixedLoadInstrumentedTest",
                "de.pulselibre.RecorderWriteEfficiencyInstrumentedTest",
                "de.pulselibre.RecorderHelperReuseBenchmarkInstrumentedTest",
                "de.pulselibre.RecorderProcessCrashInstrumentedTest",
                "de.pulselibre.ActivityProfileMetricTest",
                "de.pulselibre.DatabaseDayTimelineStripsReadPortTest",
                "de.pulselibre.DatabaseBandProjectionReadPortTest",
                "de.pulselibre.DatabaseTileActiveCaloriesReadPortTest",
                "de.pulselibre.DatabaseFitStorageSizesReadPortTest",
                "de.pulselibre.DatabaseDeviceBatteryReadPortTest",
                "de.pulselibre.DatabaseCommunicationTraceReadPortTest",
                "de.pulselibre.DatabaseHrvSummaryProjectionReadPortTest",
                "de.pulselibre.DatabaseFitSourceShaReadPortTest",
                "de.pulselibre.DatabaseBandSleepAssessmentReadPortTest",
                "de.pulselibre.CirqaDashboardReaderTest",
                "de.pulselibre.DatabaseUnknownFieldsInventoryReadPortTest",
                "de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPortTest",
                "de.pulselibre.DatabaseSleepStageReadPortTest",
                "de.pulselibre.DatabaseSqliteDiagnosticsReadPortTest",
                "de.pulselibre.FitImportDiagnosticsInstrumentedTest",
                "de.pulselibre.DiagnosticsSheetTest",
                "de.pulselibre.DatabaseDashboardSummaryReadPortTest",
                "de.pulselibre.DatabaseFitHistoryReadPortTest",
                "de.pulselibre.DatabaseHistoryReadPortTest",
                "de.pulselibre.DatabaseDashboardPollingReadPortTest",
                "de.pulselibre.DatabaseWearableStatusReadPortTest",
                "de.pulselibre.BackupRestoreParityInstrumentedTest",
                "de.pulselibre.HistoricalObservationRepositoryTest",
                "de.pulselibre.CanonicalObservationStoreInstrumentedTest",
                "de.pulselibre.VirtualTrackerEndToEndInstrumentedTest",
                "de.pulselibre.VirtualTrackerUiPathInstrumentedTest",
                "de.pulselibre.GenericObservationProvenanceInstrumentedTest",
                "de.pulselibre.GenericObservationProvenanceMeasurementInstrumentedTest",
                "de.pulselibre.GenericDeviceUiIntegrationInstrumentedTest",
                "de.pulselibre.TrendCardRetentionMeasurementInstrumentedTest",
                "de.pulselibre.FitHistoryTypedPagerMeasurementInstrumentedTest",
                "de.pulselibre.PersonalSettingsDialogTest",
                "de.pulselibre.DashboardOverviewViewTest",
                "de.pulselibre.gamification.StreakSummaryViewInstrumentedTest",
                "de.pulselibre.gamification.ShareFileProviderIsolationReviewInstrumentedTest",
                "de.pulselibre.gamification.StreakControlReviewInstrumentedTest",
                "de.pulselibre.gamification.ReviewFollowup1462InstrumentedTest",
                "de.pulselibre.activities.ActivityEditorInstrumentedTest",
                "de.pulselibre.activities.ActivityEditorScreenshotInstrumentedTest",
                "de.pulselibre.activities.ActivityEditorIndependentReviewInstrumentedTest",
                "de.pulselibre.activities.ActivityEditorReviewFixesInstrumentedTest",
                "de.pulselibre.activities.ActivityTrackExportInstrumentedTest",
                "de.pulselibre.activities.ActivityEditBackupRobustnessInstrumentedTest",
                "de.pulselibre.activities.MapTrackViewRenderInstrumentedTest",
                "de.pulselibre.WearableCanonicalIntegrationInstrumentedTest",
                "de.pulselibre.WearableProductiveEndToEndInstrumentedTest",
                "de.pulselibre.Wave16aDiagnosticsInstrumentedTest",
                "de.pulselibre.Wave16aHistoryPerformanceInstrumentedTest",
                "de.pulselibre.Wave16aLockMatrixInstrumentedTest",
                "de.pulselibre.Wave16bCanonicalStoreLifecycleInstrumentedTest",
                "de.pulselibre.Wave16bCanonicalStoreBenchmarkInstrumentedTest",
                "de.pulselibre.Wave16bShadowParityInstrumentedTest",
                "de.pulselibre.L3Wave16cLive10kBenchmarkInstrumentedTest",
                "de.pulselibre.Wave16dMappingReaderContractInstrumentedTest",
                "de.pulselibre.L3Wave16cExtendedShadowParityInstrumentedTest",
                "de.pulselibre.Wave16dDashboardDayBoundaryInstrumentedTest",
                "de.pulselibre.Wave16f1LifecycleContractInstrumentedTest",
                "de.pulselibre.Wave16f1OwnerContractInstrumentedTest",
                "de.pulselibre.Wave16f2GenerationRetentionInstrumentedTest",
                "de.pulselibre.Wave16f2TerminalQuiescenceInstrumentedTest",
                "de.pulselibre.Wave16f3OutcomeDiagnosticsInstrumentedTest",
                "de.pulselibre.Wave16f4ReaderContractMatrixInstrumentedTest",
                "de.pulselibre.Wave16dLifecycleRaceInstrumentedTest",
                "de.pulselibre.Wave16f1ReentrantLifecycleInstrumentedTest",
                "de.pulselibre.Wave16dDiagnosticsPersistenceInstrumentedTest",
                "de.pulselibre.Wave16h1OutcomeIntegrityInstrumentedTest",
                "de.pulselibre.gamification.GamificationG85BenchmarkInstrumentedTest",
                "de.pulselibre.gamification.GamificationG85InstrumentedTest",
                "de.pulselibre.gamification.GamificationG86InstrumentedTest",
                "de.pulselibre.gamification.GamificationScreenshotsInstrumentedTest",
                "de.pulselibre.gamification.GamificationG87InstrumentedTest",
                "de.pulselibre.ActivityKeyBackupInstrumentedTest",
                "de.pulselibre.gamification.GamificationG88InstrumentedTest",
                "de.pulselibre.Wave16h2TerminalAdmissionInstrumentedTest",
                "de.pulselibre.Wave16h2QuiescenceLifecycleInstrumentedTest",
                "de.pulselibre.gamification.GamificationG810Q1InstrumentedTest",
                "de.pulselibre.gamification.GamificationG810Q2InstrumentedTest",
                "de.pulselibre.gamification.GamificationG810Q4SettingsLocaleInstrumentedTest",
                "de.pulselibre.gamification.GamificationG810Q7InstrumentedTest",
                "de.pulselibre.Dashboard1418L3ReviewInstrumentedTest",
                "de.pulselibre.Dashboard1418L3ReviewScreenshotInstrumentedTest",
                "de.pulselibre.Dashboard1418FollowupInstrumentedTest",
                "de.pulselibre.Dashboard1418RereviewInstrumentedTest",
                "de.pulselibre.Dashboard1418Followup2InstrumentedTest",
                "de.pulselibre.Dashboard1418Review2InstrumentedTest",
                "de.pulselibre.Dashboard1418Followup3InstrumentedTest",
                "de.pulselibre.Dashboard1418ControlReviewInstrumentedTest",
                "de.pulselibre.DashboardIdentityContractInstrumentedTest",
                "de.pulselibre.Dashboard1465ControlReviewInstrumentedTest",
                "de.pulselibre.ReviewFollowup1436InstrumentedTest",
                "de.pulselibre.Dashboard1418CrossFileIdentityFollowupInstrumentedTest",
                "de.pulselibre.ReviewFollowup1465InstrumentedTest",
                "de.pulselibre.UnifiedMeasurementsTest",
                "de.pulselibre.UnifiedRefreshWriteGateInstrumentedTest",
                "de.pulselibre.FitImportQueueWorkerRequeueInstrumentedTest",
                "de.pulselibre.RetentionSafetyInstrumentedTest",
                "de.pulselibre.ActivityDatabaseInstrumentedTest",
                "de.pulselibre.ActivitySourceSignatureCacheInstrumentedTest",
                "de.pulselibre.ActivityRetentionReviewInstrumentedTest",
                "de.pulselibre.ActivityRetentionReviewFixInstrumentedTest",
                "de.pulselibre.GarminDeviceBoundaryInstrumentedTest",
            ],
        )

    def test_targeted_instrumentation_is_not_full_or_release_validation(self):
        emulator = self.workflow["jobs"]["emulator"]
        condition = emulator["if"]
        self.assertIn("inputs.test_scope == 'FULL' && inputs.instrumentation_class == 'ALL'", condition)
        self.assertIn("inputs.test_scope == 'QUICK' && inputs.instrumentation_class != 'ALL'", condition)
        self.assertIn("TARGETED", self.workflow["run-name"])
        runner_script = REPO_ROOT / ".github/scripts/run-android-instrumentation.sh"
        script = runner_script.read_text(encoding="utf-8")
        self.assertIn("targeted instrumentation class requires QUICK scope", script)
        self.assertIn("not FULL/RELEASE validation", script)
        self.assertIn("require-emulator-serial.sh", script)

        rejected = [
            {"CI_SCOPE": "FULL", "INSTRUMENTATION_CLASS": "de.pulselibre.RecorderDashboardPipelineInstrumentedTest"},
            {"CI_SCOPE": "QUICK", "INSTRUMENTATION_CLASS": "not.allowlisted.Test"},
            {
                "CI_SCOPE": "QUICK",
                "INSTRUMENTATION_CLASS": "de.pulselibre.RecorderDashboardPipelineInstrumentedTest",
                "RUN_HISTORY_SUMMARY_LOOKUP_BENCHMARK": "true",
            },
            {"CI_SCOPE": "QUICK", "INSTRUMENTATION_CLASS": "ALL"},
        ]
        for values in rejected:
            with self.subTest(values=values):
                result = subprocess.run(
                    ["bash", str(runner_script)],
                    cwd=REPO_ROOT,
                    env={**os.environ, **values},
                    text=True,
                    capture_output=True,
                    check=False,
                )
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

        with tempfile.TemporaryDirectory() as temp_dir:
            temp_path = pathlib.Path(temp_dir)
            gradle_args = temp_path / "gradle-args.txt"
            summary = temp_path / "summary.md"
            fake_gradle = temp_path / "gradle"
            fake_gradle.write_text(
                "#!/usr/bin/env bash\nprintf '<%s>\\n' \"$@\" >> \"$GRADLE_ARGS_FILE\"\n",
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)
            options = workflow_triggers(self.workflow)["workflow_dispatch"]["inputs"]["instrumentation_class"]["options"]
            test_classes = [item for item in options if item != "ALL"]
            self.assertIn("de.pulselibre.DatabaseSqliteDiagnosticsReadPortTest", test_classes)
            self.assertIn("de.pulselibre.DatabaseSleepStageReadPortTest", test_classes)
            for test_class in test_classes:
                with self.subTest(allowed_class=test_class):
                    gradle_args.write_text("", encoding="utf-8")
                    result = subprocess.run(
                        ["bash", str(runner_script)],
                        cwd=REPO_ROOT,
                        env={
                            **os.environ,
                            "PATH": f"{temp_dir}:/usr/bin:/bin",
                            "CI_SCOPE": "QUICK",
                            "INSTRUMENTATION_CLASS": test_class,
                            "ANDROID_SERIAL": "emulator-9999",
                            "GRADLE_ARGS_FILE": str(gradle_args),
                            "GITHUB_STEP_SUMMARY": str(summary),
                        },
                        text=True,
                        capture_output=True,
                        check=False,
                    )
                    self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                    self.assertIn(
                        f"<-Pandroid.testInstrumentationRunnerArguments.class={test_class}>",
                        gradle_args.read_text(encoding="utf-8"),
                    )
                    self.assertIn(
                        "TARGETED (not FULL/RELEASE validation)",
                        summary.read_text(encoding="utf-8"),
                    )

    def test_ci_validates_dispatch_scope_before_build_and_keeps_quick_defaults(self):
        build = self.workflow["jobs"]["build"]
        validation = next(
            step for step in build["steps"]
            if step.get("name") == "Validate manual test-scope combination"
        )
        self.assertEqual(validation["if"], "github.event_name == 'workflow_dispatch'")
        self.assertLess(
            build["steps"].index(validation),
            next(i for i, step in enumerate(build["steps"]) if str(step.get("uses", "")).startswith("actions/checkout@")),
        )
        self.assertIn("A targeted instrumentation class requires QUICK scope", validation["run"])

    def test_local_routing_does_not_depend_on_hosted_prepare_job(self):
        # A hosted prepare job would itself be blocked by a billing lock before
        # GitHub could route the actual Android work to the self-hosted runner.
        self.assertNotIn("prepare", self.workflow["jobs"])
        for job_id in ("build", "emulator"):
            with self.subTest(job=job_id):
                job = self.workflow["jobs"][job_id]
                self.assertNotIn("prepare", job.get("needs", []))
                self.assertIn("fromJSON", job["runs-on"])
                self.assertIn(LOCAL_RUNNER_JSON, job["runs-on"])
                self.assertIn(CLOUD_RUNNER_JSON, job["runs-on"])

    def test_direct_local_routing_preserves_event_and_pr_safety_guards(self):
        for job_id in ("build", "emulator"):
            with self.subTest(job=job_id):
                routing = self.workflow["jobs"][job_id]["runs-on"]
                self.assertIn("github.event_name == 'push'", routing)
                self.assertIn("github.event_name == 'workflow_dispatch'", routing)
                self.assertIn("inputs.run_environment == 'LOCAL'", routing)
                self.assertIn("vars.PULSELIBRE_LOCAL_RUNNER_ENABLED == 'true'", routing)
                self.assertIn("vars.PULSELIBRE_PR_ON_LOCAL_ENABLED == 'true'", routing)
                self.assertIn("github.event.pull_request.head.repo.fork == false", routing)

    def test_scope_is_derived_without_prepare_outputs(self):
        build = self.workflow["jobs"]["build"]
        emulator = self.workflow["jobs"]["emulator"]
        self.assertIn("inputs.test_scope", build["env"]["CI_SCOPE"])
        self.assertIn("inputs.test_scope", emulator["env"]["CI_SCOPE"])
        self.assertNotIn("needs.prepare", str(self.workflow))

    def test_job_names_are_static(self):
        # GitHub wertet 'needs' in Job-Namen nicht aus; Expressions erscheinen
        # sonst wörtlich in der Oberfläche.
        for job_id, job in self.workflow["jobs"].items():
            with self.subTest(job=job_id):
                self.assertNotIn("${{", job.get("name", ""))

    def test_emulator_only_runs_for_full_scope(self):
        # Automatische PR-/Push-Läufe bleiben QUICK; der Emulator läuft nur
        # im geplanten FULL-Lauf oder bei explizit manuell gewähltem FULL.
        emulator = self.workflow["jobs"]["emulator"]
        condition = emulator["if"]
        self.assertIn("inputs.test_scope == 'FULL'", condition)
        self.assertIn("github.event_name == 'schedule'", condition)
        self.assertNotIn("github.event_name != 'workflow_dispatch'", condition)

    def test_automatic_runs_default_to_quick(self):
        triggers = workflow_triggers(self.workflow)
        self.assertIn("schedule", triggers)
        self.assertTrue(triggers["schedule"])
        scope_input = triggers["workflow_dispatch"]["inputs"]["test_scope"]
        self.assertEqual(scope_input["default"], "FULL")
        build_scope = self.workflow["jobs"]["build"]["env"]["CI_SCOPE"]
        self.assertIn("github.event_name == 'schedule'", build_scope)
        self.assertIn("'QUICK'", build_scope)
        # Der Emulator-Job läuft nur bei schedule/dispatch FULL; sein Scope
        # darf für automatische Läufe nicht still QUICK werden.
        emulator_scope = self.workflow["jobs"]["emulator"]["env"]["CI_SCOPE"]
        self.assertIn("inputs.test_scope", emulator_scope)
        self.assertIn("'FULL'", emulator_scope)

    def test_concurrency_cancels_only_superseded_pull_requests(self):
        concurrency = self.workflow["concurrency"]
        self.assertEqual(
            concurrency["cancel-in-progress"],
            "${{ github.event_name == 'pull_request' }}",
        )
        self.assertIn("github.ref", concurrency["group"])

    def test_checkout_never_persists_credentials(self):
        checkouts = [
            step
            for _, step in iter_steps(self.workflow)
            if str(step.get("uses", "")).startswith("actions/checkout@")
        ]
        self.assertTrue(checkouts)
        for step in checkouts:
            with self.subTest(step=step.get("name", "checkout")):
                self.assertFalse(step.get("with", {}).get("persist-credentials", True))

    def test_no_write_all_permissions(self):
        self.assertNotEqual(self.workflow.get("permissions"), "write-all")
        for job_id, job in self.workflow["jobs"].items():
            with self.subTest(job=job_id):
                self.assertNotEqual(job.get("permissions"), "write-all")


class DependencyWorkflowTest(unittest.TestCase):
    def test_main_dependency_snapshot_runs_for_documentation_only_merges(self):
        workflow = load_workflow(WORKFLOW_DIR / "gradle-dependency-submission.yml")
        triggers = workflow_triggers(workflow)
        push = triggers["push"]
        self.assertIn("main", push["branches"])
        self.assertNotIn("paths", push)
        self.assertNotIn("paths-ignore", push)
        submit = workflow["jobs"]["submit-main-graph"]
        self.assertIn("github.event_name == 'push'", submit["if"])
        self.assertIn("github.event_name == 'workflow_dispatch'", submit["if"])
        self.assertIn("github.ref == 'refs/heads/main'", submit["if"])
        self.assertEqual(submit["permissions"]["contents"], "write")
        self.assertIn("generate-and-submit", submit["steps"][-1]["with"]["dependency-graph"])

    def test_dependency_review_uses_strict_gate_without_advisory_allowlist(self):
        workflow = load_workflow(WORKFLOW_DIR / "dependency-review.yml")
        steps = [step for _, step in iter_steps(workflow)
                 if str(step.get("uses", "")).startswith("actions/dependency-review-action@")]
        self.assertEqual(len(steps), 1)
        configured = steps[0]["with"]
        self.assertEqual(configured["fail-on-severity"], "high")
        self.assertNotIn("allow-ghsas", configured)
        self.assertNotIn("allow-labels", configured)
        self.assertNotIn("allow-licenses", configured)
        self.assertNotIn("fail-on-scope", configured)
        self.assertNotIn("warn-only", configured)


class AllWorkflowsTest(unittest.TestCase):
    def test_all_actions_are_pinned_to_commit_sha(self):
        failures = []
        for path in sorted(WORKFLOW_DIR.glob("*.yml")):
            workflow = load_workflow(path)
            for job_id, step in iter_steps(workflow):
                uses = str(step.get("uses", ""))
                if not uses or uses.startswith("./") or uses.startswith("docker://"):
                    continue
                if not SHA_PINNED_ACTION.match(uses):
                    failures.append(f"{path.name}:{job_id}: {uses}")
        self.assertEqual(failures, [], "Actions ohne vollständigen SHA-Pin gefunden")

    def test_workflows_parse_as_mapping(self):
        for path in sorted(WORKFLOW_DIR.glob("*.yml")):
            with self.subTest(workflow=path.name):
                workflow = load_workflow(path)
                self.assertIsInstance(workflow, dict)
                self.assertIn("jobs", workflow)
                self.assertTrue(workflow["jobs"])


if __name__ == "__main__":
    unittest.main()
