package de.pulselibre

import android.content.Context
import java.io.Closeable

/** Minimal database handle owned by [CirqaDatabaseEventLineStore]; fakes can be used in JVM tests. */
internal interface CirqaLineHandle : Closeable {
    fun insertLine(line: String): Boolean
}

/**
 * Closeable event line store that opens one [CirqaDatabase] helper lazily on the first append and reuses it
 * until [close]. Every append is still one autocommit `insertLine` call on that helper.
 *
 * Thread-safety: appends and close are serialized by [lock], so close cannot run while an append is in progress
 * and an append after close returns false instead of reopening. A failed lazy open leaves the store unopened and
 * allows a later append to retry opening; a failed write keeps the same helper for the existing retry handling.
 */
internal class CirqaDatabaseEventLineStore(
    private val open: () -> CirqaLineHandle,
) : CirqaEventLineStore, Closeable {
    constructor(context: Context) : this({
        val database = CirqaDatabase(context)
        object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = database.insertLine(line)
            override fun close() = database.close()
        }
    })

    private val lock = Any()
    private var handle: CirqaLineHandle? = null
    private var closed = false

    /** Test/diagnostic counts; bounded numbers only, never event contents. */
    internal var openCount: Int = 0
        private set
    internal var closeCount: Int = 0
        private set
    internal val isOpen: Boolean get() = synchronized(lock) { handle != null }

    override fun appendLine(line: String): Boolean = synchronized(lock) {
        if (closed) return false
        val writer = handle ?: open().also {
            handle = it
            openCount++
        }
        beforeInsertForTest?.invoke(line)
        val persisted = writer.insertLine(line)
        afterInsertForTest?.invoke(line, persisted)
        persisted
    }

    internal companion object {
        /** Test/diagnostic observations for crash/lifecycle instrumentation; null in production. */
        @Volatile internal var beforeInsertForTest: ((String) -> Unit)? = null
        @Volatile internal var afterInsertForTest: ((String, Boolean) -> Unit)? = null
    }

    override fun close() {
        val writer = synchronized(lock) {
            if (closed) return
            closed = true
            handle?.also {
                handle = null
                closeCount++
            }
        }
        writer?.close()
    }
}
