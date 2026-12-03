package de.pulselibre

import android.content.Context
import android.content.Intent

/**
 * #942: Explicit user exit is different from Home, Back, task removal or process death.
 * The persistent marker is written before requesting asynchronous service shutdown, so
 * sticky service restarts and late callbacks cannot silently reconnect to the band.
 */
object ExplicitAppExit {
    private const val STORE = "explicit_app_exit"
    private const val KEY_EXITED = "exited"

    fun isRequested(context: Context): Boolean =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getBoolean(KEY_EXITED, false)

    /** Must be durable before any stop intents are sent. */
    fun request(context: Context): Boolean =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EXITED, true).commit()

    /**
     * Only a deliberate launcher entry may re-enable BLE work.
     * A service restart, implicit activity launch, or task recreation is not a launcher entry.
     */
    fun isDeliberateLauncherEntry(action: String?, categories: Set<String>?, recreated: Boolean): Boolean =
        !recreated && action == Intent.ACTION_MAIN && categories?.contains(Intent.CATEGORY_LAUNCHER) == true

    fun resumeFromLauncher(context: Context, intent: Intent?, savedInstanceState: android.os.Bundle?) {
        if (!isDeliberateLauncherEntry(intent?.action, intent?.categories, savedInstanceState != null)) return
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EXITED, false).commit()
    }
}
