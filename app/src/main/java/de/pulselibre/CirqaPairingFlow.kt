package de.pulselibre

/** Pure state decisions for the Android bond entry flow; this does not initialize the band protocol. */
internal object CirqaPairingFlow {
    enum class Phase {
        INSTRUCTIONS,
        PERMISSION_REQUIRED,
        BLUETOOTH_REQUIRED,
        ALREADY_BONDED,
        SCANNING,
        SCAN_EMPTY,
        SCAN_READY,
        ANDROID_PROMPT,
        BONDING,
        BONDED,
        CANCELLED,
        START_FAILED,
        STALE_DEVICE,
    }

    enum class BondState { NONE, BONDING, BONDED }

    fun request(permissionGranted: Boolean, bluetoothEnabled: Boolean, alreadyBonded: Boolean): Phase = when {
        !permissionGranted -> Phase.PERMISSION_REQUIRED
        !bluetoothEnabled -> Phase.BLUETOOTH_REQUIRED
        alreadyBonded -> Phase.ALREADY_BONDED
        else -> Phase.SCANNING
    }

    fun scanFinished(candidateCount: Int): Phase {
        require(candidateCount >= 0)
        return if (candidateCount == 0) Phase.SCAN_EMPTY else Phase.SCAN_READY
    }

    fun bondChanged(state: BondState): Phase = when (state) {
        BondState.NONE -> Phase.CANCELLED
        BondState.BONDING -> Phase.BONDING
        BondState.BONDED -> Phase.BONDED
    }

    fun bondRequestStarted(state: BondState): Phase = when (state) {
        BondState.NONE -> Phase.ANDROID_PROMPT
        BondState.BONDING -> Phase.BONDING
        BondState.BONDED -> Phase.BONDED
    }
}
