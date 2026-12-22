package de.pulselibre

/**
 * Which FIT message a band value comes from. Normal (all-day) history and activity recordings are different data:
 * a downloaded activity proves nothing about the continuous history and must never be shown as if it were it.
 *
 * FIT global message numbers are protocol identity, so this classification lives in the Android-free cirqa/FIT
 * module (`wearable-cirqa`), not in the hardware-neutral `wearable-core`.
 */
enum class BandRecordKind(val globalMessageNumber: Int?) {
    /** FIT `monitoring` (global 55): the band's normal all-day history. */
    MONITORING(55),
    /** FIT `record` (global 20): samples of an explicitly recorded activity. */
    ACTIVITY(20),
    /** Any other message number, or unknown. */
    OTHER(null);

    companion object {
        fun of(globalMessageNumber: Int?): BandRecordKind =
            entries.firstOrNull { it.globalMessageNumber != null && it.globalMessageNumber == globalMessageNumber } ?: OTHER
    }
}
