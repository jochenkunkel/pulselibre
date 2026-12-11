# wearable-android

Android-specific Bluetooth GATT transport primitives. This module owns `BluetoothGatt`, Android callback compatibility (legacy and API 33+ read/write callbacks), service/characteristic lookup, and connect/disconnect/close operations. It exposes UUID/property based `GattConnection` operations to its callers.

Protocol sequencing, device-specific UUID selection, timeouts, permission decisions, session ownership, data decoding, and persistence belong to wearable adapters or the app. Keep this module free of CIRQA/Garmin protocol and app database dependencies. The first migrated caller is the bounded device metadata probe; the large realtime/history state machine remains to be migrated in a later isolated change.
