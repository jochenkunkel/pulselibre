package de.pulselibre.activities

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import de.pulselibre.AppLanguageSettings

/** Standalone graph/timeline editor for a supported activity (#1419). */
class ActivityEditorActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguageSettings.wrap(newBase))
    }

    private lateinit var editor: ActivityEditorView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(EXTRA_ACTIVITY_KEY)
        if (key.isNullOrBlank()) {
            finish()
            return
        }
        editor = ActivityEditorView(this)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(editor)
        })
        editor.load(key)
    }

    override fun onDestroy() {
        if (::editor.isInitialized) editor.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACTIVITY_KEY = "de.pulselibre.activities.EDIT_ACTIVITY_KEY"

        fun intent(context: Context, activityKey: String): Intent =
            Intent(context, ActivityEditorActivity::class.java).putExtra(EXTRA_ACTIVITY_KEY, activityKey)
    }
}
