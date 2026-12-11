package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits

/** Offline admission policy shared by listed items and device-pushed file notices. */
class CirqaSyncFileQueuePolicy(
    private val limits: CirqaSyntheticDownloadLimits = CirqaSyntheticDownloadLimits(),
    private val maxFileBytes: Long = CirqaSyntheticDownloadLimits.MAX_FILE_BYTES
) {
    sealed class Decision {
        object Accepted : Decision()
        object Duplicate : Decision()
        object InvalidSize : Decision()
        object FileCountBudget : Decision()
        object AggregateByteBudget : Decision()
    }

    private val seenReferences = HashSet<String>()

    val acceptedFiles: Int get() = limits.acceptedFiles
    val acceptedBytes: Long get() = limits.acceptedBytes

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

    fun reset() {
        seenReferences.clear()
        limits.reset()
    }
}
