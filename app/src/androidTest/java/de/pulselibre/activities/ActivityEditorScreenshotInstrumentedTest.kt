package de.pulselibre.activities

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
import de.pulselibre.CirqaDatabase
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Synthetic acceptance screenshots for the activity editor (#1419); no real device/health data. */
@RunWith(AndroidJUnit4::class)
class ActivityEditorScreenshotInstrumentedTest {
    private val appBase: Context get() = ApplicationProvider.getApplicationContext()
    private var oldLanguage: String? = null
    private var oldLanguagePresent = false

    private class IsolatedContext(private val base: Context, val root: File, private val namespace: String) : ContextWrapper(base) {
        private val stores = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "$namespace$name"
            synchronized(stores) { stores += disk }
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            val app = ApplicationProvider.getApplicationContext<Context>()
            synchronized(stores) {
                stores.forEach { app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
                stores.clear()
            }
            root.deleteRecursively()
        }
    }

    private fun isolated(resourceContext: Context): IsolatedContext {
        val root = Files.createTempDirectory(appBase.cacheDir.toPath(), "editor-shot-").toFile()
        return IsolatedContext(resourceContext, root, "editor-shot-${UUID.randomUUID()}-")
    }

    private fun screenshotDir(): File = File(appBase.filesDir, "activity_editor_screenshots").apply { mkdirs() }

    private fun publicRelativePath(): String =
        Environment.DIRECTORY_DOWNLOADS + "/PulseLibreActivityEditorScreenshots"

    private fun clearPublicScreenshots() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            appBase.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf(publicRelativePath() + "/%"),
            )
        } catch (_: Exception) {
            // Best-effort cleanup of stale public copies; assertions cover the new files.
        }
    }

    private fun publishPublicCopy(name: String, file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val mime = if (name.endsWith(".png")) "image/png" else "text/plain"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, publicRelativePath())
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = appBase.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw AssertionError("could not create public screenshot entry $name")
        appBase.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: throw AssertionError("could not open public screenshot stream $name")
        appBase.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }

    @Before fun setUp() {
        val prefs = appBase.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        oldLanguagePresent = prefs.contains("language")
        oldLanguage = prefs.getString("language", null)
        prefs.edit().putString("language", "de").commit()
        screenshotDir().listFiles { f -> f.name.endsWith(".png") || f.name == "manifest.txt" }?.forEach { it.delete() }
        clearPublicScreenshots()
    }

    @After fun tearDown() {
        val prefs = appBase.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (oldLanguagePresent) putString("language", oldLanguage) else remove("language")
        }.commit()
    }

    private fun seed(ctx: IsolatedContext, start: Long, withGps: Boolean, sha: String, device: String, summaryOrdinal: Int) {
        CirqaDatabase(ctx).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val db = helper.writableDatabase
            db.execSQL("INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(sha, 100, "verified_fit/$sha.fit", start, "test-decoder", "test-profile"))
            fun obs(metric: String, unit: String, value: Double, time: Long, suffix: String, ordinal: Int, global: Int) {
                val sample = "$device-$start-$suffix-$sha"
                db.execSQL("INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(device, metric, time, value, unit, sample))
                db.execSQL("""INSERT OR REPLACE INTO fit_observation_provenance
                    (sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf<Any>(sample, device, metric, time, sha, ordinal, global, 7, "PROFILE_VALID", "test-decoder"))
            }
            mapOf(
                "activity_duration" to 600.0, "activity_avg_heart_rate" to 142.0, "activity_max_heart_rate" to 176.0,
                "activity_calories" to 300.0, "activity_sport" to 11.0, "activity_distance" to 4200.0,
                "activity_timer_time" to 600.0, "activity_avg_speed" to 2.4, "activity_training_effect" to 3.2,
                "activity_moving_time" to 540.0, "activity_total_ascent" to 42.0, "activity_total_descent" to 38.0,
                "activity_min_altitude" to 500.0, "activity_max_altitude" to 560.0,
            ).forEach { (m, v) -> obs(m, if (m == "activity_sport") "" else "unit", v, start, m, summaryOrdinal, 18) }
            for (i in 0..60) {
                val t = start + i * 10_000L
                obs("heart_rate", "bpm", 120.0 + (i % 25), t, "hr-$i", summaryOrdinal + 1, 20)
                obs("speed", "m/s", 2.4 + (i % 5) * 0.1, t, "sp-$i", summaryOrdinal + 1, 20)
                obs("altitude", "m", 500.0 + i * 0.4, t, "alt-$i", summaryOrdinal + 1, 20)
                obs("steps", "steps", i * 9.0, t, "st-$i", summaryOrdinal + 1, 20)
            }
        }
        if (withGps) {
            PositionTrackStore(ctx).use { store ->
                val id = store.startSession(start, null)
                for (i in 0..60) {
                    store.add(id, PositionPoint(
                        start + i * 10_000L, 48.1000 + i * 0.0001, 11.5000 + i * 0.0008,
                        accuracyMeters = 5f, provider = "gps", altitudeMeters = 500.0 + i * 0.4,
                    ))
                }
                store.endSession(id, start + 600_000L)
            }
        }
        assertTrue(ActivityMigration.migrateAll(ctx, 1000).complete)
    }

    private fun seedStart(): Long = LocalDate.now(ZoneId.systemDefault()).atTime(13, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun renderVariant(
        name: String,
        language: String,
        dark: Boolean,
        fontScale: Float,
        withGps: Boolean,
        widthDp: Int? = null,
    ) {
        appBase.getSharedPreferences("app_appearance", Context.MODE_PRIVATE).edit().putString("language", language).commit()
        val localized = AppLanguageSettings.wrap(appBase)
        val config = Configuration(localized.resources.configuration).apply {
            if (dark) uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            else uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            this.fontScale = fontScale
        }
        val resourceContext = localized.createConfigurationContext(config)
        val ctx = isolated(resourceContext)
        val widthPx = widthDp?.let { (it * resourceContext.resources.displayMetrics.density).toInt() } ?: 1080
        try {
            val start = seedStart()
            val sha = "1".repeat(64)
            seed(ctx, start, withGps, sha, "band-A", 2)
            val otherSha = "2".repeat(64)
            seed(ctx, start - 300_000L, false, otherSha, "band-B", 4)
            val key = ActivityRepository.load(ctx).entries.first { it.startMs == start }.key
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var editor: ActivityEditorView? = null
            instrumentation.runOnMainSync { editor = ActivityEditorView(ctx).also { it.load(key) } }
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                var ready = false
                instrumentation.runOnMainSync {
                    val v = editor!!
                    ready = v.findViewWithTag<View>("editor_content")?.visibility == View.VISIBLE &&
                        v.findViewWithTag<TextView>("editor_compare_duration") != null &&
                        v.findViewWithTag<TextView>("editor_preview_status")?.visibility == View.GONE
                }
                if (ready) break
                Thread.sleep(30)
            }
            instrumentation.runOnMainSync {
                editor!!.applyDraftRange(start + 180_000L, start + 540_000L)
            }
            val deadline2 = System.currentTimeMillis() + 8_000L
            var bitmap: Bitmap? = null
            while (System.currentTimeMillis() < deadline2) {
                instrumentation.runOnMainSync {
                    val v = editor!!
                    val warning = v.findViewWithTag<TextView>("editor_overlap_warning")
                    val compare = v.findViewWithTag<TextView>("editor_compare_duration")?.text?.toString().orEmpty()
                    if (warning?.visibility == View.VISIBLE && compare.contains("00:06:00") &&
                        v.findViewWithTag<TextView>("editor_preview_status")?.visibility == View.GONE) {
                        val width = widthPx
                        v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        val height = v.measuredHeight.coerceIn(800, 10_000)
                        v.layout(0, 0, width, height)
                        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        v.draw(Canvas(bmp))
                        bitmap = bmp
                    }
                }
                if (bitmap != null) break
                Thread.sleep(30)
            }
            assertTrue("$name: view did not render", bitmap != null)
            val file = File(screenshotDir(), "$name.png")
            FileOutputStream(file).use { bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue("$name: screenshot empty", file.length() > 10_000)
            publishPublicCopy("$name.png", file)
            bitmap!!.recycle()
            instrumentation.runOnMainSync { editor?.release() }
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun exportSyntheticEditorScreenshots() {
        renderVariant("editor_light_de", "de", dark = false, fontScale = 1f, withGps = true)
        renderVariant("editor_dark_de", "de", dark = true, fontScale = 1f, withGps = true)
        renderVariant("editor_large_font_de", "de", dark = false, fontScale = 1.35f, withGps = true)
        renderVariant("editor_no_gps_en", "en", dark = false, fontScale = 1f, withGps = false)
        renderVariant("editor_light_es", "es", dark = false, fontScale = 1f, withGps = true)
        renderVariant("editor_dark_fr", "fr", dark = true, fontScale = 1f, withGps = true)
        renderVariant("editor_small_large_font_en", "en", dark = false, fontScale = 2f, withGps = true, widthDp = 320)
        renderVariant("editor_small_large_font_fr", "fr", dark = true, fontScale = 2f, withGps = true, widthDp = 320)
        val files = screenshotDir().listFiles { f -> f.name.endsWith(".png") }?.map { it.name }?.sorted().orEmpty()
        assertEquals(
            listOf(
                "editor_dark_de.png", "editor_dark_fr.png", "editor_large_font_de.png",
                "editor_light_de.png", "editor_light_es.png", "editor_no_gps_en.png",
                "editor_small_large_font_en.png", "editor_small_large_font_fr.png",
            ),
            files,
        )
        val manifest = File(screenshotDir(), "manifest.txt")
        manifest.writeText(files.joinToString("\n"))
        publishPublicCopy("manifest.txt", manifest)
    }
}
