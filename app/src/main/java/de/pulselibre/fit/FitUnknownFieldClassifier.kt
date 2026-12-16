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
            val expectedSize = when (mappedBaseType) {
                0, 1, 2, 10, 13 -> 1
                3, 4, 11 -> 2
                5, 6, 8, 12 -> 4
                14, 15 -> 8
                else -> -1
            }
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
        DECODER_READ_FIELDS[globalMessageNumber to fieldNumber]?.let { (bases, width) ->
            return if (base in bases && size == width) null else Kind.INCOMPATIBLE_KNOWN_FIELD
        }
        PROFILE_ARRAY_FIELDS[globalMessageNumber to fieldNumber]?.let { (expected, width) ->
            return if (base == expected && size > 0 && size % width == 0) null else Kind.INCOMPATIBLE_KNOWN_FIELD
        }
        return if (globalMessageNumber in KNOWN_STANDARD_MESSAGES) Kind.UNKNOWN_STANDARD_FIELD
        else Kind.UNKNOWN_MESSAGE
    }

    private val DEVICE_INFO_FIELDS = setOf(1, 2, 4, 5, 10, 11, 32)

    /**
     * #875: fields the offline decoder already reads through its own paths (values or time reference) but this
     * inventory still listed as unknown (S25 08.12.2026: 29 of 948 entries). Only numbers already used in
     * FitHistoricalObservations / FitProfileFieldRegistry; no new profile data. Base type (low 5 bits) and width as
     * the decoder accepts them; anything else is reported as incompatible.
     */
    private const val ENUM = 0; private const val UINT8 = 2; private const val SINT16 = 3
    private const val UINT16 = 4; private const val UINT32 = 6; private const val BYTE = 13
    private val DECODER_READ_FIELDS: Map<Pair<Int, Int>, Pair<Set<Int>, Int>> = mapOf(
        (18 to 5) to (setOf(ENUM) to 1), (18 to 6) to (setOf(ENUM) to 1), (18 to 7) to (setOf(UINT32) to 4),
        (18 to 11) to (setOf(UINT16) to 2), (18 to 16) to (setOf(UINT8) to 1), (18 to 17) to (setOf(UINT8) to 1),
        (55 to 3) to (setOf(UINT32) to 4), (55 to 4) to (setOf(UINT32) to 4), (55 to 5) to (setOf(ENUM) to 1),
        (55 to 19) to (setOf(UINT16) to 2), (55 to 24) to (setOf(BYTE) to 1), (55 to 26) to (setOf(UINT16) to 2),
        (55 to 33) to (setOf(UINT16) to 2), (55 to 34) to (setOf(UINT16) to 2),
        (211 to 0) to (setOf(UINT8) to 1), (211 to 1) to (setOf(UINT8) to 1),
        (227 to 0) to (setOf(SINT16) to 2), (227 to 1) to (setOf(UINT32) to 4),
        // 269/2: the band sends uint8 where the profile says enum; same width, observed codes within the enum range
        (269 to 0) to (setOf(UINT8) to 1), (269 to 1) to (setOf(UINT8) to 1), (269 to 2) to (setOf(ENUM, UINT8) to 1),
        (275 to 0) to (setOf(ENUM) to 1), (297 to 0) to (setOf(SINT16) to 2),
        (370 to 0) to (setOf(UINT16) to 2), (370 to 1) to (setOf(UINT16) to 2), (370 to 2) to (setOf(UINT16) to 2),
        (371 to 0) to (setOf(UINT16) to 2), (470 to 0) to (setOf(ENUM) to 1), (471 to 0) to (setOf(ENUM) to 1),
        // #875 K1–K5: plain profile scalars of FitProfileFieldRegistry (Garmin FIT SDK profile 21.223.0)
        (370 to 3) to (setOf(UINT16) to 2), (370 to 4) to (setOf(UINT16) to 2), (370 to 5) to (setOf(UINT16) to 2),
        (370 to 6) to (setOf(ENUM) to 1),
        (103 to 5) to (setOf(UINT16) to 2), (55 to 2) to (setOf(UINT32) to 4), (55 to 29) to (setOf(UINT16) to 2),
        (216 to 10) to (setOf(ENUM) to 1), (216 to 11) to (setOf(UINT8) to 1), (216 to 12) to (setOf(UINT8) to 1),
        (216 to 13) to (setOf(UINT8) to 1), (216 to 14) to (setOf(ENUM) to 1), (216 to 15) to (setOf(UINT16) to 2),
        (346 to 0) to (setOf(UINT8) to 1), (346 to 1) to (setOf(UINT8) to 1), (346 to 2) to (setOf(UINT8) to 1),
        (346 to 3) to (setOf(UINT8) to 1), (346 to 4) to (setOf(UINT8) to 1), (346 to 5) to (setOf(UINT8) to 1),
        (346 to 6) to (setOf(UINT8) to 1), (346 to 7) to (setOf(UINT8) to 1), (346 to 8) to (setOf(UINT8) to 1),
        (346 to 9) to (setOf(UINT8) to 1), (346 to 10) to (setOf(UINT8) to 1), (346 to 11) to (setOf(UINT8) to 1),
        (346 to 14) to (setOf(UINT8) to 1), (346 to 15) to (setOf(UINT16) to 2),
        (412 to 0) to (setOf(UINT32) to 4), (412 to 2) to (setOf(UINT32) to 4), (412 to 4) to (setOf(ENUM) to 1),
        (412 to 5) to (setOf(ENUM) to 1), (412 to 6) to (setOf(ENUM) to 1),
        // #875 K6
        (18 to 8) to (setOf(UINT32) to 4), (18 to 9) to (setOf(UINT32) to 4), (18 to 124) to (setOf(UINT32) to 4),
        (18 to 24) to (setOf(UINT8) to 1), (18 to 137) to (setOf(UINT8) to 1), (18 to 196) to (setOf(UINT16) to 2),
        (18 to 26) to (setOf(UINT16) to 2),
        // #875 K7
        (18 to 22) to (setOf(UINT16) to 2),
        (18 to 23) to (setOf(UINT16) to 2),
        (18 to 18) to (setOf(UINT8) to 1),
        (18 to 19) to (setOf(UINT8) to 1),
        (18 to 125) to (setOf(UINT32) to 4),
        (18 to 59) to (setOf(UINT32) to 4),
        (18 to 194) to (setOf(UINT8) to 1),
        (18 to 195) to (setOf(UINT8) to 1),
        (18 to 169) to (setOf(UINT16) to 2),
        (18 to 170) to (setOf(UINT16) to 2),
        (18 to 197) to (setOf(UINT8) to 1),
        (18 to 198) to (setOf(UINT8) to 1),
        (18 to 134) to (setOf(UINT16) to 2),
        (18 to 10) to (setOf(UINT32) to 4),
        (19 to 2) to (setOf(UINT32) to 4),
        (19 to 7) to (setOf(UINT32) to 4),
        (19 to 8) to (setOf(UINT32) to 4),
        (19 to 9) to (setOf(UINT32) to 4),
        (19 to 11) to (setOf(UINT16) to 2),
        (19 to 15) to (setOf(UINT8) to 1),
        (19 to 16) to (setOf(UINT8) to 1),
        (19 to 17) to (setOf(UINT8) to 1),
        (19 to 110) to (setOf(UINT32) to 4),
        (19 to 21) to (setOf(UINT16) to 2),
        (19 to 22) to (setOf(UINT16) to 2),
        // #875 K8
        (18 to 126) to (setOf(UINT32) to 4),
        (18 to 127) to (setOf(UINT32) to 4),
        (18 to 128) to (setOf(UINT32) to 4),
        (19 to 113) to (setOf(UINT32) to 4),
        (19 to 114) to (setOf(UINT32) to 4),
        (19 to 111) to (setOf(UINT32) to 4),
        (19 to 155) to (setOf(UINT16) to 2),
        (19 to 10) to (setOf(UINT32) to 4)
    )

    /** #875 K3/K4: array fields read per element; any whole number of elements of the profile base type is accepted. */
    private val PROFILE_ARRAY_FIELDS: Map<Pair<Int, Int>, Pair<Int, Int>> = mapOf(
        (103 to 1) to (ENUM to 1), (103 to 3) to (UINT16 to 2), (103 to 4) to (UINT16 to 2),
        (216 to 2) to (UINT32 to 4), (216 to 6) to (UINT8 to 1)
    )
    private val KNOWN_STANDARD_MESSAGES = setOf(
        GLOBAL_RECORD, GLOBAL_MONITORING, GLOBAL_DEVICE_INFO, GLOBAL_SKIN_TEMP_OVERNIGHT
    )
}
