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
class DatabaseFitStorageSizesReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getApplicationContext(): Context = this
    }

    @Test fun reportsRawFieldBytesAndOriginalFilesFromOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-storage-sizes-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val fitRoot = File(root, "verified_fit").apply { mkdirs() }
            File(fitRoot, "a.fit").writeBytes(ByteArray(10))
            File(fitRoot, "b.fit").writeBytes(ByteArray(7))
            File(fitRoot, "marker.fit.discarded").writeText("4")
            val sourceSha = "a".repeat(64)
            val genId = "1".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sourceSha, "4", "fit/a.fit", "1000", "1", "1")
                )
                db.execSQL(
                    "INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(genId, sourceSha, "1", "1", "b".repeat(64), "0", "2", "1000")
                )
                fun field(number: Int, raw: ByteArray) {
                    db.execSQL(
                        """INSERT INTO fit_generation_fields(generation_id,record_ordinal,global_message_number,field_kind,field_number,
                           base_type_code,field_size,developer_data_index,big_endian,raw_bytes,measured_at_ms,timestamp_origin)
                           VALUES(?,1,20,'STANDARD',?,NULL,?,-1,0,?,1000,'DIRECT')""",
                        arrayOf(genId, number, raw.size, raw)
                    )
                }
                field(3, ByteArray(2))
                field(4, ByteArray(5))
                db.execSQL(
                    "INSERT INTO downloaded_files(content_sha256,file_bytes,received_at_ms,payload) VALUES(?,4,1,?)",
                    arrayOf(sourceSha, ByteArray(4))
                )
            }
            var helperCreations = 0
            val port = DatabaseFitStorageSizesReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )

            val sizes = port.read()

            assertEquals(1, helperCreations)
            // 2 rows * 48 bytes metadata overhead + 2 + 5 raw bytes; 2 .fit files (17 bytes) + 4 archived bytes.
            assertEquals(FitStorageSettings.Sizes(2, 103, 2, 21), sizes)
            assertEquals(sizes, FitStorageSettings.sizes(context))
        } finally {
            root.deleteRecursively()
        }
    }
}
