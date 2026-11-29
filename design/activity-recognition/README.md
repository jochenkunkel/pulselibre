# PulsLibre · Sport Intelligence 2.1

Status: integration candidate, isolated from the Android production code. No change to the active test build, database, BLE or GPS capture. Do not merge before the owner's ongoing test acceptance.

This is a dependency-free Java 21 standalone module callable directly from Kotlin. The default self-test build generates Java 21 class files (major 65). The Android integration must retain compatibility with the current application targets (Java 17 class files, major 61) until the separate application-wide bytecode experiment has been accepted. The core source intentionally supports both. It uses a transparent rules + personal nearest-neighbour approach, not a cloud service or a fake calibrated probability. The official FIT sport IDs (profile 21.222.0) are supported as an identity catalog; sub_sport is intentionally deferred.

## Flow

```mermaid
flowchart TD
    A[Activity completed or imported] --> B[Resolve source and quality]
    B --> C{Manual sport set?}
    C -->|yes| D[Keep manual sport]
    C -->|no| E{Valid explicit FIT sport?}
    E -->|yes| F[Keep device sport]
    E -->|no| G[Extract masked features from aligned windows]
    G --> P[Soft movement-family evidence]
    P --> Q[Adaptive neighbours + temporal DTW]
    P --> R[Bounded tree ensemble]
    Q --> H[Evidence-gated candidate ranking]
    R --> H
    H --> I{Usable matching candidates?}
    I -->|yes| J[Show up to three suggestions]
    I -->|no| K[Unknown]
    J --> L[User selects or confirms]
    K --> L
    L --> M[Store manual sport]
    M --> N[Replace labelled example and atomically persist]
    N --> H
```

## Files

- SportRecognition.java: catalog, per-ID eligibility policy, rule suggestions, V1 baseline, V2 entry point, confirm/relabel/delete/reset, bounded model persistence.
- SportIntelligence.java: soft family mapping, adaptive masked neighbour distances, balanced signal-group weighting, local subprofiles, multi-resolution DTW, cached randomized balanced decision-tree ensemble, hybrid ranking and comparison modes.
- SportFeatureExtractor.java: activity windows to sparse feature vector. Uses actual interval coverage; speed quantiles are time weighted, step increments are summed only over observed coverage. Missing values stay missing. V2.1 adds per-feature coverage and 16-bin fine profiles (91 possible feature slots: 19 summaries and 72 temporal values).
- SportRecognitionSelfTest.java: synthetic regression checks.
- RunSelfTest.java: standalone compiler/test harness; run from repository root with JDK 21+ using `java design/activity-recognition/RunSelfTest.java design/activity-recognition 21` (default target 21) and repeat with target `17` for Android compatibility. It checks each generated class-file major version and compiles in a temporary directory, not an Android build.

## Verification (JDK 21)

Both standalone targets were compiled and executed on OpenJDK 21.0.13.1:

| Target | Class-file major | Checks |
|---|---:|---:|
| 21 | 65 | 397 passed |
| 17 compatibility | 61 | 397 passed |

The target 17 run used source/target 17 on JDK 21, not a separate JDK 17 runtime; the Android build and real-device validation remain pending. The local compiler lacks the release-17 platform signature archive, so the compatibility test does not assert an API-level restriction. Core code uses no Java 21-only APIs.

Expanded coverage includes every FIT sport ID and policy, explicit/manual precedence, ambiguous candidate ranking, missing/invalid/zero values, gap handling, bounded training memory, immutable input snapshots, duplicate restore rejection, persistence and relabel/delete/reset. No measured real-world classification accuracy is claimed.

V2.1 adds tests for single-signal abstention, low coverage, explicit ambiguity, cache invalidation, rare-class retention, low-quality eviction, multiple local sport profiles, fine vs coarse bins, missing fine bins and V3 persistence. Illustrative local 512-reference JDK 21 runs were roughly 6–7 ms cold and 5–7 ms warm (simple synthetic profiles, not a device/forest stress benchmark); no speedup, Android latency or battery improvement is claimed.

### Synthetic whole-session comparison

Each scenario uses 20 held-out generated sessions, separate from its training sessions. The temporal scenario intentionally holds summary values constant and reverses the order of the heart-rate bins. This establishes algorithm behaviour, not performance on real CIRQA or sports data.

| Method | Distinct summaries | Identical summaries, different time order |
|---|---:|---:|
| V1 baseline | 20/20 | 10/20 |
| Adaptive neighbours | 20/20 | 10/20 |
| Adaptive + DTW | 20/20 | 20/20 |
| Forest experiment (distance-gated) | 20/20 | 0/20 (abstained) |
| Hybrid | 20/20 | 20/20 |

The forest has no useful split on identical summary features; it abstains. Hybrid uses the temporal evidence instead. This is deliberately constructed evidence for temporal matching, not proof that V2 improves real-world accuracy. Baseline includes built-in rules; comparison modes in this fixture receive no rule candidates.

## Integration contract

1. Keep the existing source priority: manual override > valid explicitly recorded FIT sport > suggestions > unknown. Preserve unknown raw FIT numeric IDs. Technical 254/255 are not selectable sports. A generic code is not a specific sport. A valid FIT label is a device classification, never a sensor verification.
2. Adapter: use existing ActivityCatalog, PositionTrackStore, TrackSpeeds and canonical FIT/observations query. Build non-overlapping time windows in elapsed seconds, align source timestamps, use actual coverage, deduplicate FIT/live measurements, discard invalid/sentinel/status values. Do not invent a zero for missing samples. Distinguish valid zero steps from missing step intervals. For a cumulative step counter, calculate validated increments before calling extractor; never sum snapshots. Use filtered ascent from #809; only use cadence/respiration/energy/motion if their units, source and semantics are verified. Do not require optional FIT raw field persistence. No additional sampling or network access.
3. Extract using SportFeatureExtractor.extract(durationSeconds, restingHrOrNull, windows) outside the UI thread. Call Learner.match(opaqueKey, manualSportIdOrNull, fitSportIdOrNull, vector). Display candidate source and localized reason; for Result.Decision.AMBIGUOUS show multiple options with no visually preferred winner. Do not show score as probability or silently assign it. Cache by activity identity + feature/model version, invalidate on new data, correction, deletion, restore.
4. On explicit confirmation only: persist manual assignment in existing store; call confirm(stableOpaqueKey, sportId, vector). Correcting the type replaces that example. Never feed predictions back as training labels. When deleting an activity remove the associated example. On phone-track-to-band merge remap the stable identity without duplicating training evidence; use existing ActivityCatalog identity rules. Preserve old manual labels when migrating from seven types.
5. Save/load using app-private storage (prefer context.noBackupFilesDir unless owner explicitly opts into model backup). This is sensitive derived health information: do not log vectors/keys, upload, share, or put in crash reports. Store only opaque activity keys, no raw coordinate trace or raw samples. Serialize IO on a worker and use atomic replacement. Offer a learning setting and a separate clear-model action; disabling learning stops updates and ignores personal suggestions. Deleting a model must not delete activities. Rebuild from explicitly confirmed labels if needed. Handle corrupt/unsupported models without silently overwriting a good in-memory model. Model capped at 512 examples; no persistent DB migration required for the prototype. Integration must use stable opaque keys, not personally identifying names or raw position/timestamp strings.
6. UI: suggestions (up to 3, if evidence), five most-used sports from actual effective activity classifications (descending count; localized label as tie breaker), complete localized alphabetical list with search and icons. No duplicate section entries if desired but all types remain discoverable; manual choices always win. Keep weekly grouping and miniature route from ticket.

## Model

- A sparse feature vector represents valid coverage only. Minimum 3 summary features, movement evidence and 2 observed signal groups (GPS/kinematic, movement rhythm, cardio); context (duration, energy, derived step length) does not count. Compared examples must share at least 3 reliable summary features, movement and 2 shared groups and at least half of the larger summary vector. Within-group normalization prevents many GPS-derived features from overwhelming other channels. This is a conservative modality proxy, NOT proof of physically independent sensors. The data adapter must exclude inferred/derived signals such as steps estimated from GPS speed when counting a second source.
- Feature reliability is observed coverage in [0,1]; legacy/direct input defaults to .8, explicitly not measured coverage. Values below .5 cannot contribute to shared evidence; below .7 cannot train forest splits/relevance. Coverage scales group weights, reference-quality penalty and memory eviction. Coverage is not medical sensor accuracy; validate sensor quality before constructing windows.
- Rule candidates: walking/running from compatible speed and step rate, hiking from walking + reliable ascent, cycling from speed + cadence + low steps. Overlapping candidates are intentional. No stationary pulse-only cycling rule. All thresholds are provisional engineering hypotheses, not Garmin or medically validated thresholds.
- Personalized matching: at least 3 distinct confirmed examples per class; compare coherent local neighbourhoods around up to three nearest anchors, rather than mixing incompatible styles. Require three references, each within the anchor's provisional distance limit. Adaptive feature relevance uses quality-gated, class-balanced comparison evidence; small classes use prior weights. Current cutoffs are starting hypotheses. Confirming a new example changes future matching immediately. Never self-match or silently classify.
- Temporal matching: 8 and 16 normalized bins per speed, HR and step-rate channel. Minimum 60% observed interval coverage per bin; no interpolation across gaps; finer series requires sufficiently fine actual windows. Compare complete channels/resolutions only via constrained DTW (warp at most 12.5%); coexistence blends coarse/fine 40/60 within a channel so it is not counted twice. If unavailable fall back to summary distance. Summary/temporal blend: 72/28. Separate summary-distance ceiling prevents temporal similarity from rescuing an extreme summary outlier.
- Movement families are soft evidence, not a hard filter: foot, wheel, stationary, water, snow, field, other. Indoor cycling and similar overlaps must remain possible. A matching family can add a small ranking bonus; no family alone assigns a sport.
- Experimental forest: 12 deterministic depth-3 randomized decision trees, balanced bootstrap of six samples per eligible class, minimum six confirmed samples per class and at least two classes. Only features present and sufficiently covered in all sampled rows and query may split. Gini impurity; no imputation. Votes are not probabilities. They can contribute at most 0.08 score to a candidate already supported by the neighbourhood gate. Never introduce a forest-only sport. Prepared per-class weights reference group and trees are cached in bounded memory (8 exclusion identities, 8 feature masks each); confirmations, corrections, deletion, reset and restore invalidate caches. Compute outside UI thread.
- Model format V3 reads V1/V2 examples that satisfy stricter evidence gates; low-evidence legacy training examples are dropped from the derived learner, not from the activity history or manual assignments. Legacy coverage uses the conservative default, absent fine channels stay absent. V3 writes feature coverage and fine bins; bounded 512 references and 4 MiB file. Memory eviction selects the largest class, lowest coverage first and oldest as tie-break, protecting rare classes. No raw sample persistence. Disabling learning or model reset must be wired in UI by GUI agent.
- Explicit uncertainty: result decision is ASSIGNED, SUGGESTED, AMBIGUOUS or UNKNOWN. Top-two score margin <= .08 yields AMBIGUOUS; scores are not probabilities and the margin is provisional. No silent classification or training.
- Rule/learn candidates remain advisory. Most sports are learn-only; high ambiguity or sensitive categories use explicit FIT/manual assignment only. Catalog integration does not imply universal automatic recognition. Unknown/missing/sparse coverage needs a manual fallback. No opaque model scores presented as probabilities.
- Score, feature scales and coverage thresholds are versioned; evaluate against device-specific data before tuning. Model persists bounded examples rather than raw streams. On feature semantics changes increment version and rebuild from labelled activities.

## Scientific verification and release

Use Garmin Move IQ as a product benchmark (recognizes a limited set of common movements, not all FIT sports). PAMAP2 (UCI, 18 activities, IMUs + HR) is useful for experimental evaluation, not direct validation of CIRQA. Do not claim accelerometer, cycling cadence or other sensors are supported until verified. Compare rules-only with rules + personal model on held-out whole sessions, not windows of the same sessions; separate training and validation, test chronological holdout, class precision/recall, rejection rate and false predictions with missing data. Report per-class coverage and limitations. No real user data in git/CI.

Sources:
- https://github.com/garmin/fit-java-sdk/blob/main/src/main/java/com/garmin/fit/Sport.java
- https://support.garmin.com/en-ZA/?faq=zgFpy8MShkArqAxCug5wC6
- https://archive.ics.uci.edu/dataset/231/pamap2%2Bphysical%2Bactivity%2Bmonitoring
- https://www.nature.com/articles/s41746-026-02694-3

Prototype checks do not replace Android integration and regular CI. No full local emulator CI required. Keep this isolated until tests currently in progress are accepted by project owner.
