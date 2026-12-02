package de.pulselibre

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.ui.device.CirqaConnectionCardTextBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CirqaConnectionCardTextBuilderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val builder = CirqaConnectionCardTextBuilder(context)

    @Test
    fun pairedCardRendersConnectionDetailsInOrder() {
        val message = builder.build(
            bonded = true,
            scanMatch = true,
            gattState = "Connected",
            linkStatus = "Ready"
        )

        assertEquals(
            "CIRQA Smart Band\n" +
                context.getString(R.string.main_card_bonded) + "\n" +
                context.getString(R.string.main_card_scan_match) + "\n" +
                "Connected\nReady",
            message
        )
    }

    @Test
    fun unpairedCardOmitsPairingAndScanDetails() {
        val message = builder.build(
            bonded = false,
            scanMatch = true,
            gattState = "Disconnected",
            linkStatus = "Idle"
        )

        assertEquals("CIRQA Smart Band\nDisconnected\nIdle", message)
        assertFalse(message.contains(context.getString(R.string.main_card_bonded)))
        assertFalse(message.contains(context.getString(R.string.main_card_scan_match)))
        assertTrue(message.endsWith("Idle"))
    }
}
