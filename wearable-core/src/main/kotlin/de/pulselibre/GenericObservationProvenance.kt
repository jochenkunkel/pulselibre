package de.pulselibre

/** Explicit origin kind for a generic (non-FIT) observation provenance record. */
enum class GenericObservationSourceKind { LIVE, HISTORY }

/**
 * Additive vendor-neutral observation provenance. Fields that an adapter did not explicitly provide stay null;
 * nothing is inferred or backfilled. FIT provenance remains in the separate FIT contract/table.
 */
data class GenericObservationProvenance(
    val vendor: String? = null,
    /** Null means the adapter did not provide a known protocol; no placeholder protocol is invented. */
    val protocol: String? = null,
    val decoderVersion: String? = null,
    val sourceKind: GenericObservationSourceKind,
    val qualityCode: String? = null,
    val timeBasis: String? = null,
    val schemaVersion: Int = 1,
) {
    init {
        require(protocol == null || protocol.isNotBlank()) { "protocol must not be blank when present" }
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

    companion object {
        /** Blank/whitespace-only adapter or legacy values mean unknown protocol; non-blank values stay verbatim. */
        fun normalizeOptional(value: String?): String? = value?.takeIf { it.isNotBlank() }
    }
}
