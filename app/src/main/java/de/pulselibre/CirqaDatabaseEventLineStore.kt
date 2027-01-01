package de.pulselibre

import android.content.Context
import java.io.Closeable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Minimal database handle owned by [CirqaDatabaseEventLineStore]; fakes can be used in JVM tests. */
internal interface CirqaLineHandle : Closeable {
    fun insertLine(line: String): Boolean
}

/**
 * Closeable event line store that opens one [CirqaDatabase] helper lazily on the first append and reuses it
 * until [close]. Every append is still one autocommit `insertLine` call on that helper.
 *
 * Thread-safety: appends and close are serialized by [lock], so close cannot run while an append is in progress
 * and an append after close returns false instead of reopening. [close] is a state machine:
 * OPEN -> CLOSING -> CLOSED or FAILED. Concurrent callers wait for the physical close to finish; only a fully
 * completed physical close increments [closeCount], and a failed physical close is rethrown to every waiter.
 * A failed lazy open leaves the store OPEN so a later append can retry; a failed write keeps the helper.
 */
internal class CirqaDatabaseEventLineStore(
    private val open: () -> CirqaLineHandle,
    private val writePhases: RecorderWritePhaseTracker?,
) : CirqaEventLineStore, Closeable {
    constructor(open: () -> CirqaLineHandle) : this(open, null)

    constructor(context: Context, writePhases: RecorderWritePhaseTracker? = null) : this({
        val database = CirqaDatabase(context)
        object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = if (writePhases == null) {
                database.insertLine(line)
            } else {
                database.insertRecorderLine(line, writePhases)
            }
            override fun close() = database.close()
        }
    }, writePhases)

    internal enum class CloseState { OPEN, CLOSING, CLOSED, FAILED }

    private val lock = ReentrantLock()
    private val closeDone = lock.newCondition()
    private var handle: CirqaLineHandle? = null
    private var state = CloseState.OPEN
    private var closeFailure: Throwable? = null

    /** Test/diagnostic counts; bounded numbers only, never event contents. */
    internal var openCount: Int = 0
        private set
    /** Successful physical closes only, incremented after the underlying handle returned from close(). */
    internal var closeCount: Int = 0
        private set
    internal var closeRequestedCount: Int = 0
        private set
    internal var closeStartedCount: Int = 0
        private set
    internal var closeFailureCount: Int = 0
        private set
    internal val isOpen: Boolean get() = lock.withLock { handle != null }
    internal val closeState: CloseState get() = lock.withLock { state }

    override fun appendLine(line: String): Boolean {
        writePhases?.enter(RecorderWritePhase.STORE_LOCK_WAIT)
        return lock.withLock {
            if (state != CloseState.OPEN) return false
            val writer = handle ?: run {
                writePhases?.enter(RecorderWritePhase.STORE_HANDLE_OPEN)
                open().also {
                    handle = it
                    openCount++
                }
            }
            // The handle owns the next phase boundary (gate/SQLite for the recorder, or UNKNOWN for a test double).
            beforeInsertForTest?.invoke(line)
            val persisted = writer.insertLine(line)
            afterInsertForTest?.invoke(line, persisted)
            persisted
        }
    }

    override fun close() {
        val writer: CirqaLineHandle?
        lock.withLock {
            closeRequestedCount++
            when (state) {
                CloseState.OPEN -> {
                    state = CloseState.CLOSING
                    closeStartedCount++
                    writer = handle
                    handle = null
                }
                CloseState.CLOSING -> {
                    while (state == CloseState.CLOSING) {
                        try {
                            closeDone.await()
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IllegalStateException("Interrupted while waiting for store close", interrupted)
                        }
                    }
                    if (state == CloseState.FAILED) throw failure()
                    return
                }
                CloseState.CLOSED -> return
                CloseState.FAILED -> throw failure()
            }
        }
        // Physical close runs outside the lock so another append/close call can observe CLOSING, but close callers
        // wait on closeDone until the handle has actually finished closing.
        if (writer == null) {
            markClosed(physicalHandleClosed = false)
            return
        }
        val closing = writer
        try {
            closing.close()
        } catch (failure: Throwable) {
            lock.withLock {
                closeFailure = failure
                closeFailureCount++
                state = CloseState.FAILED
                closeDone.signalAll()
            }
            throw failure
        }
        markClosed(physicalHandleClosed = true)
    }

    private fun markClosed(physicalHandleClosed: Boolean) = lock.withLock {
        state = CloseState.CLOSED
        if (physicalHandleClosed) closeCount++
        closeDone.signalAll()
    }

    private fun failure(): Throwable = closeFailure ?: IllegalStateException("Store close failed")

    internal companion object {
        /** Test/diagnostic observations for crash/lifecycle instrumentation; null in production. */
        @Volatile internal var beforeInsertForTest: ((String) -> Unit)? = null
        @Volatile internal var afterInsertForTest: ((String, Boolean) -> Unit)? = null
    }
}
