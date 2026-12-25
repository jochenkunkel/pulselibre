package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.util.Base64
import de.pulselibre.backup.BackupCoreJsonLinesCodec
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent Welle-15C L3 acceptance probes on main 2a593105.
 * Synthetic isolated databases/preferences only; no hardware or production data.
 * The probes intentionally assert the required contract and therefore fail on confirmed defects.
 */
@RunWith(AndroidJUnit4::class)
class L3Wave15cAcceptanceInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefsOverride: ((String) -> SharedPreferences)? = null,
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
            prefsOverride?.let { return it(name) }
            val diskName = "l3w15_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private fun isolated(root: File, prefsOverride: ((String) -> SharedPreferences)? = null): IsolatedContext =
        IsolatedContext(ApplicationProvider.getApplicationContext(), root, prefsOverride)

    private fun baseContext(): Context = ApplicationProvider.getApplicationContext()

    private val legacyWave13cDdl = """CREATE TABLE generic_observation_provenance (
        device_id TEXT NOT NULL,
        metric TEXT NOT NULL,
        measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
        sample_id TEXT NOT NULL DEFAULT '',
        vendor TEXT,
        protocol TEXT NOT NULL CHECK(length(protocol) > 0),
        decoder_version TEXT,
        source_kind TEXT NOT NULL CHECK(source_kind IN ('LIVE', 'HISTORY')),
        quality_code TEXT,
        time_basis TEXT,
        schema_version INTEGER NOT NULL DEFAULT 1 CHECK(schema_version >= 1),
        PRIMARY KEY(device_id, metric, measured_at_ms, sample_id),
        FOREIGN KEY(device_id, metric, measured_at_ms, sample_id)
            REFERENCES observations(device_id, metric, measured_at_ms, sample_id) ON DELETE CASCADE
    )"""

    private fun installWave13cLegacyTable(context: Context, withRow: Boolean = true) {
        CirqaDatabase(context).use { db ->
            val sql = db.writableDatabase
            sql.execSQL("DROP INDEX IF EXISTS generic_provenance_by_vendor_protocol")
            sql.execSQL("DROP TABLE generic_observation_provenance")
            sql.execSQL(legacyWave13cDdl)
            sql.execSQL("""CREATE INDEX generic_provenance_by_vendor_protocol
                ON generic_observation_provenance(vendor, protocol, measured_at_ms)""")
            if (withRow) {
                sql.execSQL("""INSERT OR IGNORE INTO observations
                    (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                    VALUES('l3w15-device', 'heart_rate', 10000, 72.0, 'bpm', 'l3w15-sample', 10100)""")
                sql.execSQL("""INSERT INTO generic_observation_provenance
                    (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                     source_kind, quality_code, time_basis, schema_version)
                    VALUES('l3w15-device', 'heart_rate', 10000, 'l3w15-sample', ' l3w15-vendor ', '   ',
                     'dec', 'HISTORY', 'UNATTESTED', 'DEVICE_CLOCK', 1)""")
            }
        }
    }

    private fun querySingle(context: Context, sql: String, args: Array<String>? = null): String? =
        SQLiteDatabase.openDatabase(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath,
            null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(sql, args).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }

    @Test fun a2MigrationKeepsOrRejectsUnknownDependentSchemaObjects() {
        val root = Files.createTempDirectory(baseContext().cacheDir.toPath(), "l3-a2-deps-").toFile()
        val context = isolated(root)
        try {
            installWave13cLegacyTable(context)
            val path = context.getDatabasePath(CirqaDatabase.DATABASE_NAME).absolutePath
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { sql ->
                sql.execSQL("CREATE INDEX l3_extra_index ON generic_observation_provenance(sample_id)")
                sql.execSQL("CREATE TRIGGER l3_extra_trigger AFTER INSERT ON generic_observation_provenance BEGIN SELECT 1; END")
                sql.execSQL("CREATE VIEW l3_extra_view AS SELECT sample_id, protocol FROM generic_observation_provenance")
                sql.execSQL("""CREATE TABLE l3_external_child(id INTEGER PRIMARY KEY, dev TEXT, met TEXT, at INTEGER, sid TEXT,
                    FOREIGN KEY(dev, met, at, sid) REFERENCES generic_observation_provenance(device_id, metric, measured_at_ms, sample_id))""")
            }
            CirqaDatabase(context).use { db ->
                db.readableDatabase.rawQuery(
                    """SELECT type, name, sql FROM sqlite_master
                       WHERE name IN ('l3_extra_index','l3_extra_trigger','l3_extra_view','l3_external_child')
                       ORDER BY type, name""", null
                ).use { c ->
                    while (c.moveToNext()) println("L3_A2_DEPENDENT ${c.getString(0)} ${c.getString(1)} ${c.getString(2)}")
                }
            }
            val triggerCount = querySingle(context,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name='l3_extra_trigger'")!!
            val indexCount = querySingle(context,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='l3_extra_index'")!!
            val viewSql = querySingle(context,
                "SELECT sql FROM sqlite_master WHERE type='view' AND name='l3_extra_view'")!!
            val childSql = querySingle(context,
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='l3_external_child'")!!
            println("L3_A2_DEPENDENT_RESULT triggerCount=$triggerCount indexCount=$indexCount viewSql=$viewSql childSql=$childSql")
            assertEquals("unknown dependent trigger must not be silently dropped", "1", triggerCount)
            assertEquals("unknown dependent index must not be silently dropped", "1", indexCount)
            assertFalse("unknown view must not be rewritten to the temporary legacy table", viewSql.contains("__wave13c_legacy"))
            assertFalse("external FK must not be rewritten to the temporary legacy table", childSql.contains("__wave13c_legacy"))
        } finally {
            context.clearPrefs(); root.deleteRecursively()
        }
    }

    @Test fun a2MigrationRealSqliteCommitFailureRollsBackAndRecordsCommitStage() {
        val root = Files.createTempDirectory(baseContext().cacheDir.toPath(), "l3-a2-commit-").toFile()
        val context = isolated(root)
        try {
            installWave13cLegacyTable(context)
            CirqaDatabase.migrationBeforeCommitForTest = { db ->
                db.execSQL("CREATE TABLE l3_commit_parent(id INTEGER PRIMARY KEY)")
                db.execSQL("""CREATE TABLE l3_commit_child(pid INTEGER NOT NULL,
                    FOREIGN KEY(pid) REFERENCES l3_commit_parent(id) DEFERRABLE INITIALLY DEFERRED)""")
                db.execSQL("INSERT INTO l3_commit_child(pid) VALUES (1)")
            }
            var failure: Throwable? = null
            try {
                CirqaDatabase(context).use { it.readableDatabase }
            } catch (t: Throwable) {
                failure = t
            } finally {
                CirqaDatabase.migrationBeforeCommitForTest = null
            }
            println("L3_A2_REAL_COMMIT_FAILURE failure=$failure diagnostics=${GenericProvenanceMigrationDiagnostics.read(context)}")
            assertNotNull("real commit failure must be reported", failure)
            val ddl = querySingle(context,
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'")!!
            assertTrue("original Welle-13C DDL must survive a failed commit", ddl.contains("protocol TEXT NOT NULL"))
            assertEquals("original row must survive a failed commit", "1",
                querySingle(context, "SELECT COUNT(*) FROM generic_observation_provenance"))
            val diag = GenericProvenanceMigrationDiagnostics.read(context)!!
            assertEquals("failed", diag.status)
            assertEquals("commit", diag.failureStage)
            assertEquals("no leftover temporary table from rolled back migration", "0",
                querySingle(context, "SELECT COUNT(*) FROM sqlite_master WHERE name='generic_observation_provenance__wave13c_legacy'"))
            assertEquals("no leftover hook tables from rolled back migration", "0",
                querySingle(context, "SELECT COUNT(*) FROM sqlite_master WHERE name='l3_commit_child'"))
            // Next open without the hook completes the migration.
            CirqaDatabase(context).use { db ->
                assertTrue(db.readableDatabase.rawQuery(
                    "SELECT sql FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                ).use { it.moveToFirst(); it.getString(0).contains("protocol TEXT CHECK(protocol IS NULL") })
            }
        } finally {
            CirqaDatabase.migrationBeforeCommitForTest = null
            context.clearPrefs(); root.deleteRecursively()
        }
    }

    private fun assetBytes(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { stream ->
            Base64.decode(stream.readBytes().toString(Charsets.UTF_8), Base64.DEFAULT)
        }

    private fun rewriteManifestVersion(archive: ByteArray, version: Int): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            .put("version", version)
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    @Test fun backupV22IndependentVersionMatrixAndLiteralNullBoundary() {
        val codec = BackupCoreJsonLinesCodec()
        val literalArchiveLine = JSONObject()
            .put("device_id", "d").put("metric", "heart_rate").put("measured_at_ms", 1L)
            .put("sample_id", "s1").put("vendor", "v").put("protocol", "null")
            .put("source_kind", "HISTORY").put("schema_version", 1).toString()
        val jsonNullLine = JSONObject()
            .put("device_id", "d").put("metric", "heart_rate").put("measured_at_ms", 2L)
            .put("sample_id", "s2").put("vendor", JSONObject.NULL).put("protocol", JSONObject.NULL)
            .put("source_kind", "HISTORY").put("schema_version", 1).toString()
        assertEquals("literal string null stays literal", "null", codec.parseGenericProvenance(literalArchiveLine).provenance.protocol)
        assertNull("JSON null stays null", codec.parseGenericProvenance(jsonNullLine).provenance.protocol)
        assertEquals(22, BACKUP_VERSION)

        val v21Archive = assetBytes("wave15b1_v21_backup.b64")
        val v20Archive = assetBytes("wave15b1_v20_backup.b64")
        val base = baseContext()
        for ((label, archive, expectedVersion, expectedGeneric) in listOf(
            Quad("v20", v20Archive, 20, 0L),
            Quad("v21", v21Archive, 21, 2L),
            Quad("v21-rewritten-v22", rewriteManifestVersion(v21Archive, 22), 22, 2L),
            Quad("v22-real-write", ByteArray(0), 22, -1L),
        )) {
            if (label == "v22-real-write") continue
            val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3-bk-$label-").toFile()
            val target = isolated(root)
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                    println("L3_BACKUP_MATRIX label=$label version=${plan.version} generic=${plan.genericProvenance}")
                    assertEquals(expectedVersion, plan.version)
                    assertEquals(expectedGeneric, plan.genericProvenance)
                    DatabaseBackup.restore(target, plan)
                }
            } finally { target.clearPrefs(); root.deleteRecursively() }
        }
        // Version above BACKUP_VERSION is rejected before restore.
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3-bk-v23-").toFile()
        val target = isolated(root)
        try {
            var rejected = false
            try {
                DatabaseBackup.prepareRestore(target, ByteArrayInputStream(rewriteManifestVersion(v21Archive, 23))).close()
            } catch (_: IllegalArgumentException) { rejected = true }
            println("L3_BACKUP_V23_REJECTED=$rejected")
            assertTrue("unknown future backup version must be rejected", rejected)
        } finally { target.clearPrefs(); root.deleteRecursively() }
    }

    private data class Quad(val label: String, val archive: ByteArray, val version: Int, val generic: Long)

    private class ChainedEditor(
        private val delegate: SharedPreferences.Editor,
        private val onCommit: () -> Boolean,
    ) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor { delegate.putString(key, value); return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { delegate.putStringSet(key, values); return this }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { delegate.putInt(key, value); return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { delegate.putLong(key, value); return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { delegate.putFloat(key, value); return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { delegate.putBoolean(key, value); return this }
        override fun remove(key: String): SharedPreferences.Editor { delegate.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { delegate.clear(); return this }
        override fun commit(): Boolean = onCommit()
        override fun apply() { delegate.apply() }
    }

    private class CountingPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        val commits = AtomicInteger(0)
        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return ChainedEditor(editor) {
                commits.incrementAndGet()
                editor.commit()
            }
        }
    }

    private class SlowReadPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        override fun getInt(key: String, defValue: Int): Int {
            val value = delegate.getInt(key, defValue)
            if (key.startsWith("count_")) Thread.sleep(3)
            return value
        }
    }

    private class FailingCommitPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return ChainedEditor(editor) { false }
        }
    }

    private fun prefsContext(prefs: SharedPreferences): Context {
        val base = baseContext()
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
    }

    private fun diagRecord(id: String = "diag-$1") = CanonicalObservationRecord(
        "l3w15-diag-device", "heart_rate", 1_000L, 72.0, "bpm", id, 1_100L,
    )

    @Test fun diagnosticsCommitsSynchronouslyPerLiveObservationAndMeasureCost() {
        val base = baseContext()
        val real = base.getSharedPreferences("l3w15_counting_${System.nanoTime()}", Context.MODE_PRIVATE)
        real.edit().clear().commit()
        val counting = CountingPrefs(real)
        val context = prefsContext(counting)
        try {
            val runs = 200
            val started = System.nanoTime()
            repeat(runs) { index ->
                WearableCanonicalDiagnostics.recordLiveOutcome(context,
                    CanonicalObservationWriteOutcome.Inserted(diagRecord("diag-$index")))
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            println("L3_DIAGNOSTICS_COMMITS runs=$runs commits=${counting.commits.get()} totalMs=${"%.2f".format(elapsedMs)} msPerCommit=${"%.3f".format(elapsedMs / runs)}")
            assertEquals("one synchronous commit per accepted live observation", runs, counting.commits.get())
        } finally { real.edit().clear().commit() }
    }

    @Test fun diagnosticsConcurrentIncrementsLoseUpdates() {
        val base = baseContext()
        val real = base.getSharedPreferences("l3w15_slow_${System.nanoTime()}", Context.MODE_PRIVATE)
        real.edit().clear().commit()
        val slow = SlowReadPrefs(real)
        val context = prefsContext(slow)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val futures = (1..2).map {
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    WearableCanonicalDiagnostics.recordLiveOutcome(context,
                        CanonicalObservationWriteOutcome.Inserted(diagRecord("race-$it")))
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            val actual = WearableCanonicalDiagnostics.read(context).counts["live_inserted"]
            println("L3_DIAGNOSTICS_LOST_UPDATE expected=2 actual=$actual")
            assertEquals("concurrent read-modify-write increments must not lose updates", 2, actual)
        } finally { pool.shutdownNow(); real.edit().clear().commit() }
    }

    @Test fun diagnosticsFailedCommitHasNoFallback() {
        val base = baseContext()
        val real = base.getSharedPreferences("l3w15_failcommit_${System.nanoTime()}", Context.MODE_PRIVATE)
        real.edit().clear().commit()
        val failing = FailingCommitPrefs(real)
        val context = prefsContext(failing)
        try {
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic"))
            val snapshot = WearableCanonicalDiagnostics.read(context)
            println("L3_DIAGNOSTICS_FAILED_COMMIT count=${snapshot.counts["live_storage_failure"]} summary=${WearableCanonicalDiagnostics.summary(context)}")
            assertEquals("failed commit produces no persisted count", 0, snapshot.counts["live_storage_failure"])
            assertNull("no in-process fallback or user-visible summary on failed commit", WearableCanonicalDiagnostics.summary(context))
        } finally { real.edit().clear().commit() }
    }

    @Test fun diagnosticsSuccessOverwritesLastErrorStatus() {
        val base = baseContext()
        val real = base.getSharedPreferences("l3w15_lastcode_${System.nanoTime()}", Context.MODE_PRIVATE)
        real.edit().clear().commit()
        val context = prefsContext(real)
        try {
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.StorageFailure(0, "synthetic"))
            val afterError = WearableCanonicalDiagnostics.read(context)
            WearableCanonicalDiagnostics.recordLiveOutcome(context,
                CanonicalObservationWriteOutcome.Inserted(diagRecord("after-error")))
            val afterSuccess = WearableCanonicalDiagnostics.read(context)
            println("L3_DIAGNOSTICS_LAST_STATUS afterError=${afterError.lastCode}/${afterError.lastType} afterSuccess=${afterSuccess.lastCode}/${afterSuccess.lastType}")
            assertEquals("live_storage_failure", afterError.lastCode)
            assertEquals("live_inserted", afterSuccess.lastCode)
            assertNull("success clears last failure type", afterSuccess.lastType)
        } finally { real.edit().clear().commit() }
    }

    private class FakeEmitterSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile("l3w15-emitter", setOf(WearableTransport.SYNTHETIC),
            setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC))
        @Volatile var live: WearableEventListener? = null
        @Volatile var history: WearableEventListener? = null
        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) { live = listener }
        override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) = Unit
        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            history = listener
            return WearableOperationHandle { }
        }
        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle = WearableOperationHandle { }
        override fun requestEndActivity(): Boolean = false
        override fun close() = Unit
        override fun closeWhenQuiescent(onQuiescent: () -> Unit) = onQuiescent()
        fun emitLive(unit: String) {
            live!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = unit,
                measuredAtEpochMillis = 1_000L, receivedAtEpochMillis = 1_100L,
                provenance = WearableProvenance(identity.id, "l3w15-protocol", "l3w15-1", "l3w15-live",
                    vendor = "l3w15-vendor", sourceKind = GenericObservationSourceKind.LIVE,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
        }
        fun emitHistory(unit: String) {
            history!!.onEvent(WearableEvent.Measurement(WearableObservation(
                metricId = "heart_rate", value = WearableValue.Integer(72), unit = unit,
                measuredAtEpochMillis = 2_000L, receivedAtEpochMillis = 2_100L,
                provenance = WearableProvenance(identity.id, "l3w15-protocol", "l3w15-1", "l3w15-history",
                    vendor = "l3w15-vendor", sourceKind = GenericObservationSourceKind.HISTORY,
                    qualityCode = "UNATTESTED", timeBasis = "TEST"),
            )))
        }
        fun completeHistory() { history!!.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC)) }
    }

    @Test fun invalidLiveAndHistoryObservationsAreSkippedWithoutPersistentDiagnostics() {
        val root = Files.createTempDirectory(baseContext().cacheDir.toPath(), "l3-diag-invalid-").toFile()
        val context = isolated(root)
        try {
            val session = FakeEmitterSession(WearableIdentity("l3w15-emitter-device"))
            val registry = WearableAdapterRegistry(listOf(object : WearableAdapter {
                override val id = "l3w15-emitter-adapter"
                override fun supports(identity: WearableIdentity) = true
                override fun profile(identity: WearableIdentity) = session.profile
                override fun openSession(identity: WearableIdentity): WearableSession = session
            }))
            val observed = ArrayList<CanonicalWearableWriteEvent>()
            val canonical = WearableAdapters.openCanonicalSession(context, session.identity, { observed += it }, registry) as CanonicalWearableSession
            val forwarded = ArrayList<WearableEvent>()
            canonical.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            session.emitLive("furlong")
            canonical.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
            session.emitHistory("furlong")
            session.completeHistory()
            val diag = WearableCanonicalDiagnostics.read(context)
            println("L3_DIAGNOSTICS_INVALID observed=${observed.map { it.toString() }} counts=${diag.counts.filterValues { it > 0 }} summary=${WearableCanonicalDiagnostics.summary(context)}")
            assertEquals(listOf("UNKNOWN_UNIT", "UNKNOWN_UNIT"),
                observed.filterIsInstance<CanonicalWearableWriteEvent.Skipped>().map { it.reason })
            assertTrue("invalid observations skipped before store have no persistent diagnostics",
                diag.counts.values.all { it == 0 })
            assertNull("no summary for skipped invalid observations", WearableCanonicalDiagnostics.summary(context))
        } finally {
            context.clearPrefs(); root.deleteRecursively()
        }
    }
}
