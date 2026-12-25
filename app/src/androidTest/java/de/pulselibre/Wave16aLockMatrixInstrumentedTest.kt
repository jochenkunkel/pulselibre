package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Deterministic lock/call matrix between SQLiteOpenHelper.onOpen and CirqaSqliteWriteGate.
 * Isolated synthetic SQLite only; no hardware, production data or release evidence.
 */
@RunWith(AndroidJUnit4::class)
class Wave16aLockMatrixInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
            base.getSharedPreferences("w16a-lock-${root.name}-$name", mode)
    }

    private fun isolated(label: String): Pair<IsolatedContext, File> {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16a-$label-").toFile()
        return IsolatedContext(base, root) to root
    }

    private fun hasTable(context: Context, table: String): Boolean =
        CirqaDatabase(context).use { database ->
            database.readableDatabase.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)
            ).use { it.moveToFirst() }
        }

    private class GateHolder {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread({
            try {
                CirqaSqliteWriteGate.withWrite {
                    held.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "test did not release held write gate" }
                }
            } catch (failure: Throwable) {
                this.failure.set(failure)
            } finally {
                done.countDown()
            }
        }, "w16a-lock-gate-holder")

        fun startAndAwaitHeld() {
            thread.start()
            assertTrue("gate holder must acquire the write gate", held.await(5, TimeUnit.SECONDS))
        }

        fun releaseAndJoin() {
            release.countDown()
            assertTrue("gate holder must release", done.await(10, TimeUnit.SECONDS))
            thread.join(2_000)
            failure.get()?.let { throw AssertionError("gate holder failed", it) }
        }
    }

    @Test fun completeSchemaOnOpenIsReadOnlyWhileMissingDdlOnOpenWaitsForWriteGate() {
        val (context, root) = isolated("onopen-gate")
        val holder = GateHolder()
        val holder2 = GateHolder()
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            // Complete schema: onOpen checks are read-only and must not wait for an unrelated gate holder.
            holder.startAndAwaitHeld()
            val readStarted = CountDownLatch(1)
            val readDone = CountDownLatch(1)
            val readFailure = AtomicReference<Throwable?>()
            val reader = Thread({
                readStarted.countDown()
                try {
                    CirqaDatabase(context).use { database ->
                        database.readableDatabase.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use {
                            check(it.moveToFirst())
                        }
                    }
                } catch (failure: Throwable) {
                    readFailure.set(failure)
                } finally {
                    readDone.countDown()
                }
            }, "w16a-onopen-readonly")
            reader.start()
            assertTrue(readStarted.await(5, TimeUnit.SECONDS))
            assertTrue("read-only onOpen must complete while the write gate is held",
                readDone.await(3, TimeUnit.SECONDS))
            readFailure.get()?.let { throw AssertionError("read-only open failed", it) }
            holder.releaseAndJoin()

            // Missing additive table: onOpen needs DDL and must wait for the held write gate before any DDL.
            val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                raw.execSQL("DROP TABLE generic_observation_provenance")
            }
            holder2.startAndAwaitHeld()
            val ddlDone = CountDownLatch(1)
            val ddlFailure = AtomicReference<Throwable?>()
            val opener = Thread({
                try {
                    CirqaDatabase(context).use { database ->
                        assertTrue(database.readableDatabase.rawQuery(
                            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                        ).use { it.moveToFirst() })
                    }
                } catch (failure: Throwable) {
                    ddlFailure.set(failure)
                } finally {
                    ddlDone.countDown()
                }
            }, "w16a-onopen-ddl")
            opener.start()
            Thread.sleep(200L)
            assertFalse("onOpen DDL must wait for the coordinated write gate", ddlDone.await(100, TimeUnit.MILLISECONDS))
            val tableBeforeGrade = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
                raw.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                ).use { it.moveToFirst() }
            }
            assertFalse("table must not exist before the gate is granted", tableBeforeGrade)
            holder2.releaseAndJoin()
            assertTrue("onOpen must finish after the write gate is released", ddlDone.await(8, TimeUnit.SECONDS))
            ddlFailure.get()?.let { throw AssertionError("gated onOpen failed", it) }
            opener.join(2_000)
            assertTrue("gated onOpen creates the additive table", hasTable(context, "generic_observation_provenance"))
        } finally {
            holder.releaseAndJoin()
            holder2.releaseAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun onOpenMigrationReentersWriteGateOnSameThreadWithoutDeadlock() {
        val (context, root) = isolated("onopen-reentrant")
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                raw.execSQL("DROP TABLE generic_observation_provenance")
            }
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "w16a-same-thread-gate-open")
            }
            try {
                val future = executor.submit<Boolean> {
                    // Same thread already holds the fair gate; onOpen's DDL branch must re-enter it reentrantly.
                    CirqaSqliteWriteGate.withWrite {
                        CirqaDatabase(context).use { database ->
                            database.readableDatabase.rawQuery(
                                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                            ).use { it.moveToFirst() }
                        }
                    }
                }
                assertTrue("same-thread onOpen re-entry must not deadlock", future.get(8, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
            assertTrue(hasTable(context, "generic_observation_provenance"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun r1LiveAutocommitWaitsOnWriteGateWithoutBusyRetriesAndAcksOnlyAfterPersistence() {
        val (context, root) = isolated("r1-gate-wait")
        val holder = GateHolder()
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            holder.startAndAwaitHeld()
            val lineStore = CirqaDatabaseEventLineStore(context)
            try {
                val liveLog = CirqaLocalLog(lineStore)
                val metrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
                liveLog.onAppendMetrics = { metrics.add(it) }
                val done = CountDownLatch(1)
                val persisted = AtomicReference<Boolean?>()
                val failure = AtomicReference<Throwable?>()
                val writer = Thread({
                    try {
                        persisted.set(liveLog.append("reading", mapOf(
                            "received_at_utc" to "2026-12-25T10:00:00Z", "service" to 6, "bpm" to 72,
                        )))
                    } catch (throwable: Throwable) {
                        failure.set(throwable)
                    } finally {
                        done.countDown()
                    }
                }, "w16a-r1-live-writer")
                writer.start()
                Thread.sleep(150L)
                assertFalse("R1 append must wait for the write gate before SQLite", done.await(100, TimeUnit.MILLISECONDS))
                CirqaDatabase(context).use { database ->
                    assertEquals("no row may exist while the gate is held", 0L, database.eventCount())
                }
                holder.releaseAndJoin()
                assertTrue("R1 append must finish after gate release", done.await(8, TimeUnit.SECONDS))
                writer.join(2_000)
                failure.get()?.let { throw AssertionError("R1 append failed", it) }
                assertEquals(true, persisted.get())
                assertEquals("R1 autocommit persists exactly one row", 1L,
                    CirqaDatabase(context).use { it.eventCount() })
                assertEquals(1, metrics.size)
                assertEquals("coordinated wait must not consume SQLite busy retries", 0, metrics.single().busyRetries)
            } finally {
                lineStore.close()
            }
        } finally {
            holder.releaseAndJoin()
            root.deleteRecursively()
        }
    }
}
