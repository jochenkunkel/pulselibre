package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CirqaSyncSessionDeadlineTest {
    @Test fun progressResetsTheIdleDeadline() {
        val deadline = CirqaSyncSessionDeadline(startMs = 0)

        assertNull(deadline.check("queued", 0))
        assertNull(deadline.check("transferring", CirqaSyncSessionDeadline.IDLE_LIMIT_MS))
        assertNull(deadline.check("transferring", 2 * CirqaSyncSessionDeadline.IDLE_LIMIT_MS - 1))
        assertEquals(
            CirqaSyncSessionDeadline.Expiry.IDLE,
            deadline.check("transferring", 2 * CirqaSyncSessionDeadline.IDLE_LIMIT_MS)
        )
    }

    @Test fun totalSessionLimitWinsEvenWhenProgressContinues() {
        val deadline = CirqaSyncSessionDeadline(startMs = 10)

        assertNull(deadline.check("a", CirqaSyncSessionDeadline.MAX_SESSION_MS - 1))
        assertEquals(
            CirqaSyncSessionDeadline.Expiry.TOTAL,
            deadline.check("b", 10 + CirqaSyncSessionDeadline.MAX_SESSION_MS)
        )
    }

    @Test fun repeatedSignatureDoesNotCountAsProgress() {
        val deadline = CirqaSyncSessionDeadline(startMs = 0)

        assertNull(deadline.check("same", 0))
        assertEquals(
            CirqaSyncSessionDeadline.Expiry.IDLE,
            deadline.check("same", CirqaSyncSessionDeadline.IDLE_LIMIT_MS)
        )
    }
}
