package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Proves SQLite rolls back a killed source-local projection and the durable signature drives recovery. */
@RunWith(AndroidJUnit4::class)
class HistoricalProjectionProcessCrashTest {
    @Test fun processDeathDuringSourceProjectionRollsBackAndNextRefreshReconciles() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "projection-crash-").toFile()
        val databaseRoot = File(root, "database")
        val context = isolatedContext(base, databaseRoot)
        val source = "c".repeat(64)
        var childPid = -1
        try {
            commit(context, source, "projection-crash-old", 61.0, 1_000L, FitHistoricalObservations.DECODER_VERSION)
            CirqaDatabase(context).use { database -> UnifiedMeasurements(database.writableDatabase).refresh() }
            val committedSignature = signature(context)

            // A new active decoder generation commits independently; the projection remains at the old generation.
            commit(context, source, "projection-crash-new", 72.0, 1_000L, "projection-crash-decoder-v2")
            CirqaDatabase(context).use { database ->
                database.activateFitDecoderGeneration(
                    source,
                    FitDecoderGeneration.id(source, "projection-crash-decoder-v2", FitHistoricalObservations.PROFILE_VERSION)
                )
            }
            CirqaDatabase(context).use { database ->
                assertEquals("projection-crash-new", database.readableDatabase.rawQuery(
                    "SELECT o.sample_id FROM fit_generation_observations o JOIN fit_active_generations a " +
                        "ON a.generation_id = o.generation_id WHERE a.source_sha256 = ?", arrayOf(source)
                ).use { assertTrue(it.moveToFirst()); it.getString(0) })
                assertEquals(listOf(61.0), UnifiedMeasurements(database.readableDatabase)
                    .points(MeasurementOrigin.BAND, "heart_rate", 0, 10_000).map { it.second })
            }
            assertEquals(committedSignature, signature(context))

            val signals = File(root, "process_crash_signals")
            val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "am startservice -n de.pulselibre/.FitImportCrashTestService " +
                    "--es ${FitImportCrashTestService.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} " +
                    "--es ${FitImportCrashTestService.EXTRA_SHA} $source " +
                    "--es ${FitImportCrashTestService.EXTRA_PHASE} ${FitImportCrashTestService.PHASE_PROJECTION_REFRESH}"
            )
            val output = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
            assertTrue("Emulator shell could not start projection crash child: $output", "Starting service" in output)
            awaitSignal(File(signals, "started"), File(signals, "failure"), 30)
            childPid = File(signals, "started").readText().trim().toInt()
            awaitProjectionBarrier(signals, childPid, 60)
            assertTrue("Test must kill a distinct OS process", childPid > 0 && childPid != Process.myPid())
            Process.killProcess(childPid)
            awaitProcessExit(childPid)
            childPid = -1

            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                db.execSQL("DROP TRIGGER IF EXISTS projection_crash_test_barrier")
                // SIGKILL before the transaction commit leaves the old rows and signature intact.
                assertEquals(committedSignature, db.rawQuery(
                    "SELECT value FROM unified_state WHERE key = ?", arrayOf(ProjectionSignature.STATE_KEY)
                ).use { assertTrue(it.moveToFirst()); it.getString(0) })
                assertEquals(listOf(61.0), UnifiedMeasurements(db)
                    .points(MeasurementOrigin.BAND, "heart_rate", 0, 10_000).map { it.second })

                UnifiedMeasurements(db).refresh()
                assertEquals(listOf(72.0), UnifiedMeasurements(db)
                    .points(MeasurementOrigin.BAND, "heart_rate", 0, 10_000).map { it.second })
                assertEquals(1L, db.rawQuery(
                    "SELECT COUNT(*) FROM unified_measurements WHERE origin = 'band' AND metric = 'heart_rate'",
                    null
                ).use { assertTrue(it.moveToFirst()); it.getLong(0) })
            }
            assertTrue(signature(context) != committedSignature)
        } finally {
            if (childPid > 0 && childPid != Process.myPid()) Process.killProcess(childPid)
            root.deleteRecursively()
        }
    }

    private fun commit(context: Context, source: String, sample: String, value: Double, at: Long, decoder: String) {
        val observation = FitHistoricalObservations.Observation(
            metric = FitHistoricalObservations.Metric.HEART_RATE,
            timestampEpochMillis = at,
            value = value,
            unit = "bpm",
            sourceFileSha256 = source,
            recordOrdinal = 1,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID,
            idempotencyKey = sample,
            duplicateFingerprint = "projection-crash-$sample"
        )
        CirqaDatabase(context).use { database ->
            database.commitFitFile(
                sourceSha256 = source,
                fileBytes = 100,
                relativePath = "verified_fit/$source.fit",
                validatedAtEpochMillis = at,
                decoderVersion = decoder,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = listOf(observation),
                deviceKey = "projection-process-crash-test"
            )
        }
    }

    private fun signature(context: Context): String = CirqaDatabase(context).use { database ->
        database.readableDatabase.rawQuery(
            "SELECT value FROM unified_state WHERE key = ?", arrayOf(ProjectionSignature.STATE_KEY)
        ).use { assertTrue(it.moveToFirst()); it.getString(0) }
    }

    private fun awaitSignal(signal: File, failure: File, timeoutSeconds: Long) {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("Crash-test child failed before ${signal.name}: ${failure.readText()}")
            if (signal.isFile) return
            SystemClock.sleep(25)
        }
        error("Crash-test child did not reach ${signal.name} within ${timeoutSeconds}s")
    }

    private fun awaitProjectionBarrier(signals: File, pid: Int, timeoutSeconds: Long) {
        val barrier = File(signals, "projection_in_transaction")
        val returned = File(signals, "projection_refresh_returned")
        val failure = File(signals, "failure")
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("Crash-test child failed before projection barrier: ${failure.readText()}")
            if (barrier.isFile) return
            if (returned.isFile) error("Projection refresh returned without visiting the changed source row")
            if (!processAlive(pid)) error("Projection crash child exited before reaching its SQL barrier")
            SystemClock.sleep(25)
        }
        val installed = File(signals, "projection_trigger_installed").isFile
        error("Projection crash child timed out before SQL barrier (triggerInstalled=$installed)")
    }

    private fun awaitProcessExit(pid: Int) {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(10)
        while (SystemClock.elapsedRealtime() < deadline && processAlive(pid)) SystemClock.sleep(25)
        assertTrue("SQLite projection child must exit after SIGKILL", !processAlive(pid))
    }

    private fun processAlive(pid: Int): Boolean = File("/proc/$pid/stat").let {
        it.exists() && it.readText().split(' ').getOrNull(2) != "Z"
    }

    private fun shellArgument(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_./-]+"))) { "Unsafe emulator test argument" }
        return value
    }

    private fun isolatedContext(base: Context, databaseRoot: File): Context {
        check(databaseRoot.isDirectory || databaseRoot.mkdirs())
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = databaseRoot
            override fun getDatabasePath(name: String): File = File(databaseRoot, name)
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
}
