# Local data persistence

This page describes software-level persistence requirements. Current
implementation details are defined by the database and storage code.

## Storage contract

- Keep received source files separate from decoded and normalized
  measurements.
- Preserve source bytes before semantic processing where the application
  supports file archival.
- Treat decoded measurements as derived data; they must not replace the
  retained source representation.
- Do not silently report a partial import as complete when processing limits
  or validation failures prevent full handling.
- Schema migrations, replay, backup, and restore must preserve existing user
  data and be covered by automated tests.

## Privacy

Stored files can contain sensitive content. Keep personal data on-device and
out of source control. Repository fixtures must be synthetic and reviewed.

Persisting data does not establish its medical validity and does not authorize
additional device or transport operations.
