package de.pulselibre

import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/**
 * Process-wide fair coordination between the live R1 writer and long (maintenance/import/rollup) SQLite write
 * transactions of the same process.
 *
 * SQLite already serializes writers with BEGIN EXCLUSIVE/IMMEDIATE and the per-connection busy timeout, but a long
 * transaction or a loop of short transactions from a reader/maintenance path can keep the live recorder waiting
 * until its bounded busy retries are exhausted. Wrapping every write transaction (and the live single-row autocommit)
 * in this fair lock makes the live write wait on our own coordination point instead, and fairness ensures it gets
 * the next turn between two bulk transactions. Locks held outside this gate (another process, raw SQLite connection
 * or persistent failure) still hit the existing bounded SQLite busy retry/fail-closed path unchanged.
 *
 * Observed lock nesting (outer -> inner), kept consistent by the mixed-load/cancellation instrumentation:
 * writer lease/exclusivity (service/backup) -> queue monitor only for admission/snapshot, never while executing
 * a task -> live store lock -> fair write gate -> helper/database monitor -> SQLite transaction/locks. Canonical
 * store and FIT/history maintenance acquire the fair write gate before opening/touching their own helper; backup
 * takes a writer lease and its restore lock before reading its own helper. A task callback runs outside the queue
 * monitor, and a physical close runs outside the event-line store lock. No path waits on a queue/store lock while
 * holding the SQLite write gate; keep this ordering if new coordinated paths are added.
 */
internal object CirqaSqliteWriteGate {
    internal val lock = ReentrantLock(true)
    @PublishedApi internal val activeOwnerRef = AtomicReference<CoordinatedWriteKind?>(null)

    internal fun activeOwner(): CoordinatedWriteKind? = activeOwnerRef.get()

    internal inline fun <T> withWrite(
        operation: CoordinatedWriteKind = CoordinatedWriteKind.OTHER,
        block: () -> T,
    ): T {
        val outermost = !lock.isHeldByCurrentThread
        return lock.withLock {
            if (outermost) activeOwnerRef.set(operation)
            try {
                block()
            } finally {
                if (outermost) activeOwnerRef.set(null)
            }
        }
    }
}

internal inline fun <T> withCoordinatedSqliteWrite(
    operation: CoordinatedWriteKind = CoordinatedWriteKind.OTHER,
    block: () -> T,
): T = CirqaSqliteWriteGate.withWrite(operation, block)
