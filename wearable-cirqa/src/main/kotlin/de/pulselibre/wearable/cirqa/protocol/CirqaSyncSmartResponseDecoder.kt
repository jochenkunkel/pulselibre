package de.pulselibre.wearable.cirqa.protocol

/**
 * Pure classification of one completely reassembled Smart sync response.
 * It reports protocol facts only; session state, persistence and follow-up writes stay with the caller.
 */
object CirqaSyncSmartResponseDecoder {
    sealed interface Event {
        data object SyncResponse : Event
        data object MonitoringFlushResponse : Event
        data object ActivitySubscribed : Event
        data class ActivityState(val code: Int) : Event
        data class BatteryStatus(val response: GarminDeviceStatusProtobuf.BatteryResponse) : Event
        data class SetFlagsResult(val result: Long) : Event
        data class PullResult(val result: CirqaFileAccessItemListParser.PullResult) : Event
        data class ItemListPage(val page: CirqaFileAccessItemListParser.ItemListPage) : Event
    }

    /**
     * Emits recognized facts in the app handler's established processing order.
     * Malformed or unrelated Smart payloads yield an empty list.
     */
    fun decode(smart: ByteArray): List<Event> = buildList {
        if (CirqaSyncResponseParser.isSyncResponse(smart)) add(Event.SyncResponse)
        if (CirqaMonitoringFlushRequest.isResponse(smart)) add(Event.MonitoringFlushResponse)
        if (CirqaActivityStatus.isSubscribed(smart)) add(Event.ActivitySubscribed)
        CirqaActivityStatus.stateCode(smart)?.let { add(Event.ActivityState(it)) }
        GarminDeviceStatusProtobuf.parseBatteryResponse(smart)?.let { add(Event.BatteryStatus(it)) }
        CirqaSetFlagsResponseParser.parse(smart)?.let { add(Event.SetFlagsResult(it)) }
        CirqaFileAccessItemListParser.parsePullResult(smart)?.let { add(Event.PullResult(it)) }
        CirqaFileAccessItemListParser.parsePage(smart)?.let { add(Event.ItemListPage(it)) }
    }
}
