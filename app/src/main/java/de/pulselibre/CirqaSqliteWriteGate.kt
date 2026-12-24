package de.pulselibre

import java.util.concurrent.locks.ReentrantLock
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
 */
internal object CirqaSqliteWriteGate {
    internal val lock = ReentrantLock(true)

    internal inline fun <T> withWrite(block: () -> T): T = lock.withLock(block)
}

internal inline fun <T> withCoordinatedSqliteWrite(block: () -> T): T =
    CirqaSqliteWriteGate.lock.withLock(block)
