package de.pulselibre.fit

/** Profile definitions for fields decoded as review-only FIT candidates. */
internal object FitReviewCandidateFieldRegistry {
    data class Field(
        val number: Int,
        val name: String,
        val baseType: Int,
        val invalid: Long,
        val unit: String
    )

    private val fieldsByMessage = mapOf(
        GLOBAL_SPO2_DATA to listOf(
            Field(0, "reading_spo2", 2, 0xff, "percent"),
            Field(1, "reading_confidence", 2, 0xff, "profile_code"),
            Field(2, "spo2_measurement_mode", 0, 0xff, "profile_code")
        ),
        GLOBAL_STRESS_LEVEL to listOf(
            Field(0, "stress_level_value", 0x83, 0x7fff, "profile_raw")
        )
    )

    fun fieldsFor(globalMessageNumber: Int): List<Field> = fieldsByMessage[globalMessageNumber].orEmpty()

    private const val GLOBAL_SPO2_DATA = 269
    private const val GLOBAL_STRESS_LEVEL = 227
}
