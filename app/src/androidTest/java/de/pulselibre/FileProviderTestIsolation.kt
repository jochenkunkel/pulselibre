package de.pulselibre

import androidx.core.content.FileProvider

/**
 * AndroidX FileProvider stores one path strategy per authority in a process-global map (`sCache`), resolved from the
 * cache directory of the first context that asks for a URI. Synthetic tests use isolated Contexts with different cache
 * roots in the same process, so a FileProvider user must reset that cache around its use; otherwise one test's root
 * makes another test's valid file fail with "Failed to find configured root".
 */
internal object FileProviderTestIsolation {
    fun resetCacheForTest() {
        val field = FileProvider::class.java.getDeclaredField("sCache")
        field.isAccessible = true
        val cache = field.get(null) as? MutableMap<*, *> ?: return
        synchronized(cache) { cache.clear() }
    }
}
