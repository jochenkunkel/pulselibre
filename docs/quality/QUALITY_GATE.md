# PulseLibre: getrennte Entwicklungs- und Release-Gates

## Soll-Zustand und derzeitige CI-Abdeckung

**GitHub Actions (am 20.12.2026 gegen Workflow und CI-Skript geprüft):** `.github/workflows/android.yml` startet automatisch bei Pull Requests gegen `main` auch für reine Dokumentationsänderungen. Bei Pushes auf `main` schließt `paths-ignore` reine Änderungen unter `docs/**` bzw. mit `.md`/`.mdx`/`.rst`/`.txt` aus. Zusätzlich ist `workflow_dispatch` möglich: `test_scope=QUICK` führt den begrenzten Schnelllauf aus; `test_scope=FULL` fordert auch Lint, Android-Test-APK und Emulator-Instrumentierung an. Der Ausführungsort wird über `run_environment=LOCAL|CLOUD` und die Runner-Konfiguration gesteuert. Eine signierte Update-Debug-APK wird nur bei entsprechend konfigurierten Signing-Secrets bereitgestellt. **Diese Beschreibung belegt keinen konkreten erfolgreichen CI-Lauf**; vor einer Freigabe müssen die tatsächlichen Ergebnisse aller erforderlichen Gates geprüft werden. Siehe auch [Docs-only-CI-Regel](ci/DOCS_ONLY_CI_POLICY.md) und [Hybrid-CI](ci/HYBRID_CI.md).

## Normal development gate (PR / main)
- QUICK: Python regression tests, JVM unit tests, debug and R8 release builds, APK/signing diagnostics.
- The agent explicitly authorized to integrate follows the current AGENTS.md role and review requirements; required QUICK and applicable dependency checks must pass.
- No routine lint, instrumentation APK or emulator gate on each PR/commit.

## FULL verification (nightly / risk-based / release)
- Nightly 02:17 UTC: lint, androidTest APK, API-35 emulator instrumentation plus QUICK phases.
- Before release: successful FULL on exact release commit, validated signing certificate continuity and APK metadata.
- For demonstrably high-risk changes: document risk-based validation and meet specific acceptance criteria; no blanket FULL merge gate. Separate owner/safety gates remain binding.
- No phone installation solely on the basis of a QUICK run; preserve device lease, backup and signing protections.
- Inspect actual CI results; skipped or absent jobs are never reported as successful.

## Hardware-independent fault scenarios to add
- Permission grant/deny/revoke; Bluetooth disabled mid-scan
- Scan callback error and empty results
- Duplicate advertisement, missing device name, varying RSSI
- Connection failure, disconnect, GATT discovery error
- Android lifecycle and background transitions
- Notification bytes malformed/empty/large, device protocol framing
- Data minimization, local persistence failures, schema migrations
- No unintended pairing/unpairing and no loss of data in other apps

## Limitations
An emulator does not emulate a Garmin CIRQA radio or proprietary protocol. Passing CI does not prove CIRQA compatibility. Do not describe the prototype as release-ready until actual CI results have been inspected and required simulated failure tests are implemented.
