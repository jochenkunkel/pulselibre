package de.pulselibre.ui.settings

import de.pulselibre.*
import android.content.Context
import android.content.Intent
import de.pulselibre.avatar.AvatarEditorActivity
import de.pulselibre.avatar.AvatarStore
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog

/** Single-user, offline preferences. No account, network request, or cloud synchronization. */
object PersonalSettings {
    private const val STORE = SpO2DisplaySettings.STORE
    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    fun show(
        context: Context,
        onSaved: () -> Unit = {},
        onRequestBackgroundLocation: (() -> Unit)? = null,
        deviceRegistry: de.pulselibre.wearable.core.WearableAdapterRegistry = WearableAdapters.registry(context),
    ) {
        val p = prefs(context)
        val scroll = ScrollView(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val d = (20 * resources.displayMetrics.density).toInt()
            setPadding(d, d / 2, d, d)
        }
        scroll.addView(layout)
        val palette = AppPalette.of(context)
        fun dp(v: Int) = (v * context.resources.displayMetrics.density + 0.5f).toInt()
        fun showInfo(title: String, text: String) {
            AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(R.string.settings_ok, null).show()
        }
        /** Compact section header: icon + title, optional ⓘ opening the long explanation. */
        fun heading(icon: PlIcon, label: String, info: String? = null) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(4))
            }
            row.addView(PlIcon.view(context, icon, 24), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
            row.addView(TextView(context).apply {
                text = label; textSize = 16f; setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(palette.accent)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (info != null) row.addView(FrameLayout(context).apply {
                contentDescription = context.getString(R.string.settings_explanation_for, label)
                isClickable = true; isFocusable = true
                setOnClickListener { showInfo(label, info) }
                addView(PlIcon.view(context, PlIcon.INFO, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            layout.addView(row)
        }
        val compactRows = context.resources.configuration.screenWidthDp < 340 || context.resources.configuration.fontScale >= 1.3f
        fun newField(label: String, key: String, numeric: Boolean, decimal: Boolean, unitHint: String?): Pair<LinearLayout, EditText> {
            val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            box.addView(TextView(context).apply {
                text = label; textSize = 12f; setTextColor(palette.muted)
                // Fields in one row keep their inputs aligned even if a label wraps (narrow width / large font).
                if (compactRows) minLines = 2
            })
            val edit = EditText(context).apply {
                setSingleLine(true)
                inputType = if (numeric) InputType.TYPE_CLASS_NUMBER or
                    (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                // Some keys (SpO2 scale, activity thresholds) are stored as Int by their own settings classes;
                // getString would throw ClassCastException once they were saved (crash on opening Config).
                setText(p.all[key]?.toString().orEmpty())
                hint = unitHint.orEmpty()
                minimumHeight = dp(48)
                contentDescription = label
            }
            box.addView(edit)
            return box to edit
        }
        /** Puts several fields side by side so the dialog stays short. */
        fun fieldRow(vararg specs: Triple<String, String, String?>, numeric: Boolean = true, decimal: Boolean = false): List<EditText> {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val edits = ArrayList<EditText>()
            specs.forEachIndexed { i, (label, key, unit) ->
                val (box, edit) = newField(label, key, numeric, decimal && i == specs.lastIndex, unit)
                edits += edit
                row.addView(box, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i < specs.lastIndex) marginEnd = dp(8) })
            }
            layout.addView(row)
            return edits
        }
        fun field(label: String, key: String, numeric: Boolean = false, decimal: Boolean = false): EditText =
            fieldRow(Triple(label, key, null), numeric = numeric, decimal = decimal)[0]
        /** [options]: stored value (language independent, unchanged from earlier versions) to displayed label. */
        fun choice(label: String, key: String, options: List<Pair<String, String>>): Spinner {
            layout.addView(TextView(context).apply { text = label; textSize = 12f; setTextColor(palette.muted) })
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.map { it.second })
                setSelection(options.indexOfFirst { it.first == p.getString(key, options[0].first) }.coerceAtLeast(0))
                contentDescription = label
                layout.addView(this)
            }
        }

        heading(PlIcon.IDENTITY, context.getString(R.string.profile_heading), context.getString(R.string.profile_info))
        // Image selection and crop are isolated in their own Activity. No storage permission or server.
        layout.addView(Button(context).apply {
            text = context.getString(R.string.avatar_settings_button)
            isAllCaps = false
            minimumHeight = dp(48)
            setTextColor(palette.accent)
            tag = "settings_avatar_upload"
            contentDescription = context.getString(R.string.avatar_settings_button)
            setOnClickListener {
                context.startActivity(Intent(context, AvatarEditorActivity::class.java))
            }
        }, LinearLayout.LayoutParams(-1, dp(52)))
        val name = field(context.getString(R.string.profile_display_name), "display_name")
        // Stored values stay the German originals (older versions and the avatar logic rely on them); only the labels are localized.
        val genderOptions = listOf("Keine Angabe" to context.getString(R.string.gender_none), "Männlich" to context.getString(R.string.gender_male),
            "Weiblich" to context.getString(R.string.gender_female), "Divers / andere" to context.getString(R.string.gender_other))
        val gender = choice(context.getString(R.string.profile_gender), "gender", genderOptions)
        // Birth date instead of a static age (#117): the age is derived for today and never stored.
        var birthDate: java.time.LocalDate? = AgeCalculator.parse(p.getString("birth_date", ""))
        val dateFormat = java.time.format.DateTimeFormatter.ofPattern("dd.MM.uuuu")
        layout.addView(TextView(context).apply { text = context.getString(R.string.profile_birth_date); textSize = 12f; setTextColor(palette.muted) })
        val birthButton = Button(context).apply {
            isAllCaps = false
            minHeight = dp(48)
            setTextColor(palette.ink)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.TRANSPARENT); setStroke(dp(1), palette.muted); cornerRadius = dp(12).toFloat()
            }
            tag = "settings_birth_date"
        }
        val legacyAge = p.getString("age_years", "").orEmpty().trim()
        val legacyNote = TextView(context).apply {
            textSize = 12f; setTextColor(palette.muted)
            text = context.getString(R.string.profile_birth_legacy, legacyAge)
        }
        fun refreshBirth() {
            val today = java.time.LocalDate.now()
            val b = birthDate
            birthButton.text = if (b == null) context.getString(R.string.profile_birth_choose)
                else context.getString(R.string.profile_birth_with_age, b.format(dateFormat),
                    AgeCalculator.ageOn(b, today)?.let { context.getString(R.string.profile_age_years, it) } ?: context.getString(R.string.profile_age_invalid))
            birthButton.contentDescription = if (b == null) context.getString(R.string.profile_birth_choose)
                else context.getString(R.string.profile_birth_change_cd, b.format(dateFormat))
            legacyNote.visibility = if (b == null && legacyAge.toIntOrNull() != null) android.view.View.VISIBLE else android.view.View.GONE
        }
        birthButton.setOnClickListener {
            val start = birthDate ?: java.time.LocalDate.now().minusYears(30) // picker start only, nothing is stored until confirmed
            android.app.DatePickerDialog(context, { _, y, m, d ->
                birthDate = java.time.LocalDate.of(y, m + 1, d); refreshBirth()
            }, start.year, start.monthValue - 1, start.dayOfMonth).apply {
                datePicker.maxDate = System.currentTimeMillis() // no future dates
            }.show()
        }
        layout.addView(birthButton, LinearLayout.LayoutParams(-1, -2))
        layout.addView(legacyNote)
        refreshBirth()

        heading(PlIcon.FITNESS, context.getString(R.string.body_heading))
        val (height, weight) = fieldRow(
            Triple(context.getString(R.string.body_height), "height_cm", null), Triple(context.getString(R.string.body_weight), "weight_kg", null), decimal = true)
        val (stepGoal, sleepGoal) = fieldRow(
            Triple(context.getString(R.string.body_step_goal), "step_goal", null), Triple(context.getString(R.string.body_sleep_goal), "sleep_goal_hours", null), decimal = true)
        val resting = field(context.getString(R.string.body_resting_hr), "resting_hr", true)

        heading(PlIcon.CALORIES, context.getString(R.string.energy_title), context.getString(R.string.energy_info_intro))
        val energyPreferences = EnergyLevelPreferences.read(context)
        fun energySwitch(label: String, tagName: String, checked: Boolean) = androidx.appcompat.widget.SwitchCompat(context).apply {
            text = label
            isChecked = checked
            tag = tagName
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            contentDescription = label
            layout.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val energyDisplay = energySwitch(context.getString(R.string.energy_setting_display), "settings_energy_display", energyPreferences.enabled)
        val energyGoal = energySwitch(context.getString(R.string.energy_setting_goal), "settings_energy_goal", energyPreferences.goalEnabled)
        val formulaParameters = listOf(
            "UNSET" to context.getString(R.string.energy_formula_unset),
            "MALE" to context.getString(R.string.energy_formula_male),
            "FEMALE" to context.getString(R.string.energy_formula_female),
        )
        val energyFormula = choice(context.getString(R.string.energy_setting_formula), EnergyLevelPreferences.FORMULA, formulaParameters)
        layout.addView(TextView(context).apply {
            text = context.getString(R.string.energy_setting_formula_note)
            textSize = 12f
            setTextColor(palette.muted)
            setPadding(0, dp(2), 0, dp(4))
        })
        val energyDeficit = field(context.getString(R.string.energy_setting_deficit), EnergyLevelPreferences.DEFICIT, true)
            .apply { setText(energyPreferences.targetDeficitKcal.toString()); hint = context.getString(R.string.energy_kcal_hint) }
        val activityLevels = listOf(
            EnergyLevelForecast.ActivityLevel.MODERATE.name to context.getString(R.string.energy_activity_moderate),
            EnergyLevelForecast.ActivityLevel.LOW.name to context.getString(R.string.energy_activity_low),
            EnergyLevelForecast.ActivityLevel.LIGHT.name to context.getString(R.string.energy_activity_light),
            EnergyLevelForecast.ActivityLevel.HIGH.name to context.getString(R.string.energy_activity_high),
        )
        val energyActivity = choice(context.getString(R.string.energy_setting_activity), EnergyLevelPreferences.ACTIVITY, activityLevels)
        val energyCalibration = energySwitch(context.getString(R.string.energy_setting_calibration), "settings_energy_calibration", energyPreferences.autoCalibration)
        layout.addView(TextView(context).apply {
            text = context.getString(R.string.energy_setting_calibration_note)
            textSize = 12f
            setTextColor(palette.muted)
            setPadding(0, dp(2), 0, dp(4))
        })
        val energyIntake = field(context.getString(R.string.energy_setting_intake), EnergyLevelPreferences.INTAKE, true)
            .apply { hint = context.getString(R.string.energy_setting_intake_hint) }

        heading(PlIcon.ACTIVITY_CALENDAR, context.getString(R.string.gm_title))
        layout.addView(Button(context).apply {
            text = context.getString(R.string.gm_settings_entry)
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setTextColor(palette.accent)
            contentDescription = context.getString(R.string.gm_settings_entry_cd)
            tag = "settings_gamification"
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.tinted); cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                de.pulselibre.gamification.GamificationSettingsDialog.show(context) { onSaved() }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })

        heading(PlIcon.CIRQA_BAND, context.getString(R.string.other_heading))
        val wristOptions = listOf("Nicht angegeben" to context.getString(R.string.wear_none),
            "Links" to context.getString(R.string.wear_left), "Rechts" to context.getString(R.string.wear_right))
        val handedness = choice(context.getString(R.string.other_wear_side), "wrist", wristOptions)
        val unitOptions = listOf("Metrisch (kg, cm)" to context.getString(R.string.units_metric),
            "Imperial (Anzeige später)" to context.getString(R.string.units_imperial))
        val units = choice(context.getString(R.string.other_units), "units", unitOptions)
        val notes = field(context.getString(R.string.other_note), "profile_note")
        // Explicit device selection for dashboard/history/sleep/trend reads; CIRQA stays the default path.
        heading(PlIcon.CIRQA_BAND, context.getString(R.string.device_selection_heading), context.getString(R.string.device_selection_info))
        val deviceGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            tag = "settings_device_selection"
        }
        val deviceByRadioId = HashMap<Int, String?>()
        fun capabilityText(choice: MeasurementDeviceChoice): String = when (choice.capabilities) {
            DeviceCapabilityState.UNKNOWN -> context.getString(R.string.device_selection_capabilities_unknown)
            DeviceCapabilityState.NONE_REPORTED -> context.getString(R.string.device_selection_no_capabilities)
            DeviceCapabilityState.KNOWN -> {
                val profile = choice.profile
                val labels = profile?.capabilities.orEmpty().sortedBy { it.name }.map { cap ->
                    context.getString(when (cap) {
                        de.pulselibre.wearable.core.WearableCapability.LIVE_METRICS -> R.string.device_cap_live_metrics
                        de.pulselibre.wearable.core.WearableCapability.ACTIVITY_DETECTION -> R.string.device_cap_activity_detection
                        de.pulselibre.wearable.core.WearableCapability.HISTORICAL_SYNC -> R.string.device_cap_historical_sync
                        de.pulselibre.wearable.core.WearableCapability.DEVICE_METADATA -> R.string.device_cap_device_metadata
                        de.pulselibre.wearable.core.WearableCapability.ACTIVITY_CONTROL -> R.string.device_cap_activity_control
                    })
                }
                context.getString(R.string.device_selection_capabilities, labels.joinToString(", "))
            }
        }
        fun addDeviceRadio(deviceId: String?, label: String, tagName: String): RadioButton {
            val radio = RadioButton(context).apply {
                id = android.view.View.generateViewId()
                text = label
                contentDescription = label
                tag = tagName
                setTextColor(palette.ink)
                minimumHeight = dp(48)
            }
            deviceByRadioId[radio.id] = deviceId
            deviceGroup.addView(radio, LinearLayout.LayoutParams(-1, -2))
            return radio
        }
        val defaultRadio = addDeviceRadio(
            null, context.getString(R.string.device_selection_cirqa_default), "settings_device_cirqa_default",
        )
        deviceGroup.check(defaultRadio.id)
        val deviceSelectionStatus = TextView(context).apply {
            textSize = 12f
            setTextColor(palette.muted)
            tag = "settings_device_selection_status"
        }
        fun updateDeviceSelectionStatus() {
            deviceSelectionStatus.text = MeasurementDeviceSelectionStore.selectedDeviceId(context)?.let {
                context.getString(R.string.device_selection_status_device, it)
            } ?: context.getString(R.string.device_selection_status_default)
        }
        updateDeviceSelectionStatus()
        var suppressSelectionCallback = false
        fun checkProgrammatically(radioId: Int) {
            if (deviceGroup.checkedRadioButtonId == radioId) return
            suppressSelectionCallback = true
            try {
                deviceGroup.check(radioId)
            } finally {
                suppressSelectionCallback = false
            }
        }
        var pendingSelectionToken: Long? = null
        var pendingSelectionId: String? = null
        deviceGroup.setOnCheckedChangeListener { _, checkedId ->
            if (suppressSelectionCallback) return@setOnCheckedChangeListener
            if (!deviceByRadioId.containsKey(checkedId)) return@setOnCheckedChangeListener
            val chosen = deviceByRadioId[checkedId]
            val current = MeasurementDeviceSelectionStore.selectedDeviceId(context)
            val hasPending = pendingSelectionToken != null
            if (chosen == current && !hasPending) return@setOnCheckedChangeListener
            if (hasPending && chosen == pendingSelectionId) return@setOnCheckedChangeListener
            deviceSelectionStatus.text = context.getString(R.string.device_selection_saving)
            val token = MeasurementDeviceSelectionStore.submitAsync(context, chosen) { result ->
                if (pendingSelectionToken != result.token) return@submitAsync
                pendingSelectionToken = null
                pendingSelectionId = null
                if (result.stale) {
                    updateDeviceSelectionStatus()
                    return@submitAsync
                }
                if (result.success == true) {
                    updateDeviceSelectionStatus()
                    onSaved()
                } else {
                    deviceSelectionStatus.text = context.getString(R.string.device_selection_save_failed)
                    val persisted = MeasurementDeviceSelectionStore.selectedDeviceId(context)
                    val revertId = deviceByRadioId.entries.firstOrNull { it.value == persisted }?.key ?: defaultRadio.id
                    checkProgrammatically(revertId)
                }
            }
            pendingSelectionToken = token
            pendingSelectionId = chosen
        }
        val deviceDirectoryStatus = TextView(context).apply {
            textSize = 12f
            setTextColor(palette.muted)
            tag = "settings_device_directory_status"
            text = context.getString(R.string.device_selection_loading)
        }
        layout.addView(deviceGroup, LinearLayout.LayoutParams(-1, -2))
        layout.addView(deviceSelectionStatus)
        layout.addView(deviceDirectoryStatus)

        // DB and discovery run off the UI thread; failures stay visible as source errors, never as confirmed absence.
        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            val snapshotResult = runCatching { MeasurementDeviceDirectory.snapshot(context, deviceRegistry) }
            uiHandler.post {
                val snapshot = snapshotResult.getOrNull()
                if (snapshot == null) {
                    deviceDirectoryStatus.text = context.getString(R.string.device_selection_directory_failed)
                    return@post
                }
                snapshot.choices.forEach { choice ->
                    val status = when {
                        choice.staleSelection -> context.getString(R.string.device_selection_stale)
                        !choice.registered && !choice.discovered -> context.getString(R.string.device_selection_stored_only)
                        choice.discovered && choice.connection == DeviceConnectionStatus.AVAILABLE && choice.stored ->
                            context.getString(R.string.device_selection_stored_discovered_available)
                        choice.discovered && choice.connection == DeviceConnectionStatus.AVAILABLE ->
                            context.getString(R.string.device_selection_discovered_available)
                        choice.discovered && choice.connection == DeviceConnectionStatus.UNAVAILABLE ->
                            context.getString(R.string.device_selection_discovered_unavailable)
                        else -> context.getString(R.string.device_selection_registered_unknown)
                    }
                    val label = context.getString(R.string.device_selection_option, choice.deviceId) + "\n" + status +
                        "\n" + capabilityText(choice)
                    addDeviceRadio(choice.deviceId, label, "settings_device_option_${choice.deviceId}")
                }
                // Preserve a selection changed while discovery was running; only check the matching radio explicitly.
                val currentSelection = MeasurementDeviceSelectionStore.selectedDeviceId(context)
                val selectedRadio = deviceByRadioId.entries.firstOrNull { it.value == currentSelection }?.key
                checkProgrammatically(selectedRadio ?: defaultRadio.id)
                val notices = ArrayList<String>()
                if (snapshot.storedState != DeviceDirectoryLoadState.LOADED) {
                    notices += context.getString(R.string.device_selection_storage_failed)
                }
                if (snapshot.discoveryState != DeviceDirectoryLoadState.LOADED) {
                    notices += context.getString(R.string.device_selection_discovery_failed)
                }
                deviceDirectoryStatus.text = notices.joinToString("\n")
                deviceDirectoryStatus.visibility = if (notices.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            }
        }, "measurement-device-directory").start()

        heading(PlIcon.RECORD_START, context.getString(R.string.recording_heading), context.getString(R.string.recording_info))
        val autoStart = androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.recording_autostart)
            isChecked = AutoStartRecording.isEnabled(context)
            tag = "settings_auto_start"
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            contentDescription = context.getString(R.string.recording_autostart_cd)
            layout.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val backgroundActivityDetection = androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.activity_detect_background_question)
            isChecked = BackgroundActivityDetection.isEnabled(context)
            tag = "settings_activity_detect_background"
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            contentDescription = context.getString(R.string.activity_detect_background_question)
            layout.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        // #788: GPS track during an activity started on the band; default off.
        val gpsTrack = androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.pos_switch)
            isChecked = de.pulselibre.positiontracking.PositionTracking.isEnabled(context)
            tag = "settings_gps_track"
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            layout.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        layout.addView(TextView(context).apply {
            text = context.getString(R.string.pos_info)
            setTextColor(palette.muted); textSize = 13f
        })
        // #791: without "Allow all the time" the track started by the recorder gets no positions
        val bgMissing = android.os.Build.VERSION.SDK_INT >= 29 && androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED
        layout.addView(TextView(context).apply {
            text = context.getString(if (bgMissing) R.string.pos_bg_hint_missing else R.string.pos_bg_hint_ok)
            setTextColor(if (bgMissing) palette.pulse else palette.muted); textSize = 13f
            setPadding(0, dp(6), 0, 0)
            tag = "settings_gps_bg_hint"
        })
        if (bgMissing && onRequestBackgroundLocation != null) layout.addView(TextView(context).apply {
            text = context.getString(R.string.pos_bg_setup)
            setTextColor(palette.accent); textSize = 15f; setTypeface(null, android.graphics.Typeface.BOLD)
            minimumHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL
            isFocusable = true; isClickable = true; tag = "settings_gps_bg_setup"
            setOnClickListener {
                de.pulselibre.positiontracking.PositionTracking.setEnabled(context, true)
                gpsTrack.isChecked = true
                onRequestBackgroundLocation()
            }
        })

        // owner 29.11.: optional place name from OpenStreetMap Nominatim, default off (second internet exception)
        val placeNames = androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.place_switch)
            isChecked = de.pulselibre.activities.PlaceNameLookup.isEnabled(context)
            tag = "settings_place_names"
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            layout.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        layout.addView(TextView(context).apply {
            text = context.getString(R.string.place_info)
            setTextColor(palette.muted); textSize = 13f
        })

        val main = android.os.Handler(android.os.Looper.getMainLooper())
        // #815: personal sport recognition – learning off by default, local model only, resettable
        val recognizer = de.pulselibre.activities.SportRecognizer
        layout.addView(TextView(context).apply { text = context.getString(R.string.sport_learn_title); textSize = 15f; setTextColor(palette.ink)
            setTypeface(null, android.graphics.Typeface.BOLD); setPadding(0, dp(12), 0, 0) })
        val refCount = TextView(context).apply { setTextColor(palette.muted); textSize = 13f; text = context.getString(R.string.fitstore_size_loading) }
        fun refreshRefs() = Thread {
            val n = try { recognizer.referenceCount(context) } catch (_: Exception) { 0 }
            main.post { refCount.text = context.getString(R.string.sport_learn_count, n) }
        }.start()
        layout.addView(androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.sport_learn_toggle); isChecked = recognizer.isEnabled(context)
            tag = "settings_sport_learning"; setTextColor(palette.ink); minimumHeight = dp(48)
            setOnCheckedChangeListener { _, on -> recognizer.setEnabled(context, on) }
        }, LinearLayout.LayoutParams(-1, -2))
        layout.addView(refCount)
        layout.addView(TextView(context).apply {
            text = context.getString(R.string.sport_learn_reset); setTextColor(palette.pulse); textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL
            isClickable = true; isFocusable = true; tag = "settings_sport_reset"
            setOnClickListener {
                AlertDialog.Builder(context).setTitle(R.string.sport_learn_reset)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.sport_learn_reset) { _, _ ->
                        Thread { try { recognizer.reset(context) } catch (_: Exception) {}
                            main.post { android.widget.Toast.makeText(context, R.string.sport_learn_reset_done, android.widget.Toast.LENGTH_SHORT).show() }
                            refreshRefs() }.start()
                    }.show()
            }
        })
        refreshRefs()

        // Owner 29.11.2026: what is kept of the FIT files – raw fields and originals separately, with their current size
        heading(PlIcon.CIRQA_BAND, context.getString(R.string.fitstore_heading), context.getString(R.string.fitstore_info))
        // #171 (owner 30.11.2026): mark downloaded files on the band as transferred.
        layout.addView(androidx.appcompat.widget.SwitchCompat(context).apply {
            text = context.getString(R.string.band_release_toggle); isChecked = CirqaFileAccessFlags.enabled(context)
            tag = "settings_band_release"; setTextColor(palette.ink); minHeight = dp(48)
            setOnCheckedChangeListener { _, on -> CirqaFileAccessFlags.setEnabled(context, on) }
        }, LinearLayout.LayoutParams(-1, -2))
        layout.addView(TextView(context).apply { text = context.getString(R.string.band_release_info); setTextColor(palette.muted); textSize = 13f })
        val fieldSize = TextView(context).apply { setTextColor(palette.muted); textSize = 13f; text = context.getString(R.string.fitstore_size_loading) }
        val originalSize = TextView(context).apply { setTextColor(palette.muted); textSize = 13f; text = context.getString(R.string.fitstore_size_loading) }
        fun refreshSizes() = Thread {
            val s = try { FitStorageSettings.sizes(context) } catch (_: Exception) { null }
            main.post {
                fieldSize.text = if (s == null) "–" else context.getString(R.string.fitstore_fields_size, FitStorageSettings.formatBytes(s.fieldBytes), s.fieldRows)
                originalSize.text = if (s == null) "–" else context.getString(R.string.fitstore_originals_size, FitStorageSettings.formatBytes(s.originalBytes), s.originalFiles)
            }
        }.start()
        fun storeBlock(title: Int, size: TextView, keep: Boolean, tagName: String, onKeep: (Boolean) -> Unit, deleteMsg: Int,
                       keepLabel: Int = R.string.fitstore_keep, dropLabel: Int = R.string.fitstore_discard, keepWarning: Int? = null,
                       delete: (CirqaDatabase) -> Unit) {
            layout.addView(TextView(context).apply { text = context.getString(title); textSize = 15f; setTextColor(palette.ink)
                setTypeface(null, android.graphics.Typeface.BOLD); setPadding(0, dp(8), 0, 0) })
            layout.addView(size)
            val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
            val keepBtn = RadioButton(context).apply { id = android.view.View.generateViewId(); text = context.getString(keepLabel); setTextColor(palette.ink); minHeight = dp(48); tag = "${tagName}_keep" }
            val dropBtn = RadioButton(context).apply { id = android.view.View.generateViewId(); text = context.getString(dropLabel); setTextColor(palette.ink); minHeight = dp(48); tag = "${tagName}_discard" }
            group.addView(keepBtn); group.addView(dropBtn)
            group.check(if (keep) keepBtn.id else dropBtn.id)
            group.setOnCheckedChangeListener { g, checked ->
                val on = checked == keepBtn.id
                if (on && keepWarning != null) {
                    // #812: storing parser raw fields can take several hundred MB – confirm first
                    AlertDialog.Builder(context).setTitle(title).setMessage(keepWarning)
                        .setNegativeButton(R.string.action_cancel) { _, _ -> g.check(dropBtn.id) }
                        .setPositiveButton(R.string.fitstore_store_confirm) { _, _ -> onKeep(true) }
                        .setCancelable(false).show()
                } else onKeep(on)
            }
            layout.addView(group)
            layout.addView(TextView(context).apply {
                text = context.getString(R.string.fitstore_delete_all); setTextColor(palette.pulse); textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL
                isClickable = true; isFocusable = true; tag = "${tagName}_delete"
                setOnClickListener {
                    AlertDialog.Builder(context).setTitle(R.string.fitstore_delete_all).setMessage(deleteMsg)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.fitstore_delete_confirm) { _, _ ->
                            size.text = context.getString(R.string.fitstore_deleting)
                            Thread {
                                try { CirqaDatabase(context.applicationContext).use { delete(it) } } catch (_: Exception) {}
                                context.getSharedPreferences("storage_maintenance", Context.MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                                refreshSizes()
                            }.start()
                        }.show()
                }
            })
        }
        storeBlock(R.string.fitstore_fields_title, fieldSize, FitStorageSettings.keepFields(context), "fit_fields",
            { FitStorageSettings.setKeepFields(context, it) }, R.string.fitstore_fields_delete_msg,
            R.string.fitstore_store, R.string.fitstore_dont_store, R.string.fitstore_fields_warning) { it.discardFitRawFields() }
        storeBlock(R.string.fitstore_originals_title, originalSize, FitStorageSettings.keepOriginals(context), "fit_originals",
            { FitStorageSettings.setKeepOriginals(context, it) }, R.string.fitstore_originals_delete_msg) { it.discardFitOriginals(FitStorageSettings.fitRoot(context)) }
        refreshSizes()

        // #810 (owner 29.11.2026): long-term compaction, configurable retention
        heading(PlIcon.CALENDAR, context.getString(R.string.rollup_heading), context.getString(R.string.rollup_info))
        val maintenanceSnapshot = AggregationMaintenanceDiagnostics.read(context)
        val maintenanceStatus = if (maintenanceSnapshot.status == "never") {
            context.getString(R.string.aggregation_859_status_never)
        } else {
            val stateLabel = context.getString(when (maintenanceSnapshot.status) {
                "running" -> R.string.aggregation_859_status_running
                "partial" -> R.string.aggregation_859_status_partial
                "interrupted" -> R.string.aggregation_859_status_interrupted
                else -> R.string.aggregation_859_status_complete
            })
            val timestamp = if (maintenanceSnapshot.finishedAtMs > 0) {
                android.text.format.DateFormat.getDateFormat(context).format(java.util.Date(maintenanceSnapshot.finishedAtMs)) + " " +
                    android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(maintenanceSnapshot.finishedAtMs))
            } else "—"
            val lastSuccessful = if (maintenanceSnapshot.lastSuccessfulAtMs > 0) {
                android.text.format.DateFormat.getDateFormat(context).format(java.util.Date(maintenanceSnapshot.lastSuccessfulAtMs)) + " " +
                    android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(maintenanceSnapshot.lastSuccessfulAtMs))
            } else context.getString(R.string.aggregation_859_status_no_success)
            val liveBlocker = context.getString(when (maintenanceSnapshot.liveBlocker) {
                "activity-window" -> R.string.aggregation_859_live_activity_blocker
                "projection-pending" -> R.string.aggregation_859_live_projection_blocker
                "missing-rollup" -> R.string.aggregation_859_live_coverage_blocker
                "fine-rollup-coverage" -> R.string.aggregation_859_live_fine_coverage_blocker
                "no-permanent-tier" -> R.string.aggregation_859_live_permanent_blocker
                "rollup-verification" -> R.string.aggregation_859_live_verification_blocker
                "unrepresentable-reading" -> R.string.aggregation_859_live_payload_blocker
                else -> R.string.aggregation_859_live_no_blocker
            })
            context.getString(R.string.aggregation_859_status_summary, timestamp, stateLabel,
                maintenanceSnapshot.fitDeleted, maintenanceSnapshot.examinedDays,
                maintenanceSnapshot.skippedDays, maintenanceSnapshot.failures) + buildString {
                append("\n").append(context.getString(R.string.aggregation_859_status_last_success, lastSuccessful))
                if (maintenanceSnapshot.status == "running") de.pulselibre.DashboardWorkerWatch.maintenanceNow()?.let {
                    append("\n").append(context.getString(R.string.aggregation_875_status_step, it))
                }
                if (maintenanceSnapshot.lastFailure.isNotBlank()) append("\n")
                    .append(context.getString(R.string.aggregation_859_status_last_error, maintenanceSnapshot.lastFailure))
                if (maintenanceSnapshot.blockers.isNotBlank()) append("\n")
                    .append(context.getString(R.string.aggregation_859_status_blockers, maintenanceSnapshot.blockers))
                append("\n").append(context.getString(R.string.aggregation_859_live_summary,
                    maintenanceSnapshot.liveDeleted, maintenanceSnapshot.liveProtectedWindows, liveBlocker))
                if (maintenanceSnapshot.backfillPending) append("\n")
                    .append(context.getString(R.string.aggregation_859_backfill_pending))
            }
        }
        layout.addView(TextView(context).apply {
            text = maintenanceStatus; textSize = 12f; setTextColor(palette.muted)
            setPadding(0, dp(4), 0, dp(8)); tag = "aggregation_859_maintenance_status"
        })
        val retention = RollupRetentionSettings.retention(context)
        fun daysLabel(days: Int) = when {
            days == 0 -> context.getString(R.string.rollup_unlimited)
            days % 365 == 0 -> context.resources.getQuantityString(R.plurals.rollup_years, days / 365, days / 365)
            else -> context.resources.getQuantityString(R.plurals.rollup_days, days, days)
        }
        fun retentionChoice(label: Int, choices: List<Int>, current: Int, tagName: String): Spinner {
            layout.addView(TextView(context).apply { text = context.getString(label); textSize = 12f; setTextColor(palette.muted); setPadding(0, dp(6), 0, 0) })
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, choices.map(::daysLabel))
                setSelection(choices.indexOf(current).coerceAtLeast(0)); tag = tagName; contentDescription = context.getString(label)
                layout.addView(this)
            }
        }
        val rawOptions = (RollupRetentionSettings.RAW_CHOICES + 3 + retention.rawDays).distinct().sorted()
        val rawChoice = retentionChoice(R.string.rollup_raw, rawOptions, retention.rawDays, "rollup_raw")
        fun saveRetention() = AggregationPreferences.save(context, AggregationPreferences.read(context)
            .copy(rawDays = rawOptions[rawChoice.selectedItemPosition]))
        var rawShown = retention.rawDays
        rawChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val days = rawOptions[position]
                if (days == rawShown) return
                // switching from "keep" to a limit deletes old single values: explicit confirmation (irreversible)
                if (days != 0 && (rawShown == 0 || days < rawShown)) {
                    AlertDialog.Builder(context).setTitle(R.string.rollup_confirm_title)
                        .setMessage(context.getString(R.string.rollup_confirm_msg, daysLabel(days)))
                        .setNegativeButton(R.string.action_cancel) { _, _ -> rawChoice.setSelection(rawOptions.indexOf(rawShown)) }
                        .setPositiveButton(R.string.rollup_confirm_ok) { _, _ -> rawShown = days; saveRetention() }
                        .setCancelable(false).show()
                } else { rawShown = days; saveRetention() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        val sleepDays = AggregationPreferences.read(context).sleepDays
        val sleepOptions = (listOf(0, 7, 14, 30, 90, 180, 365, 730) + sleepDays).distinct().sorted()
        val sleepChoice = retentionChoice(R.string.rollup_sleep, sleepOptions, sleepDays, "rollup_sleep")
        var sleepShown = sleepDays
        sleepChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val days = sleepOptions[position]
                if (days == sleepShown) return
                if (days != 0 && (sleepShown == 0 || days < sleepShown)) {
                    AlertDialog.Builder(context).setTitle(R.string.rollup_sleep_confirm_title)
                        .setMessage(context.getString(R.string.rollup_sleep_confirm_msg, daysLabel(days)))
                        .setNegativeButton(R.string.action_cancel) { _, _ -> sleepChoice.setSelection(sleepOptions.indexOf(sleepShown)) }
                        .setPositiveButton(R.string.rollup_confirm_ok) { _, _ ->
                            sleepShown = days
                            AggregationPreferences.save(context, AggregationPreferences.read(context).copy(sleepDays = days))
                        }
                        .setCancelable(false).show()
                } else {
                    sleepShown = days
                    AggregationPreferences.save(context, AggregationPreferences.read(context).copy(sleepDays = days))
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        // #859: independent controls for all five tiers. Changes are non-destructive;
        // already stored aggregates are not erased when a tier is disabled.
        val fineChoices = listOf(0, 3, 7, 10, 15, 30, 90, 180, 365, 730)
        for ((tier, label) in listOf(
            de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES to R.string.aggregation_859_five,
            de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES to R.string.aggregation_859_fifteen,
            de.pulselibre.datenaggregation.Resolution.HOUR to R.string.rollup_hour,
            de.pulselibre.datenaggregation.Resolution.THREE_HOURS to R.string.rollup_three,
            de.pulselibre.datenaggregation.Resolution.DAY to R.string.aggregation_859_day)) {
            val current = AggregationPreferences.read(context).tiers.getValue(tier)
            val title = TextView(context).apply {
                text = context.getString(label)
                textSize = 14f
                setTextColor(palette.muted)
                setPadding(0, dp(12), 0, 0)
            }
            layout.addView(title)
            val toggle = android.widget.CheckBox(context).apply {
                text = context.getString(R.string.aggregation_859_enabled)
                isChecked = current.enabled
                layout.addView(this)
            }
            val selectedDays = current.keepFor?.toDays()?.toInt() ?: 0
            val durations = (fineChoices + selectedDays).distinct().sorted()
            val duration = retentionChoice(R.string.aggregation_859_keep, durations, selectedDays,
                "aggregation_859_${tier.name}")
            fun persistFine() {
                val previous = AggregationPreferences.read(context)
                val days = durations[duration.selectedItemPosition]
                val rule = de.pulselibre.datenaggregation.Retention(toggle.isChecked,
                    if (days == 0) null else java.time.Duration.ofDays(days.toLong()))
                AggregationPreferences.save(context, previous.copy(
                    tiers = previous.tiers + (tier to rule)))
            }
            toggle.setOnCheckedChangeListener { _, _ -> persistFine() }
            duration.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?,
                                            position: Int, id: Long) = persistFine()
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        // #810 (owner 30.11.): how long connection diagnostics (attempts, reconnects, sessions) are kept
        val diagChoice = retentionChoice(R.string.diag_events_keep, DiagnosticEventRetention.CHOICES, DiagnosticEventRetention.days(context), "diag_events_keep")
        diagChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) =
                DiagnosticEventRetention.save(context, DiagnosticEventRetention.CHOICES[position])
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Owner 04.12.2026: how often the open History tab reloads (with / without new data)
        fun minutesChoice(label: Int, choices: List<Int>, current: Int, tagName: String, save: (Int) -> Unit) {
            layout.addView(TextView(context).apply { text = context.getString(label); textSize = 12f; setTextColor(palette.muted); setPadding(0, dp(6), 0, 0) })
            Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                    choices.map { context.getString(R.string.history_refresh_minutes, it) })
                setSelection(choices.indexOf(current).coerceAtLeast(0)); tag = tagName; contentDescription = context.getString(label)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = save(choices[position])
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
                layout.addView(this)
            }
        }
        minutesChoice(R.string.history_refresh_new_data, HistoryRefreshSettings.NEW_DATA_CHOICES,
            HistoryRefreshSettings.newDataMinutes(context), "history_refresh_new_data") { HistoryRefreshSettings.saveNewData(context, it) }
        minutesChoice(R.string.history_refresh_idle, HistoryRefreshSettings.IDLE_CHOICES,
            HistoryRefreshSettings.idleMinutes(context), "history_refresh_idle") { HistoryRefreshSettings.saveIdle(context, it) }

        heading(PlIcon.OVERVIEW, context.getString(R.string.appearance_heading))
        val themeChoice = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                ThemePreference.entries.map { context.getString(it.labelRes) })
            setSelection(AppAppearance.preference(context).ordinal)
            contentDescription = context.getString(R.string.appearance_theme_cd)
            layout.addView(this)
        }

        heading(PlIcon.OVERVIEW, context.getString(R.string.settings_language_heading), context.getString(R.string.settings_language_hint))
        val languageChoice = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                AppLanguage.entries.map { it.label(context) })
            setSelection(AppLanguageSettings.preference(context).ordinal)
            contentDescription = context.getString(R.string.settings_language_content_description)
            tag = "settings_language"
            layout.addView(this)
        }

        heading(PlIcon.STEPS, context.getString(R.string.activity_heading), context.getString(R.string.activity_info))
        val activitySettings = ActivityDetectionPreference.read(context)
        val (restSteps, sportSteps, activityWindow) = fieldRow(
            Triple(context.getString(R.string.activity_rest), "activity_rest_below", null),
            Triple(context.getString(R.string.activity_sport), "activity_sport_above", null),
            Triple(context.getString(R.string.activity_window), "activity_window_minutes", null))
        restSteps.setText(activitySettings.restBelowStepsPerMinute.toString())
        sportSteps.setText(activitySettings.sportAboveStepsPerMinute.toString())
        activityWindow.setText(activitySettings.windowMinutes.toString())

        val spo2Settings = SpO2DisplaySettings.read(context)
        heading(PlIcon.OXYGEN, context.getString(R.string.spo2_heading), context.getString(R.string.spo2_info, spo2Settings.bandLabel(),
            context.getString(if (spo2Settings.colorBandsEnabled) R.string.spo2_colors_on else R.string.spo2_colors_off)))
        val (spo2Green, spo2Orange) = fieldRow(
            Triple(context.getString(R.string.spo2_green_from), "spo2_display_green_from", null),
            Triple(context.getString(R.string.spo2_orange_from), "spo2_display_red_below", null))
        spo2Green.setText(spo2Settings.greenFrom.toString())
        spo2Orange.setText(spo2Settings.redBelow.toString())

        // Version / build: first thing in the settings so installed builds can be told apart.
        val versionInfo = AppVersionInfo.read(context)
        layout.addView(TextView(context).apply {
            text = versionInfo.detail()
            compoundDrawablePadding = dp(10)
            setCompoundDrawablesRelativeWithIntrinsicBounds(PlIcon.drawable(context, PlIcon.FIRMWARE, 22), null, null, null)
            textSize = 14f
            setTextColor(palette.ink)
            setTypeface(null, android.graphics.Typeface.BOLD)
            tag = "settings_version"
            contentDescription = context.getString(R.string.settings_version_cd, versionInfo.detail())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.tinted); cornerRadius = dp(12).toFloat()
            }
        })

        layout.addView(TextView(context).apply {
            text = context.getString(R.string.settings_developer)
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesRelativeWithIntrinsicBounds(PlIcon.drawable(context, PlIcon.IDENTITY, 18, palette.muted), null, null, null)
            textSize = 13f
            setTextColor(palette.muted)
            tag = "settings_developer"
            contentDescription = context.getString(R.string.settings_developer_cd)
            setPadding(dp(4), dp(8), dp(4), 0)
        })
        // Explanation of the violet tile border (moved here from the dashboard): calm info bar, full wording kept.
        layout.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.tinted); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), UnvalidatedFeatures.color(palette.dark))
            }
            tag = "settings_unvalidated_note"
            contentDescription = DomainText.tr(context, UnvalidatedFeatures.LEGEND)
            addView(PlIcon.view(context, PlIcon.INFO, 22), LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
            addView(TextView(context).apply { text = DomainText.tr(context, UnvalidatedFeatures.LEGEND); textSize = 12f; setTextColor(palette.ink)
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Destructive action sits apart at the end of the scrolling content, never next to "Speichern".
        heading(PlIcon.STORAGE, context.getString(R.string.delete_heading))
        val deleteButton = Button(context).apply {
            text = context.getString(R.string.delete_button)
            isAllCaps = false
            contentDescription = context.getString(R.string.delete_button_cd)
            setTextColor(palette.ink)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.TRANSPARENT); setStroke(dp(1), palette.muted); cornerRadius = dp(12).toFloat()
            }
            minHeight = dp(48)
        }
        layout.addView(deleteButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })

        fun barButton(label: String, filled: Boolean) = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            minHeight = dp(48)
            setTextColor(if (filled) Color.WHITE else palette.accent)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (filled) palette.primary else palette.tinted); cornerRadius = dp(12).toFloat()
            }
        }
        val closeButton = barButton(context.getString(R.string.action_close), false)
        val saveButton = barButton(context.getString(R.string.action_save), true)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            addView(closeButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(saveButton, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(-1, -2))
            layoutParams = ViewGroup.LayoutParams(-1, (context.resources.displayMetrics.heightPixels * 0.78f).toInt())
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.settings_title)
            .setView(container)
            .create()
        closeButton.setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener {
            deleteButton.setOnClickListener {
                // Two separate confirmations: scope first, then the irreversible final step.
                DialogProbe.track(AlertDialog.Builder(context)
                    .setTitle(R.string.delete_confirm_title)
                    .setMessage(R.string.delete_confirm_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_continue) { _, _ ->
                        DialogProbe.track(AlertDialog.Builder(context)
                            .setTitle(R.string.delete_final_title)
                            .setMessage(R.string.delete_final_message)
                            .setNegativeButton(R.string.action_cancel, null)
                            .setPositiveButton(R.string.delete_final_button) { _, _ ->
                                // Only profile data goes; SpO2 thresholds and the validation gate share this store and stay.
                                val edit = p.edit()
                                p.all.keys.filter { it !in SpO2DisplaySettings.PRESERVED_KEYS }.forEach { edit.remove(it) }
                                edit.apply()
                                // Custom image and step-goal history are private profile data and must be removed with the profile.
                                StepGoalSettings.clear(context)
                                if (!AvatarStore.remove(context)) {
                                    Toast.makeText(context, R.string.avatar_error_saving, Toast.LENGTH_LONG).show()
                                }
                                onSaved()
                                dialog.dismiss()
                            }.create()).show()
                    }.create()).show()
            }
            saveButton.setOnClickListener {
                fun intValue(v: EditText, min: Int, max: Int): Boolean =
                    v.text.isBlank() || v.text.toString().toIntOrNull()?.let { it in min..max } == true
                fun stepGoalValue(v: EditText): Boolean =
                    v.text.isBlank() || de.pulselibre.localStepGoal(v.text.toString()) != null
                fun decimalValue(v: EditText, min: Double, max: Double): Boolean =
                    v.text.isBlank() || v.text.toString().replace(',', '.').toDoubleOrNull()?.let { it in min..max } == true
                if (!intValue(height, 50, 250) || !decimalValue(weight, 15.0, 400.0) ||
                    !stepGoalValue(stepGoal) || !decimalValue(sleepGoal, 1.0, 16.0) ||
                    !intValue(resting, 25, 220) ||
                    !intValue(energyDeficit, EnergyLevelForecast.MIN_DEFICIT_KCAL, EnergyLevelForecast.MAX_DEFICIT_KCAL) ||
                    !intValue(energyIntake, 800, 8_000) ||
                    restSteps.text.toString().toIntOrNull()?.let { it !in 0..99 } != false ||
                    sportSteps.text.toString().toIntOrNull()?.let { it !in 1..300 } != false ||
                    activityWindow.text.toString().toIntOrNull()?.let { it !in 2..15 } != false ||
                    (restSteps.text.toString().toIntOrNull() ?: 100) >= (sportSteps.text.toString().toIntOrNull() ?: 0) ||
                    spo2Green.text.toString().toIntOrNull()?.let { it !in 2..100 } != false ||
                    spo2Orange.text.toString().toIntOrNull()?.let { it !in 1 until (spo2Green.text.toString().toIntOrNull() ?: 0) } != false) {
                    Toast.makeText(context, R.string.settings_validation_toast, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                AutoStartRecording.save(context, autoStart.isChecked)
                BackgroundActivityDetection.save(context, backgroundActivityDetection.isChecked)
                de.pulselibre.positiontracking.PositionTracking.setEnabled(context, gpsTrack.isChecked)
                de.pulselibre.activities.PlaceNameLookup.setEnabled(context, placeNames.isChecked)
                // #803/1: switching off ends a running track at once
                if (!gpsTrack.isChecked) PositionTrackFollow.follow(context, false)
                ActivityDetectionPreference.save(context, ActivityDetectionSettings(
                    restBelowStepsPerMinute = restSteps.text.toString().toInt(),
                    sportAboveStepsPerMinute = sportSteps.text.toString().toInt(),
                    windowMinutes = activityWindow.text.toString().toInt()
                ))
                SpO2DisplaySettings.save(context, SpO2DisplaySettings(
                    greenFrom = spo2Green.text.toString().toInt(),
                    redBelow = spo2Orange.text.toString().toInt()
                ))
                val edit = p.edit()
                fun save(key: String, value: String) { edit.putString(key, value) }
                save("display_name", name.text.toString().trim().take(60))
                save("gender", genderOptions[gender.selectedItemPosition].first)
                // age_years / birth_year of older versions stay untouched; only a chosen birth date is written.
                birthDate?.let { save("birth_date", it.toString()) }
                save("height_cm", height.text.toString().trim())
                save("weight_kg", weight.text.toString().trim().replace(',', '.'))
                save("step_goal", stepGoal.text.toString().trim())
                StepGoalSettings.recordProfileGoal(context, stepGoal.text.toString().trim(), java.time.LocalDate.now())
                save("wrist", wristOptions[handedness.selectedItemPosition].first)
                save("units", unitOptions[units.selectedItemPosition].first)
                save("sleep_goal_hours", sleepGoal.text.toString().trim().replace(',', '.'))
                save("resting_hr", resting.text.toString().trim())
                save("profile_note", notes.text.toString().trim().take(300))
                edit.putBoolean(EnergyLevelPreferences.DISPLAY, energyDisplay.isChecked)
                edit.putBoolean(EnergyLevelPreferences.GOAL, energyGoal.isChecked)
                save(EnergyLevelPreferences.FORMULA, formulaParameters[energyFormula.selectedItemPosition].first)
                edit.putInt(EnergyLevelPreferences.DEFICIT, energyDeficit.text.toString().toIntOrNull()
                    ?: EnergyLevelForecast.DEFAULT_DEFICIT_KCAL)
                save(EnergyLevelPreferences.ACTIVITY, activityLevels[energyActivity.selectedItemPosition].first)
                edit.putBoolean(EnergyLevelPreferences.CALIBRATION, energyCalibration.isChecked)
                save(EnergyLevelPreferences.INTAKE, energyIntake.text.toString().trim())
                edit.apply()
                onSaved()
                Toast.makeText(context, R.string.settings_saved_toast, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                AppAppearance.save(context, ThemePreference.entries[themeChoice.selectedItemPosition])
                AppLanguage.entries[languageChoice.selectedItemPosition].let { chosen ->
                    if (chosen != AppLanguageSettings.preference(context)) AppLanguageSettings.save(context, chosen)
                }
            }
        }
        DialogProbe.track(dialog).show()
    }
}
