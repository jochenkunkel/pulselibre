# Recorder Queue Diagnostics

`BoundedLiveWriteQueue` tracks queue and writer counters in memory for its recorder generation. When the recorder first
latches a storage fault, it stores one payload-free snapshot alongside the existing fault reason and generation:

- active and peak queue depth, oldest accepted task age, and admitted task count;
- task bodies finished, explicitly persisted, failed, and rejected at admission or by the executor;
- maximum task latency, total and maximum queue wait, and total and maximum task execution time;
- total and maximum completion-callback time and callback failures;
- total and maximum event-store call time, and total and maximum measured SQLite BUSY retry wait with retry count.
- a coherent sample time, current serial-writer phase, active task age, and live phase/callback/store-call ages.

Queue task counts are distinct from the user-visible count of individual readings that were not saved. A queue task may
represent a session or status event rather than a measurement. `PERSISTED` continues to mean the store returned a
positive persistence result; queue diagnostics do not change acknowledgements, retry policy, capacity, or stop behavior.

Completion callbacks run serially with queue work, so their duration is measured separately from task execution. A
callback failure is counted but does not change the writer task's persistence result or stop queue draining. The first
fault and queue snapshot remain stable within a recording generation. A separate local ring keeps the first event and
the most recent later events up to three payload-free entries total (time, cause, dropped-reading count, rejection
depth, and that event's queue snapshot), so later failures remain visible without displacing the first event. A new
generation starts a new ring; explicit acknowledgement clears both. Preferences use `apply()`, which is not a synchronous
durability guarantee.

The queue monitor protects both counters and live depth/phase during each sample. `admissionAccepted` counts tasks admitted
to the bounded queue, including a task later rejected by the backing executor; it differs from `accepted` in that edge
case. The recorder aggregates the existing `CirqaLocalLog` append timings with counters only. It does not record event
types or payloads. Queue wait, store-call time, known SQLite BUSY retry wait, and completion-callback time remain separate
so a slow queue consumer can be distinguished from an observed SQLite retry.

The snapshot contains no event payloads, metric values, device identifiers, or BLE data. It is stored as a small local
SharedPreferences value through `apply()`, which updates the process view immediately but is not a synchronous durability
guarantee across process death, abrupt power loss, or storage exhaustion. This diagnostic is intended to distinguish
queue admission pressure from slow task execution and callback delay on future failures; it does not reconstruct older
incidents whose builds did not capture these counters.
