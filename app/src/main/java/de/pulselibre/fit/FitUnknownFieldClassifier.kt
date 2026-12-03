package de.pulselibre.fit

/** Classifies FIT definition fields without reading or retaining field values. */
internal object FitUnknownFieldClassifier {
    enum class Kind { UNKNOWN_MESSAGE, UNKNOWN_STANDARD_FIELD, INCOMPATIBLE_KNOWN_FIELD }

    // FIT global message numbers from the profile, used only to choose the inventory category.
    private const val GLOBAL_RECORD = 20
    private const val GLOBAL_DEVICE_INFO = 23
    private const val GLOBAL_MONITORING = 55
    private const val GLOBAL_SKIN_TEMP_OVERNIGHT = 398

    fun classify(
        globalMessageNumber: Int,
        fieldNumber: Int,
        baseType: Int,
        size: Int,
        mappedBaseType: Int?
    ): Kind? {
        val base = baseType and 0x1f
        if (fieldNumber == 253) {
            return if (base == 6 && size == 4) null else Kind.INCOMPATIBLE_KNOWN_FIELD
        }
        if (mappedBaseType != null) {
            val expectedSize = when (mappedBaseType) { 2 -> 1; 4 -> 2; 6 -> 4; else -> -1 }
            return if (base != mappedBaseType || size != expectedSize) Kind.INCOMPATIBLE_KNOWN_FIELD else null
        }
        if (globalMessageNumber == GLOBAL_SKIN_TEMP_OVERNIGHT) {
            val expectedBaseType = when (fieldNumber) {
                0 -> 6 // local_timestamp: uint32
                1, 2, 4 -> 8 // profile float32; preserve its existing unpromoted semantics
                else -> null
            }
            if (expectedBaseType != null) {
                return if (base != expectedBaseType || size != 4) Kind.INCOMPATIBLE_KNOWN_FIELD else null
            }
        }
        if (globalMessageNumber == GLOBAL_DEVICE_INFO && fieldNumber in DEVICE_INFO_FIELDS) return null
        return if (globalMessageNumber in KNOWN_STANDARD_MESSAGES) Kind.UNKNOWN_STANDARD_FIELD
        else Kind.UNKNOWN_MESSAGE
    }

    private val DEVICE_INFO_FIELDS = setOf(1, 2, 4, 5, 10, 11, 32)
    private val KNOWN_STANDARD_MESSAGES = setOf(
        GLOBAL_RECORD, GLOBAL_MONITORING, GLOBAL_DEVICE_INFO, GLOBAL_SKIN_TEMP_OVERNIGHT
    )
}
