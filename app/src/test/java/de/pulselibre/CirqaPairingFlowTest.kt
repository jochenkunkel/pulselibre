package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class CirqaPairingFlowTest {
    @Test fun requestRequiresPermissionAndEnabledBluetoothBeforeScanning() {
        assertEquals(CirqaPairingFlow.Phase.PERMISSION_REQUIRED, CirqaPairingFlow.request(false, true, false))
        assertEquals(CirqaPairingFlow.Phase.BLUETOOTH_REQUIRED, CirqaPairingFlow.request(true, false, false))
        assertEquals(CirqaPairingFlow.Phase.ALREADY_BONDED, CirqaPairingFlow.request(true, true, true))
        assertEquals(CirqaPairingFlow.Phase.SCANNING, CirqaPairingFlow.request(true, true, false))
    }

    @Test fun scanResultHasRecoverableEmptyAndReadyStates() {
        assertEquals(CirqaPairingFlow.Phase.SCAN_EMPTY, CirqaPairingFlow.scanFinished(0))
        assertEquals(CirqaPairingFlow.Phase.SCAN_READY, CirqaPairingFlow.scanFinished(1))
    }

    @Test fun bondBroadcastTransitionsThroughBondingToSuccessOrCancellation() {
        assertEquals(CirqaPairingFlow.Phase.BONDING, CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.BONDING))
        assertEquals(CirqaPairingFlow.Phase.BONDED, CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.BONDED))
        assertEquals(CirqaPairingFlow.Phase.CANCELLED, CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.NONE))
    }

    @Test fun androidBondSuccessDoesNotClaimGarminInitialization() {
        val bonded = CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.BONDED)
        assertEquals(true, bonded.androidBondEstablished)
        assertEquals(false, bonded.garminInitializationVerified)

        val existingBond = CirqaPairingFlow.request(permissionGranted = true, bluetoothEnabled = true, alreadyBonded = true)
        assertEquals(true, existingBond.androidBondEstablished)
        assertEquals(false, existingBond.garminInitializationVerified)
    }

    @Test fun missingConnectPermissionCannotBeReportedAsBondSuccess() {
        assertEquals(CirqaPairingFlow.Phase.PERMISSION_REQUIRED, CirqaPairingFlow.request(false, true, true))
    }

    @Test fun bondRequestReflectsWhetherAndroidMustStartWaitOrReuseTheBond() {
        assertEquals(CirqaPairingFlow.Phase.ANDROID_PROMPT, CirqaPairingFlow.bondRequestStarted(CirqaPairingFlow.BondState.NONE))
        assertEquals(CirqaPairingFlow.Phase.BONDING, CirqaPairingFlow.bondRequestStarted(CirqaPairingFlow.BondState.BONDING))
        assertEquals(CirqaPairingFlow.Phase.BONDED, CirqaPairingFlow.bondRequestStarted(CirqaPairingFlow.BondState.BONDED))
    }

    @Test(expected = IllegalArgumentException::class)
    fun scanRejectsAnImpossibleNegativeCandidateCount() {
        CirqaPairingFlow.scanFinished(-1)
    }

    @Test fun onlyABandAnswerVerifiesGarminInitialization() {
        assertEquals(true, CirqaPairingFlow.shouldVerify(CirqaPairingFlow.Phase.BONDED))
        assertEquals(true, CirqaPairingFlow.shouldVerify(CirqaPairingFlow.Phase.ALREADY_BONDED))
        assertEquals(false, CirqaPairingFlow.shouldVerify(CirqaPairingFlow.Phase.BONDING))

        val verified = CirqaPairingFlow.verificationFinished(bandAnswered = true, busy = false)
        assertEquals(CirqaPairingFlow.Phase.GARMIN_VERIFIED, verified)
        assertEquals(true, verified.garminInitializationVerified)

        val busy = CirqaPairingFlow.verificationFinished(bandAnswered = false, busy = true)
        assertEquals(CirqaPairingFlow.Phase.VERIFY_BUSY, busy)
        val silent = CirqaPairingFlow.verificationFinished(bandAnswered = false, busy = false)
        assertEquals(CirqaPairingFlow.Phase.GARMIN_UNVERIFIED, silent)
        for (phase in listOf(busy, silent, CirqaPairingFlow.Phase.VERIFYING)) {
            assertEquals(true, phase.androidBondEstablished)
            assertEquals(false, phase.garminInitializationVerified)
        }
        assertEquals(1, CirqaPairingFlow.Phase.values().count { it.garminInitializationVerified })
    }
}
