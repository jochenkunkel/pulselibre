# PulseLibre · Sport Intelligence 2.3

Status (2026-12-01): The standalone design/test harness is retained under `design/activity-recognition/`, while copies of the recognition classes are already present in the Android app source tree. `SportRecognizer.kt` imports and uses the app-side `SportRecognition` and feature adapters; `ActivitiesView.kt` invokes `SportRecognizer`. Thus the previous claim that this module is isolated from Android production code is outdated. The standalone harness remains useful for independent regression tests. This documentation correction does not establish release approval or device-test acceptance.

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
- PhoneGpsContext.java: V2.2 separates phone placement/trajectory from athlete motion, computes ten additional context slots (101 total); no coordinates in the learner.
- BandStepPatterns.java: V2.3 band counter-increment adapter and twelve additional step-pattern features (113 possible feature slots total), independent of phone placement.
- SportRecognitionSelfTest.java: synthetic regression checks.
- RunSelfTest.java: standalone compiler/test harness; run from repository root with JDK 21+ using `java design/activity-recognition/RunSelfTest.java design/activity-recognition 21` (default target 21) and repeat with target `17` for Android compatibility. It checks each generated class-file major version and compiles in a temporary directory, not an Android build.

## Verification (JDK 21)

Both standalone targets were compiled and executed on OpenJDK 21.0.13.1:

| Target | Class-file major | Checks |
|---|---:|---:|
| 21 | 65 | 613 passed |
| 17 compatibility | 61 | 613 passed |

The target 17 run used source/target 17 on JDK 21, not a separate JDK 17 runtime; the Android build and real-device validation remain pending. The local compiler lacks the release-17 platform signature archive, so the compatibility test does not assert an API-level restriction. Core code uses no Java 21-only APIs.

Expanded coverage includes every FIT sport ID and policy, explicit/manual precedence, ambiguous candidate ranking, missing/invalid/zero values, gap handling, bounded training memory, immutable input snapshots, duplicate restore rejection, persistence and relabel/delete/reset. No measured real-world classification accuracy is claimed.

V2.1 added tests for single-signal abstention, low coverage, explicit ambiguity, cache invalidation, rare-class retention, low-quality eviction, multiple local sport profiles, fine vs coarse bins, missing fine bins and V3 persistence. V2.2 additionally checks phone context for all 83 IDs, stationary/slow/mobile/confined phone trajectories, missing GPS, accuracy, temporal band/phone alignment, placement masking, multiple indistinguishable court sports, learned profiles and V4 persistence. Timings are printed by the harness for illustrative synthetic profiles only; no CPU speedup, Android latency or battery improvement is claimed.

V2.3 tests counter resets, interval gaps, genuine zero increments, low-resolution masking, all 83 step-expectation categories, compatibility of older examples and V5 persistence.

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

V2.3 additionally uses three synthetic, parked-phone activity patterns with the same average step rate (80/min), same coarse/fine-bin mean and same HR. Only within-bin step rhythm differs. Baseline matches 1/3 labels, V2.3 matches 3/3 template labels. The held-out keys are separate but the feature templates are deliberately identical to their training patterns: this is a mechanism test, not an estimate of generalization or a claim that these are real tennis/basketball/football signatures.

## Integration contract

1. Keep the existing source priority: manual override > valid explicitly recorded FIT sport > suggestions > unknown. Preserve unknown raw FIT numeric IDs. Technical 254/255 are not selectable sports. A generic code is not a specific sport. A valid FIT label is a device classification, never a sensor verification.
2. Adapter: use existing ActivityCatalog, PositionTrackStore, TrackSpeeds and canonical FIT/observations query. Build non-overlapping time windows in elapsed seconds, align source timestamps, use actual coverage, deduplicate FIT/live measurements, discard invalid/sentinel/status values. Do not invent a zero for missing samples. Distinguish valid zero steps from missing step intervals. For a cumulative step counter, calculate validated increments before calling extractor; never sum snapshots. Use filtered ascent from #809 only from verified athlete sources; only use cadence/respiration/energy/motion if their units, source and semantics are verified. **Never pass phone-derived speed, ascent, distance or motion as band/athlete data without establishing the source and relationship.** Do not require optional FIT raw field persistence. No additional sampling or network access.
3. Extract using PhoneGpsContext.extract(durationSeconds, restingHrOrNull, athleteWindows, phoneFixes, placement) outside the UI thread. Source-aware athlete windows must contain only verified athlete/band measurements; the phone track is separate. Use Placement.UNKNOWN unless independently confirmed carried/left-aside (e.g. an optional user indication); BLE connection or stationary GPS alone does not establish placement. No phone fix is a wearable fix. Existing SportFeatureExtractor.extract is still available for athlete-only inputs. Call Learner.match(opaqueKey, manualSportIdOrNull, fitSportIdOrNull, vector). Display candidate source and localized reason; for Result.Decision.AMBIGUOUS show multiple options with no visually preferred winner. Do not show score as probability or silently assign it. Cache by activity identity + feature/model version, invalidate on new data, correction, deletion, restore.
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
- Model format V5 reads V1–V4 examples that satisfy stricter evidence gates; low-evidence V1/V2 training examples are dropped from the derived learner, not from activity history or manual assignments. Legacy coverage uses the conservative default, absent phone context/fine channels/new step features stay absent. V5 writes feature coverage, fine bins, phone and step summaries; bounded 512 references and 4 MiB file. Optional new features do not count against core shared-feature coverage, so older examples can still match. Memory eviction selects the largest class, lowest coverage first and oldest as tie-break, protecting rare classes. No raw sample persistence. Disabling learning or model reset must be wired in UI by GUI agent.
- Explicit uncertainty: result decision is ASSIGNED, SUGGESTED, AMBIGUOUS or UNKNOWN. Top-two score margin <= .08 yields AMBIGUOUS; scores are not probabilities and the margin is provisional. No silent classification or training.

## Phone context (V2.2): sport != phone movement

| Example | Possible phone pattern | Evidence used |
|---|---|---|
| Tennis, basketball, football | Parked at court/pitch or carried within confined area | Band step/cadence/HR, personal labels; stationary phone alone cannot distinguish them |
| Golf, walking, outdoor cycling | Phone moves along route if carried | Band evidence plus phone context; speed only if carrying established |
| Indoor cycling, fitness, HIIT | Parked or stationary carried phone | Band movement/cadence/HR, learned labels; cycling main sport 2 (sub_sport deferred) |
| Any sport with GPS missing/poor | Unavailable | Athlete/band evidence only, no zero placeholders |

All 83 FIT codes have an expectation category (usually carried, often left aside, stationary/left, variable, special). This is not a universal behavioural assumption. Phone context adds a small positive tie-breaking bonus only for already evidence-supported candidates, never creates a candidate or penalizes a sport merely for changed placement. Explicit-only sport policies remain unchanged.

Location inputs: sorted elapsed-time fixes, accuracy <=15 m, segments <=30 s, at least 10 segments and >=50% observed session; these are provisional engineering thresholds. Compute robust phone extent (5th–95th percentile bounding rectangle diagonal), conservative noise-subtracted path, stationary-consistent fraction, path/extent ratio, turns and burst rate only with sufficient fine data (<=5 s, <=5 m reported accuracy). The subtraction is a noise heuristic, not a statistical guarantee of distance. Local projection and thresholds require device validation; do not use for authoritative distance or speed. Align observed band movement with phone intervals; association is not proof that the phone is carried or that the athlete is stationary. Coarse or missing tracks remain missing; no interpolation of gaps. Only independently confirmed carried status enables optional conservative speed evidence where path displacement clearly exceeds reported uncertainty, and never overrides or mixes with available athlete speed series. No inferred athlete distance or step length is produced by the phone adapter.

Phone features are grouped as context, not an independent athlete sensor group; they do not satisfy minimum movement evidence, cannot drive forest splits, and are absent if GPS is inadequate. No raw coordinates retained in model snapshots, no map or network lookup. The GUI adapter must not store a private placement history beyond the existing local activity model or log coordinates.

## Band step dynamics (V2.3)

The device's cumulative day counter keeps moving independently of the phone location. Use its valid increments even with a parked, disconnected or missing phone track; missing delivery of actual band data remains missing. Do not derive increments from GPS or infer a paused athlete from stationary phone GPS.

- Adapter helper BandStepPatterns.increments accepts ordered, valid counter snapshots with a caller-provided epoch boundary for local day/device resets. It emits actual nonnegative differences between adjacent observations in the same epoch, including measured zeros, skips counter decreases, implausible increments (>5 steps/s), reset boundaries and gaps >60 s. It does not fill/redistribute gaps. Adapter must deduplicate and align actual measurement timestamps, never sum cumulative snapshots or synthesize short intervals from a day total. If a counter reset or source change is detected, start a new epoch. Pass only intervals fully inside the activity or correctly aligned by the canonical data adapter.
- Fine dynamics require actual measurement windows <=30 s, at least four valid windows and >=50% session coverage (>=30 s). Use time-weighted P10/P90/IQR, active/zero/high-rate fractions, observed active and high-rate bout starts per minute, median completed active/pause bout lengths, adjacent rate changes and coefficient of variation. Provisional 12/120 steps/min thresholds describe interval rates, not verified foot-strike frequency or true sprint detection. Do not infer dynamics from coarse 60-second buckets, zero from gaps, or bout transitions across gaps; incomplete first/last bouts excluded. Wearable step count can be affected by wrist motion and missed steps; quality must be validated.
- All 83 sport IDs have a broad step-expectation category (step dominant, intermittent, low/optional, variable, explicit/special). Walking/running/hiking, court/field sports and golf, wheeled/swim/rowing sport patterns can be compared and refined locally. No hard classification from the category, no universal sport-specific rate threshold, no negative penalty for unexpected patterns. A tiny positive bonus (<=.015) may reorder already evidence-supported sport candidates. Explicit-only policies do not change.
- The twelve features stay in the movement signal group, with reduced within-group weight; they do not add independent sensor evidence. The matcher learns individual signatures using confirmed activities and supports multiple styles per sport. Similar step rhythms or missing step data remain ambiguous/unknown if other evidence is insufficient.
- Test real sessions with different phone placement and sensor sampling rates, including golf, tennis, basketball, football, cycling and indoor training. Use held-out whole activities and report precision, recall, abstention and confusion by sport. Do not promise to distinguish all sports from step counts alone.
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
