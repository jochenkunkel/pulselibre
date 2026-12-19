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

/** Debug-only second process used by API tests to SIGKILL real import persistence phases. */
class FitImportCrashTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = intent.getStringExtra(EXTRA_ROOT)?.let(::File)
        val sha = intent.getStringExtra(EXTRA_SHA)
        val phase = intent.getStringExtra(EXTRA_PHASE) ?: PHASE_SQLITE_COMMITTED
        val source = intent.getStringExtra(EXTRA_SOURCE)?.let(::File)
        val checkpoint = intent.getStringExtra(EXTRA_CHECKPOINT)
        if (root == null || (phase !in setOf(PHASE_ORIGINAL_PUBLISHED, PHASE_QUEUE_ENQUEUED) && sha == null) ||
            (phase in setOf(PHASE_ORIGINAL_PUBLISHED, PHASE_QUEUE_ENQUEUED) && source == null)) {
            finish()
            return
        }
        val signals = File(root, "process_crash_signals").apply { mkdirs() }
        try {
            check(root.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                "Crash-test files must remain under the app cache directory"
            }
            if (source != null) check(source.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                "Crash-test FIT input must remain under the isolated test root"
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
                val observe: (String) -> Unit = { reached ->
                    if (reached == checkpoint) pauseAt(signals, reached)
                }
                val queue = FitImportQueue(originals, File(root, "fit_import_queue"), observe)
                when (phase) {
                    PHASE_ORIGINAL_PUBLISHED -> {
                        CirqaVerifiedFitStore(originals, observe).saveVerified(source!!.readBytes())
                        pauseAt(signals, "original_published")
                    }
                    PHASE_QUEUE_ENQUEUED -> {
                        queue.saveAndEnqueue(source!!.readBytes())
                        pauseAt(signals, "queue_enqueued")
                    }
                    PHASE_QUEUE_RUNNING -> queue.process(sha!!) {
                        pauseAt(signals, "queue_running")
                        0
                    }
                    PHASE_QUEUE_COMPLETED -> {
                        queue.process(sha!!) { 0 }
                        pauseAt(signals, "queue_completed")
                    }
                    PHASE_SQLITE_COMMITTED -> CirqaDatabase(isolatedContext(File(root, "database"))).use { database ->
                        queue.process(sha!!) { original ->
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
                                    pauseAt(signals, "sqlite_committed")
                                }
                            )
                        }
                    }
                    else -> error("Unknown crash-test phase: $phase")
                }
            } catch (failure: Throwable) {
                File(signals, "failure").writeText(failure.javaClass.name)
            } finally {
                runOnUiThread { finish() }
            }
        }, "fit-import-crash-test").start()
    }

    private fun pauseAt(signals: File, name: String) {
        File(signals, name).writeText(Process.myPid().toString())
        // The instrumentation process kills this process while it is at the named durable boundary.
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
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
        const val EXTRA_PHASE = "fit_import_crash_phase"
        const val EXTRA_SOURCE = "fit_import_crash_source"
        const val EXTRA_CHECKPOINT = "fit_import_crash_checkpoint"
        const val PHASE_ORIGINAL_PUBLISHED = "original_published"
        const val PHASE_QUEUE_ENQUEUED = "queue_enqueued"
        const val PHASE_QUEUE_RUNNING = "queue_running"
        const val PHASE_SQLITE_COMMITTED = "sqlite_committed"
        const val PHASE_QUEUE_COMPLETED = "queue_completed"
    }
}
