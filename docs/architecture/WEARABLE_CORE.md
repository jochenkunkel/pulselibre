# Wearable communication boundary

`wearable-core` is the Android-free home for wearable identities, profiles, capabilities, typed observations, lifecycle plans, session/event contracts, adapter selection, and process-wide exclusive session ownership. Android services and screens should depend on these contracts instead of device protocol details.

The app currently registers one adapter, `cirqa-garmin-ml`. It translates the existing CIRQA/Garmin realtime GATT implementation into neutral observation and activity events. Its profile advertises only the live metrics, activity detection, and activity control operations that are connected to the active recording session. Historical downloads and device metadata still use their existing bounded flows; the core contract exposes those operations so they can be migrated later, but the CIRQA adapter does not claim to implement them yet.

The current CIRQA matcher uses the app's explicit `cirqa-primary` identity because this flow already resolves the paired CIRQA band. It is not a general BLE discovery classifier. A new band requires its own adapter, verified identification strategy, protocol implementation, and tests. No compatibility with an untested band is implied.

## Retrieval planning

`WearableRetrievalPlanner` is pure Kotlin. It preserves current precedence: a sync resume or live full recording keeps ownership with its existing flow; visible overview selects realtime; otherwise the visible app or enabled background detection selects activity watch; all other states stop collection. Android components remain responsible for lifecycle, permissions, foreground service, persistence, reconnect timing, and user-facing status.

`WearableSessionCoordinator` owns one process-local session at a time. The existing CIRQA gate delegates to it, so current diagnostics, metadata probes, and recorder operations retain their established mutual exclusion. It is not a cross-process lock, and owners must release only after their transport has become quiescent. Core contract tests replay typed measurement, activity, sync progress, completion, and cancellation events through a fake adapter without Android or BLE hardware; `tools/test_wearable_module_boundaries.py` guards the Android-free module boundary.

## Current migration boundary

The app's lifecycle policies delegate their decisions to `WearableRetrievalPlanner`. The continuous recorder resolves the `cirqa-garmin-ml` adapter and receives vendor-neutral measurement/session events through a compatibility bridge, preserving its existing log schema and reconnect/watchdog behavior. Pure Multi-Link realtime decoding, typed-value mapping, and bounded private legacy FIT-file storage live in the Android-free `wearable-cirqa` module, which depends on `wearable-core`. Historical download and bounded metadata refresh now start through the same session API and publish neutral progress, metadata, and completion events; the app retains its pause/retry policy, metadata persistence, and FIT validation/import pipeline. The underlying Android GATT state machine and other diagnostics and RFCOMM preparation remain in app-side adapter components. Keep Android Bluetooth APIs and protocol code out of `wearable-core`.
