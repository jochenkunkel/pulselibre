package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EventPersistenceDiagnosticsTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun syntheticLine(index: Int): String =
        """{"schema":1,"type":"reading","received_at_utc":"2027-01-01T00:00:${"%02d".format(index % 60)}Z","service":6,"bpm":${60 + index % 40}}"""

    @Test fun foundNotFoundAndInvalidKeyAgainstRealSqliteUniqueIndex() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-basic-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val first = syntheticLine(1)
            val second = syntheticLine(2)
            CirqaDatabase(context).use { helper ->
                assertTrue(helper.insertLine(first))
                assertTrue(helper.insertLine(second))
            }
            val dbFile = DatabaseFiles.sqliteFile(context)
            val before = dbFile.readBytes()
            val port = DatabaseEventPersistenceReadPort(context)
            val firstKey = EventPersistenceIdentity.lineSha256(first)
            val missingKey = EventPersistenceIdentity.lineSha256(syntheticLine(99))

            val found = port.lookup(firstKey, null)
            assertEquals(EventPersistenceStatus.FOUND, found.status)
            assertEquals("matched", found.reasonCode)
            assertEquals(
                EventPersistenceStatus.FOUND,
                port.lookup(firstKey.uppercase(), null).status
            )
            val missing = port.lookup(missingKey, null)
            assertEquals(EventPersistenceStatus.NOT_FOUND, missing.status)
            assertEquals("no_match", missing.reasonCode)

            val invalid = port.lookup("not-a-sha256", null)
            assertEquals(EventPersistenceStatus.UNAVAILABLE, invalid.status)
            assertEquals("invalid_key", invalid.reasonCode)
            assertEquals(EventPersistenceStatus.UNAVAILABLE, port.lookup("", null).status)

            assertTrue("read-only lookup must not modify the database file", before.contentEquals(dbFile.readBytes()))
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM events", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(2L, rows.getLong(0))
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun queryPlanUsesExistingUniqueIndexAndNeverScansEvents() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-plan-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper -> helper.writableDatabase }
            val dbFile = DatabaseFiles.sqliteFile(context)
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val details = db.rawQuery(
                    EVENT_PERSISTENCE_QUERY_PLAN_SQL,
                    arrayOf("a".repeat(64)),
                    null,
                ).use { rows ->
                    buildList {
                        while (rows.moveToNext()) add(rows.getString(3))
                    }
                }
                Log.i(TAG, "EVENT_PERSISTENCE_QUERY_PLAN=" + details.joinToString(" | "))
                assertTrue("expected indexed SEARCH plan: $details", details.any {
                    it.contains("SEARCH events USING") && it.contains("sqlite_autoindex_events_1")
                })
                assertTrue("must not scan events: $details", details.none { it.contains("SCAN events") })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun missingDatabaseWrongSchemaRestoreAndActiveWriterAreNeverNotFound() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val validKey = "b".repeat(64)
        val missingRoot = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-missing-").toFile()
        val wrongRoot = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-wrong-").toFile()
        val noIndexRoot = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-noindex-").toFile()
        val activeRoot = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-writer-").toFile()
        try {
            val missingContext = IsolatedContext(base, missingRoot)
            val missing = DatabaseEventPersistenceReadPort(missingContext).lookup(validKey, null)
            assertEquals(EventPersistenceStatus.UNAVAILABLE, missing.status)
            assertEquals("database_missing", missing.reasonCode)

            val wrongContext = IsolatedContext(base, wrongRoot)
            val wrongFile = DatabaseFiles.sqliteFile(wrongContext)
            SQLiteDatabase.openOrCreateDatabase(wrongFile, null).use { db ->
                db.execSQL("CREATE TABLE other(x TEXT)")
            }
            val wrong = DatabaseEventPersistenceReadPort(wrongContext).lookup(validKey, null)
            assertEquals(EventPersistenceStatus.UNAVAILABLE, wrong.status)
            assertTrue(wrong.reasonCode in setOf("query_failed", "query_plan_unverified"))

            val noIndexContext = IsolatedContext(base, noIndexRoot)
            val noIndexFile = DatabaseFiles.sqliteFile(noIndexContext)
            SQLiteDatabase.openOrCreateDatabase(noIndexFile, null).use { db ->
                db.execSQL("CREATE TABLE events(line_sha256 TEXT)")
                db.execSQL("INSERT INTO events VALUES(?)", arrayOf(validKey))
            }
            val noIndex = DatabaseEventPersistenceReadPort(noIndexContext).lookup(validKey, null)
            assertEquals(EventPersistenceStatus.UNAVAILABLE, noIndex.status)
            assertEquals("query_plan_unverified", noIndex.reasonCode)

            val restoreContext = IsolatedContext(base, wrongRoot)
            val marker = File(restoreContext.filesDir, ".restore-pending")
            assertTrue(marker.createNewFile() || marker.exists())
            try {
                val restore = DatabaseEventPersistenceReadPort(restoreContext).lookup(validKey, null)
                assertEquals(EventPersistenceStatus.UNAVAILABLE, restore.status)
                assertEquals("restore_active", restore.reasonCode)
            } finally {
                marker.delete()
            }

            val activeContext = IsolatedContext(base, activeRoot)
            CirqaDatabase(activeContext).use { helper ->
                assertTrue(helper.insertLine(syntheticLine(7)))
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = Thread {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.RECORDER_EVENT) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            writer.start()
            try {
                assertTrue("writer gate acquired", entered.await(2, TimeUnit.SECONDS))
                val active = DatabaseEventPersistenceReadPort(activeContext).lookup(validKey, null)
                assertEquals(EventPersistenceStatus.BUSY, active.status)
                assertEquals("writer_active", active.reasonCode)
            } finally {
                release.countDown()
                writer.join(5_000)
            }
        } finally {
            listOf(missingRoot, wrongRoot, noIndexRoot, activeRoot).forEach { it.deleteRecursively() }
        }
    }

    @Test fun preCancelledSignalReturnsCancelledWithoutNotFound() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-cancel-").toFile()
        try {
            val signal = CancellationSignal()
            signal.cancel()
            val result = DatabaseEventPersistenceReadPort(IsolatedContext(base, root))
                .lookup("c".repeat(64), signal)
            assertEquals(EventPersistenceStatus.CANCELLED, result.status)
            assertEquals("cancelled", result.reasonCode)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun collectorUsesBoundedTimeoutBusyAndRecoveryOnSharedWorker() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "event-persist-collector-").toFile()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val calls = AtomicInteger(0)
        try {
            val context = IsolatedContext(base, root)
            val port = EventPersistenceReadPort { _, _ ->
                calls.incrementAndGet()
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                finished.countDown()
                EventPersistenceResult(EventPersistenceStatus.FOUND, "injected")
            }
            val invalidCalls = AtomicInteger(0)
            val invalid = DiagnosticsCollector.lookupEventPersistence(
                context,
                "bad-key",
                read = { _, _ ->
                    invalidCalls.incrementAndGet()
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "injected")
                },
            )
            assertEquals(EventPersistenceStatus.UNAVAILABLE, invalid.status)
            assertEquals("invalid_key", invalid.reasonCode)
            assertEquals(0, invalidCalls.get())
            val disabled = DiagnosticsCollector.lookupEventPersistence(
                context,
                "d".repeat(64),
                timeoutMs = 0L,
                read = port,
            )
            assertEquals(EventPersistenceStatus.TIMEOUT, disabled.status)
            assertEquals("budget_disabled", disabled.reasonCode)
            assertEquals(0, calls.get())

            val started = System.nanoTime()
            val timedOut = DiagnosticsCollector.lookupEventPersistence(context, "d".repeat(64), 150L, port)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("entered injected read", entered.await(1, TimeUnit.SECONDS))
            assertEquals(EventPersistenceStatus.TIMEOUT, timedOut.status)
            assertEquals("timeout", timedOut.reasonCode)
            assertTrue("lookup export must stay bounded, took ${elapsedMs}ms", elapsedMs < 1_000L)

            val busy = DiagnosticsCollector.lookupEventPersistence(context, "d".repeat(64), 150L, port)
            assertEquals(EventPersistenceStatus.BUSY, busy.status)
            assertEquals("previous_read_active", busy.reasonCode)
            assertEquals(1, calls.get())

            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var recovered = EventPersistenceStatus.BUSY
            while (System.nanoTime() < deadline && recovered == EventPersistenceStatus.BUSY) {
                recovered = DiagnosticsCollector.lookupEventPersistence(
                    context,
                    "d".repeat(64),
                    500L,
                    EventPersistenceReadPort { _, _ ->
                        EventPersistenceResult(EventPersistenceStatus.FOUND, "recovered")
                    },
                ).status
                if (recovered == EventPersistenceStatus.BUSY) Thread.sleep(10)
            }
            assertEquals(EventPersistenceStatus.FOUND, recovered)
        } finally {
            release.countDown()
            finished.await(5, TimeUnit.SECONDS)
            root.deleteRecursively()
        }
    }

    @Test fun testLaboratoryOffersExplicitBoundedReferenceDiagnosisWithoutKeyInput() {
        RecorderPersistenceReferenceTracker.resetForTest()
        try {
            fun views(root: View): List<View> {
                val result = mutableListOf<View>()
                fun visit(view: View) {
                    result += view
                    if (view is ViewGroup) {
                        for (index in 0 until view.childCount) visit(view.getChildAt(index))
                    }
                }
                visit(root)
                return result
            }
            ActivityScenario.launch(CirqaTestLaboratoryActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val all = views(activity.findViewById(android.R.id.content))
                    assertTrue(all.filterIsInstance<TextView>().any {
                        it.text.toString().contains("Einzelwert-Persistenzdiagnose")
                    })
                    assertTrue(all.filterIsInstance<EditText>().isEmpty())
                    val toggle = all.filterIsInstance<Button>().first {
                        it.text.toString() == "Einzelwertdiagnose aktivieren"
                    }
                    assertTrue("diagnosis is disabled by default", !RecorderPersistenceReferenceTracker.isEnabled)
                    toggle.performClick()
                    assertTrue("explicit activation enables tracker", RecorderPersistenceReferenceTracker.isEnabled)
                    val allActive = views(activity.findViewById(android.R.id.content))
                    assertTrue(allActive.filterIsInstance<TextView>().any {
                        it.text.toString().contains("Diagnose aktiv") &&
                            it.text.toString().contains("max. 16 Referenzen")
                    })
                    val disable = allActive.filterIsInstance<Button>().first {
                        it.text.toString() == "Einzelwertdiagnose deaktivieren und löschen"
                    }
                    disable.performClick()
                    assertTrue("deactivation clears tracker", !RecorderPersistenceReferenceTracker.isEnabled)
                    val allOff = views(activity.findViewById(android.R.id.content))
                    assertTrue(allOff.filterIsInstance<TextView>().any {
                        it.text.toString().contains("Diagnose aus")
                    })
                }
            }
        } finally {
            RecorderPersistenceReferenceTracker.resetForTest()
        }
    }

    private companion object {
        const val TAG = "EventPersistenceDiagnostics"
    }
}
