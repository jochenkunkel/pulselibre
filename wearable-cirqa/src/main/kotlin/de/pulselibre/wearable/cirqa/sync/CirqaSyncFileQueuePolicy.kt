package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits

/** Offline admission policy shared by listed items and device-pushed file notices. */
class CirqaSyncFileQueuePolicy(
    private val limits: CirqaSyntheticDownloadLimits = CirqaSyntheticDownloadLimits(),
    private val maxFileBytes: Long = CirqaSyntheticDownloadLimits.MAX_FILE_BYTES
) {
    data class QueuedFile(val item: CirqaFileAccessItemListParser.Item, val localId: Long)

    sealed class PullDecision {
        object Empty : PullDecision()
        data class InvalidSize(val file: QueuedFile) : PullDecision()
        data class Ready(val file: QueuedFile, val requestId: Int) : PullDecision()
    }

    sealed class PageAction {
        data class Accepted(val item: CirqaFileAccessItemListParser.Item) : PageAction()
        data class VerifiedLocalImport(val item: CirqaFileAccessItemListParser.Item) : PageAction()
        data class Duplicate(val item: CirqaFileAccessItemListParser.Item) : PageAction()
        data class Rejected(
            val item: CirqaFileAccessItemListParser.Item,
            val reason: Decision,
        ) : PageAction()
    }

    sealed class Decision {
        object Accepted : Decision()
        object Duplicate : Decision()
        object InvalidSize : Decision()
        object FileCountBudget : Decision()
        object AggregateByteBudget : Decision()
    }

    private val seenReferences = HashSet<String>()
    private val pending = java.util.ArrayDeque<QueuedFile>()

    val acceptedFiles: Int get() = limits.acceptedFiles
    val acceptedBytes: Long get() = limits.acceptedBytes
    val pendingCount: Int get() = pending.size
    val hasPending: Boolean get() = pending.isNotEmpty()

    /** Adds a file after admission and local pipeline selection have both succeeded. */
    fun enqueueAccepted(item: CirqaFileAccessItemListParser.Item, localId: Long) {
        require(localId > 0)
        pending.addLast(QueuedFile(item, localId))
    }

    fun pollNext(): QueuedFile? = pending.pollFirst()

    /** Selects the next queued file and allocates an ID only for a valid pull. */
    fun nextPull(requestIds: CirqaSyncRequestIdSequence): PullDecision {
        val file = pending.pollFirst() ?: return PullDecision.Empty
        if (file.item.dataSize !in 1..maxFileBytes) return PullDecision.InvalidSize(file)
        return PullDecision.Ready(file, requestIds.next())
    }

    fun clearPending() = pending.clear()

    /** Duplicate exact references are ignored; changed metadata remains a distinct candidate. */
    fun admit(item: CirqaFileAccessItemListParser.Item, elapsedMillis: Long = 0): Decision {
        val key = CirqaFileAccessItemListParser.pushDeduplicationKey(item)
        if (key in seenReferences) return Decision.Duplicate
        if (item.dataSize !in 1..maxFileBytes) return Decision.InvalidSize
        if (limits.acceptedFiles >= CirqaSyntheticDownloadLimits.MAX_FILES) return Decision.FileCountBudget
        if (!limits.canAcceptFile(item.dataSize, elapsedMillis, maxFileBytes)) {
            return Decision.AggregateByteBudget
        }
        check(limits.acceptFile(item.dataSize, elapsedMillis, maxFileBytes))
        seenReferences += key
        return Decision.Accepted
    }

    /**
     * Plans pulls for one parsed item-list page in wire order. The caller supplies its local
     * verified-import check; protocol admission, deduplication and budgets stay here.
     * Planning stops at the first rejected item so later entries cannot be mistaken as queued.
     */
    fun admitPage(
        items: List<CirqaFileAccessItemListParser.Item>,
        shouldPull: (CirqaFileAccessItemListParser.Item) -> Boolean = { true },
    ): List<PageAction> {
        val actions = ArrayList<PageAction>()
        for (item in items) {
            if (!shouldPull(item)) {
                actions += PageAction.VerifiedLocalImport(item)
                continue
            }
            when (val decision = admit(item)) {
                Decision.Accepted -> actions += PageAction.Accepted(item)
                Decision.Duplicate -> actions += PageAction.Duplicate(item)
                Decision.InvalidSize,
                Decision.FileCountBudget,
                Decision.AggregateByteBudget -> {
                    actions += PageAction.Rejected(item, decision)
                    break
                }
            }
        }
        return actions
    }

    fun reset() {
        seenReferences.clear()
        pending.clear()
        limits.reset()
    }
}
