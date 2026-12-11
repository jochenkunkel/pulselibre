package de.pulselibre.wearable.cirqa.protocol

/**
 * Interprets a FileAccess ItemList response without conflating session
 * pagination with a separate transaction token. This model never emits BLE.
 */
object CirqaItemListProgress {
    const val ITEM_LIST_SUCCESS_STATUS = 0L
    enum class Next {
        FAILED,
        SESSION_PAGE,
        TRANSACTION_PENDING,
        COMPLETE
    }

    fun next(page: CirqaFileAccessItemListParser.ItemListPage): Next {
        if (page.status != ITEM_LIST_SUCCESS_STATUS) {
            return Next.FAILED
        }
        return when {
            page.sessionId != null -> Next.SESSION_PAGE
            page.nextTransactionId != null -> Next.TRANSACTION_PENDING
            else -> Next.COMPLETE
        }
    }
}
