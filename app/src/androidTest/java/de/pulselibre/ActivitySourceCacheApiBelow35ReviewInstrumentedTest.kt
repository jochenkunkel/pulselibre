package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityBackup
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

/**
 * Dedicated API < 35 emulator probe: exercises the non-transactional cross-table hash path under
 * concurrent committed source changes (synthetic, no hardware). Intended only for API 34 and below.
 */
@RunWith(AndroidJUnit4::class)
class ActivitySourceCacheApiBelow35ReviewInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "$prefix$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "review-1460-api-below-35-").toFile()
        return IsolatedContext(base, root, "review-1460-api-below-35-${UUID.randomUUID()}-")
    }

    private fun addBand(context: Context, device: String, start: Long, calories: Double) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            fun put(metric: String, value: Double, unit: String) {
                db.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, start, value, unit, "$device-$start-$metric"),
                )
            }
            put("activity_duration", 1800.0, "s")
            put("activity_calories", calories, "kcal")
        }
    }

    private fun addUnifiedBand(context: Context, device: String, start: Long, value: Double) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            UnifiedMeasurements(db).ensureSchema()
            db.execSQL(
                "INSERT OR REPLACE INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band',?,?,?,?,?,?)",
                arrayOf<Any>(device, "heart_rate", start + 60_000L, value, "bpm", 20),
            )
        }
    }

    private fun zipLines(bytes: ByteArray, entryName: String): List<JSONObject> {
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name == entryName) {
                    return input.readBytes().toString(Charsets.UTF_8)
                        .lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.toList()
                }
            }
        }
        error("missing zip entry $entryName")
    }

    private fun backupBytes(context: Context): ByteArray =
        ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()

    @Test
    fun apiBelow35ConcurrentCrossTableWritesNeverFalseCompleteAndConverge() {
        assertTrue("This dedicated probe must run on an API < 35 emulator (API=${android.os.Build.VERSION.SDK_INT})",
            android.os.Build.VERSION.SDK_INT < 35)
        val context = isolated()
        try {
            val base = 1_920_000_000_000L
            val device = "review-api-below-35"
            addBand(context, device, base, 120.0)
            addUnifiedBand(context, device, base, 140.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 70, "synthetic" to true)))

            val committedCalories = ConcurrentSkipListSet<Double>().apply { add(120.0); add(120.0) }
            val writerFailure = AtomicReference<Throwable?>(null)
            val stopWriter = AtomicBoolean(false)
            var committedWrites = 0
            val writer = Thread {
                try {
                    for (i in 0 until 90) {
                        if (stopWriter.get()) break
                        val calories = 130.0 + i
                        val heart = 141.0 + i
                        committedCalories.add(calories)
                        CirqaDatabase(context).use { helper ->
                            val db = helper.writableDatabase
                            db.beginTransaction()
                            try {
                                db.execSQL(
                                    "UPDATE observations SET value=? WHERE device_id=? AND metric='activity_calories'",
                                    arrayOf<Any>(calories, device),
                                )
                                db.execSQL(
                                    "UPDATE unified_measurements SET value=? WHERE device_id=? AND metric='heart_rate'",
                                    arrayOf<Any>(heart, device),
                                )
                                db.setTransactionSuccessful()
                            } finally {
                                db.endTransaction()
                            }
                        }
                        committedWrites++
                        Thread.sleep(12)
                    }
                } catch (t: Throwable) {
                    writerFailure.set(t)
                }
            }.apply { isDaemon = true; name = "review-api-below-35-writer"; start() }

            val errors = ArrayList<String>()
            var pendingLoads = 0
            var freshLoads = 0
            var backups = 0
            var completeBackups = 0
            val deadline = System.currentTimeMillis() + 30_000L
            while ((writer.isAlive || backups < 4) && System.currentTimeMillis() < deadline) {
                val loaded = ActivityRepository.load(context)
                if (loaded.sourceCheckPending) pendingLoads++ else if (loaded.fromDatabase && !loaded.sourceCheckFailed) {
                    freshLoads++
                    val value = loaded.entries.firstOrNull { it.band?.sourceDeviceId == device }?.band?.calories
                    if (value != null && value !in committedCalories) errors += "freshValueNotCommitted=$value"
                }
                if (backups < 4) {
                    try {
                        val bytes = backupBytes(context)
                        val activityLines = zipLines(bytes, ActivityBackup.ENTRY)
                        val state = activityLines.single { it.optString("kind") == "state" }
                        val status = state.getString("status")
                        if (status == "COMPLETE") {
                            completeBackups++
                            if (state.isNull("signature")) errors += "completeBackupWithoutSignature"
                            val canonical = zipLines(bytes, "canonical_observations.jsonl")
                                .firstOrNull { it.getString("device_id") == device && it.getString("metric") == "activity_calories" }
                                ?.getDouble("value")
                            val band = activityLines.single {
                                it.optString("kind") == "band" && it.optString("source_device") == device
                            }
                            val bandValue = if (band.isNull("calories")) null else band.getDouble("calories")
                            if (canonical != bandValue) {
                                errors += "completeBackupMismatch canonical=$canonical archiveBand=$bandValue"
                            }
                            if (canonical != null && canonical !in committedCalories && canonical != 250.0) {
                                errors += "completeBackupCanonicalNotCommitted=$canonical"
                            }
                        } else {
                            if (status != "PENDING" && status != "FAILED") errors += "unexpectedBackupStatus=$status"
                            if (!state.isNull("signature")) errors += "incompleteBackupHasSignature"
                        }
                    } catch (t: Throwable) {
                        errors += "backupFailure=${t.javaClass.simpleName}:${t.message}"
                    }
                    backups++
                }
                Thread.sleep(35)
            }
            stopWriter.set(true)
            writer.join(10_000L)
            if (writer.isAlive) errors += "writerStillAlive"
            writerFailure.get()?.let { errors += "writerFailure=${it.javaClass.simpleName}:${it.message}" }
            assertTrue("concurrent writer committed $committedWrites writes", committedWrites >= 1)

            // Deterministic final transaction after writer stopped; both tables updated atomically.
            val finalCalories = 260.0
            committedCalories.add(finalCalories)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL(
                        "UPDATE observations SET value=? WHERE device_id=? AND metric='activity_calories'",
                        arrayOf<Any>(finalCalories, device),
                    )
                    db.execSQL(
                        "UPDATE unified_measurements SET value=? WHERE device_id=? AND metric='heart_rate'",
                        arrayOf<Any>(271.0, device),
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            var converged = false
            val finalDeadline = System.currentTimeMillis() + 20_000L
            var lastValue: Double? = null
            while (System.currentTimeMillis() < finalDeadline && !converged) {
                val loaded = ActivityRepository.load(context)
                lastValue = loaded.entries.firstOrNull { it.band?.sourceDeviceId == device }?.band?.calories
                converged = loaded.fromDatabase && !loaded.sourceCheckPending && !loaded.sourceCheckFailed &&
                    lastValue == finalCalories
                if (!converged) Thread.sleep(60)
            }
            if (!converged) errors += "finalConvergenceFailed last=$lastValue"

            val finalExport = ArrayList<String>()
            ActivityBackup.export(context) { finalExport += it }
            val finalExportLines = finalExport.map { JSONObject(it) }
            val finalExportState = finalExportLines.single { it.optString("kind") == "state" }
            if (finalExportState.getString("status") != "COMPLETE") errors += "finalExport=${finalExportState.getString("status")}"
            val finalBackup = backupBytes(context)
            val finalBackupState = zipLines(finalBackup, ActivityBackup.ENTRY).single { it.optString("kind") == "state" }
            if (finalBackupState.getString("status") != "COMPLETE") errors += "finalBackup=${finalBackupState.getString("status")}"
            val finalCanonical = zipLines(finalBackup, "canonical_observations.jsonl")
                .first { it.getString("device_id") == device && it.getString("metric") == "activity_calories" }.getDouble("value")
            val finalBand = zipLines(finalBackup, ActivityBackup.ENTRY).single {
                it.optString("kind") == "band" && it.optString("source_device") == device
            }.getDouble("calories")
            if (finalCanonical != finalCalories || finalBand != finalCalories) {
                errors += "finalBackupMismatch canonical=$finalCanonical band=$finalBand"
            }
            println("REVIEW_API_BELOW_35 sdk=${android.os.Build.VERSION.SDK_INT} committedWrites=$committedWrites " +
                "freshLoads=$freshLoads pendingLoads=$pendingLoads backups=$backups completeBackups=$completeBackups " +
                "finalCalories=$finalCalories finalCanonical=$finalCanonical finalBand=$finalBand errors=$errors")
            assertTrue("API<35 concurrent invariants failed: $errors", errors.isEmpty())
            assertEquals(finalCalories, finalCanonical, 0.0)
            assertEquals(finalCalories, finalBand, 0.0)
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }
}
