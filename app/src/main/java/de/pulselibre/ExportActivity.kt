package de.pulselibre

import de.pulselibre.activities.ActivityEditInvalidEntry
import de.pulselibre.activities.ActivityEditStore
import de.pulselibre.activities.ActivityKeys
import de.pulselibre.activities.ActivityTrackExport
import de.pulselibre.activities.describeInvalidEdits
import de.pulselibre.ui.main.MainNavigationView
import android.app.DatePickerDialog
import android.content.Context
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** User-initiated local CSV export. Never transmits measurements over the network. */
class ExportActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(AppLanguageSettings.wrap(newBase))
    private var from = LocalDate.now().minusDays(30)
    private var through = LocalDate.now()
    private var fromTime = LocalTime.MIDNIGHT
    private var throughTime = LocalTime.of(23, 59)
    private val zone = ZoneId.systemDefault()
    private lateinit var fromButton: TextView
    private lateinit var throughButton: TextView
    private lateinit var fromTimeButton: TextView
    private lateinit var throughTimeButton: TextView
    private lateinit var feedback: TextView
    private lateinit var databaseFeedback: TextView
    private var restoredFeedback: CharSequence? = null
    private lateinit var dailyBackupToggle: androidx.appcompat.widget.SwitchCompat
    private lateinit var dailyBackupFolderButton: TextView
    private lateinit var dailyBackupTimeButton: TextView
    private lateinit var dailyBackupModeButton: TextView
    private lateinit var dailyBackupKeepButton: TextView
    private lateinit var dailyBackupRunButton: TextView
    private lateinit var dailyBackupStatus: TextView
    private var suppressDailyToggle = false
    private var manualBackupWorkActive = false
    /** Bar and step text while a backup is created, checked or restored (null phase = hidden). */
    private lateinit var databaseProgress: android.widget.ProgressBar
    @Volatile private var progressShownKey: String? = null

    /**
     * Worker-thread progress → main thread. Only a changed text is posted, so a busy copy loop cannot flood the UI.
     * The feedback line keeps the step; "do not close the app" stays visible below it.
     */
    private fun progressSink(): BackupProgress = BackupProgress { phase, done, total ->
        val text = BackupProgressText.text(Strings.of(this), phase, done, total)
        if (text == progressShownKey) return@BackupProgress
        progressShownKey = text
        val percent = BackupProgressText.percent(phase, done, total)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            databaseFeedback.text = text + "\n" + getString(R.string.ex_progress_keep_open)
            databaseProgress.visibility = android.view.View.VISIBLE
            databaseProgress.isIndeterminate = percent == null
            if (percent != null) databaseProgress.progress = percent
        }
    }

    private fun hideProgress() {
        progressShownKey = null
        if (::databaseProgress.isInitialized) databaseProgress.visibility = android.view.View.GONE
    }
    private val executor = Executors.newSingleThreadExecutor()
    private val operationHandler = Handler(Looper.getMainLooper())
    private var pendingWindow: ExportWindow? = null
    private var pendingQuiescenceToken: Any? = null
    private var recorderActionToRestart = CirqaContinuousRecordingService.ACTION_START

    private val createDatabaseBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) {
            databaseFeedback.text = getString(R.string.ex_backup_cancelled)
        } else {
            databaseFeedback.text = getString(R.string.ex_backup_running)
            executor.execute {
                try {
                    val output = contentResolver.openOutputStream(uri)
                        ?: error("Backup-Ziel kann nicht geöffnet werden")
                    val report = output.use { DatabaseBackup.write(this, it, progressSink()) }
                    val invalidEdits = ActivityEditStore.invalidEntries(this)
                    runOnUiThread {
                        hideProgress()
                        databaseFeedback.text = getString(R.string.ex_backup_done, report.events, report.legacyReadings, report.fitSources, report.fitProvenance, report.canonicalReadings, report.canonicalFitSources, report.canonicalFitProvenance, report.canonicalDeviceMetadata, report.rawDeviceMetadata, report.sportModelBytes, report.avatarBytes) +
                            if (invalidEdits.isNotEmpty()) "\n" + getString(R.string.ex_backup_edits_invalid_warning,
                                invalidEdits.size, invalidEdits.describeInvalidEdits()) else ""
                    }
                } catch (e: Exception) {
                    // The picker already created the target file: never leave a 0-byte "backup" behind.
                    val removed = runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
                    val reason = when (e) {
                        is AppSettingsBackup.ExportException -> getString(when (e.failure) {
                            AppSettingsBackup.ExportFailure.UNSUPPORTED_VALUE -> R.string.ex_settings_backup_unsupported
                            AppSettingsBackup.ExportFailure.INVALID_VALUE -> R.string.ex_settings_backup_invalid
                            AppSettingsBackup.ExportFailure.LIMIT_EXCEEDED -> R.string.ex_settings_backup_limit
                        })
                        else -> BackupFailure.reason(e)
                    }
                    // Expose technical identifiers for P0 diagnosis, never stored preference values.
                    val diagnostic = (e as? AppSettingsBackup.ExportException)?.diagnostic()
                        ?: if (e is android.database.sqlite.SQLiteDatabaseLockedException ||
                            e is android.database.sqlite.SQLiteTableLockedException) BackupBusyDiagnostics.now() else ""
                    val detailedReason = if (diagnostic.isEmpty()) reason else "$reason ($diagnostic)"
                    val blockedEdits = if (e is AppSettingsBackup.ExportException &&
                        e.store == ActivityKeys.STORE_ACTIVITY_EDITS) ActivityEditStore.invalidEntries(this) else emptyList()
                    runOnUiThread {
                        hideProgress()
                        databaseFeedback.text = getString(if (removed) R.string.ex_backup_failed_removed else R.string.ex_backup_failed) +
                            "\n" + getString(R.string.ex_backup_reason, detailedReason)
                        if (blockedEdits.isNotEmpty() && !isFinishing && !isDestroyed) {
                            promptRepairInvalidEdits(blockedEdits)
                        }
                    }
                } catch (e: OutOfMemoryError) {
                    try {
                        android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
                    } catch (_: Exception) {
                        // Preserve the export failure; cleanup is best effort.
                    }
                    runOnUiThread { hideProgress(); databaseFeedback.text = getString(R.string.ex_backup_failed) + "\n" + getString(R.string.ex_backup_reason, "OutOfMemoryError") }
                }
            }
        }
    }

    private val chooseDailyBackupFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            DailyBackupPreferences.saveTreeUri(this, uri)
            DailyBackupScheduler.refresh(this, replacePending = true)
            renderDailyBackup()
        } catch (_: SecurityException) {
            DailyBackupPreferences.recordError(this, "permission")
            renderDailyBackup()
        }
    }

    private fun promptRepairInvalidEdits(entries: List<ActivityEditInvalidEntry>) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ex_backup_edits_repair_title)
            .setMessage(getString(R.string.ex_backup_edits_repair_msg, entries.size, entries.describeInvalidEdits()))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.ex_backup_edits_repair_confirm) { _, _ ->
                executor.execute {
                    val report = ActivityEditStore.quarantineInvalid(this)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        databaseFeedback.text = if (report.failed) getString(R.string.ex_backup_edits_repair_failed)
                        else getString(R.string.ex_backup_edits_repair_done, report.quarantined.size, report.quarantined.describeInvalidEdits())
                    }
                }
            }
            .show()
    }

    private val restoreDatabaseBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            databaseFeedback.text = getString(R.string.ex_backup_checking)
            executor.execute {
                try {
                    val input = contentResolver.openInputStream(uri)
                        ?: error("Backup-Datei kann nicht geöffnet werden")
                    val plan = input.use { DatabaseBackup.prepareRestore(this, it, progressSink()) }
                    runOnUiThread {
                        hideProgress()
                        if (isFinishing || isDestroyed) plan.close() else confirmRestore(plan)
                    }
                } catch (e: Exception) {
                    val reason = BackupFailure.reason(e)
                    runOnUiThread { hideProgress(); databaseFeedback.text = getString(R.string.ex_backup_invalid) + "\n" + getString(R.string.ex_backup_reason, reason) }
                }
            }
        }
    }

    /** #328: raw FIT originals as a ZIP, only after a warning and into a location the user picks. */
    private val createFitOriginals = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) {
            databaseFeedback.text = getString(R.string.ex_fit_cancelled)
        } else {
            databaseFeedback.text = getString(R.string.ex_fit_running)
            executor.execute {
                try {
                    val output = contentResolver.openOutputStream(uri) ?: error("Ziel kann nicht geöffnet werden")
                    val expectedSources = readFitSourceShasOrNull(DatabaseFitSourceShaReadPort(this))
                    val result = output.use {
                        FitOriginalsArchive.write(java.io.File(filesDir, "verified_fit"), it, expectedSources)
                    }
                    runOnUiThread {
                        databaseFeedback.text = getString(R.string.ex_fit_done, result.files) +
                            (if (result.skipped > 0) getString(R.string.ex_fit_skipped, result.skipped) else "") +
                            (when {
                                result.missingSources == null -> getString(R.string.ex_fit_completeness_unknown)
                                result.missingSources > 0 -> getString(R.string.ex_fit_missing, result.missingSources)
                                else -> ""
                            }) +
                            getString(R.string.ex_zip_unencrypted)
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        databaseFeedback.text = getString(R.string.ex_export_failed)
                    }
                }
            }
        }
    }

    /** Explicit user-selected export of opaque, verified raw CIRQA originals. */
    private val createVerifiedRawOriginals = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) {
            databaseFeedback.text = getString(R.string.ex_raw_cancelled)
        } else {
            databaseFeedback.text = getString(R.string.ex_raw_running)
            executor.execute {
                try {
                    val output = contentResolver.openOutputStream(uri) ?: error("Ziel kann nicht geöffnet werden")
                    val result = output.use {
                        CirqaVerifiedRawArchive.write(java.io.File(filesDir, "verified_raw"), it)
                    }
                    runOnUiThread {
                        databaseFeedback.text = getString(R.string.ex_raw_done, result.files, result.bytes) +
                            (if (result.skipped > 0) getString(R.string.ex_raw_skipped, result.skipped) else "") +
                            getString(R.string.ex_raw_tail)
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        databaseFeedback.text = getString(R.string.ex_export_failed)
                    }
                }
            }
        }
    }

    private val createDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val window = pendingWindow
        pendingWindow = null
        if (uri == null || window == null) {
            feedback.text = getString(R.string.ex_csv_cancelled)
        } else {
            feedback.text = getString(R.string.ex_csv_running)
            executor.execute {
                try {
                    val stream = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Datei kann nicht geöffnet werden")
                    val result = stream.use { DatabaseUnifiedExportReadPort(applicationContext).write(it, window) }
                    runOnUiThread {
                        feedback.text = getString(R.string.ex_csv_done, result.recordsWritten) +
                            (if (result.unreadableRows > 0) getString(R.string.ex_csv_unreadable, result.unreadableRows) else "")
                    }
                } catch (error: Throwable) {
                    // Includes OutOfMemoryError: report instead of killing the app with a half-written file.
                    runOnUiThread {
                        // Name the cause like the activity list does (#999); a bare "failed" was undiagnosable on the S10.
                        feedback.text = getString(R.string.ex_csv_failed) + "\n" + de.pulselibre.activities.ActivitiesView.loadErrorSummary(error)
                    }
                }
            }
        }
    }

    // Stored position tracks are exported only on explicit user request (#788/#812, edited selection #1419/B3).
    private var selectedTrackId: Long? = null
    private var selectedTrackEdited = false
    private var selectedTrackActivityKey: String? = null
    private var selectedTrackOriginalLabeled = false
    private var trackPickerDialog: AlertDialog? = null
    private var trackPickerLoading = false
    private var trackPickerGeneration = 0
    private var trackPickerButton: View? = null
    private var trackPickerStatus: TextView? = null
    private val createPositionTrack = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/geo+json")
    ) { uri -> uri?.let { writePositionTrack(it) } }

    private fun loadPositionTrackCatalog(): List<ActivityTrackExport.Item> {
        trackCatalogLoaderForTest?.let { loader ->
            return loader(this).map { (session, count) ->
                ActivityTrackExport.Item(session, emptyList(), edited = false, activityKey = null,
                    showOriginalLabel = false, displayCount = count)
            }
        }
        return ActivityTrackExport.catalog(this)
    }

    private fun showTrackPickerMessage(text: String) {
        trackPickerStatus?.apply {
            this.text = text
            visibility = View.VISIBLE
        }
    }

    private fun clearTrackPickerMessage() {
        trackPickerStatus?.apply {
            text = ""
            visibility = View.GONE
        }
    }

    private fun pickPositionTrack() {
        if (isFinishing || isDestroyed || trackPickerLoading) return
        trackPickerLoading = true
        val generation = ++trackPickerGeneration
        val button = trackPickerButton
        button?.isEnabled = false
        clearTrackPickerMessage()
        executor.execute {
            val loaded = runCatching { loadPositionTrackCatalog() }
            runOnUiThread {
                if (generation != trackPickerGeneration || isFinishing || isDestroyed) return@runOnUiThread
                trackPickerLoading = false
                button?.isEnabled = true
                val tracks = loaded.getOrElse {
                    // A failed load must never be presented as a genuinely empty track list.
                    showTrackPickerMessage(getString(R.string.pos_export_load_failed))
                    return@runOnUiThread
                }
                if (tracks.isEmpty()) {
                    showTrackPickerMessage(getString(R.string.pos_export_none))
                    return@runOnUiThread
                }
                clearTrackPickerMessage()
                val zone = ZoneId.systemDefault()
                val labels = tracks.map { ActivityTrackExport.label(this, it, zone) }.toTypedArray()
                val dialog = AlertDialog.Builder(this).setTitle(R.string.pos_export)
                    .setItems(labels) { _, which ->
                        val item = tracks[which]
                        val session = item.session
                        selectedTrackId = session.id
                        selectedTrackEdited = item.edited
                        selectedTrackActivityKey = item.activityKey
                        selectedTrackOriginalLabeled = item.showOriginalLabel
                        val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmm")
                            .withZone(zone).format(Instant.ofEpochMilli(session.startMs))
                        val suffix = when {
                            item.edited -> "_bearbeitet"
                            item.showOriginalLabel -> "_original"
                            else -> ""
                        }
                        if (!isFinishing && !isDestroyed) createPositionTrack.launch("pulselibre_spur_${stamp}${suffix}.geojson")
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .create()
                trackPickerDialog = dialog
                dialog.setOnDismissListener { if (trackPickerDialog === dialog) trackPickerDialog = null }
                dialog.show()
            }
        }
    }

    private fun writePositionTrack(uri: android.net.Uri) {
        val id = selectedTrackId ?: return
        val selection = ActivityTrackExport.Selection(
            trackId = id,
            edited = selectedTrackEdited,
            activityKey = selectedTrackActivityKey,
            originalLabeled = selectedTrackOriginalLabeled,
        )
        executor.execute {
            val resolved = try {
                val target = ActivityTrackExport.resolve(this, selection)
                if (target == null) null else {
                    val health = de.pulselibre.positiontracking.PositionTrackHealthReader(this).read(target.session)
                    val json = de.pulselibre.positiontracking.PositionGeoJson.export(
                        target.session, target.points, health,
                        edited = target.edited,
                        originalStartMs = target.originalStartMs,
                        originalEndMs = target.originalEndMs,
                    )
                    val written = contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } != null
                    if (written) target else null
                }
            } catch (_: Exception) { null }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val message = when {
                        resolved == null -> R.string.pos_export_failed
                        resolved.originalLabeled -> R.string.pos_export_original_done
                        resolved.edited -> R.string.pos_export_edited_done
                        else -> R.string.pos_export_done
                    }
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PendingRestoreRecovery.isRunning || PendingRestoreRecovery.failed != null) { finish(); return }
        restoreSelection(savedInstanceState)
        val palette = AppPalette.of(this)
        val violet = palette.accent
        val ink = palette.ink
        val muted = palette.muted
        fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        fun rounded(color: Int, radius: Int = 18) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
        fun label(value: String, size: Float, color: Int = ink, bold: Boolean = false) =
            TextView(this).apply {
                text = value
                textSize = size
                setTextColor(color)
                includeFontPadding = false
                if (bold) setTypeface(null, Typeface.BOLD)
            }
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
            fitsSystemWindows = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.header, palette.headerEnd)
            )
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(label("‹", 32f, Color.WHITE), LinearLayout.LayoutParams(dp(48), dp(48)).apply { // 48 dp touch target
            rightMargin = dp(0) // the wider target takes the former margin, the title keeps its position
        })
        headerRow.getChildAt(0).apply {
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.ex_back)
            setOnClickListener { finish() }
        }
        headerRow.addView(label(getString(R.string.ex_title), DesignTokens.TAB_TITLE_SP, Color.WHITE, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        headerRow.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_humerus_settings)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.ex_icon_cd)
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        header.addView(headerRow)
        header.addView(label(getString(R.string.ex_subtitle), 12f, Color.WHITE))
        screen.addView(header)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(16))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        screen.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            FoldTiles.style(this@ExportActivity, this, FoldTiles.Level.GROUP)
        }
        root.addView(panel)
        panel.addView(label(getString(R.string.ex_period), DesignTokens.GROUP_TITLE_SP, ink, true),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        fun dateField(): TextView = label("", 14f, violet, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(palette.tinted, 12)
            isClickable = true
            isFocusable = true
        }
        fromButton = dateField().apply {
            setOnClickListener { pickDate(from) { from = it; updateLabels() } }
        }
        throughButton = dateField().apply {
            setOnClickListener { pickDate(through) { through = it; updateLabels() } }
        }
        fromTimeButton = dateField().apply {
            setOnClickListener { pickTime(fromTime) { fromTime = it; updateLabels() } }
        }
        throughTimeButton = dateField().apply {
            setOnClickListener { pickTime(throughTime) { throughTime = it; updateLabels() } }
        }
        fun intervalRow(title: String, date: TextView, time: TextView): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(label(title, 13f, muted, true),
                LinearLayout.LayoutParams(dp(42), -2))
            row.addView(date, LinearLayout.LayoutParams(0, -2, 1.6f).apply {
                rightMargin = dp(8)
            })
            row.addView(time, LinearLayout.LayoutParams(0, -2, 1f))
            return row
        }
        panel.addView(intervalRow(getString(R.string.ex_from), fromButton, fromTimeButton),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        panel.addView(intervalRow(getString(R.string.ex_to), throughButton, throughTimeButton))
        feedback = label(getString(R.string.ex_zone, zone.id), 11f, muted)
        panel.addView(feedback, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(10)
            bottomMargin = dp(14)
        })
        val exportButton = label(getString(R.string.ex_csv_button), 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(54)
            background = rounded(palette.primary, 14)
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.ex_csv_cd)
            setOnClickListener {
                try {
                    val start = from.atTime(fromTime).atZone(zone).toInstant().toEpochMilli()
                    val end = through.atTime(throughTime).atZone(zone).toInstant().toEpochMilli() + 60_000L
                    require(end > start) { "Das Ende muss nach dem Beginn liegen" }
                    pendingWindow = ExportWindow(start, end)
                    createDocument.launch("pulselibre_${from}_${fromTime.toString().replace(':', '-')}_bis_${through}_${throughTime.toString().replace(':', '-')}.csv")
                } catch (_: IllegalArgumentException) {
                    feedback.text = getString(R.string.ex_invalid_period)
                }
            }
        }
        panel.addView(exportButton)
        panel.addView(label(getString(R.string.ex_local_only), 12f, muted).apply {
            setCompoundDrawablesRelative(PlIcon.drawable(this@ExportActivity, PlIcon.STORAGE, 16, muted), null, null, null)
            compoundDrawablePadding = (8 * resources.displayMetrics.density).toInt()
        },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        // Position track export: same card/table styling as period and local database.
        val trackPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            FoldTiles.style(this@ExportActivity, this, FoldTiles.Level.GROUP)
            tag = "position_track_export_panel"
        }
        root.addView(trackPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        trackPanel.addView(label(getString(R.string.pos_heading), DesignTokens.GROUP_TITLE_SP, ink, true))
        trackPanel.addView(label(getString(R.string.dev_data_track_info), 12f, muted),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })
        val trackExportAction = label(getString(R.string.pos_export), 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(52)
            background = rounded(palette.primary, 14)
            isClickable = true
            isFocusable = true
            tag = "data_track_export"
            setOnClickListener { pickPositionTrack() }
        }
        trackPickerButton = trackExportAction
        trackPanel.addView(trackExportAction)
        val trackPickerStatusView = label("", 12f, muted).apply {
            visibility = View.GONE
            tag = "track_picker_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        trackPickerStatus = trackPickerStatusView
        trackPanel.addView(trackPickerStatusView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        trackPanel.addView(label(getString(R.string.pos_export_edited_note), 12f, muted).apply {
            tag = "track_picker_note"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val dataPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            FoldTiles.style(this@ExportActivity, this, FoldTiles.Level.GROUP)
        }
        root.addView(dataPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        dataPanel.addView(label(getString(R.string.ex_db_title), DesignTokens.GROUP_TITLE_SP, ink, true))
        dataPanel.addView(label(
            getString(R.string.ex_db_note), 12f, muted
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })
        fun databaseAction(title: String, description: String, background: Int, action: () -> Unit) =
            // #1032: white text on the light accent violet had too little contrast; pick dark text on light backgrounds
            label(title, 15f, if (androidx.core.graphics.ColorUtils.calculateLuminance(background) > 0.4) 0xFF1B1430.toInt() else Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(52)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                this.background = rounded(background, 14)
                isClickable = true
                isFocusable = true
                contentDescription = description
                setOnClickListener { action() }
            }
        dataPanel.addView(databaseAction(
            getString(R.string.ex_btn_backup), getString(R.string.ex_btn_backup_cd), palette.primary
        ) {
            createDatabaseBackup.launch("pulselibre_backup_${LocalDate.now()}.zip")
        })
        dataPanel.addView(label(getString(R.string.ex_daily_title), DesignTokens.GROUP_TITLE_SP, ink, true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18); bottomMargin = dp(4) })
        dailyBackupToggle = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = getString(R.string.ex_daily_enabled)
            textSize = 14f
            setTextColor(ink)
            minHeight = dp(52)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnCheckedChangeListener { _, enabled ->
                if (suppressDailyToggle) return@setOnCheckedChangeListener
                val current = DailyBackupPreferences.read(this@ExportActivity)
                if (enabled && (current.treeUri == null ||
                        !DailyBackupPreferences.hasPersistedWritePermission(this@ExportActivity, current.treeUri))) {
                    suppressDailyToggle = true
                    isChecked = false
                    suppressDailyToggle = false
                    DailyBackupPreferences.recordError(this@ExportActivity,
                        if (current.treeUri == null) "folder" else "permission")
                    renderDailyBackup()
                    chooseDailyBackupFolder.launch(null)
                    return@setOnCheckedChangeListener
                }
                DailyBackupPreferences.saveSettings(this@ExportActivity, current.settings.copy(enabled = enabled))
                DailyBackupScheduler.refresh(this@ExportActivity, replacePending = true)
                renderDailyBackup()
            }
        }
        dataPanel.addView(dailyBackupToggle)
        dailyBackupFolderButton = databaseAction("", getString(R.string.ex_daily_folder), palette.accent) {
            chooseDailyBackupFolder.launch(null)
        }
        dataPanel.addView(dailyBackupFolderButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dailyBackupTimeButton = databaseAction("", getString(R.string.ex_daily_time), palette.accent) {
            val current = DailyBackupPreferences.read(this@ExportActivity).settings
            TimePickerDialog(this@ExportActivity, { _, hour, minute ->
                val latest = DailyBackupPreferences.read(this@ExportActivity).settings
                DailyBackupPreferences.saveSettings(this@ExportActivity, latest.copy(hour = hour, minute = minute))
                DailyBackupScheduler.refresh(this@ExportActivity, replacePending = true)
                renderDailyBackup()
            }, current.hour, current.minute, true).show()
        }
        dataPanel.addView(dailyBackupTimeButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dailyBackupModeButton = databaseAction("", getString(R.string.ex_daily_mode), palette.accent) {
            val modes = arrayOf(getString(R.string.ex_daily_mode_overwrite), getString(R.string.ex_daily_mode_continuous))
            AlertDialog.Builder(this@ExportActivity).setTitle(R.string.ex_daily_mode)
                .setItems(modes) { _, which ->
                    val latest = DailyBackupPreferences.read(this@ExportActivity).settings
                    val mode = if (which == 0) DailyBackupPolicy.Mode.OVERWRITE else DailyBackupPolicy.Mode.CONTINUOUS
                    DailyBackupPreferences.saveSettings(this@ExportActivity, latest.copy(mode = mode))
                    DailyBackupScheduler.refresh(this@ExportActivity, replacePending = true)
                    renderDailyBackup()
                }.setNegativeButton(R.string.action_cancel, null).show()
        }
        dataPanel.addView(dailyBackupModeButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dailyBackupKeepButton = databaseAction("", getString(R.string.ex_daily_keep), palette.accent) {
            val input = EditText(this@ExportActivity).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(DailyBackupPreferences.read(this@ExportActivity).settings.keepCount.toString())
                selectAll()
            }
            AlertDialog.Builder(this@ExportActivity).setTitle(R.string.ex_daily_keep)
                .setView(input).setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val count = input.text.toString().toIntOrNull()
                    if (count == null || count !in DailyBackupPolicy.MIN_KEEP_COUNT..DailyBackupPolicy.MAX_KEEP_COUNT) {
                        android.widget.Toast.makeText(this@ExportActivity, R.string.ex_daily_keep_invalid,
                            android.widget.Toast.LENGTH_LONG).show()
                    } else {
                        val latest = DailyBackupPreferences.read(this@ExportActivity).settings
                        DailyBackupPreferences.saveSettings(this@ExportActivity, latest.copy(keepCount = count))
                        DailyBackupScheduler.refresh(this@ExportActivity, replacePending = true)
                        renderDailyBackup()
                    }
                }.show()
        }
        dataPanel.addView(dailyBackupKeepButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dailyBackupRunButton = databaseAction("", getString(R.string.ex_daily_run_now), palette.primary) {
            runCatching { DailyBackupScheduler.enqueueManual(this@ExportActivity) }
                .onFailure { DailyBackupPreferences.recordError(this@ExportActivity, "folder") }
            renderDailyBackup()
        }
        dataPanel.addView(dailyBackupRunButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dailyBackupStatus = label("", 12f, muted).apply {
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        dataPanel.addView(dailyBackupStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dataPanel.addView(label(getString(R.string.ex_daily_note), 12f, muted),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(8) })
        renderDailyBackup()
        val workManager = androidx.work.WorkManager.getInstance(this)
        workManager
            .getWorkInfosForUniqueWorkLiveData(DailyBackupScheduler.SCHEDULED_WORK)
            .observe(this) { renderDailyBackup() }
        workManager
            .getWorkInfosForUniqueWorkLiveData(DailyBackupScheduler.MANUAL_WORK)
            .observe(this) { infos ->
                manualBackupWorkActive = infos.any { it.state == androidx.work.WorkInfo.State.RUNNING ||
                    it.state == androidx.work.WorkInfo.State.ENQUEUED }
                renderDailyBackup()
            }
        dataPanel.addView(databaseAction(
            getString(R.string.ex_btn_fit), getString(R.string.ex_btn_fit_cd), palette.accent
        ) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.ex_fit_confirm_title))
                .setMessage(getString(R.string.ex_fit_confirm_msg))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.ex_export_btn)) { _, _ ->
                    createFitOriginals.launch("pulselibre_fit_originale_${LocalDate.now()}.zip")
                }
                .show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dataPanel.addView(databaseAction(
            getString(R.string.ex_btn_raw),
            getString(R.string.ex_btn_raw_cd),
            palette.accent
        ) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.ex_raw_confirm_title))
                .setMessage(
                    getString(R.string.ex_raw_confirm_msg)
                )
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.ex_export_btn)) { _, _ ->
                    createVerifiedRawOriginals.launch("pulselibre_rohdateien_${LocalDate.now()}.zip")
                }
                .show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dataPanel.addView(databaseAction(
            getString(R.string.ex_btn_restore), getString(R.string.ex_btn_restore_cd), palette.accent
        ) {
            restoreDatabaseBackup.launch(arrayOf("application/zip", "application/octet-stream"))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dataPanel.addView(databaseAction(
            getString(R.string.ex_btn_reset), getString(R.string.ex_btn_reset_cd), Color.rgb(170, 52, 65)
        ) { confirmReset() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        databaseFeedback = label(restoredFeedback?.toString() ?: getString(R.string.ex_prefs_kept), 12f, muted)
        databaseProgress = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = android.view.View.GONE; tag = "database_progress"
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO // the text below says the same
        }
        dataPanel.addView(databaseProgress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(12) })
        dataPanel.addView(databaseFeedback, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        // Screen readers hear each step as it changes.
        databaseFeedback.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        updateLabels()
        screen.addView(MainNavigationView(this, MainActivity::class.java, 4))
        setContentView(screen)
    }

    override fun onResume() {
        super.onResume()
        if (::dailyBackupStatus.isInitialized) renderDailyBackup()
    }

    private fun renderDailyBackup() {
        if (!::dailyBackupStatus.isInitialized) return
        val state = DailyBackupPreferences.read(this)
        suppressDailyToggle = true
        dailyBackupToggle.isChecked = state.settings.enabled
        suppressDailyToggle = false
        val tree = state.treeUri
        val permission = tree != null && DailyBackupPreferences.hasPersistedWritePermission(this, tree)
        val folderName = tree?.let { DailyBackupFiles.displayName(this, it) ?: it.lastPathSegment }
            ?: getString(R.string.ex_daily_choose_folder)
        dailyBackupFolderButton.text = "${getString(R.string.ex_daily_folder)}: $folderName"
        dailyBackupFolderButton.contentDescription = dailyBackupFolderButton.text
        val time = state.settings.localTime.format(DateTimeFormatter.ofPattern("HH:mm"))
        dailyBackupTimeButton.text = "${getString(R.string.ex_daily_time)}: $time"
        dailyBackupModeButton.text = "${getString(R.string.ex_daily_mode)}: " + getString(
            if (state.settings.mode == DailyBackupPolicy.Mode.OVERWRITE)
                R.string.ex_daily_mode_overwrite else R.string.ex_daily_mode_continuous)
        dailyBackupKeepButton.visibility = if (state.settings.mode == DailyBackupPolicy.Mode.CONTINUOUS)
            android.view.View.VISIBLE else android.view.View.GONE
        dailyBackupKeepButton.text = "${getString(R.string.ex_daily_keep)}: ${state.settings.keepCount}"
        dailyBackupRunButton.text = getString(R.string.ex_daily_run_now)
        dailyBackupRunButton.isEnabled = permission && !manualBackupWorkActive
        val lines = mutableListOf<String>()
        if (manualBackupWorkActive) lines += getString(R.string.ex_daily_status_running)
        state.lastErrorCode?.let { code ->
            val resource = when (code) {
                "permission" -> R.string.ex_daily_error_permission
                "folder" -> R.string.ex_daily_error_folder
                "storage" -> R.string.ex_daily_error_storage
                "validation" -> R.string.ex_daily_error_validation
                "busy" -> R.string.ex_daily_error_busy
                else -> R.string.ex_daily_error_unknown
            }
            lines += getString(resource)
            state.lastErrorDetail?.let { detail ->
                val at = state.lastErrorAtMs?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
                lines += if (at == null) "[$detail]" else "[$at · $detail]"
            }
        }
        state.lastSuccessMs?.let {
            lines += getString(R.string.ex_daily_status_success,
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
        }
        if (state.lastSuccessMs == null && state.lastErrorCode == null) {
            lines += getString(R.string.ex_daily_status_never)
        }
        // #1032: no "next run" while the daily backup is off, and never a time that already lies in the past
        state.nextRunMs?.takeIf { state.settings.enabled && it > System.currentTimeMillis() }?.let {
            lines += getString(R.string.ex_daily_status_next,
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
        }
        dailyBackupStatus.text = lines.joinToString("\n")
    }

    private fun confirmRestore(plan: PreparedDatabaseRestore) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ex_restore_title))
            .setMessage(
                getString(R.string.ex_restore_msg, plan.createdAt, plan.events, plan.legacyReadings, plan.syncCursors, plan.fitSources, plan.fitProvenance,
                    plan.canonicalReadings, plan.canonicalFitSources, plan.canonicalFitProvenance, plan.canonicalDeviceMetadata, plan.rawDeviceMetadata,
                    if (plan.containsSettings || plan.containsAvatar) getString(R.string.ex_restore_settings_replaced, plan.appSettings,
                        when {
                            !plan.containsSportModel -> getString(R.string.ex_restore_model_kept)
                            plan.sportModelBytes == 0L -> getString(R.string.ex_restore_model_clear)
                            else -> getString(R.string.ex_restore_model_replace, plan.sportModelBytes)
                        }) + " " + when {
                            !plan.containsAvatar -> getString(R.string.ex_restore_avatar_kept)
                            plan.avatarBytes == 0L -> getString(R.string.ex_restore_avatar_clear)
                            else -> getString(R.string.ex_restore_avatar_replace, plan.avatarBytes)
                        }
                    else getString(R.string.ex_restore_settings_kept)) +
                    (if (plan.invalidActivityEdits.isNotEmpty()) "\n\n" + getString(R.string.ex_restore_confirm_invalid_edits,
                        plan.invalidActivityEdits.size, plan.invalidActivityEdits.describeInvalidEdits()) else "") +
                    "\n\n" + getString(R.string.ex_restore_originals_note)
            )
            .setNegativeButton(getString(R.string.action_cancel)) { _, _ ->
                plan.close()
                databaseFeedback.text = getString(R.string.ex_restore_cancelled)
            }
            // owner 29.11.2026: a third dialog button fell below the screen edge (long message) – the choice is a list now
            .setPositiveButton(getString(if (plan.containsSettings || plan.containsAvatar) R.string.ex_restore_choose else R.string.ex_replace)) { _, _ ->
                if (!plan.containsSettings && !plan.containsAvatar) {
                    stopRecorderThen(onCancel = { plan.close() }) { stopped, token -> runRestore(plan, includeData = true, restartRecorder = stopped, quiescenceToken = token) }
                    return@setPositiveButton
                }
                if (!plan.containsSettings) {
                    runRestore(plan, includeData = false, includeSettings = true)
                    return@setPositiveButton
                }
                AlertDialog.Builder(this@ExportActivity)
                    .setTitle(R.string.ex_restore_choose)
                    .setItems(arrayOf(getString(R.string.ex_restore_all), getString(R.string.ex_restore_settings_only), getString(R.string.ex_restore_data_only))) { _, which ->
                        when (which) {
                            0 -> stopRecorderThen(onCancel = { plan.close() }) { stopped, token -> runRestore(plan, includeData = true, restartRecorder = stopped, quiescenceToken = token) }
                            1 -> runRestore(plan, includeData = false) // databases untouched: the recorder may keep running
                            else -> stopRecorderThen(onCancel = { plan.close() }) { stopped, token ->
                                runRestore(plan, includeData = true, restartRecorder = stopped, includeSettings = false, quiescenceToken = token) }
                        }
                    }
                    .setNegativeButton(R.string.action_cancel) { _, _ -> plan.close(); databaseFeedback.text = getString(R.string.ex_restore_cancelled) }
                    .setOnCancelListener { plan.close(); databaseFeedback.text = getString(R.string.ex_restore_cancelled) }
                    .show()
            }
            .setOnCancelListener {
                plan.close()
                databaseFeedback.text = getString(R.string.ex_restore_cancelled)
            }
            .show()
    }

    private fun runRestore(
        plan: PreparedDatabaseRestore,
        includeData: Boolean,
        restartRecorder: Boolean = false,
        includeSettings: Boolean = true,
        quiescenceToken: Any? = null
    ) {
        // Replacing the databases while a BLE session (e.g. a history download) still writes would mix both states.
        val gate = Any()
        if (includeData && !CirqaBleSessionGate.acquire(
                gate, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.DATABASE_MAINTENANCE,
            )) {
            databaseFeedback.text = getString(R.string.ex_ble_busy)
            if (quiescenceToken != null) RestoreQuiescenceGate.release(quiescenceToken)
            plan.close()
            if (restartRecorder) restartRecorder()
            return
        }
        databaseFeedback.text = getString(if (includeData) R.string.ex_restore_running else R.string.ex_progress_settings)
        progressShownKey = null
        executor.execute {
            try {
                if (includeData) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            progressShownKey = "waiting-for-gps-drain"
                            databaseFeedback.text = getString(R.string.ex_progress_gps) + "\n" + getString(R.string.ex_progress_keep_open)
                            databaseProgress.visibility = android.view.View.VISIBLE
                            databaseProgress.isIndeterminate = true
                        }
                    }
                    check(stopGpsAndAwaitDrain()) { "GPS-Dienst hat Schreibvorgänge nicht rechtzeitig beendet" }
                    progressShownKey = "waiting-for-restore"
                    check(DashboardWorkerWatch.awaitMaintenanceIdle(60_000L)) {
                        "Wartungsarbeiten haben Schreibvorgänge nicht rechtzeitig beendet (${DashboardWorkerWatch.maintenanceStep()})"
                    }
                    check(RestoreQuiescenceGate.awaitWritersIdle(10_000L)) {
                        "Hintergrundschreiber haben Schreibvorgänge nicht rechtzeitig beendet"
                    }
                }
                val settingsRestored = (plan.containsSettings || plan.containsAvatar) && includeSettings
                val restoredInvalidEdits = if (settingsRestored) plan.invalidActivityEdits else emptyList()
                DatabaseBackup.restore(this, plan, progressSink(), includeData, includeSettings)
                if (settingsRestored) DailyBackupScheduler.refresh(this, replacePending = true)
                runOnUiThread {
                    hideProgress()
                    databaseFeedback.text = getString(if (includeData) R.string.ex_restore_done else R.string.ex_restore_settings_done) +
                        if (restoredInvalidEdits.isNotEmpty()) "\n" + getString(R.string.ex_restore_invalid_edits_warning,
                            restoredInvalidEdits.size, restoredInvalidEdits.describeInvalidEdits()) else ""
                    if (settingsRestored && !isFinishing && !isDestroyed) {
                        // Theme and language of the restored settings take effect now (activity is recreated).
                        AppAppearance.apply(AppAppearance.preference(this))
                        recreate()
                    }
                }
            } catch (e: Exception) {
                // #918: show the technical cause (exception type and message, never stored values), as the check phase does.
                val reason = BackupFailure.reason(e)
                runOnUiThread {
                    hideProgress()
                    databaseFeedback.text = getString(R.string.ex_restore_failed) + "\n" + getString(R.string.ex_backup_reason, reason)
                }
            } finally {
                plan.close()
                CirqaBleSessionGate.release(gate)
                if (quiescenceToken != null) RestoreQuiescenceGate.release(quiescenceToken)
                // FIT 26.11.: the previous recording state comes back after the restore, also when it failed.
                if (restartRecorder) runOnUiThread { restartRecorder() }
            }
        }
    }

    /** Starts the recording again that [stopRecorderThen] stopped; says so if Android refuses. */
    private fun restartRecorder() {
        val ok = try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, CirqaContinuousRecordingService::class.java).setAction(recorderActionToRestart))
            true
        } catch (_: Exception) { false }
        if (!isFinishing && !isDestroyed) databaseFeedback.append("\n" + getString(if (ok) R.string.ex_rec_restarted else R.string.ex_rec_restart_failed))
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ex_reset_title))
            .setMessage(
                getString(R.string.ex_reset_msg)
            )
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.ex_reset_delete)) { _, _ ->
                stopRecorderThen { stopped, token ->
                    // FIT 26.11.: a running history download writes originals; deleting them under it would lose bytes.
                    val gate = Any()
                    if (!CirqaBleSessionGate.acquire(
                            gate, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.DATABASE_MAINTENANCE,
                        )) {
                        databaseFeedback.text = getString(R.string.ex_ble_busy)
                        RestoreQuiescenceGate.release(token)
                        if (stopped) restartRecorder()
                        return@stopRecorderThen
                    }
                    databaseFeedback.text = getString(R.string.ex_reset_running)
                    executor.execute {
                        try {
                            check(stopGpsAndAwaitDrain()) { "GPS-Dienst hat Schreibvorgänge nicht rechtzeitig beendet" }
                            check(DashboardWorkerWatch.awaitMaintenanceIdle(60_000L)) {
                                "Wartungsarbeiten haben Schreibvorgänge nicht rechtzeitig beendet (${DashboardWorkerWatch.maintenanceStep()})"
                            }
                            check(RestoreQuiescenceGate.awaitWritersIdle(10_000L)) {
                                "Hintergrundschreiber haben Schreibvorgänge nicht rechtzeitig beendet"
                            }
                            val deleted = DatabaseBackup.reset(this)
                            runOnUiThread { databaseFeedback.text = getString(R.string.ex_reset_done, deleted) }
                        } catch (failure: OriginalFileDeletionException) {
                            val report = failure.report
                            runOnUiThread {
                                databaseFeedback.text = getString(
                                    R.string.ex_reset_partial, report.deletedFiles, report.failedFiles, report.failedDirectories
                                )
                            }
                        } catch (_: Exception) {
                            runOnUiThread { databaseFeedback.text = getString(R.string.ex_reset_failed) }
                        } finally {
                            CirqaBleSessionGate.release(gate)
                            RestoreQuiescenceGate.release(token)
                            if (stopped) runOnUiThread { restartRecorder() }
                        }
                    }
                }
            }
            .show()
    }

    /** Stop the explicit background recorder before a destructive database operation. */
    /**
     * Stops the recording before the databases are replaced and waits until it has really ended: the running flag is
     * cleared AND the service is gone (its last write finished). [action] learns whether it was stopped here, so the
     * caller can start it again afterwards (FIT 26.11.2026: restore the previous recording state, also on errors).
     */
    private fun stopRecorderThen(onCancel: () -> Unit = {}, action: (stopped: Boolean, token: Any) -> Unit) {
        val quiescenceToken = Any()
        if (!RestoreQuiescenceGate.acquire(quiescenceToken)) {
            databaseFeedback.text = getString(R.string.ex_restore_failed)
            onCancel()
            return
        }
        pendingQuiescenceToken = quiescenceToken
        val cancel = {
            RestoreQuiescenceGate.release(quiescenceToken)
            if (pendingQuiescenceToken === quiescenceToken) pendingQuiescenceToken = null
            onCancel()
        }
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        if (!RecorderStatus.isRunning(prefs) && !AutoStartRecording.isServiceAlive(this)) {
            pendingQuiescenceToken = null
            action(false, quiescenceToken)
            return
        }
        recorderActionToRestart = when {
            prefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false) -> CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH
            prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false) -> CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME
            else -> CirqaContinuousRecordingService.ACTION_START
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ex_rec_title))
            .setMessage(getString(R.string.ex_rec_msg))
            .setNegativeButton(getString(R.string.action_cancel)) { _, _ -> cancel() }
            .setPositiveButton(getString(R.string.ex_rec_stop)) { _, _ ->
                try {
                    startService(Intent(this, CirqaContinuousRecordingService::class.java)
                        .setAction(CirqaContinuousRecordingService.ACTION_STOP))
                } catch (_: Exception) {
                    databaseFeedback.text = getString(R.string.ex_rec_stop_failed)
                    cancel()
                    return@setPositiveButton
                }
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                val wait = object : Runnable {
                    override fun run() {
                        if (!RecorderStatus.isRunning(prefs) && !AutoStartRecording.isServiceAlive(this@ExportActivity)) {
                            pendingQuiescenceToken = null
                            action(true, quiescenceToken)
                        }
                        else if (SystemClock.elapsedRealtime() >= deadline) {
                            databaseFeedback.text = getString(R.string.ex_rec_still)
                            cancel()
                        } else operationHandler.postDelayed(this, 100L)
                    }
                }
                operationHandler.post(wait)
            }
            .setOnCancelListener { cancel() }
            .show()
    }

    /** Stops GPS and waits until its final point, session end, and database close have completed. */
    private fun stopGpsAndAwaitDrain(): Boolean {
        val serviceWasActive = !de.pulselibre.positiontracking.PositionTrackingService.quiescent
        if (serviceWasActive) {
            try {
                startService(Intent(this, de.pulselibre.positiontracking.PositionTrackingService::class.java)
                    .setAction(de.pulselibre.positiontracking.PositionTrackingService.ACTION_STOP))
            } catch (_: Exception) { return false }
        }
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (!de.pulselibre.positiontracking.PositionTrackingService.quiescent) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try { Thread.sleep(50L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("export_from", from.toString())
        outState.putString("export_through", through.toString())
        outState.putString("export_from_time", fromTime.toString())
        outState.putString("export_through_time", throughTime.toString())
        // The restore result must survive the recreate() that applies restored theme and language.
        if (::databaseFeedback.isInitialized) outState.putCharSequence("export_feedback", databaseFeedback.text)
        pendingWindow?.let {
            outState.putLong("export_pending_start", it.startInclusiveEpochMillis)
            outState.putLong("export_pending_end", it.endExclusiveEpochMillis)
        }
        selectedTrackId?.let {
            outState.putLong("export_selected_track_id", it)
            outState.putBoolean("export_selected_track_edited", selectedTrackEdited)
            outState.putString("export_selected_track_activity_key", selectedTrackActivityKey)
            outState.putBoolean("export_selected_track_original_labeled", selectedTrackOriginalLabeled)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        trackPickerGeneration++
        trackPickerLoading = false
        trackPickerDialog?.dismiss()
        trackPickerDialog = null
        trackPickerButton = null
        trackPickerStatus = null
        operationHandler.removeCallbacksAndMessages(null)
        pendingQuiescenceToken?.let { RestoreQuiescenceGate.release(it) }
        pendingQuiescenceToken = null
        executor.shutdown()
        super.onDestroy()
    }

    private fun restoreSelection(state: Bundle?) {
        if (state == null) return
        restoredFeedback = state.getCharSequence("export_feedback")
        from = state.getString("export_from")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: from
        through = state.getString("export_through")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: through
        fromTime = state.getString("export_from_time")?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: fromTime
        throughTime = state.getString("export_through_time")?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: throughTime
        if (state.containsKey("export_pending_start") && state.containsKey("export_pending_end")) {
            val start = state.getLong("export_pending_start")
            val end = state.getLong("export_pending_end")
            pendingWindow = ExportWindow(start, end).takeIf { end > start }
        }
        if (state.containsKey("export_selected_track_id")) {
            val id = state.getLong("export_selected_track_id")
            selectedTrackId = id.takeIf { it > 0L }
            selectedTrackEdited = selectedTrackId != null && state.getBoolean("export_selected_track_edited", false)
            selectedTrackActivityKey = if (selectedTrackEdited) state.getString("export_selected_track_activity_key") else null
            selectedTrackOriginalLabeled = selectedTrackId != null &&
                state.getBoolean("export_selected_track_original_labeled", false)
        } else {
            selectedTrackEdited = false
            selectedTrackActivityKey = null
            selectedTrackOriginalLabeled = false
        }
    }

    private fun updateLabels() {
        // #1032: dates in the user's locale format, not ISO (2026-11-06)
        val dateFormat = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .withLocale(resources.configuration.locales[0])
        fromButton.text = dateFormat.format(from)
        throughButton.text = dateFormat.format(through)
        fromTimeButton.text = fromTime.toString()
        throughTimeButton.text = throughTime.toString()
    }

    private fun pickTime(current: LocalTime, onSelected: (LocalTime) -> Unit) {
        TimePickerDialog(this, { _, hour, minute ->
            onSelected(LocalTime.of(hour, minute))
        }, current.hour, current.minute, true).show()
    }

    private fun pickDate(current: LocalDate, onSelected: (LocalDate) -> Unit) {
        DatePickerDialog(this, { _, year, month, day ->
            onSelected(LocalDate.of(year, month + 1, day))
        }, current.year, current.monthValue - 1, current.dayOfMonth).show()
    }


    companion object {
        /** Test-only loader injection for deterministic thread/lifecycle checks of the off-main track picker. */
        @Volatile internal var trackCatalogLoaderForTest: ((Context) -> List<Pair<de.pulselibre.positiontracking.PositionSession, Int>>)? = null
    }
}
