package de.pulselibre

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyBackupFilesTest {
    @Test
    fun treeUriIsConvertedToQueryableRootDocumentUri() {
        val tree = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3APulseLibre"
        )

        val document = DailyBackupFiles.documentUriForQuery(tree)

        assertTrue(DocumentsContract.isTreeUri(tree))
        assertTrue(DocumentsContract.isDocumentUri(
            InstrumentationRegistry.getInstrumentation().targetContext, document))
        assertEquals("primary:PulseLibre", DocumentsContract.getDocumentId(document))
    }

    @Test
    fun documentUriIsPreserved() {
        val document = Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3APulseLibre"
        )

        assertEquals(document, DailyBackupFiles.documentUriForQuery(document))
    }
}
