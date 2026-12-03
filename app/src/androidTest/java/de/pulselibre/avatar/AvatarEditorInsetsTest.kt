package de.pulselibre.avatar

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import de.pulselibre.AppAppearance
import de.pulselibre.AppPalette
import de.pulselibre.ThemePreference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvatarEditorInsetsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var originalTheme: ThemePreference

    @Before fun seedExistingAvatarToAvoidPicker() {
        originalTheme = AppAppearance.preference(context)
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            assertTrue(AvatarStore.save(context, bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @After fun removeFixtureAvatar() {
        AvatarStore.remove(context)
        AppAppearance.save(context, originalTheme)
    }

    @Test fun actionButtonsStayInsideTheSafeBottomAreaForNavigationInsets() {
        for (theme in listOf(ThemePreference.LIGHT, ThemePreference.DARK)) {
            AppAppearance.save(context, theme)
            ActivityScenario.launch(AvatarEditorActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertEquals(theme == ThemePreference.DARK, AppPalette.of(activity).dark)
                    val root = (activity.findViewById<View>(android.R.id.content) as ViewGroup).getChildAt(0)
                    val actions = root.findViewWithTag<ViewGroup>("avatar_editor_actions")
                    val cancel = root.findViewWithTag<Button>("avatar_cancel")
                    val save = root.findViewWithTag<Button>("avatar_save")
                    assertNotNull(actions)
                    assertNotNull(cancel)
                    assertNotNull(save)

                    assertEquals(2, actions.childCount)
                    val buttonHeight = (48 * activity.resources.displayMetrics.density + 0.5f).toInt()
                    assertEquals(buttonHeight, cancel.layoutParams.height)
                    assertEquals(buttonHeight, save.layoutParams.height)
                    val baseBottomPadding = (12 * activity.resources.displayMetrics.density + 0.5f).toInt()
                    for (navigationInsetDp in listOf(24, 48)) {
                        val navigationInset = (navigationInsetDp * activity.resources.displayMetrics.density + 0.5f).toInt()
                        val insets = WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navigationInset))
                            .build()
                        ViewCompat.dispatchApplyWindowInsets(root, insets)
                        assertEquals(baseBottomPadding + navigationInset, actions.paddingBottom)
                    }
                }
            }
        }
    }
}
