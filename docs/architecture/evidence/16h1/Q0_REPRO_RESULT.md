# Welle 16H.1 Q0 – unveränderte 16G-Reviewtest-Reproduktion

- Referenzstand: `59ab32b1703377c5c488f4c90962aefe63eb313d` (16F-Main vor #1414), Test-only-Branch
  `server/w16h1-q0-repro` @ `ca054183d0be6e3ebe1c28faf374bf3cf1a744ee` (nicht für Merge bestimmt).
- Datei: `L3Wave16gReviewInstrumentedTest.kt` byteidentisch, SHA-256
  `81b0f1c5ef21a1ca4b0edee4d96e2b9dc6685fe17e5139a6e668702a1c23f0cb` (siehe `SHA256SUMS`).
- Targeted API-35-Lauf: Workflow-Run `51999619816` (QUICK, `run_environment=CLOUD`,
  `instrumentation_class=de.pulselibre.L3Wave16gReviewInstrumentedTest`), Head `ca054183`.
- Ergebnis-XML: `13 Tests / 4 Failures / 0 Errors / 0 Skipped` (9 PASS / 4 FAIL).
- Bekannte 4 FAILs:
  1. `bUncertainRollbackMustNotClassifyIndexedRecordAsConfirmedNotPersisted` (P1-16G-1, in 16H.1 Q1 zu beheben)
  2. `v2QuarantineSessionMustNotOpenAdapterOrDelegateResources` (P2-16G-2, nicht Teil 16H.1)
  3. `v3DelegateExceptionAfterQuiescenceCallbackMustBeTerminal` (P2-16G-3, nicht Teil 16H.1)
  4. `v4QuiescenceStateMustNotBeCompletedBeforeReleaseFinishes` (P2-16G-4, nicht Teil 16H.1)
- Die drei Lifecycle-FAILs bleiben für 16H.1 bekannte, außerhalb des Auftrags liegende Bestandsfehler; sie werden
  nicht behoben und nicht als neue Fehler gezählt. Kein Datenverlust wird als bestätigt behauptet.
