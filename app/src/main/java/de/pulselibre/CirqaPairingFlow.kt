package de.pulselibre

/** Pure state decisions for the Android bond entry flow; this does not initialize the band protocol. */
internal object CirqaPairingFlow {
    enum class Phase(
        val androidBondEstablished: Boolean = false,
        /** No phase in the Android bond wizard proves Garmin Connect setup or band initialization. */
        val garminInitializationVerified: Boolean = false,
    ) {
        INSTRUCTIONS,
        PERMISSION_REQUIRED,
        BLUETOOTH_REQUIRED,
        ALREADY_BONDED(androidBondEstablished = true),
        SCANNING,
        SCAN_EMPTY,
        SCAN_READY,
        ANDROID_PROMPT,
        BONDING,
        /** Android's system bond is complete; Garmin Connect setup/initialization is not verified here. */
        BONDED(androidBondEstablished = true),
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
