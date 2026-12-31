package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.positiontracking.PositionTrackStore
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActivityCorruptSourceApi34DiagTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String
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
            val disk = "${prefix}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "element34-diag-").toFile()
        return IsolatedContext(base, root, "element34-diag-${UUID.randomUUID()}-")
    }

    private fun addBand(context: Context, device: String, start: Long, calories: Double) {
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val w = helper.writableDatabase
            fun add(metric: String, value: Double, unit: String, suffix: String) {
                w.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any?>(device, metric, start, value, unit, "$device-$start-$suffix")
                )
            }
            add("activity_duration", 1800.0, "s", "duration")
            add("activity_calories", calories, "kcal", "calories")
        }
    }

    private fun stateRow(context: Context): String = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery(
            "SELECT status||'|'||phase||'|'||migrated_bands||'|'||migrated_tracks||'|'||COALESCE(last_error,'')||'|'||COALESCE(legacy_signature,'') FROM ${ActivityDatabase.STATE} WHERE id=1",
            null
        ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
    }

    private fun storedSignature(context: Context): String? = ActivityDatabase(context).use { helper ->
        helper.readableDatabase.rawQuery("SELECT legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null)
            .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    }

    private fun checkpointMain(context: Context) {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
    }

    private fun prepare(context: IsolatedContext, base: Long): File {
        addBand(context, "diag-u1", base, 120.0)
        PositionTrackStore(context).use { it.sessions() }
        val info = ActivityMigration.migrateAll(context)
        val loaded = ActivityRepository.load(context)
        println("DIAG34 prepare sdk=${android.os.Build.VERSION.SDK_INT} info=$info loadedFromDb=${loaded.fromDatabase} pending=${loaded.sourceCheckPending} failed=${loaded.sourceCheckFailed} state=${stateRow(context)}")
        checkpointMain(context)
        ActivityMigration.resetCachesForTest()
        val mainFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        listOf("-wal", "-shm", "-journal").forEach { File(mainFile.path + it).delete() }
        mainFile.writeBytes("not a sqlite database".toByteArray(Charsets.UTF_8))
        return mainFile
    }

    @Test
    fun diagCorruptSourceLoadVsCheckFreshness() {
        val base = 1_844_000_000_000L
        val a = isolated()
        val b = isolated()
        try {
            val mainA = prepare(a, base)
            val storedA = storedSignature(a)
            println("DIAG34 A beforeLoad stored=$storedA state=${stateRow(a)} mainExists=${mainA.isFile} mainSize=${mainA.length()}")
            try {
                val r = ActivityRepository.load(a)
                println("DIAG34 A load returned fromDatabase=${r.fromDatabase} pending=${r.sourceCheckPending} failed=${r.sourceCheckFailed} migration=${r.migration} entries=${r.entries.size} stateAfter=${stateRow(a)} mainExists=${mainA.isFile} mainSize=${mainA.length()}")
            } catch (t: Throwable) {
                println("DIAG34 A load threw ${t.javaClass.name}: ${t.message}")
            }

            val mainB = prepare(b, base)
            val storedB = storedSignature(b)
            println("DIAG34 B beforeCheck stored=$storedB state=${stateRow(b)} mainExists=${mainB.isFile} mainSize=${mainB.length()}")
            try {
                val check = ActivityMigration.checkFreshness(b, storedB ?: "")
                println("DIAG34 B checkFreshness returned $check stateAfter=${stateRow(b)}")
            } catch (t: Throwable) {
                println("DIAG34 B checkFreshness threw ${t.javaClass.name}: ${t.message}")
            }
        } finally {
            ActivityMigration.resetCachesForTest()
            try { a.cleanup() } catch (_: Exception) { }
            try { b.cleanup() } catch (_: Exception) { }
        }
    }
    private fun updateCalories(context: Context, device: String, value: Double) {
        CirqaDatabase(context).use { helper ->
            helper.writableDatabase.execSQL(
                "UPDATE observations SET value=? WHERE device_id=? AND metric='activity_calories'",
                arrayOf<Any>(value, device)
            )
        }
    }

    private fun bandCalories(loaded: de.pulselibre.activities.ActivityLoadResult, device: String): Double =
        loaded.entries.single { it.band?.sourceDeviceId == device }.band?.calories ?: Double.NaN

    @Test
    fun diagExactProductSequence() {
        val context = isolated()
        try {
            val base = 1_844_000_000_000L
            addBand(context, "review-u1", base, 120.0)
            PositionTrackStore(context).use { it.sessions() }
            assertTrue(ActivityMigration.migrateAll(context).complete)
            assertTrue(ActivityRepository.load(context).fromDatabase)
            assertTrue(CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 75, "synthetic" to true)))
            updateCalories(context, "review-u1", 250.0)
            val pending = ActivityRepository.load(context)
            println("DIAG34 SEQ pending pending=${pending.sourceCheckPending} fail=${pending.sourceCheckFailed} mig=${pending.migration} state=${stateRow(context)}")
            val deadline = System.currentTimeMillis() + 20_000L
            var settledPrint = ""
            while (System.currentTimeMillis() < deadline) {
                val last = ActivityRepository.load(context)
                settledPrint = "fromDb=${last.fromDatabase} pending=${last.sourceCheckPending} fail=${last.sourceCheckFailed} cal=${bandCalories(last, "review-u1")}"
                if (!last.sourceCheckPending && !last.sourceCheckFailed && bandCalories(last, "review-u1") == 250.0) break
                Thread.sleep(60)
            }
            println("DIAG34 SEQ settled $settledPrint state=${stateRow(context)} stored=${storedSignature(context)}")
            checkpointMain(context)
            ActivityMigration.resetCachesForTest()
            val mainFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val original = mainFile.readBytes()
            listOf("-wal", "-shm", "-journal").forEach { File(mainFile.path + it).delete() }
            mainFile.writeBytes("not a sqlite database".toByteArray(Charsets.UTF_8))
            println("DIAG34 SEQ beforeCorruptLoad state=${stateRow(context)} stored=${storedSignature(context)} mainSize=${mainFile.length()}")
            val failed = ActivityRepository.load(context)
            println("DIAG34 SEQ corruptLoad fromDb=${failed.fromDatabase} pending=${failed.sourceCheckPending} failed=${failed.sourceCheckFailed} mig=${failed.migration} cal=${bandCalories(failed, "review-u1")} state=${stateRow(context)} stored=${storedSignature(context)} mainExists=${mainFile.isFile} mainSize=${mainFile.length()}")
            println("DIAG34 SEQ afterLoad state=${stateRow(context)} stored=${storedSignature(context)}")
            val check = try { ActivityMigration.checkFreshness(context, storedSignature(context) ?: "") } catch (t: Throwable) { "threw ${t.javaClass.name}: ${t.message}" }
            println("DIAG34 SEQ afterLoadCheckFreshness $check")
            print("DIAG34 SEQ originalSize=${original.size} ")
            mainFile.writeBytes(original)
            ActivityMigration.resetCachesForTest()
        } finally {
            ActivityMigration.resetCachesForTest()
            context.cleanup()
        }
    }

}
