package de.pulselibre.ble.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaSyncContinuationRequest
import de.pulselibre.CirqaSyncPipelineLedger
import de.pulselibre.CirqaSyncTiming

internal sealed interface CirqaSyncWriteTag {
    data class Pull(val requestId: Int, val localId: Long) : CirqaSyncWriteTag
    data class ItemList(
        val requestId: Int,
        val continuation: CirqaSyncContinuationRequest.Kind? = null
    ) : CirqaSyncWriteTag
    data class Bootstrap(val requestId: Int) : CirqaSyncWriteTag
}

/** Applies sync bookkeeping after the Android GATT write API accepts or rejects a request. */
internal class CirqaSyncWriteObserver(
    private val ledger: CirqaSyncPipelineLedger,
    private val continuationRequest: CirqaSyncContinuationRequest,
    private val timing: CirqaSyncTiming
) {
    /** Returns true when the accepted request is a file pull. */
    fun accepted(tag: CirqaSyncWriteTag?): Boolean = when (tag) {
        is CirqaSyncWriteTag.Pull -> {
            ledger.record(tag.localId, CirqaSyncPipelineLedger.Stage.BLE_WRITE_ACCEPTED)
            timing.start("item:${tag.localId}:transfer", CirqaSyncTiming.Stage.FILE_TRANSFER)
            true
        }
        is CirqaSyncWriteTag.ItemList -> {
            tag.continuation?.let { continuationRequest.writeAccepted(tag.requestId) }
            timing.start(
                "list:${tag.requestId}",
                when (tag.continuation) {
                    CirqaSyncContinuationRequest.Kind.SESSION_PAGE -> CirqaSyncTiming.Stage.SESSION_PAGE
                    CirqaSyncContinuationRequest.Kind.TRANSACTION_FOLLOWUP ->
                        CirqaSyncTiming.Stage.TRANSACTION_FOLLOWUP
                    null -> CirqaSyncTiming.Stage.ITEM_LIST_RESPONSE
                }
            )
            false
        }
        is CirqaSyncWriteTag.Bootstrap -> {
            timing.start("bootstrap", CirqaSyncTiming.Stage.BOOTSTRAP)
            false
        }
        null -> false
    }

    /** Returns true only when this rejection newly marks a selected file failed. */
    fun rejected(tag: CirqaSyncWriteTag?): Boolean = when (tag) {
        is CirqaSyncWriteTag.Pull -> {
            val failed = ledger.failWriteIfNoResponse(tag.localId)
            timing.stop("item:${tag.localId}:transfer", CirqaSyncTiming.Stage.FILE_TRANSFER)
            failed
        }
        is CirqaSyncWriteTag.ItemList -> {
            tag.continuation?.let {
                continuationRequest.writeRejected(tag.requestId)
                timing.stop("list:${tag.requestId}")
            }
            false
        }
        is CirqaSyncWriteTag.Bootstrap -> {
            timing.stop("bootstrap", CirqaSyncTiming.Stage.BOOTSTRAP)
            false
        }
        null -> false
    }

    /** Returns true when this callback failure newly marks a selected file failed. */
    fun callbackFailed(tag: CirqaSyncWriteTag?): Boolean = when (tag) {
        is CirqaSyncWriteTag.Pull -> ledger.failWriteIfNoResponse(tag.localId)
        is CirqaSyncWriteTag.ItemList -> {
            tag.continuation?.let { continuationRequest.writeFailed(tag.requestId) }
            false
        }
        is CirqaSyncWriteTag.Bootstrap, null -> false
    }
}
