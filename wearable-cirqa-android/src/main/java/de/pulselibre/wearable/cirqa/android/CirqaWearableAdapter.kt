package de.pulselibre.wearable.cirqa.android

import android.bluetooth.BluetoothManager
import android.content.Context
import de.pulselibre.wearable.cirqa.CirqaWearableProfile
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession

/** Android adapter shell; the host supplies its app-specific lifecycle session implementation. */
class CirqaWearableAdapter(
    private val context: Context,
    private val sessionFactory: (WearableIdentity, WearableProfile) -> WearableSession,
) : WearableAdapter {
    override val id: String = CirqaWearableProfile.ADAPTER_ID

    override fun supports(identity: WearableIdentity): Boolean = CirqaWearableProfile.supports(identity)

    override fun profile(identity: WearableIdentity): WearableProfile = CirqaWearableProfile.profile(identity)

    override fun openSession(identity: WearableIdentity): WearableSession {
        val profile = profile(identity)
        check(context.getSystemService(BluetoothManager::class.java)?.adapter != null) {
            "Bluetooth is unavailable"
        }
        return sessionFactory(identity, profile)
    }
}
