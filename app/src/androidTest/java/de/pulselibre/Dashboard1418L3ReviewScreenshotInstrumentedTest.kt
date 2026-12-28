package de.pulselibre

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
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.ChallengesActivity
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import org.junit.Before
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent #1418 review screenshots. Synthetic fixtures only; every PNG is saved to the app's private files dir
 * (`dashboard_review_screenshots`) for CI-side pull and visual inspection. No product data or hardware claims.
 */
@RunWith(AndroidJUnit4::class)
class Dashboard1418L3ReviewScreenshotInstrumentedTest {
    private class ScreenshotContext(
        private val base: Context,
        private val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val screenshotDir = File(base.filesDir, "dashboard_review_screenshots").apply { mkdirs() }
    private val publicRelativePath = Environment.DIRECTORY_DOWNLOADS + "/PulseLibreDashboardReviewScreenshots"

    @Before fun cleanPublicDir() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            base.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("$publicRelativePath/%"),
            )
        } catch (_: Exception) { }
    }

    private fun publishPublicCopy(name: String, file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val mime = if (name.endsWith(".png")) "image/png" else "text/plain"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, publicRelativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = base.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        base.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        base.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }

    private fun syntheticMetrics(now: Instant): List<DashboardMetric> {
        val values = mapOf(
            DashboardMeasurement.PULSE to "72 bpm",
            DashboardMeasurement.RESTING_PULSE to "58 bpm",
            DashboardMeasurement.STEPS to "5432",
            DashboardMeasurement.GOAL to "10000",
            DashboardMeasurement.OXYGEN to "97 %",
            DashboardMeasurement.RR to "850 ms",
            DashboardMeasurement.STRESS to "34 / 100",
            DashboardMeasurement.BODY_BATTERY to "72 / 100",
            DashboardMeasurement.RESPIRATION to "14 / min",
            DashboardMeasurement.CALORIES_TOTAL to "1850 kcal",
            DashboardMeasurement.CALORIES_ACTIVE to "640 kcal",
            DashboardMeasurement.MODERATE to "23 min",
            DashboardMeasurement.VIGOROUS to "8 min",
        )
        return DashboardMeasurement.entries.map { m ->
            DashboardMetric(m.title, values.getValue(m), "Quelle: synthetisch", now)
        } + listOf(
            DashboardMetric("Schlaf", "7 h 20 min", "Quelle: synthetisch", now),
            DashboardMetric("Ground Rules", "Quellen & Grenzen", "Quelle: synthetisch", now),
        )
    }

    private fun configuredContext(
        locale: String,
        night: Boolean,
        fontScale: Float,
        widthDp: Int,
        label: String,
    ): ScreenshotContext {
        val configuration = Configuration(base.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(locale))
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            this.fontScale = fontScale
            screenWidthDp = widthDp
        }
        val localized = base.createConfigurationContext(configuration)
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-shot-$label-").toFile()
        return ScreenshotContext(localized, root, "dash1418shot-${System.nanoTime()}")
    }

    private fun writeConfiguredOverrides(ctx: ScreenshotContext, detail: Boolean) {
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        if (detail) {
            val ids = listOf(
                DashboardTileCatalog.HEART,
                DashboardTileCatalog.SPO2,
                DashboardTileCatalog.STEPS,
                DashboardTileCatalog.idFor(DashboardMeasurement.STRESS),
                DashboardTileCatalog.idFor(DashboardMeasurement.CALORIES_ACTIVE),
                DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION),
            )
            val configs = ids.associateWith { DashboardTileCatalog.supportedFeatures(it) }
            prefs.edit().putString(
                DashboardTilePreferences.CONFIG_KEY,
                DashboardTileCatalog.encodeConfigs(configs),
            ).commit()
        }
    }

    private fun capture(name: String, locale: String, night: Boolean, fontScale: Float, widthDp: Int, detail: Boolean) {
        val ctx = configuredContext(locale, night, fontScale, widthDp, name)
        writeConfiguredOverrides(ctx, detail)
        val metrics = syntheticMetrics(Instant.now())
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.setBackgroundColor(AppPalette.of(ctx).background)
                    view.render(metrics)
                }
                // Let background tile/stat/diagnostic readers finish; screenshots are synthetic and non-attached reads are empty.
                Thread.sleep(900)
                var bitmap: Bitmap? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val density = ctx.resources.displayMetrics.density
                    val widthPx = (widthDp * density + 0.5f).toInt().coerceAtLeast(320)
                    view.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    val height = view.measuredHeight.coerceIn(1, 10_000)
                    view.layout(0, 0, widthPx, height)
                    val shot = Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(shot)
                    canvas.drawColor(AppPalette.of(ctx).background)
                    view.draw(canvas)
                    bitmap = shot
                }
                val file = File(screenshotDir, name)
                file.outputStream().use { requireNotNull(bitmap).compress(Bitmap.CompressFormat.PNG, 100, it) }
                assertTrue("PNG screenshot not written: ${file.absolutePath}", file.length() > 1_000)
                assertTrue("PNG signature missing", file.readBytes().take(4).toByteArray()
                    .contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
                publishPublicCopy(name, file)
                println("REVIEW_SCREENSHOT name=$name locale=$locale night=$night fontScale=$fontScale widthDp=$widthDp detail=$detail bytes=${file.length()}")
            }
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun exportIndependentDashboardReviewScreenshots() {
        screenshotDir.listFiles { file -> file.endsWith(".png") }?.forEach { it.delete() }
        capture("01_normal_de_light.png", "de", night = false, fontScale = 1f, widthDp = 360, detail = false)
        capture("02_configured_detail_de_light.png", "de", night = false, fontScale = 1f, widthDp = 360, detail = true)
        capture("03_narrow_large_font_de_light.png", "de", night = false, fontScale = 2f, widthDp = 320, detail = true)
        capture("04_normal_de_dark.png", "de", night = true, fontScale = 1f, widthDp = 360, detail = false)
        capture("05_configured_detail_fr_light.png", "fr", night = false, fontScale = 1f, widthDp = 360, detail = true)
        val manifest = File(screenshotDir, "manifest.txt")
        manifest.writeText(
            "Synthetic #1418 dashboard review screenshots\n" +
                "01 normal DE light default options\n" +
                "02 configured detail DE light (all supported options on representative tiles)\n" +
                "03 narrow 320dp + large font 2x DE light detail\n" +
                "04 normal DE dark\n" +
                "05 configured detail FR light\n",
        )
        publishPublicCopy("manifest.txt", manifest)
    }
}
