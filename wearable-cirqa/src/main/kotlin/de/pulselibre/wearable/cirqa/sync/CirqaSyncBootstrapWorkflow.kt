package de.pulselibre.wearable.cirqa.sync

/**
 * One-shot plan for entering an accepted historical FileAccess sync session.
 * Android code executes the returned requests on its GATT transport.
 */
class CirqaSyncBootstrapWorkflow {
    data class RequestPlan(
        val monitoringFlushId: Int,
        val batteryStatusId: Int,
        val activitySubscriptionId: Int,
        val initialItemListId: Int = INITIAL_ITEM_LIST_ID,
    )

    private var initialListPlanned = false

    @Synchronized
    fun planIfReady(
        syncAccepted: Boolean,
        handleAvailable: Boolean,
        requestIds: CirqaSyncRequestIdSequence,
    ): RequestPlan? {
        if (!syncAccepted || !handleAvailable || initialListPlanned) return null
        initialListPlanned = true
        return RequestPlan(
            monitoringFlushId = requestIds.next(),
            batteryStatusId = requestIds.next(),
            activitySubscriptionId = requestIds.next(),
        )
    }

    @Synchronized
    fun reset() {
        initialListPlanned = false
    }

    companion object {
        const val INITIAL_ITEM_LIST_ID = 2
    }
}
