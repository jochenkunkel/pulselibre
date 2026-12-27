package de.pulselibre.ui.device

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import de.pulselibre.AppPalette
import de.pulselibre.PlIcon
import de.pulselibre.R
import de.pulselibre.RecorderStorageFault

/** Local recorder controls; service, permission, and confirmation decisions stay with the host. */
class CirqaRecorderControlsView(
    context: Context,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onStorageFaultAcknowledged: () -> Unit = {},
) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private val stateLabel = TextView(context).apply {
        tag = STATE_TAG
        textSize = 15f
        setTextColor(palette.muted)
        setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
    }
    private val startButton = actionButton(
        label = context.getString(R.string.main_rec_start),
        primary = true,
        icon = PlIcon.RECORD_START,
        action = onStartRequested
    ).apply { tag = START_TAG }
    private val stopButton = actionButton(
        label = context.getString(R.string.main_rec_stop),
        primary = false,
        icon = PlIcon.RECORD_STOP,
        action = onStopRequested
    ).apply { tag = STOP_TAG }
    private val storageFaultLabel = TextView(context).apply {
        tag = STORAGE_FAULT_TAG
        textSize = 14f
        setTextColor(palette.pulse)
        setTypeface(null, Typeface.BOLD)
        visibility = View.GONE
    }
    private val recoveryDiagnosticLabel = TextView(context).apply {
        tag = RECOVERY_DIAGNOSTIC_TAG
        textSize = 14f
        setTextColor(palette.pulse)
        setTypeface(null, Typeface.BOLD)
        visibility = View.GONE
    }
    private val storageFaultAcknowledge = actionButton(
        label = context.getString(R.string.main_rec_storage_fault_acknowledge),
        primary = false,
        icon = PlIcon.STORAGE,
        action = onStorageFaultAcknowledged
    ).apply {
        tag = STORAGE_FAULT_ACK_TAG
        visibility = View.GONE
    }

    private var lastRunning: Boolean? = null
    private var lastStorageFaultText: String? = null
    private var lastRecoveryDiagnosticText: String? = null

    init {
        orientation = VERTICAL
        addView(stateLabel, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val buttons = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(startButton, LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            addView(stopButton, LayoutParams(0, -2, 1f))
        }
        addView(buttons, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        addView(recoveryDiagnosticLabel, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        addView(storageFaultLabel, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        addView(storageFaultAcknowledge, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        showRunning(false)
    }

    /** Returns false when the displayed running state has not changed. */
    fun showRunning(running: Boolean): Boolean {
        if (lastRunning == running) return false
        lastRunning = running
        showState(
            text = context.getString(if (running) R.string.main_rec_on else R.string.main_rec_off),
            icon = if (running) PlIcon.RECORD_START else PlIcon.RECORD_STOP
        )
        startButton.alpha = if (running) 0.45f else 1f
        stopButton.alpha = if (running) 1f else 0.45f
        startButton.isEnabled = !running
        stopButton.isEnabled = running
        return true
    }

    fun showStarting() = showState(context.getString(R.string.main_rec_starting), PlIcon.HOURGLASS)

    fun showStopping() = showState(context.getString(R.string.main_rec_stopping), PlIcon.HOURGLASS)

    /** Persistent close-failure recovery hint; hidden only when no diagnostic code is required. */
    internal fun showRecoveryDiagnostic(diagnosticCode: String?) {
        if (diagnosticCode == null) {
            if (lastRecoveryDiagnosticText != null) {
                lastRecoveryDiagnosticText = null
                recoveryDiagnosticLabel.visibility = View.GONE
            }
            return
        }
        val message = context.getString(R.string.main_rec_close_failure_recovery, diagnosticCode)
        if (message != lastRecoveryDiagnosticText) {
            lastRecoveryDiagnosticText = message
            recoveryDiagnosticLabel.text = message
            recoveryDiagnosticLabel.visibility = View.VISIBLE
        }
    }

    internal fun showStorageFault(fault: RecorderStorageFault, currentGeneration: String?, running: Boolean) {
        if (!fault.active) {
            if (lastStorageFaultText != null) {
                lastStorageFaultText = null
                storageFaultLabel.visibility = View.GONE
                storageFaultAcknowledge.visibility = View.GONE
            }
            return
        }
        val sameRun = fault.recordingGeneration != null && fault.recordingGeneration == currentGeneration
        val whenText = fault.atMs?.let {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
        } ?: context.getString(R.string.main_rec_storage_time_unknown)
        val message = when {
            running && !sameRun -> context.getString(
                R.string.main_rec_storage_fault_previous,
                fault.failedWrites,
                fault.droppedReadings,
                causeText(fault),
                whenText,
            )
            running -> context.getString(
                R.string.main_rec_storage_fault_current,
                fault.failedWrites,
                fault.droppedReadings,
                causeText(fault),
                whenText,
            )
            !running && !sameRun -> context.getString(
                R.string.main_rec_storage_fault_previous_stopped,
                fault.failedWrites,
                fault.droppedReadings,
                causeText(fault),
                whenText,
            )
            else -> context.getString(
                R.string.main_rec_storage_fault_stopped,
                fault.failedWrites,
                fault.droppedReadings,
                causeText(fault),
                whenText,
            )
        }
        val diagnostics = fault.queueDiagnostics?.let { queue ->
            context.getString(
                R.string.main_rec_storage_queue_diagnostics,
                queue.inFlight,
                fault.queueCapacity?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.peakInFlight,
                queue.oldestAgeMs?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.admissionAccepted,
                queue.finished,
                queue.persisted,
                queue.failed,
                queue.admissionRejected,
                queue.executorRejected,
                queue.phase.name,
                queue.activeTaskAgeMs?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.activePhaseMs?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.activeCallbackMs?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.activeStoreCallMs?.toString() ?: context.getString(R.string.main_rec_storage_unknown_value),
                queue.maxQueueWaitMs,
                queue.maxExecutionMs,
                queue.maxCallbackMs,
                queue.maxStoreCallMs,
                queue.busyRetries,
                queue.totalBusyRetryWaitMs,
                queue.maxBusyRetryWaitMs,
                queue.callbackFailures,
                DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(queue.sampledAtMs)),
            )
        }
        val laterFailures = fault.eventHistory.drop(1).takeLast(2).joinToString("\n") { event ->
            val eventTime = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(event.atMs))
            context.getString(
                R.string.main_rec_storage_later_failure,
                eventTime,
                causeText(event.cause, event.queueDepthAtFailure, event.queueCapacity),
                event.droppedReadings,
            )
        }
        val visibleMessage = listOfNotNull(message, laterFailures.takeIf { it.isNotEmpty() }, diagnostics)
            .joinToString("\n")
        if (visibleMessage != lastStorageFaultText) {
            lastStorageFaultText = visibleMessage
            storageFaultLabel.text = visibleMessage
            storageFaultLabel.visibility = View.VISIBLE
            storageFaultAcknowledge.visibility = View.VISIBLE
        }
    }

    private fun causeLabel(cause: String?): Int = when (cause) {
        "queue_capacity_exceeded", "queue_closed", "queue_rejected" -> R.string.main_rec_storage_cause_queue
        "queue_capacity_or_closed" -> R.string.main_rec_storage_cause_queue
        "executor_rejected" -> R.string.main_rec_storage_cause_executor
        "sqlite_busy_exhausted", "sqlite_busy_interrupted" -> R.string.main_rec_storage_cause_busy
        "sqlite_full" -> R.string.main_rec_storage_cause_full
        "store_returned_false" -> R.string.main_rec_storage_cause_store
        "sqlite_open_failed" -> R.string.main_rec_storage_cause_open
        "sqlite_io" -> R.string.main_rec_storage_cause_io
        "sqlite_corrupt" -> R.string.main_rec_storage_cause_corrupt
        else -> R.string.main_rec_storage_cause_unknown
    }

    private fun causeText(fault: RecorderStorageFault): String = when (fault.cause) {
        else -> causeText(fault.cause, fault.queueDepthAtFailure, fault.queueCapacity)
    }

    private fun causeText(cause: String?, depth: Int?, capacity: Int?): String = when (cause) {
        "queue_capacity_exceeded" -> if (depth != null && capacity != null) {
            context.getString(
                R.string.main_rec_storage_cause_queue_full,
                depth,
                capacity,
            )
        } else context.getString(R.string.main_rec_storage_cause_queue_full_unknown)
        "queue_closed" -> depth?.let {
            context.getString(R.string.main_rec_storage_cause_queue_closed, it)
        } ?: context.getString(R.string.main_rec_storage_cause_queue_closed_unknown)
        else -> context.getString(causeLabel(cause))
    }

    private fun showState(text: String, icon: PlIcon) {
        stateLabel.text = text
        stateLabel.setCompoundDrawablesRelative(
            PlIcon.drawable(context, icon, 20, palette.muted), null, null, null
        )
        stateLabel.compoundDrawablePadding = dp(10)
    }

    private fun actionButton(
        label: String,
        primary: Boolean,
        icon: PlIcon,
        action: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        val drawable = ContextCompat.getDrawable(context, icon.res)!!.mutate()
        DrawableCompat.setTint(drawable, if (primary) Color.WHITE else palette.accent)
        val iconSize = dp(22)
        drawable.setBounds(0, 0, iconSize, iconSize)
        setCompoundDrawablesRelative(drawable, null, null, null)
        compoundDrawablePadding = dp(8)
        contentDescription = icon.label
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else palette.accent)
        background = GradientDrawable().apply {
            setColor(if (primary) palette.primary else palette.tinted)
            cornerRadius = dp(14).toFloat()
        }
        minHeight = dp(52)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val STATE_TAG = "cirqa_recorder_state"
        const val START_TAG = "cirqa_recorder_start"
        const val STOP_TAG = "cirqa_recorder_stop"
        const val STORAGE_FAULT_TAG = "cirqa_recorder_storage_fault"
        const val STORAGE_FAULT_ACK_TAG = "cirqa_recorder_storage_fault_acknowledge"
        const val RECOVERY_DIAGNOSTIC_TAG = "cirqa_recorder_recovery_diagnostic"
    }
}
