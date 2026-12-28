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
| `activity_types` | User-selected sport for each saved activity | Versioned activity key contract: legacy `band:<startMs>` / `gps:<startMs>`, or compact provenance key `band:v2:<startMs>:<20-char token>`. |
| `activity_hidden` | User-hidden activities | Same versioned activity key contract. |
| `activity_saved` | Saved activity snapshots | Same versioned activity key contract and existing validated string payloads. |
| `activity_places_v2` | Optional cached place labels associated with an activity | Same versioned activity key contract; values remain subject to the archive's normal size and checksum validation. |
| `activity_groups`, `analysis_groups`, `device_groups` | User-facing section expanded/collapsed state | Bounded preference keys; these stores contain presentation state only. Activity fold keys use the compact activity key so every derived key stays within 64 characters. |
| `activity_multi_profile` | Selected metric series in an activity chart | Per-activity `StringSet` under the versioned activity key; set values are sorted in the archive and restored to the same activity key. |
| `position_tracking` | Whether to record GPS during a band activity | Only `enabled` is portable. `active_session` and background-permission prompt state remain device-local and are preserved on the current device during settings-only restore. |
| `sport_recognition` | Whether learning is enabled | Only `learning_enabled` is portable. Runtime/session keys are excluded. |
| `daily_backup` | Daily local backup enabled state, destination URI, local time, retention mode and count | These user choices are portable. Persisted SAF grants and managed/pending document URIs, run status, and schedule timestamps are device-local and excluded; after restore, scheduling resumes only if the destination grant is still valid. |

## Activity key contract (G8.8-A)

Activity-bound preferences use a versioned, bounded key contract (`de.pulselibre.activities.ActivityKeys`):

- **v1 legacy:** `band:<startMs>` for sessions without provenance and for forward-only lookup of pre-G8.3 settings; `gps:<startMs>` for phone-only tracks. Both remain portable.
- **v2 compact provenance:** `band:v2:<startMs>:<token>` where `<token>` is the unpadded base64url encoding of the first 120 bits (15 bytes) of SHA-256 over a domain-separated, length-prefixed tuple of version, start time, source device id and source record id. The token is 20 characters, so the key is at most 45 characters and derived fold keys (`activity_elevation_` prefix) stay within the existing 64-character limit.
- Two activities with the same start time on different devices or from different FIT source records receive different keys; the raw device id and SHA-256 are not exposed in preference keys. Legacy keys remain valid fallback aliases.
- The pre-v2 raw key `band:<startMs>:<sourceDeviceId>:<sourceRecordId>` is **not** a portable backup key. Before export, `ActivityKeys.migrateLegacyPreferences` rewrites existing local raw keys in `activity_types`, `activity_hidden`, `activity_saved`, `activity_places_v2`, `activity_multi_profile` and the derived fold keys in `activity_groups` to the canonical v2 key without changing values (an already existing canonical value wins). The migration is idempotent and also runs when the activities view is opened; the learned Sport Intelligence model rewrites stored example keys on load/restore.
- Backup parsing accepts exactly the three portable forms above per activity store and still rejects raw, oversized, malformed, wrong-version or manipulated keys before any restore begins.

## File-backed learning data

The learned Sport Intelligence model is stored outside SharedPreferences under `noBackupFilesDir`. Version 19 includes it as `sport_model.jsonl`, with model version, byte count, SHA-256, strict decoder validation, and a 4 MiB limit. A backup with no learned model contains an explicit empty marker. Restore stages and validates the model before replacing the file and updates the in-process learner cache. Older backups leave the current model untouched.

## Private profile image

The optional 512×512 WebP avatar is stored at `filesDir/profile_avatar.webp`. Version 20 contains `profile_avatar.jsonl` with a SHA-256 checked base64 payload and an explicit empty marker; image dimensions, MIME type and the existing 2 MiB size bound are validated before restore. An empty marker removes the current avatar, while v1–v19 backups leave it unchanged. The restore confirmation reports replacement, removal, or preservation. The durable restore snapshot includes the current avatar, so both a failed restore and interrupted-process recovery restore the prior image.

## Deliberately local state

The source inventory test classifies every SharedPreferences store as portable or local-only. Local-only stores include BLE and sync attempt gates, recorder/session state, band activity state, SAF/device grants, diagnostic traces, maintenance flags, test-laboratory controls, and worker diagnostics. `spo2_device_validation_recorded` is also excluded because device validation does not transfer with a profile. No generic SharedPreferences dump is used.

## Inventory maintenance

`AppSettingsBackupInventoryTest` scans production Kotlin sources for every `getSharedPreferences` store and fails unless each discovered store appears in either the portable set or the local-only classification. `AppSettingsBackupTest` covers representative portable keys, exclusion of the device-validation gate and runtime/session values, string-set round trips, legacy retention, and Sport Intelligence model restore/rollback. `DatabaseBackupTest.avatarSurvivesVersion20BackupRestoreAndEmptyMarkerRemovesIt` covers avatar round trip, explicit removal, and rollback; `version19BackupHasNoAvatarAndLeavesCurrentAvatarUntouched` covers compatibility. The same test class covers archive integration, older versions, and restore validation.

When a new preference is introduced, add its portable key rule or local-only rationale, update this matrix, and extend the round-trip coverage before merging.
