package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator

/**
 * Names what else held the database or the band session when a backup gave up (nightly "busy" since 10.12.2026
 * on the S25, cause unproven). Only type and step names plus durations; no measurement values, no identifiers.
 */
internal object BackupBusyDiagnostics {
    fun describe(
        restoreExclusive: Boolean,
        session: WearableSessionCoordinator.Holder?,
        maintenance: String?,
        refreshRunningMs: Long?,
    ): String {
        val parts = mutableListOf<String>()
        if (restoreExclusive) parts += "restore"
        session?.let { parts += "session ${it.name} ${it.heldMs / 1000}s" }
        maintenance?.takeIf { it.isNotBlank() }?.let { parts += "maintenance ${it.take(80)}" }
        refreshRunningMs?.let { parts += "refresh ${it / 1000}s" }
        return if (parts.isEmpty()) "no holder seen" else parts.joinToString(" · ")
    }

    fun now(): String = describe(
        RestoreQuiescenceGate.isExclusive(),
        WearableSessionCoordinator.holder(),
        DashboardWorkerWatch.maintenanceNow(),
        UnifiedMeasurements.runningRefreshMs(),
    )
}
