package de.pulselibre

import android.content.Context

/**
 * Persistence for dashboard layout and per-tile display configuration. Both live in the existing portable
 * `dashboard_display` store and therefore flow through the existing manual/automatic backup allowlist.
 */
internal object DashboardTilePreferences {
    const val STORE = "dashboard_display"
    const val LAYOUT_KEY = "layout_v1"
    const val CONFIG_KEY = "tile_config_v1"

    fun readConfigs(context: Context): Map<String, Set<DashboardTileFeature>> =
        migrateConfigKeys(DashboardTileCatalog.decodeConfigs(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(CONFIG_KEY, null)))

    /** Migrates stored legacy tile titles to stable measurement/card IDs without changing their selected features. */
    fun migrateConfigKeys(stored: Map<String, Set<DashboardTileFeature>>): Map<String, Set<DashboardTileFeature>> {
        val out = LinkedHashMap<String, Set<DashboardTileFeature>>()
        for ((key, features) in stored) {
            val id = DashboardTileCatalog.stableTileId(key)
            if (DashboardTileCatalog.descriptor(id) == null) continue
            out[id] = DashboardTileCatalog.sanitize(id, features)
        }
        return out
    }

    fun featuresFor(configs: Map<String, Set<DashboardTileFeature>>, id: String): Set<DashboardTileFeature> =
        if (id in configs) DashboardTileCatalog.sanitize(id, configs.getValue(id))
        else DashboardTileCatalog.defaultFeatures(id)

    fun readLayout(context: Context, availableKeys: List<String>): List<DashboardLayout.Entry> {
        val stored = DashboardLayout.decode(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(LAYOUT_KEY, null))
            .map(DashboardTileCatalog::stableEntry)
        return DashboardLayout.resolve(stored, availableKeys)
    }

    fun save(
        context: Context,
        entries: List<DashboardLayout.Entry>,
        configs: Map<String, Set<DashboardTileFeature>>,
    ): Boolean {
        val sanitized = LinkedHashMap<String, Set<DashboardTileFeature>>()
        for ((id, features) in configs) {
            if (DashboardTileCatalog.descriptor(id) == null) continue
            sanitized[id] = DashboardTileCatalog.sanitize(id, features)
        }
        val stableEntries = entries.map(DashboardTileCatalog::stableEntry)
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .putString(LAYOUT_KEY, DashboardLayout.encode(stableEntries))
            .putString(CONFIG_KEY, DashboardTileCatalog.encodeConfigs(sanitized))
            .apply()
        DashboardTileStatisticsCache.invalidate()
        return true
    }

    fun saveConfigs(context: Context, configs: Map<String, Set<DashboardTileFeature>>): Boolean {
        val sanitized = LinkedHashMap<String, Set<DashboardTileFeature>>()
        for ((id, features) in configs) {
            if (DashboardTileCatalog.descriptor(id) == null) continue
            sanitized[id] = DashboardTileCatalog.sanitize(id, features)
        }
        // apply() updates the in-memory prefs synchronously and writes to disk off the UI thread (#1418 B13).
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .putString(CONFIG_KEY, DashboardTileCatalog.encodeConfigs(sanitized))
            .apply()
        DashboardTileStatisticsCache.invalidate()
        return true
    }

    /** Resets one tile to its built-in defaults; its visibility/order entry in layout_v1 is untouched. */
    fun resetTile(context: Context, id: String): Boolean {
        val current = readConfigs(context).toMutableMap()
        current.remove(id)
        return saveConfigs(context, current)
    }

    /** Resets the whole start page: layout (order/visibility/favorites) and all tile display options. */
    fun resetAll(context: Context): Boolean {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .remove(LAYOUT_KEY)
            .remove(CONFIG_KEY)
            .apply()
        DashboardTileStatisticsCache.invalidate()
        return true
    }
}
