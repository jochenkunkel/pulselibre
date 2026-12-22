package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseBandSleepAssessmentReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun littleEndian(value: Long, size: Int) = ByteArray(size) { i -> ((value shr (8 * i)) and 0xFF).toByte() }

    @Test fun readsActiveGenerationAssessmentMatchingDirectRead() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "band-sleep-assessment-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val sourceSha = "a".repeat(64)
            val inactiveSourceSha = "c".repeat(64)
            val genId = "1".repeat(64)
            val inactiveGenId = "2".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                for ((index, sha) in listOf(sourceSha, inactiveSourceSha).withIndex()) {
                    db.execSQL(
                        "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                        arrayOf(sha, "1", "fit/$index.fit", "1000", "1", "1")
                    )
                }
                for ((gen, sha) in listOf(genId to sourceSha, inactiveGenId to inactiveSourceSha)) {
                    db.execSQL(
                        "INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                        arrayOf(gen, sha, "1", "1", "b".repeat(64), "0", "0", "1000")
                    )
                }
                db.execSQL(
                    "INSERT INTO fit_active_generations(source_sha256,generation_id) VALUES(?,?)",
                    arrayOf(sourceSha, genId)
                )
                fun field(gen: String, record: Int, message: Int, fieldNumber: Int, baseType: Int, size: Int, raw: ByteArray) {
                    db.execSQL(
                        """INSERT INTO fit_generation_fields(generation_id,record_ordinal,global_message_number,field_kind,field_number,
                           base_type_code,field_size,developer_data_index,big_endian,raw_bytes,measured_at_ms,timestamp_origin)
                           VALUES(?,?,?,'STANDARD',?,?,?,-1,0,?,1000,'DIRECT')""",
                        arrayOf(gen, record, message, fieldNumber, baseType, size, raw)
                    )
                }
                // 521 window record: fields 3 (start) and 5 (end) in one record, FIT seconds 1000..2000.
                field(genId, 1, 521, 3, 0x86, 4, littleEndian(1_000, 4))
                field(genId, 1, 521, 5, 0x86, 4, littleEndian(2_000, 4))
                // 346 assessment record: field 6 score 85, field 15 average stress 300 -> 3.0.
                field(genId, 2, 346, 6, 0x02, 1, byteArrayOf(85))
                field(genId, 2, 346, 15, 0x84, 2, littleEndian(300, 2))
                // 382 restless record: field 1 restless moments 4.
                field(genId, 3, 382, 1, 0x02, 1, byteArrayOf(4))
                // Inactive generation must not be read.
                field(inactiveGenId, 1, 521, 3, 0x86, 4, littleEndian(3_000, 4))
                field(inactiveGenId, 1, 521, 5, 0x86, 4, littleEndian(4_000, 4))
                field(inactiveGenId, 2, 346, 6, 0x02, 1, byteArrayOf(99))
            }
            var helperCreations = 0
            val port = DatabaseBandSleepAssessmentReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )

            val nights = port.read()

            assertEquals(1, helperCreations)
            val direct = CirqaDatabase(context).use { BandSleepAssessment.read(it.readableDatabase) }
            assertEquals(direct, nights)
            assertEquals(1, nights.size)
            assertEquals(85, nights.single().score)
            assertEquals(3.0, nights.single().avgStress!!, 0.0)
            assertEquals(4, nights.single().restlessMoments)
            assertEquals((1_000L + 631_065_600L) * 1000L, nights.single().startMs)
            assertEquals((2_000L + 631_065_600L) * 1000L, nights.single().endMs)
            assertEquals(nights, BandSleepAssessment.read(context))
        } finally {
            root.deleteRecursively()
        }
    }
}
