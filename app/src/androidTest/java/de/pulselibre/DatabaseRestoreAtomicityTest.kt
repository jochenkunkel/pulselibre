package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import de.pulselibre.positiontracking.PositionTracking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** Cross-store restore rollback and process-recovery tests (#844 A2). */
@RunWith(AndroidJUnit4::class)
class DatabaseRestoreAtomicityTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()

    private fun isolated(): Pair<Context, File> {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "restore-atomic-").toFile()
        val prefPrefix = "restore-atomic-${root.name}-"
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                base.getSharedPreferences(prefPrefix + name, mode)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                              errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
        return context to root
    }

    private fun cleanup(root: File) {
        (AppSettingsBackup.STORES + "position_tracking").forEach {
            base.deleteSharedPreferences("restore-atomic-${root.name}-$it")
        }
        root.deleteRecursively()
    }

    private fun addReading(context: Context, bpm: Int, minute: Int) {
        val time = "2026-11-25T10:%02d:00Z".format(minute)
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            assertTrue(db.insertLine("""{"schema":1,"type":"reading","service":6,"received_at_utc":"$time","bpm":$bpm}"""))
        }
    }

    private fun addTrack(context: Context, start: Long, label: String): Long = PositionTrackStore(context).use { store ->
        store.startSession(start, label).also { id ->
            assertTrue(store.add(id, PositionPoint(start + 1, 51.5, -0.1, null, "gps", null, null, null)))
        }
    }

    private fun addRollup(context: Context, start: Long, value: Double) {
        CirqaDatabase(context).use { database ->
            val db = database.writableDatabase
            ObservationRollups.ensureSchema(db)
            db.execSQL(
                """INSERT INTO ${ObservationRollups.TABLE} (device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,
                   value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
                   VALUES('cirqa','heart_rate','bpm',1,?,?,1,?,?,?, ?, ?, ?,1,1)""",
                arrayOf<Any>(start, start + 3_600_000L, value, value, value, start + 1, start + 2, value)
            )
        }
    }

    private fun prepareTarget(context: Context): de.pulselibre.PreparedDatabaseRestore {
        addReading(context, 70, 0)
        addTrack(context, 1_000L, "backup")
        context.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit().putString("theme", "dark").commit()
        addRollup(context, 0L, 70.0)
        val archive = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
        return DatabaseBackup.prepareRestore(context, ByteArrayInputStream(archive))
    }

    private fun prepareCurrentState(context: Context) {
        addReading(context, 81, 1)
        val id = addTrack(context, 2_000L, "current")
        PositionTracking.setActive(context, id)
        context.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit()
            .putString("theme", "light").putString("language", "de").commit()
        addRollup(context, 3_600_000L, 81.0)
    }

    private fun assertCurrentState(context: Context) {
        CirqaDatabase(context).use { db -> assertEquals(2, db.allLines().size) }
        PositionTrackStore(context).use { store ->
            val sessions = store.sessions()
            val labels = sessions.mapNotNull { it.label }.toSet()
            assertEquals(setOf("backup", "current"), labels)
            assertEquals(2, sessions.sumOf { store.pointCount(it.id) })
            assertEquals(null, PositionTracking.activeSession(context))
        }
        assertEquals("light", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
        assertEquals("de", context.getSharedPreferences("app_appearance", 0).getString("language", null))
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM ${ObservationRollups.TABLE}", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        }
    }

    @Test fun failuresAfterEachRestorePhaseRollBackAllStores() {
        for (phase in DatabaseBackup.RestorePhase.entries) {
            val (context, root) = isolated()
            try {
                val target = prepareTarget(context)
                prepareCurrentState(context)
                try {
                    DatabaseBackup.restoreWithInjectedFailure(context, target, phase)
                    throw AssertionError("injected $phase failure was ignored")
                } catch (error: IllegalStateException) {
                    assertTrue(error.message.orEmpty().contains("Injected restore failure"))
                }
                target.close()
                assertCurrentState(context)
                assertFalse(File(root, ".restore-pending").exists())
                assertFalse(File(root, ".restore-rollback.zip").exists())
            } finally { cleanup(root) }
        }
    }

    @Test fun processAbortAfterDatabasePhaseRecoversFromDurableSnapshot() {
        val (context, root) = isolated()
        try {
            val target = prepareTarget(context)
            prepareCurrentState(context)
            try {
                DatabaseBackup.restoreWithInjectedFailure(context, target, DatabaseBackup.RestorePhase.DATABASE,
                    simulateProcessAbort = true)
                throw AssertionError("simulated process abort was ignored")
            } catch (_: DatabaseBackup.SimulatedRestoreProcessAbort) { }
            target.close()
            assertTrue(File(root, ".restore-pending").isFile)

            DatabaseBackup.recoverPendingRestore(context)

            assertCurrentState(context)
            assertFalse(File(root, ".restore-pending").exists())
        } finally { cleanup(root) }
    }

    /** #918 (S25): the UI holds the exclusive gate during a restore; the before-image must not need a writer lease. */
    @Test fun restoreSucceedsWhileTheUiHoldsTheExclusiveQuiescenceGate() {
        val (context, root) = isolated()
        val token = Any()
        try {
            val target = prepareTarget(context)
            prepareCurrentState(context)
            assertTrue(RestoreQuiescenceGate.acquire(token))
            try {
                target.use { DatabaseBackup.restore(context, it) }
                assertEquals("dark", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
                CirqaDatabase(context).use { db -> assertEquals(1, db.allLines().size) }
                // Ordinary backups stay blocked while the restore owns the gate.
                try { DatabaseBackup.write(context, ByteArrayOutputStream()); fail("backup ran during exclusive restore") }
                catch (_: IllegalStateException) { }
            } finally { RestoreQuiescenceGate.release(token) }
        } finally { cleanup(root) }
    }

    @Test fun dataOnlyRestoreKeepsThePhonesPersonalSettings() {
        val (context, root) = isolated()
        try {
            val target = prepareTarget(context)
            prepareCurrentState(context)
            target.use { DatabaseBackup.restore(context, it, includeSettings = false) }
            assertEquals("light", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
        } finally { cleanup(root) }
    }

    @Test fun settingsOnlyRestoreLeavesSqlGpsAndRollupsUntouched() {
        val (context, root) = isolated()
        try {
            val target = prepareTarget(context)
            prepareCurrentState(context)
            target.use { DatabaseBackup.restore(context, it, includeData = false) }

            CirqaDatabase(context).use { assertEquals(2, it.allLines().size) }
            PositionTrackStore(context).use { store ->
                assertEquals(setOf("backup", "current"), store.sessions().mapNotNull { it.label }.toSet())
                assertEquals(2, store.sessions().sumOf { store.pointCount(it.id) })
                assertTrue(PositionTracking.activeSession(context) != null)
            }
            CirqaDatabase(context).use { db ->
                db.readableDatabase.rawQuery("SELECT COUNT(*) FROM ${ObservationRollups.TABLE}", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(2, it.getInt(0))
                }
            }
            assertEquals("dark", context.getSharedPreferences("app_appearance", 0).getString("theme", null))
        } finally { cleanup(root) }
    }
}
