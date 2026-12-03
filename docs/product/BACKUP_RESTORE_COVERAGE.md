# Backup and restore coverage

Backups use the versioned archive and per-entry manifest checksums implemented by `DatabaseBackup`. User preferences are written to `app_settings.jsonl`; portable values use explicit store/key rules in `AppSettingsBackup`. Restoring a version 12–18 archive replaces only the legacy preference stores it contains and leaves newer preferences in place. Version 19 adds the versioned Sport Intelligence model entry. Version 20 adds the optional private profile avatar. An invalid archive is rejected before the restore journal begins; an apply failure is rolled back from the journal snapshot, including the avatar.

## Persistent preference inventory

| Store | Persisted user data | Backup and restore behavior |
| --- | --- | --- |
| `local_personal_profile` | Profile name, gender, birth date and legacy age fields, height, weight, step/sleep goals, wrist, units, resting heart rate, note; SpO₂ display thresholds; raw/FIT/rollup/sleep/diagnostic retention; FIT parser-field and original-file choices; place-name lookup switch | Exact portable keys plus the five aggregation tier `enabled`/`days` pairs are exported. The device validation record is excluded. |
| `app_appearance` | Theme and language | Exact keys; restored values are applied by the existing appearance/language lifecycle. |
| `activity_detection` | Step-rate thresholds, window, background activity detection | Exact keys; restored to the existing settings store. |
| `recording_settings` | Automatic recording on app launch | Exact key; transient recorder state is excluded. |
| `dashboard_display` | Overview tile order, visibility and favourites | `layout_v1` string. |
| `history_charts` | History tile layout and per-metric expanded state | `history_layout_v1` and `expanded_*` keys. |
| `activity_types` | User-selected sport for each saved activity | `band:<id>` / `gps:<id>` keys. |
| `activity_hidden` | User-hidden activities | `band:<id>` / `gps:<id>` keys. |
| `activity_saved` | Saved activity snapshots | `band:<id>` / `gps:<id>` keys and existing validated string payloads. |
| `activity_places_v2` | Optional cached place labels associated with an activity | `band:<id>` / `gps:<id>` keys; values remain subject to the archive's normal size and checksum validation. |
| `activity_groups`, `analysis_groups`, `device_groups` | User-facing section expanded/collapsed state | Bounded preference keys; these stores contain presentation state only. |
| `activity_multi_profile` | Selected metric series in an activity chart | Per-activity `StringSet`; set values are sorted in the archive and restored to the same activity key. |
| `position_tracking` | Whether to record GPS during a band activity | Only `enabled` is portable. `active_session` and background-permission prompt state remain device-local and are preserved on the current device during settings-only restore. |
| `sport_recognition` | Whether learning is enabled | Only `learning_enabled` is portable. Runtime/session keys are excluded. |
| `daily_backup` | Daily local backup enabled state, destination URI, local time, retention mode and count | These user choices are portable. Persisted SAF grants and managed/pending document URIs, run status, and schedule timestamps are device-local and excluded; after restore, scheduling resumes only if the destination grant is still valid. |

## File-backed learning data

The learned Sport Intelligence model is stored outside SharedPreferences under `noBackupFilesDir`. Version 19 includes it as `sport_model.jsonl`, with model version, byte count, SHA-256, strict decoder validation, and a 4 MiB limit. A backup with no learned model contains an explicit empty marker. Restore stages and validates the model before replacing the file and updates the in-process learner cache. Older backups leave the current model untouched.

## Private profile image

The optional 512×512 WebP avatar is stored at `filesDir/profile_avatar.webp`. Version 20 contains `profile_avatar.jsonl` with a SHA-256 checked base64 payload and an explicit empty marker; image dimensions, MIME type and the existing 2 MiB size bound are validated before restore. An empty marker removes the current avatar, while v1–v19 backups leave it unchanged. The restore confirmation reports replacement, removal, or preservation. The durable restore snapshot includes the current avatar, so both a failed restore and interrupted-process recovery restore the prior image.

## Deliberately local state

The source inventory test classifies every SharedPreferences store as portable or local-only. Local-only stores include BLE and sync attempt gates, recorder/session state, band activity state, SAF/device grants, diagnostic traces, maintenance flags, test-laboratory controls, and worker diagnostics. `spo2_device_validation_recorded` is also excluded because device validation does not transfer with a profile. No generic SharedPreferences dump is used.

## Inventory maintenance

`AppSettingsBackupInventoryTest` scans production Kotlin sources for every `getSharedPreferences` store and fails unless each discovered store appears in either the portable set or the local-only classification. `AppSettingsBackupTest` covers representative portable keys, exclusion of the device-validation gate and runtime/session values, string-set round trips, legacy retention, and Sport Intelligence model restore/rollback. `DatabaseBackupTest.avatarSurvivesVersion20BackupRestoreAndEmptyMarkerRemovesIt` covers avatar round trip, explicit removal, and rollback; `version19BackupHasNoAvatarAndLeavesCurrentAvatarUntouched` covers compatibility. The same test class covers archive integration, older versions, and restore validation.

When a new preference is introduced, add its portable key rule or local-only rationale, update this matrix, and extend the round-trip coverage before merging.
