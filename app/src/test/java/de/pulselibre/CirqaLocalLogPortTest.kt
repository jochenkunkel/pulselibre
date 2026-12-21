package de.pulselibre

import android.database.sqlite.SQLiteDatabaseLockedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaLocalLogPortTest {
    @Test
    fun appendDelegatesJsonLineToEventStore() {
        val lines = mutableListOf<String>()
        val log = CirqaLocalLog(
            lineStore = { line -> lines += line; true },
            lineBuilder = { type, fields -> """{"type":"$type","mode":"${fields["mode"]}"}""" },
        )

        val ok = log.append("session_start", mapOf("mode" to "continuous_notifications"))

        assertTrue(ok)
        assertEquals(listOf("""{"type":"session_start","mode":"continuous_notifications"}"""), lines)
    }

    @Test
    fun appendReportsStoreFailure() {
        val log = CirqaLocalLog(lineStore = { false }, lineBuilder = { _, _ -> "{}" })

        val ok = log.append("session_start")

        assertFalse(ok)
    }

    @Test
    fun appendRetriesBusyStoreAndReportsCallback() {
        val attempts = mutableListOf<Int>()
        var writes = 0
        val log = CirqaLocalLog(
            lineStore = {
                writes++
                if (writes < 3) throw SQLiteDatabaseLockedException("locked")
                true
            },
            lineBuilder = { _, _ -> "{}" },
        )
        log.onSqliteBusyForTest = { attempts += writes }

        val ok = log.append("session_start")

        assertTrue(ok)
        assertEquals(3, writes)
        assertEquals(listOf(1, 2), attempts)
    }

    @Test
    fun appendStopsAfterBusyRetries() {
        var writes = 0
        val log = CirqaLocalLog(
            lineStore = {
                writes++
                throw SQLiteDatabaseLockedException("locked")
            },
            lineBuilder = { _, _ -> "{}" },
        )
        log.onSqliteBusyForTest = {}

        val ok = log.append("session_start")

        assertFalse(ok)
        assertEquals(6, writes)
    }
}
