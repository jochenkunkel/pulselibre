package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActivityDataDeletionTest {
    @Test fun restoredDuplicateDurationRowsDeleteOnlyTheirOneProvenActivitySource() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-delete-").toFile()
        val context = isolatedContext(base, root)
        val selectedSha = "a".repeat(64)
        val otherSha = "b".repeat(64)
        val selectedStart = 1_795_000_000_000L
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                addActivitySource(db, selectedSha, "1".repeat(64), selectedStart,
                    listOf("restored-a", "restored-b"))
                addActivitySource(db, otherSha, "2".repeat(64), selectedStart + 3_600_000L,
                    listOf("other-activity"))

                assertEquals(ActivityDataDeletion.Result.DELETED,
                    ActivityDataDeletion.delete(context, db, selectedStart))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM observations WHERE sample_id IN ('restored-a','restored-b')"))
                assertEquals(1L, count(db, "SELECT COUNT(*) FROM observations WHERE sample_id='other-activity'"))
                assertTrue(ActivityDataDeletion.isDeleted(db, selectedSha))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sameStartOwnedByMultipleRestoredSourcesRemainsUntouched() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-delete-ambiguous-").toFile()
        val context = isolatedContext(base, root)
        val start = 1_795_000_000_000L
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                addActivitySource(db, "a".repeat(64), "1".repeat(64), start, listOf("activity-a"))
                addActivitySource(db, "b".repeat(64), "2".repeat(64), start, listOf("activity-b"))

                assertEquals(ActivityDataDeletion.Result.MULTIPLE_FIT_SOURCES,
                    ActivityDataDeletion.delete(context, db, start))
                assertEquals(2L, count(db, "SELECT COUNT(*) FROM observations WHERE metric='activity_duration' AND measured_at_ms=$start"))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM deleted_activity_fit_sources"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun restoredActivityWithoutProvenanceRemainsUntouched() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-delete-unproven-").toFile()
        val context = isolatedContext(base, root)
        val start = 1_795_000_000_000L
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','activity_duration',?,1800,'s','unproven')",
                    arrayOf(start))

                assertEquals(ActivityDataDeletion.Result.MISSING_PROVENANCE,
                    ActivityDataDeletion.delete(context, db, start))
                assertEquals(1L, count(db, "SELECT COUNT(*) FROM observations WHERE sample_id='unproven'"))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM deleted_activity_fit_sources"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun partialDurationProvenanceIsReportedAndNothingIsDeleted() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-delete-partial-").toFile()
        val context = isolatedContext(base, root)
        val sha = "a".repeat(64)
        val start = 1_795_000_000_000L
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                addActivitySource(db, sha, "1".repeat(64), start, listOf("proven"))
                db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','activity_duration',?,1800,'s','unproven')",
                    arrayOf(start))

                assertEquals(ActivityDataDeletion.Result.PARTIAL_PROVENANCE,
                    ActivityDataDeletion.delete(context, db, start))
                assertEquals(2L, count(db, "SELECT COUNT(*) FROM observations WHERE metric='activity_duration' AND measured_at_ms=$start"))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM deleted_activity_fit_sources"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun unverifiedFileTypeIsReportedAndActivityRemainsUntouched() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activity-delete-file-type-").toFile()
        val context = isolatedContext(base, root)
        val sha = "a".repeat(64)
        val generation = "1".repeat(64)
        val start = 1_795_000_000_000L
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                addActivitySource(db, sha, generation, start, listOf("activity"))
                db.execSQL("DELETE FROM fit_generation_fields WHERE generation_id=? AND global_message_number=0 AND field_number=0",
                    arrayOf(generation))

                assertEquals(ActivityDataDeletion.Result.SOURCE_TYPE_UNVERIFIED,
                    ActivityDataDeletion.delete(context, db, start))
                assertEquals(1L, count(db, "SELECT COUNT(*) FROM observations WHERE sample_id='activity'"))
                assertEquals(0L, count(db, "SELECT COUNT(*) FROM deleted_activity_fit_sources"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun addActivitySource(db: android.database.sqlite.SQLiteDatabase, sha: String, generation: String,
        start: Long, sampleIds: List<String>) {
        db.execSQL("""INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version)
            VALUES(?,100,?,0,'test-decoder','test-profile')""", arrayOf(sha, "$sha.fit"))
        db.execSQL("""INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,
            output_digest,output_count,decoded_field_count,completed_at_ms)
            VALUES(?,?,'test-decoder','test-profile',?,${sampleIds.size},1,0)""", arrayOf(generation, sha, "3".repeat(64)))
        db.execSQL("INSERT INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)", arrayOf(sha, generation))
        db.execSQL("""INSERT INTO fit_generation_fields(generation_id,record_ordinal,global_message_number,field_kind,
            field_number,base_type_code,field_size,developer_data_index,big_endian,raw_bytes,timestamp_origin)
            VALUES(?,1,0,'STANDARD',0,0,1,-1,0,?,'DIRECT')""", arrayOf(generation, byteArrayOf(4)))
        sampleIds.forEach { sample ->
            db.execSQL("""INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                VALUES('band','activity_duration',?,1800,'s',?)""", arrayOf<Any>(start, sample))
            db.execSQL("""INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,
                record_ordinal,global_message_number,field_number,quality,decoder_version)
                VALUES(?,'band','activity_duration',?,?,1,18,0,'PROFILE_VALID','test-decoder')""", arrayOf<Any>(sample, start, sha))
        }
    }

    private fun count(db: android.database.sqlite.SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?) =
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory)
    }
}
