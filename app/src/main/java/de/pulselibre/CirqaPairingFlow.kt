package de.pulselibre

/** Pure state decisions for the Android bond entry flow; this does not initialize the band protocol. */
internal object CirqaPairingFlow {
    enum class Phase(
        val androidBondEstablished: Boolean = false,
        /** Only [GARMIN_VERIFIED] proves that the band answered PulseLibre in the Garmin protocol. */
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
        /** Read-only check running: GFDI registration plus a settings-screen read on the band. */
        VERIFYING(androidBondEstablished = true),
        /** The band registered GFDI and answered a settings read: it is set up and usable here. */
        GARMIN_VERIFIED(androidBondEstablished = true, garminInitializationVerified = true),
        /** Bonded, but the band did not answer in the Garmin protocol (busy, out of range or not set up). */
        GARMIN_UNVERIFIED(androidBondEstablished = true),
        /** Bonded; the check could not run because another PulseLibre Bluetooth session is active. */
        VERIFY_BUSY(androidBondEstablished = true),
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

    /** Phases after which the wizard starts the read-only Garmin protocol check. */
    fun shouldVerify(phase: Phase): Boolean = phase == Phase.BONDED || phase == Phase.ALREADY_BONDED

    /** Outcome of the check; only an actual band answer counts as verified. */
    fun verificationFinished(bandAnswered: Boolean, busy: Boolean): Phase = when {
        bandAnswered -> Phase.GARMIN_VERIFIED
        busy -> Phase.VERIFY_BUSY
        else -> Phase.GARMIN_UNVERIFIED
    }

    /** The wizard row stays visible while a pairing run is in progress or reports its result. */
    fun keepsWizardVisible(phase: Phase): Boolean = phase != Phase.INSTRUCTIONS

    fun bondRequestStarted(state: BondState): Phase = when (state) {
        BondState.NONE -> Phase.ANDROID_PROMPT
        BondState.BONDING -> Phase.BONDING
        BondState.BONDED -> Phase.BONDED
    }
}
