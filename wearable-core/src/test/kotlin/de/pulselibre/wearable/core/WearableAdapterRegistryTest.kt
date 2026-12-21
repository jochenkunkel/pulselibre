package de.pulselibre.wearable.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearableAdapterRegistryTest {
    @Test fun sessionCoordinatorAllowsOnlyOneOwnerAndRequiresMatchingRelease() {
        val first = Any()
        val second = Any()

        assertEquals(true, WearableSessionCoordinator.acquire(first))
        try {
            assertEquals(false, WearableSessionCoordinator.acquire(second))
            WearableSessionCoordinator.release(second)
            assertEquals(true, WearableSessionCoordinator.isBusy())
        } finally {
            WearableSessionCoordinator.release(first)
        }
        assertEquals(false, WearableSessionCoordinator.isBusy())
    }

    @Test fun holderNamesTheOwnerTypeAndHowLongItHeldTheSession() {
        class SyncProbe
        val owner = SyncProbe()
        assertNull(WearableSessionCoordinator.holder())
        assertEquals(true, WearableSessionCoordinator.acquire(owner, nowMs = 1_000L))
        try {
            assertEquals(WearableSessionCoordinator.Holder(
                "SyncProbe", 41_000L, WearableSessionCoordinator.JobKind.OTHER,
            ), WearableSessionCoordinator.holder(nowMs = 42_000L))
        } finally {
            WearableSessionCoordinator.release(owner)
        }
        assertNull(WearableSessionCoordinator.holder())
    }

    @Test fun selectsFirstAdapterThatSupportsAnIdentity() {
        val expected = FakeAdapter("example", supports = true)
        val registry = WearableAdapterRegistry(listOf(FakeAdapter("other", false), expected))

        assertEquals(expected, registry.adapterFor(WearableIdentity("opaque-device-id")))
    }

    @Test fun unknownDeviceDoesNotFallBackToAnUnrelatedAdapter() {
        val registry = WearableAdapterRegistry(listOf(FakeAdapter("example", supports = false)))

        assertNull(registry.adapterFor(WearableIdentity("unknown")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateAdapterIdsAreRejected() {
        WearableAdapterRegistry(listOf(FakeAdapter("same", false), FakeAdapter("same", true)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankAdapterIdsAreRejected() {
        WearableAdapterRegistry(listOf(FakeAdapter(" ", true)))
    }

    private class FakeAdapter(
        override val id: String,
        private val supports: Boolean,
    ) : WearableAdapter {
        override fun supports(identity: WearableIdentity): Boolean = supports

        override fun profile(identity: WearableIdentity) = WearableProfile(
            adapterId = id,
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = setOf(WearableCapability.LIVE_METRICS),
        )

        override fun openSession(identity: WearableIdentity): WearableSession =
            error("Registry tests do not create sessions")
    }
}
