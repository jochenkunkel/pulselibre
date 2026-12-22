package de.pulselibre

/** Where a unified measurement comes from. Each origin keeps its own time basis (see UnifiedMeasurements). */
enum class MeasurementOrigin(val code: String) {
    /** Live readings received over the BLE connection; time is reception time on the phone. */
    LIVE("live"),
    /** Observations imported from older stores or backups without FIT provenance; time as stored. */
    IMPORT("import"),
    /** Active FIT decoder generation; time is measurement time of the band. */
    BAND("band")
}
