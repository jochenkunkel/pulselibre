package de.pulselibre

import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.IBinder
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Debug-only child process used to abort a real SQLite migration transaction with SIGKILL. */
class ProvenanceMigrationCrashTestService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val runToken = intent?.getStringExtra(EXTRA_RUN_TOKEN)
        if (root == null || runToken == null || !runToken.matches(Regex("[0-9a-f]{32}"))) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val signals = File(root, "process_crash_signals").apply { mkdirs() }
        try {
            check(root.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                "Crash-test files must remain under the app cache directory"
            }
            publishMarker(signals, "started", "$runToken|${Process.myPid()}")
        } catch (failure: Throwable) {
            try { publishMarker(signals, "failure", "$runToken|${failure.javaClass.name}") } catch (_: Throwable) { }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Thread({
            try {
                val dbRoot = File(root, "database").apply { mkdirs() }
                val context = isolatedContext(dbRoot)
                val dbPath = File(dbRoot, CirqaDatabase.DATABASE_NAME)
                if (!dbPath.exists()) {
                    val db = SQLiteDatabase.openOrCreateDatabase(dbPath, null)
                    try {
                        db.execSQL("""CREATE TABLE observations (
                            device_id TEXT NOT NULL, metric TEXT NOT NULL,
                            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
                            value REAL NOT NULL, unit TEXT NOT NULL,
                            sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
                            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
                        db.execSQL("""CREATE TABLE generic_observation_provenance (
                            device_id TEXT NOT NULL, metric TEXT NOT NULL,
                            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
                            sample_id TEXT NOT NULL DEFAULT '', vendor TEXT,
                            protocol TEXT NOT NULL CHECK(length(protocol) > 0),
                            decoder_version TEXT, source_kind TEXT NOT NULL CHECK(source_kind IN ('LIVE', 'HISTORY')),
                            quality_code TEXT, time_basis TEXT,
                            schema_version INTEGER NOT NULL DEFAULT 1 CHECK(schema_version >= 1),
                            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
                            FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
                                REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE)""")
                        db.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                            ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
                        db.execSQL("""INSERT INTO observations
                            (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                            VALUES('welle13c-crash', 'heart_rate', 1000, 70.0, 'bpm', 'crash-1', 1100)""")
                        db.execSQL("""INSERT INTO generic_observation_provenance
                            (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                             source_kind, quality_code, time_basis, schema_version)
                            VALUES('welle13c-crash', 'heart_rate', 1000, 'crash-1', '  ', '   ', NULL,
                             'HISTORY', 'UNATTESTED', 'DEVICE_CLOCK', 1)""")
                        db.version = 12
                    } finally { db.close() }
                }
                CirqaDatabase.migrationAfterCopyForTest = {
                    publishMarker(signals, "migration_copy_done", "$runToken|${Process.myPid()}")
                    CountDownLatch(1).await(2, TimeUnit.MINUTES)
                }
                CirqaDatabase(context).use { it.readableDatabase }
                publishMarker(signals, "migration_unexpectedly_completed", "$runToken|${Process.myPid()}")
            } catch (failure: Throwable) {
                try { publishMarker(signals, "failure", "$runToken|${failure.javaClass.name}") } catch (_: Throwable) { }
            } finally {
                stopSelf(startId)
            }
        }, "provenance-migration-crash-test").start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun publishMarker(directory: File, name: String, contents: String) {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create crash-test signal directory" }
        val target = File(directory, name)
        val temporary = File.createTempFile(".$name-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(contents.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            check(temporary.renameTo(target)) { "Atomic marker rename failed for $name" }
        } finally { temporary.delete() }
    }

    private fun isolatedContext(root: File): Context {
        check(root.isDirectory || root.mkdirs())
        return object : ContextWrapper(this) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(
                name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: android.database.DatabaseErrorHandler?,
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
    }

    companion object {
        const val EXTRA_ROOT = "root"
        const val EXTRA_RUN_TOKEN = "run_token"
    }
}
