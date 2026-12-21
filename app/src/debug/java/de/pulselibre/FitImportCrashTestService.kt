package de.pulselibre

import android.app.Service
import android.annotation.TargetApi
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.IBinder
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Debug-only non-sticky child process used by API tests to SIGKILL persistence phases. */
class FitImportCrashTestService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val sha = intent?.getStringExtra(EXTRA_SHA)
        val phase = intent?.getStringExtra(EXTRA_PHASE) ?: PHASE_SQLITE_COMMITTED
        val source = intent?.getStringExtra(EXTRA_SOURCE)?.let(::File)
        val checkpoint = intent?.getStringExtra(EXTRA_CHECKPOINT)
        val runToken = intent?.getStringExtra(EXTRA_RUN_TOKEN)
        val stageJob = intent?.getStringExtra(EXTRA_STAGE_JOB)
        val stageVersion = intent?.getLongExtra(EXTRA_STAGE_VERSION, -1L) ?: -1L
        val stageRestore = intent?.getLongExtra(EXTRA_STAGE_RESTORE, -1L) ?: -1L
        val stageSegment = intent?.getIntExtra(EXTRA_STAGE_SEGMENT, -1) ?: -1
        val nonShaPhases = setOf(PHASE_ORIGINAL_PUBLISHED, PHASE_QUEUE_ENQUEUED, PHASE_STAGE_HEAD_PREPARE)
        if (root == null || (phase !in nonShaPhases && sha == null) ||
            (phase in setOf(PHASE_ORIGINAL_PUBLISHED, PHASE_QUEUE_ENQUEUED) && source == null) ||
            (phase == PHASE_STAGE_HEAD_PREPARE && (stageJob == null || !stageJob.matches(Regex("[A-Za-z0-9-]{36}")) || stageVersion <= 0 || stageRestore < 0 || stageSegment < 0)) ||
            runToken == null || !runToken.matches(Regex("[0-9a-f]{32}"))) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val signals = File(root, "process_crash_signals").apply { mkdirs() }
        try {
            check(root.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                "Crash-test files must remain under the app cache directory"
            }
            if (source != null) check(source.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                "Crash-test FIT input must remain under the isolated test root"
            }
            publishMarker(signals, "started", "$runToken|${Process.myPid()}")
        } catch (failure: Throwable) {
            android.util.Log.e("FitImportCrashTest", "Could not publish started marker", failure)
            try {
                publishMarker(signals, "failure", "$runToken|${failure.javaClass.name}")
            } catch (markerFailure: Throwable) {
                android.util.Log.e("FitImportCrashTest", "Could not publish startup failure marker", markerFailure)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Thread({
            try {
                val originals = File(root, "verified_fit")
                val observe: (String) -> Unit = { reached ->
                    if (reached == checkpoint) pauseAt(signals, reached, runToken)
                }
                val queue = FitImportQueue(originals, File(root, "fit_import_queue"), observe)
                when (phase) {
                    PHASE_ORIGINAL_PUBLISHED -> {
                        CirqaVerifiedFitStore(originals, observe).saveVerified(source!!.readBytes())
                        pauseAt(signals, "original_published", runToken)
                    }
                    PHASE_QUEUE_ENQUEUED -> {
                        queue.saveAndEnqueue(source!!.readBytes())
                        pauseAt(signals, "queue_enqueued", runToken)
                    }
                    PHASE_QUEUE_RUNNING -> queue.process(sha!!) {
                        pauseAt(signals, "queue_running", runToken)
                        0
                    }
                    PHASE_QUEUE_COMPLETED -> {
                        queue.process(sha!!) { 0 }
                        pauseAt(signals, "queue_completed", runToken)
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
                                    pauseAt(signals, "sqlite_committed", runToken)
                                }
                            )
                        }
                    }
                    PHASE_PROJECTION_REFRESH -> CirqaDatabase(isolatedContext(File(root, "database"))).use { database ->
                        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            "SQLite projection crash barrier requires API 30 or newer"
                        }
                        val db = database.writableDatabase
                        installProjectionCrashBarrier(db, signals, runToken)
                        UnifiedMeasurements(db).refresh()
                        publishMarker(signals, "projection_refresh_returned", "$runToken|returned")
                    }
                    PHASE_STAGE_HEAD_PREPARE -> runStageHeadPrepareCrash(root, signals, runToken, stageJob!!, stageVersion, stageRestore, stageSegment)
                    else -> error("Unknown crash-test phase: $phase")
                }
            } catch (failure: Throwable) {
                android.util.Log.e("FitImportCrashTest", "Crash-test child failed before its checkpoint", failure)
                try {
                    publishMarker(signals, "failure", "$runToken|${failure.javaClass.name}")
                } catch (markerFailure: Throwable) {
                    android.util.Log.e("FitImportCrashTest", "Could not publish child failure marker", markerFailure)
                }
            } finally {
                stopSelf(startId)
            }
        }, "fit-import-crash-test").start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun pauseAt(signals: File, name: String, runToken: String) {
        publishMarker(signals, name, "$runToken|${Process.myPid()}")
        // The instrumentation process kills this process while it is at the named durable boundary.
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun installProjectionCrashBarrier(db: SQLiteDatabase, signals: File, runToken: String) {
        db.setCustomScalarFunction("projection_crash_barrier") { value ->
            pauseAt(signals, "projection_in_transaction", runToken)
            value
        }
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS projection_crash_test_barrier
            BEFORE DELETE ON unified_measurements
            WHEN OLD.origin = 'band' AND OLD.sample_id = 'projection-crash-old'
            BEGIN SELECT projection_crash_barrier(OLD.sample_id); END""")
        publishMarker(signals, "projection_trigger_installed", "$runToken|ready")
    }

    /** Test-only SQLite insert barrier for the versioned projection stage/publish prototype. */
    @TargetApi(Build.VERSION_CODES.R)
    private fun runStageHeadPrepareCrash(root: File, signals: File, runToken: String, job: String, version: Long, restore: Long, segment: Int) {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Prototype SQLite crash barrier requires API 30 or newer" }
        val databaseFile = File(root, "projection.db")
        check(databaseFile.canonicalPath.startsWith(root.canonicalPath + File.separator) && databaseFile.isFile) {
            "Projection stage crash DB must be the test DB under its isolated cache root"
        }
        val database = SQLiteDatabase.openDatabase(databaseFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.setCustomScalarFunction("prototype_head_crash_barrier") { value ->
                pauseAt(signals, "prototype_head_in_transaction", runToken)
                value
            }
            database.execSQL("""CREATE TRIGGER IF NOT EXISTS proto_stage_head_crash_barrier
                BEFORE INSERT ON proto_heads
                WHEN NEW.job = (SELECT job FROM proto_stage_crash_target LIMIT 1)
                BEGIN SELECT prototype_head_crash_barrier(NEW.job); END""")
            publishMarker(signals, "prototype_head_trigger_installed", "$runToken|ready")
            database.beginTransactionNonExclusive()
            try {
                database.execSQL("INSERT INTO proto_heads VALUES(?,?,?,?)", arrayOf<Any>(restore, segment, version, job))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            publishMarker(signals, "prototype_head_insert_returned", "$runToken|returned")
        } finally {
            database.close()
        }
    }

    /** Publish complete markers atomically so the parent never parses a zero-length PID file. */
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
        } finally {
            temporary.delete()
        }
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
        const val EXTRA_RUN_TOKEN = "fit_import_crash_run_token"
        const val PHASE_ORIGINAL_PUBLISHED = "original_published"
        const val PHASE_QUEUE_ENQUEUED = "queue_enqueued"
        const val PHASE_QUEUE_RUNNING = "queue_running"
        const val PHASE_SQLITE_COMMITTED = "sqlite_committed"
        const val PHASE_QUEUE_COMPLETED = "queue_completed"
        const val PHASE_PROJECTION_REFRESH = "projection_refresh"
        const val PHASE_STAGE_HEAD_PREPARE = "stage_head_prepare"
        const val EXTRA_STAGE_JOB = "prototype_stage_job"
        const val EXTRA_STAGE_VERSION = "prototype_stage_version"
        const val EXTRA_STAGE_RESTORE = "prototype_stage_restore"
        const val EXTRA_STAGE_SEGMENT = "prototype_stage_segment"
    }
}
