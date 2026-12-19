package de.pulselibre

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Process
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Debug-only second process used to kill FIT import after its SQLite commit but before queue completion. */
class FitImportCrashTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = intent.getStringExtra(EXTRA_ROOT)?.let(::File)
        val sha = intent.getStringExtra(EXTRA_SHA)
        if (root == null || sha == null) {
            finish()
            return
        }
        val signals = File(root, "process_crash_signals").apply { mkdirs() }
        try {
            check(root.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                "Crash-test files must remain under the app cache directory"
            }
            File(signals, "started").writeText(Process.myPid().toString())
        } catch (failure: Throwable) {
            File(signals, "failure").writeText(failure.javaClass.name)
            finish()
            return
        }
        Thread({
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
                                // The instrumentation process SIGKILLs this process while the queue is RUNNING.
                                CountDownLatch(1).await(2, TimeUnit.MINUTES)
                            }
                        )
                    }
                }
            } catch (failure: Throwable) {
                File(signals, "failure").writeText(failure.javaClass.name)
            } finally {
                runOnUiThread { finish() }
            }
        }, "fit-import-crash-test").start()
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
