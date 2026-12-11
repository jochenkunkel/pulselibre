# wearable-android

Android-specific Bluetooth GATT transport primitives. This module owns `BluetoothGatt`, Android callback compatibility (legacy and API 33+ read/write callbacks), service/characteristic lookup, and connect/disconnect/close operations. It exposes UUID/property based `GattConnection` operations to its callers.

Protocol sequencing, device-specific UUID selection, timeouts, permission decisions, session ownership, data decoding, and persistence belong to wearable adapters or the app. Keep this module free of CIRQA/Garmin protocol and app database dependencies. The bounded metadata probe and discovery-only GATT probe use this transport. Discovery callbacks report service UUIDs even when a service has no characteristics. Pure Garmin Multi-Link handshake packet construction and transitions live in `wearable-cirqa`; the app still owns the large GATT callback and realtime/history state machine, which needs a separate migration.
