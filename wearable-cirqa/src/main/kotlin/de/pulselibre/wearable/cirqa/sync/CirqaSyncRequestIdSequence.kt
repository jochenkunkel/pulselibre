package de.pulselibre.wearable.cirqa.sync

/** Allocates the nonzero 16-bit request IDs used by one FileAccess sync run. */
class CirqaSyncRequestIdSequence(initialId: Int = FIRST_ID) {
    companion object {
        const val MAX_ID = 0xffff
        const val FIRST_ID = 1
    }

    private var nextId = initialId.also { require(it in FIRST_ID..MAX_ID) }

    @Synchronized
    fun next(): Int {
        val result = nextId
        nextId = if (result == MAX_ID) FIRST_ID else result + 1
        return result
    }

    @Synchronized
    fun reset(initialId: Int = FIRST_ID) {
        require(initialId in FIRST_ID..MAX_ID)
        nextId = initialId
    }
}
