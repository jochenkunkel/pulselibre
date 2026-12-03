package de.pulselibre.ble.transport

import java.util.ArrayDeque

/** FIFO for GATT writes that must wait until the current write callback completes. */
internal class CirqaDeferredWriteQueue<T : Any> {
    private val entries = ArrayDeque<T>()

    val isEmpty: Boolean get() = entries.isEmpty()
    val size: Int get() = entries.size

    fun enqueue(value: T) {
        entries.addLast(value)
    }

    fun removeNext(writePending: Boolean): T? =
        if (writePending || entries.isEmpty()) null else entries.removeFirst()

    fun clear() = entries.clear()
}
