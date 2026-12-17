package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CirqaNotificationSettingsCodecTest {
    @Test fun encodesAndDecodesContextualNotificationSettingTransitions() {
        for (setting in CirqaNotificationSettingsCodec.observedSettings) {
            for (enabled in listOf(false, true)) {
                val encoded = CirqaNotificationSettingsCodec.encodeObservedTransition(setting.key, enabled)
                val decoded = CirqaNotificationSettingsCodec.decodeObservedTransition(encoded)
                assertEquals(setting, decoded?.first)
                assertEquals(enabled, decoded?.second)
            }
        }
    }

    @Test fun rejectsUnknownMalformedAndAmbiguousContext() {
        assertNull(CirqaNotificationSettingsCodec.decodeObservedTransition(byteArrayOf(0x0a)))
        assertNull(CirqaNotificationSettingsCodec.decodeObservedTransition(byteArrayOf()))
        val unknown = CirqaNotificationSettingsCodec.encodeObservedTransition("vo2max_change", true)
            .copyOf()
        // State codes outside the observed binary domain are rejected by parser contract.
        assertNull(CirqaNotificationSettingsCodec.decodeObservedTransition(unknown + byteArrayOf(0x00)))
    }

    @Test fun unsupportedAlarmAndHeartRateControlsCannotBeEncoded() {
        try {
            CirqaNotificationSettingsCodec.encodeObservedTransition("abnormal_hr_upper", true)
            throw AssertionError("alarm option must stay unsupported")
        } catch (_: IllegalArgumentException) {
            // Expected: alarm CRUD and readback are not established.
        }
    }
}
