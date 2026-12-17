# CIRQA pairing hardware acceptance

This checklist is prepared for a supervised test on a dedicated CIRQA/S10 test
setup. The current app flow requests and observes Android's BLE system bond
only. Garmin Connect setup and proprietary post-bond initialization remain
unverified; do not record the Android bond alone as end-to-end pairing success.

## Before the session

- Confirm the S10 device lease is available and held for the whole session.
- Use a band reserved for this test or one the owner has explicitly placed in a
  fresh pairing state. Do not unpair, reset, or alter the currently configured
  band to create that state.
- Record app/build version, Android version, band model/firmware, and the test
  operator in the private test log. Keep addresses, raw captures, and device
  identifiers in approved private storage only.
- Confirm Bluetooth and Nearby Devices permission are available; note whether
  location settings or Android prompts affect discovery.

## Pairing flow

- Open the device screen with no PulseLibre-selected band and confirm the
  guided setup action is visible.
- Exercise permission denied, Bluetooth disabled, scan empty, one candidate,
  multiple candidates, stale candidate, Android prompt cancellation, and bond
  success. Record the displayed recoverable outcome for each case.
- On the dedicated test band, accept Android's system bond prompt and verify
  that PulseLibre reports only Android bond completion. Confirm it does not
  claim Garmin initialization or a working data connection.
- Restart PulseLibre and verify the OS bond is not mistaken for completed
  Garmin setup. Finish Garmin Connect setup only as an explicitly supervised
  user action, then return to PulseLibre and separately test its normal
  connection flow.
- Capture a separate, user-authorized Garmin Connect post-bond setup session if
  proprietary initialization is to be implemented. Map request/response
  semantics offline before any new BLE command is added.

## Acceptance evidence

- Attach sanitized app logs/screenshots and a private event timeline for scan,
  Android bond, Garmin Connect setup, PulseLibre connection, and process restart.
- Report Android bond, Garmin setup, and PulseLibre data connection as separate
  outcomes. Leave any unobserved stage explicitly unverified.
- Stop on unexpected writes, device-state changes, or any need to unpair/reset;
  obtain separate authorization before such an action.
