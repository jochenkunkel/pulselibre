package de.pulselibre.wearable.cirqa.protocol

/**
 * Toggle settings whose screen, entry and change/response round trip were observed in the private
 * S10 Garmin Connect capture (#1168). Screen and entry ids are only used after the band's own
 * definition confirms the entry is a toggle carrying the expected language-independent
 * resource key; otherwise the setting is reported as unavailable instead of being written.
 *
 * Not included because their write semantics were not observed: heart-rate thresholds (numeric
 * entries), alarm create/edit/delete, and the "Apps" sub-toggle.
 */
object CirqaNotificationSettingsCatalog {
    const val NOTIFICATIONS_SCREEN = 36374L
    const val HEART_RATE_ALERTS_SCREEN = 1L

    enum class Setting(val screenId: Long, val entryId: Long, val resourceKey: String) {
        HIGH_STRESS(NOTIFICATIONS_SCREEN, 1, "a4a4e20d"),
        VO2MAX_CHANGE(NOTIFICATIONS_SCREEN, 2, "1b3f8ef7"),
        FITNESS_AGE(NOTIFICATIONS_SCREEN, 3, "c130a36c"),
        SLEEP_SCORE_READY(NOTIFICATIONS_SCREEN, 4, "632ac87e"),
        BEDTIME_APPROACHING(NOTIFICATIONS_SCREEN, 5, "54808509"),
        GOAL_ALERTS(NOTIFICATIONS_SCREEN, 6, "3f0d7ed3"),
        SMART_NOTIFICATIONS(NOTIFICATIONS_SCREEN, 7, "e54bcfb2"),
        CALLS(NOTIFICATIONS_SCREEN, 8, "cc63ec7d"),
        TEXTS(NOTIFICATIONS_SCREEN, 9, "00739da4"),
        HOURLY_ALERTS(NOTIFICATIONS_SCREEN, 11, "05da3ab1"),
        HIGH_HEART_RATE_ALERT(HEART_RATE_ALERTS_SCREEN, 0, "ab546351"),
        LOW_HEART_RATE_ALERT(HEART_RATE_ALERTS_SCREEN, 2, "7b18f3db"),
    }

    val screens: List<Long> = Setting.values().map { it.screenId }.distinct()

    /** The band's definition must show the expected toggle at the expected entry id. */
    fun verified(setting: Setting, definition: CirqaSettingsScreenProtocol.ScreenDefinition?): Boolean {
        if (definition == null || definition.screenId != setting.screenId) return false
        val entry = definition.entries.singleOrNull { it.entryId == setting.entryId } ?: return false
        return entry.type == CirqaSettingsScreenProtocol.ENTRY_TYPE_TOGGLE &&
            entry.resourceKey.equals(setting.resourceKey, ignoreCase = true)
    }

    /** Displayed state of one setting; [enabled] is null when the band did not report a value. */
    data class Reading(val setting: Setting, val available: Boolean, val enabled: Boolean?, val disabledByBand: Boolean)

    fun read(
        setting: Setting,
        definition: CirqaSettingsScreenProtocol.ScreenDefinition?,
        state: CirqaSettingsScreenProtocol.ScreenState?,
    ): Reading {
        val screenState = state?.takeIf { it.screenId == setting.screenId && verified(setting, definition) }
        val entry = screenState?.entry(setting.entryId)
        val enabled = when (entry?.value) { 0L -> false; 1L -> true; else -> null }
        return Reading(setting, enabled != null, enabled, entry?.disabled == true)
    }
}
