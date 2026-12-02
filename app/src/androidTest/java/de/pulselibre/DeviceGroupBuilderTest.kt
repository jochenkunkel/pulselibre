package de.pulselibre

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.device.DeviceGroupBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceGroupBuilderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun routesItemsIntoGroupsAndRegistersOnlyTopLevelBodies() {
        val preferences = context.getSharedPreferences("device_group_builder_test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val root = LinearLayout(context)
                val views = mutableListOf<View>()
                val topLevelBodies = mutableListOf<LinearLayout>()
                val builder = DeviceGroupBuilder(context, root, views, topLevelBodies, preferences)
                val heading = View(context)
                builder.add(heading, marginDp = 4)

                builder.beginGroup("band", "Band", openByDefault = true)
                val bandTile = root.getChildAt(1)
                val bandBody = root.findViewWithTag<LinearLayout>("device_group_body_band")
                val bandItem = View(context)
                builder.add(bandItem, marginDp = 8)

                builder.beginSubgroup("recording", "Aufzeichnung", openByDefault = false)
                val recordingTile = root.findViewWithTag<View>("device_group_recording")
                val recordingBody = root.findViewWithTag<LinearLayout>("device_group_recording_body")
                val recordingItem = View(context)
                builder.add(recordingItem, marginDp = 0)
                builder.endGroup()

                builder.beginGroup("data", "Daten", openByDefault = false)
                val dataTile = root.getChildAt(2)

                assertSame(root, heading.parent)
                assertSame(root, bandTile.parent)
                assertSame(bandBody, bandItem.parent)
                assertSame(bandBody, recordingTile.parent.parent)
                assertSame(recordingBody, recordingItem.parent)
                assertSame(root, dataTile.parent)
                assertEquals(2, topLevelBodies.size)
                assertSame(bandBody, topLevelBodies[0])
                assertSame(root.findViewWithTag<LinearLayout>("device_group_body_data"), topLevelBodies[1])
                assertEquals(6, views.size)
                views.forEach { assertEquals(View.GONE, it.visibility) }
                assertEquals(View.GONE, bandTile.visibility) // its body is exposed when the device tab is selected
                assertEquals(View.VISIBLE, bandBody.visibility)
                assertFalse(preferences.contains("recording")) // creation does not persist or change a user's choice
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }
}
