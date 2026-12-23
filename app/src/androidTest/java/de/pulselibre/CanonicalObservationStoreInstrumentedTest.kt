package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SQLite regression matrix for the existing canonical primary key
 * `(device_id, metric, measured_at_ms, sample_id)` and the current `INSERT OR IGNORE` behavior of
 * [DatabaseCanonicalObservationStore]. The tests document current conflict behavior for the follow-up decision;
 * they do not authorize a new conflict or transaction semantic.
 */
@RunWith(AndroidJUnit4::class)
class CanonicalObservationStoreInstrumentedTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun withStore(block: (Context, DatabaseCanonicalObservationStore) -> Unit) {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-store-").toFile()
        try {
            val context = IsolatedContext(base, root)
            block(context, DatabaseCanonicalObservationStore(context))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun rec(
        device: String = "virtual-synthetic-alpha",
        metric: String = "heart_rate",
        at: Long = 1_000L,
        value: Double = 72.0,
        unit: String = "bpm",
        sample: String = "sample-1",
        received: Long? = 1_500L,
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sample, received)

    private fun rows(context: Context): List<String> =
        CirqaDatabase(context).use { db ->
            db.readableDatabase.rawQuery(
                """SELECT device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms
                   FROM observations ORDER BY device_id, metric, measured_at_ms, sample_id""", null
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add("${c.getString(0)}|${c.getString(1)}|${c.getLong(2)}|${c.getDouble(3)}|" +
                            "${c.getString(4)}|${c.getString(5)}|${if (c.isNull(6)) "null" else c.getLong(6)}")
                    }
                }
            }
        }

    @Test fun actualPrimaryKeyAndIdenticalConflictMatrixAreDocumentedBySQLite() = withStore { context, store ->
        // Trigger schema creation before inspecting the effective primary key.
        assertEquals(1, store.append(listOf(rec())))
        CirqaDatabase(context).use { db ->
            val pk = ArrayList<Pair<Int, String>>()
            db.readableDatabase.rawQuery("PRAGMA table_info(observations)", null).use { c ->
                while (c.moveToNext()) {
                    val order = c.getInt(c.getColumnIndexOrThrow("pk"))
                    if (order > 0) pk += order to c.getString(c.getColumnIndexOrThrow("name"))
                }
            }
            assertEquals(
                listOf(1 to "device_id", 2 to "metric", 3 to "measured_at_ms", 4 to "sample_id"),
                pk.sortedBy { it.first },
            )
            val defaultSample = db.readableDatabase.rawQuery("PRAGMA table_info(observations)", null).use { c ->
                var default: String? = null
                while (c.moveToNext()) {
                    if (c.getString(c.getColumnIndexOrThrow("name")) == "sample_id") {
                        default = c.getString(c.getColumnIndexOrThrow("dflt_value"))
                    }
                }
                default
            }
            assertEquals("''", defaultSample)
        }

        assertEquals("exact repeat is ignored", 0, store.append(listOf(rec())))
        assertEquals("same identity with different value is currently ignored", 0, store.append(listOf(rec(value = 73.0))))
        assertEquals("same identity with different unit is currently ignored", 0, store.append(listOf(rec(unit = "count"))))
        assertEquals("same identity with different received time is currently ignored", 0, store.append(listOf(rec(received = 1_600L))))
        assertEquals(listOf("virtual-synthetic-alpha|heart_rate|1000|72.0|bpm|sample-1|1500"), rows(context))
    }

    @Test fun contradictoryRecordsWithinOneImportAndLaterReImportKeepFirstRowOnly() = withStore { context, store ->
        val first = rec(sample = "in-import", value = 60.0, unit = "bpm")
        val exact = first.copy()
        val conflictingValue = first.copy(value = 61.0)
        val conflictingUnit = first.copy(unit = "count")
        // Distinct() removes the exact duplicate before SQL; conflicting keys still reach INSERT OR IGNORE.
        assertEquals("only the first conflicting identity is inserted", 1, store.append(listOf(first, exact, conflictingValue, conflictingUnit)))
        assertEquals(0, store.append(listOf(first.copy(value = 62.0))))
        assertEquals(listOf("virtual-synthetic-alpha|heart_rate|1000|60.0|bpm|in-import|1500"), rows(context))
    }

    @Test fun missingSampleIdUsesBlankPrimaryKeyAndSeparatesNonBlankSamples() = withStore { context, store ->
        assertEquals(1, store.append(listOf(rec(sample = "", value = 10.0, unit = "count"))))
        assertEquals("blank sample id is not a duplicate if identity differs", 0,
            store.append(listOf(rec(sample = "", value = 11.0, unit = "count"))))
        assertEquals(0, store.append(listOf(rec(sample = "", value = 10.0, unit = "count"))))
        assertEquals(1, store.append(listOf(rec(sample = "other-sample", value = 12.0, unit = "count"))))
        assertEquals(
            listOf(
                "virtual-synthetic-alpha|heart_rate|1000|10.0|count||1500",
                "virtual-synthetic-alpha|heart_rate|1000|12.0|count|other-sample|1500",
            ),
            rows(context),
        )
    }

    @Test fun simultaneousDevicesTimestampsAndMetricsRemainDistinctPrimaryKeys() = withStore { context, store ->
        val batch = listOf(
            rec(device = "virtual-synthetic-alpha", metric = "heart_rate", sample = "", value = 70.0, unit = "bpm"),
            rec(device = "virtual-synthetic-beta", metric = "heart_rate", sample = "", value = 80.0, unit = "bpm"),
            rec(device = "virtual-synthetic-alpha", metric = "steps", sample = "", value = 120.0, unit = "count"),
            rec(device = "virtual-synthetic-alpha", metric = "heart_rate", at = 2_000L, sample = "", value = 71.0, unit = "bpm"),
        )
        assertEquals(4, store.append(batch))
        assertEquals(4, rows(context).size)
        assertEquals("same timestamp across devices+metrics does not conflict", 0, store.append(batch))
    }

    @Test fun invalidRecordsAreRejectedBeforeOpeningOrWritingAnyRow() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-invalid-").toFile()
        var opened = 0
        try {
            val context = IsolatedContext(base, root)
            val store = DatabaseCanonicalObservationStore(context) { ctx ->
                opened++
                CirqaDatabase(ctx)
            }
            val invalid = listOf(
                rec(device = " "),
                rec(metric = "\t"),
                rec(unit = " "),
                rec(at = -1L),
                rec(value = Double.NaN),
                rec(value = Double.POSITIVE_INFINITY),
                rec(received = -1L),
            )
            invalid.forEach { record ->
                try {
                    store.append(listOf(record))
                    fail("invalid record must fail: $record")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
            }
            // Also ensure a valid record followed by an invalid one never starts the helper/transaction.
            try {
                store.append(listOf(rec(), rec(at = -5L)))
                fail("mixed invalid batch must fail before writes")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertEquals("validation happens before helper/transaction", 0, opened)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sqliteFailureRollsBackWholeBatchAndClosesStatementForNextCall() = withStore { context, store ->
        assertEquals(1, store.append(listOf(rec(sample = "existing"))))
        CirqaDatabase(context).use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER canonical_fail_trigger BEFORE INSERT ON observations
                   WHEN NEW.sample_id = 'boom' BEGIN SELECT RAISE(ABORT, 'synthetic canonical failure'); END"""
            )
        }
        try {
            store.append(listOf(rec(sample = "before-failure", at = 2_000L), rec(sample = "boom", at = 3_000L)))
            fail("triggered SQLite failure must propagate")
        } catch (_: SQLiteException) {
            // expected
        }
        assertEquals("rolled back batch must not leave the first row", 1, rows(context).size)
        assertNull(rows(context).firstOrNull { it.contains("before-failure") })
        CirqaDatabase(context).use { db -> db.writableDatabase.execSQL("DROP TRIGGER canonical_fail_trigger") }
        assertEquals("store and compiled statement remain usable after rollback", 1,
            store.append(listOf(rec(sample = "after-failure", at = 4_000L))))
        assertTrue(rows(context).any { it.contains("after-failure") })
    }
}
