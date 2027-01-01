package de.pulselibre

import kotlin.concurrent.withLock

/** Process-wide barrier for operations that replace persisted activity and health data. */
internal object RestoreQuiescenceGate {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val noWriters = lock.newCondition()
    private var owner: Any? = null
    private var activeWriters = 0

    class WriterLease internal constructor(private val onRelease: () -> Unit) {
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) onRelease() }
    }

    fun beginWriter(): WriterLease? = lock.withLock {
        if (owner != null) return@withLock null
        activeWriters++
        WriterLease { lock.withLock { activeWriters--; noWriters.signalAll() } }
    }

    fun acquire(candidate: Any): Boolean = lock.withLock {
        if (owner != null) return@withLock false
        owner = candidate
        true
    }

    fun release(candidate: Any) = lock.withLock {
        if (owner === candidate) owner = null
    }

    fun isExclusive(): Boolean = lock.withLock { owner != null }

    /** Test-only cleanup for fail-closed close-failure scenarios that deliberately leak a writer lease. */
    internal fun resetForTest() = lock.withLock {
        owner = null
        activeWriters = 0
        noWriters.signalAll()
    }

    fun awaitWritersIdle(timeoutMs: Long): Boolean = lock.withLock {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (activeWriters > 0) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return@withLock false
            try { noWriters.awaitNanos(remaining) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); return@withLock false }
        }
        true
    }
}
