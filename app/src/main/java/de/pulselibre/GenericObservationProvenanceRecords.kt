package de.pulselibre

/** Backup/storage record pairing the canonical observation identity with its additive generic provenance. */
data class StoredGenericObservationProvenance(
    val deviceId: String,
    val metric: String,
    val measuredAtEpochMillis: Long,
    val sampleId: String,
    val provenance: GenericObservationProvenance,
) {
    fun isValid(): Boolean = deviceId.isNotBlank() && metric.isNotBlank() && measuredAtEpochMillis >= 0L
}
