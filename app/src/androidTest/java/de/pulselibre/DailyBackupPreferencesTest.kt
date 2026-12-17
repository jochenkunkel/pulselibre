package de.pulselibre

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A stale folder/permission error (e.g. restored with the settings) must clear once a folder is chosen again. */
@RunWith(AndroidJUnit4::class)
class DailyBackupPreferencesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val folder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3APulseLibre")
    private var saved: Map<String, *> = emptyMap<String, Any>()

    private fun store() = context.getSharedPreferences("daily_backup", Context.MODE_PRIVATE)

    @Before fun keep() { saved = store().all.toMap() }

    @After fun restore() {
        val editor = store().edit().clear()
        for ((k, v) in saved) when (v) {
            is String -> editor.putString(k, v); is Int -> editor.putInt(k, v); is Long -> editor.putLong(k, v)
            is Boolean -> editor.putBoolean(k, v)
            is Set<*> -> editor.putStringSet(k, v.filterIsInstance<String>().toSet())
        }
        editor.commit()
    }

    @Test fun choosingAFolderClearsAStalePermissionError() {
        DailyBackupPreferences.recordError(context, "permission", detail = "restored")
        DailyBackupPreferences.saveTreeUri(context, folder)
        val state = DailyBackupPreferences.read(context)
        assertNull(state.lastErrorCode)
        assertNull(state.lastErrorDetail)
        assertEquals(folder, state.treeUri)
    }

    @Test fun choosingAFolderKeepsUnrelatedErrors() {
        DailyBackupPreferences.recordError(context, "storage")
        DailyBackupPreferences.saveTreeUri(context, folder)
        assertEquals("storage", DailyBackupPreferences.read(context).lastErrorCode)
    }
}
