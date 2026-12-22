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
class DatabaseUnknownFieldsInventoryReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getApplicationContext(): Context = this
    }

    @Test fun emptyInventoryReturnsEmptyListFromOneHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "unknown-fields-empty-").toFile()
        try {
            var helperCreations = 0
            val port = DatabaseUnknownFieldsInventoryReadPort(
                IsolatedContext(base, root),
                helperFactory = { context -> helperCreations++; CirqaDatabase(context) }
            )
            assertTrue(port.read().isEmpty())
            assertEquals(1, helperCreations)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readsOnlyCurrentDecoderVersionInventoryRows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "unknown-fields-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val sha = "a".repeat(64)
            val gen = "1".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "1", "fit/a.fit", "1000", "2", "1")
                )
                db.execSQL(
                    "INSERT INTO fit_decoder_generations(generation_id,source_sha256,decoder_version,profile_version,output_digest,output_count,decoded_field_count,completed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(gen, sha, "2", "1", "b".repeat(64), "0", "0", "1000")
                )
                fun row(fieldNumber: Int, classification: String, version: String, status: String) {
                    db.execSQL(
                        """INSERT INTO fit_unmapped_fields(source_sha256,global_message_number,field_kind,field_number,
                           base_type_code,field_size,developer_data_index,classification,definition_count,observed_message_count,
                           valid_element_count,invalid_element_count,decoder_version,profile_version,review_status)
                           VALUES(?,55,'STANDARD',?,0,2,-1,?,1,20,3,NULL,?, '1',?)""",
                        arrayOf<Any>(sha, fieldNumber, classification, version, status)
                    )
                }
                row(7, "FIELD_NOT_DECODED_BY_APP", "2", "UNREVIEWED")
                row(3, "MESSAGE_NOT_DECODED_BY_APP", "2", "IGNORED")
                row(4, "FIELD_NOT_DECODED_BY_APP", "1", "INVESTIGATING")
            }
            var helperCreations = 0
            val port = DatabaseUnknownFieldsInventoryReadPort(
                context,
                helperFactory = { dbContext -> helperCreations++; CirqaDatabase(dbContext) }
            )

            val rows = port.read()

            assertEquals(1, helperCreations)
            val direct = CirqaDatabase(context).use { it.storedFitUnmappedFields() }
            assertEquals(direct, rows)
            assertEquals(listOf(3, 7), rows.map { it.fieldNumber })
            assertEquals(listOf(FitFieldInventoryStatus.IGNORED, FitFieldInventoryStatus.UNREVIEWED), rows.map { it.status })
            assertEquals(
                listOf("MESSAGE_NOT_DECODED_BY_APP", "FIELD_NOT_DECODED_BY_APP"),
                rows.map { it.classification }
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
