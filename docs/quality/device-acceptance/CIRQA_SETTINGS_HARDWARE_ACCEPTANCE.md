# CIRQA notification and alert settings – hardware acceptance (#1168)

The in-app dialog (Device → Notifications and alerts) reads the band's own
settings screens and changes at most one toggle per user action. It reports a
change as confirmed only when the band's change response has status 0 and
echoes the requested value, and a subsequent state read-back matches.

Protocol basis: offline decoding of a private, user-authorized S10 Garmin
Connect capture (2026-12-15). Before writing, the app verifies the band's own
screen definition: the entry must be a toggle with the expected
language-independent resource key, and the band must not grey it out.

## Preconditions

- Explicit owner approval for this session; S10 device lease held.
- No recording or history download running (the dialog needs the exclusive
  Bluetooth session and reports "busy" otherwise).
- Note the current values in Garmin Connect before starting; restore them at the end.

## Steps

1. Open the dialog: values must appear only after "Settings read from the band".
   Compare every switch with Garmin Connect. Calls/Texts must be greyed out
   while Smart notifications is off.
2. Toggle one low-impact setting (for example Fitness age): the switch must
   flip only after "Change confirmed by the band and read back".
3. Close and reopen the dialog (fresh connection): the new value must persist.
4. Restart PulseLibre and re-read: value unchanged. Optionally verify in Garmin Connect.
5. Toggle the setting back; repeat 3–4.
6. Negative cases: start the dialog while a recording runs (busy message, no
   connection); switch Bluetooth off during "Sending change…" (unknown-outcome
   message, no false success; "Read again" shows the band's real value).

## Stop criteria

Stop on any unexpected band reaction, any value that differs from Garmin
Connect after a confirmed change, or any request to unpair/reset. Heart-rate
thresholds and alarms (wecker) are read-only/not offered until their write
semantics are captured and verified.

## Bootstrap frames 5024/5050

- The settings session recognises band-initiated 5024 (DeviceInformation) and 5050 frames, counts
  them and **never answers them**. The only ACK candidates in the repository
  (`GarminDeviceInformationAckCandidate`, 5050 host capabilities) are unverified hypotheses, and
  `CirqaConnect531HandshakePreflight` keeps them blocked.
- Evidence for this choice: the production recorder sends 5043 requests right after GFDI
  registration without any bootstrap, and the band answered (S10, 2026-11-29).
- If the band sends 5024/5050 and then answers no settings request before the 45 s timeout, the
  dialog reports `BOOTSTRAP_PENDING` instead of a generic timeout. The band is not changed.
- Acceptance check: record `Result.bootstrapFrames` together with the outcome. If
  `BOOTSTRAP_PENDING` shows up on the device, that is the evidence needed to decide on a 5024 ACK
  in a separately approved experiment. Do not enable that experiment on the production band.
