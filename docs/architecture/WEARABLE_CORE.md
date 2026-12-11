# Wearable communication boundary

`wearable-core` is the Android-free home for wearable identities, profiles, capabilities, typed observations, lifecycle plans, session/event contracts, adapter selection, and process-wide exclusive session ownership. Android services and screens should depend on these contracts instead of device protocol details.

The app currently registers one adapter, `cirqa-garmin-ml`. It translates the existing CIRQA/Garmin realtime GATT implementation into neutral observation and activity events. Its profile advertises only the live metrics, activity detection, and activity control operations that are connected to the active recording session. Historical downloads and device metadata still use their existing bounded flows; the core contract exposes those operations so they can be migrated later, but the CIRQA adapter does not claim to implement them yet.

The current CIRQA matcher uses the app's explicit `cirqa-primary` identity because this flow already resolves the paired CIRQA band. It is not a general BLE discovery classifier. A new band requires its own adapter, verified identification strategy, protocol implementation, and tests. No compatibility with an untested band is implied.

## Ownership and retrieval

`WearableSessionCoordinator` is process-local and permits only one current owner. The existing CIRQA gate delegates to it so older diagnostics and probes continue to participate in the same exclusion policy. This is not a cross-process lock.

`WearableRetrievalPlanner` is pure Kotlin. It preserves current precedence: a sync resume or live full recording keeps ownership with its existing flow; visible overview selects realtime; otherwise the visible app or enabled background detection selects activity watch; all other states stop collection. Android components remain responsible for lifecycle, permissions, foreground service, persistence, reconnect timing, and user-facing status.

## Current migration boundary

`CirqaContinuousRecordingService` now creates its realtime link via the adapter registry. A compatibility bridge keeps the existing recorder log schema, watchdog, and recorder test seam intact while the service storage API still uses CIRQA's typed reading model. The CIRQA GATT state machine, diagnostic probes, metadata reader, RFCOMM preparation, and historical FIT storage/import have not all moved into separate Android transport/protocol modules yet. Continue that work in small, independently reviewed steps; keep protocol code and Android Bluetooth APIs out of `wearable-core`.
