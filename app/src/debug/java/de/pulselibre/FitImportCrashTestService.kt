package de.pulselibre

import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Debug-only second process used to kill FIT import after its SQLite commit but before queue completion. */
class FitImportCrashTestService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val sha = intent?.getStringExtra(EXTRA_SHA)
        if (root == null || sha == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        Thread({
            val signals = File(root, "process_crash_signals").apply { mkdirs() }
            File(signals, "started").writeText(Process.myPid().toString())
            try {
                val originals = File(root, "verified_fit")
                val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
                CirqaDatabase(isolatedContext(File(root, "database"))).use { database ->
                    queue.process(sha) { original ->
                        CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            deviceKey = "fit-process-crash-test",
                            onAfterSqliteCommit = {
                                val persisted = database.readableDatabase.rawQuery(
                                    "SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256 = ?",
                                    arrayOf(sha)
                                ).use { it.moveToFirst() && it.getInt(0) == 1 }
                                check(persisted) { "SQLite commit callback fired without an active generation" }
                                File(signals, "sqlite_committed").writeText(Process.myPid().toString())
                                // The instrumentation process SIGKILLs this service process while the queue
                                // is still RUNNING. Reaching this barrier proves SQLite commit returned.
                                CountDownLatch(1).await(2, TimeUnit.MINUTES)
                            }
                        )
                    }
                }
            } catch (failure: Throwable) {
                File(signals, "failure").writeText(failure.javaClass.name)
            } finally {
                stopSelf(startId)
            }
        }, "fit-import-crash-test").start()
        return START_NOT_STICKY
    }

    private fun isolatedContext(root: File): Context {
        check(root.isDirectory || root.mkdirs())
        return object : ContextWrapper(this) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                openOrCreateDatabase(name, mode, factory, null)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
    }

    companion object {
        const val EXTRA_ROOT = "fit_import_crash_root"
        const val EXTRA_SHA = "fit_import_crash_sha"
    }
}
