# CI für reine Dokumentationsänderungen (Stand 20.12.2026)

Die frühere Regel vom 21.11.2026 ist durch die tatsächlichen Workflow-Trigger überholt. Die nachfolgenden Regeln wurden am 20.12.2026 gegen `.github/workflows/android.yml`, `dependency-review.yml` und `gradle-dependency-submission.yml` geprüft.

| Ereignis | Android CI | Dependency Review | Gradle Dependency Submission |
|---|---|---|---|
| Pull Request nach main, auch docs-only | QUICK | ja | PR-Graph |
| Push nach main, ausschließlich ignorierte Doku-Dateien | kein automatischer Lauf | kein Push-Trigger | kein automatischer Lauf |
| Push nach main, mindestens eine nicht ignorierte Datei | QUICK | kein Push-Trigger | Main-Graph |
| Nächtlicher Android-Lauf / manueller Dispatch | FULL nachts, Umfang bei Dispatch wählbar | — | eigener Dispatch möglich |

Bei Pushes verwenden die Android- und Gradle-Dependency-Submission-Workflows `paths-ignore` für `docs/**`, `**/*.md`, `**/*.mdx`, `**/*.rst`, `**/*.txt`. Pull Requests nach main enthalten dagegen keine solchen Filter: erforderliche Checks auch bei reinen Dokumentationsänderungen nicht umgehen. Die Tabelle beschreibt Trigger, nicht das Ergebnis eines konkreten CI-Laufs.

Lokale Android-Builds oder Emulatorläufe sind für reine Dokumentation nicht pauschal nötig; Link-/Formatprüfung und Dokumentationsreview genügen lokal. Normale erforderliche PR-Checks und Branch-Protection bleiben verbindlich. FULL bleibt vor Release auf dem exakten Release-Commit verpflichtend, nicht pauschal vor Merge. Siehe [CI-Regel](../../ci/FAST_FULL_POLICY.md).

Historische Validierungsbefunde zur früheren Docs-only-Filterregel bleiben in der Git-Historie erhalten. Diese Aktualisierung ändert keine Workflows und deaktiviert keine Pflichtchecks.
