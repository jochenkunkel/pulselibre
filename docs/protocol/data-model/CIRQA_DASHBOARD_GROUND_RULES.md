# Dashboard data handling

This page describes implementation constraints for displaying locally stored
data. Current code and tests are authoritative.

## Data path

- `CirqaDatabase` stores event records locally.
- `CirqaDashboardReader` prepares supported records for the overview.
- `CirqaHistoryReader` prepares supported observations for history views.
- Presentation components format values and represent unavailable data.

## Display rules

- Do not fabricate or interpolate readings.
- Keep cumulative counters distinct from interval increments.
- Preserve units; do not infer a unit that is not represented in the data
  contract.
- Keep phone reception time distinct from any measurement timestamp.
- Unsupported or unavailable metrics remain unavailable rather than inferred.
- Do not present device values as a diagnosis, treatment recommendation, or
  medically validated measurement.

## Implementation

Keep database access, data selection, and UI formatting in their respective
layers. When changing a reader or metric contract, update the relevant unit or
instrumentation tests and the user-facing unavailable/error state.
