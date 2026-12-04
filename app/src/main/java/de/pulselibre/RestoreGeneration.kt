package de.pulselibre

import java.util.concurrent.atomic.AtomicLong

/**
 * Counts completed backup restores in this process. Screens that render restored data or settings remember the
 * value they were built with and rebuild when it changed (e.g. the overview below the data screen still showed
 * the replaced profile until the app was restarted).
 */
internal object RestoreGeneration {
    private val value = AtomicLong(0L)
    fun current(): Long = value.get()
    fun completed(): Long = value.incrementAndGet()
    fun changedSince(seen: Long): Boolean = current() != seen
}
