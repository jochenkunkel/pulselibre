package de.pulselibre

/** Explicit origin kind for a generic (non-FIT) observation provenance record. */
enum class GenericObservationSourceKind { LIVE, HISTORY }

/**
 * Additive vendor-neutral observation provenance. Fields that an adapter did not explicitly provide stay null;
 * nothing is inferred or backfilled. FIT provenance remains in the separate FIT contract/table.
 */
data class GenericObservationProvenance(
    val vendor: String? = null,
    val protocol: String,
    val decoderVersion: String? = null,
    val sourceKind: GenericObservationSourceKind,
    val qualityCode: String? = null,
    val timeBasis: String? = null,
    val schemaVersion: Int = 1,
) {
    init {
        require(protocol.isNotBlank()) { "protocol must not be blank" }
        require(vendor == null || vendor.isNotBlank()) { "vendor must not be blank when present" }
        require(decoderVersion == null || decoderVersion.isNotBlank()) {
            "decoderVersion must not be blank when present"
        }
        require(qualityCode == null || qualityCode.isNotBlank()) {
            "qualityCode must not be blank when present"
        }
        require(timeBasis == null || timeBasis.isNotBlank()) { "timeBasis must not be blank when present" }
        require(schemaVersion >= 1) { "schemaVersion must be positive" }
    }
}
