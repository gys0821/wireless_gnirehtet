package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.ScrollView
import java.util.Locale

internal class TimerControls(
    private val activity: Activity,
    private val codes: () -> FixedCodes,
    private val refresh: () -> Unit
) {
    private val controls = activity.findViewById<View>(R.id.timer_controls)
    private val settings = RelaySettings(activity)
    private val setupToggle = activity.findViewById<Button>(R.id.timer_setup_toggle)
    private val mode = activity.findViewById<Button>(R.id.timer_mode)
    private var expanded = false
    private var needsSetup = false
    private var wasLive = false
    private var restoring = false
    private val fields = activity.findViewById<View>(R.id.timer_fields)
    private val setup = activity.findViewById<View>(R.id.timer_setup_fields)
    private val auto = activity.findViewById<CheckBox>(R.id.timer_auto_start)
    private val commandTitle = activity.findViewById<TextView>(R.id.timer_command_title)
    private val python = activity.findViewById<View>(R.id.timer_python)
    private val command = activity.findViewById<TextView>(R.id.timer_setup_command)
    private val autoWarning = activity.findViewById<View>(R.id.timer_auto_warning)
    private val pin = activity.findViewById<EditText>(R.id.timer_pin)
    private val forget = activity.findViewById<Button>(R.id.timer_forget)
    private val enabled = activity.findViewById<CheckBox>(R.id.timer_enabled)
    private val duration = activity.findViewById<View>(R.id.timer_duration_fields)
    private val minutes = activity.findViewById<EditText>(R.id.timer_minutes)
    private val durationLabel = activity.findViewById<TextView>(R.id.timer_duration_label)
    private val status = activity.findViewById<View>(R.id.timer_status)
    private val actions = activity.findViewById<View>(R.id.timer_actions)
    private val apply = activity.findViewById<Button>(R.id.timer_apply)
    private val disable = activity.findViewById<Button>(R.id.timer_disable)
    private val presets = mapOf(R.id.quick_15 to 15, R.id.quick_30 to 30, R.id.quick_60 to 60)
        .mapKeys { activity.findViewById<Button>(it.key) }
    private var dialog: AlertDialog? = null
    private var rejectedPin = false
    val autoStart get() = settings.autoStart
    val selected get() = enabled.isChecked || settings.requested || autoStart || pin.length() != 0 || rejectedPin

    init {
        for ((button, value) in presets) {
            button.text = activity.getString(R.string.quick_minutes, value)
            button.setOnClickListener {
                minutes.setText(String.format(Locale.ROOT, "%d", value))
                minutes.setSelection(minutes.length())
                minutes.error = null
            }
        }
        minutes.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val value = s.toString().toIntOrNull()
                for ((button, duration) in presets) button.isSelected = value == duration
            }
        })
        pin.limitCode(activity.findViewById(R.id.timer_pin_count), FixedCodes.PIN_LENGTH, R.string.timer_pin_invalid) {
            rejectedPin = it == CodeState.REJECTED
            if (setup.isShown) renderMode(codes().hasPin())
        }
        restoreDuration()
        setupToggle.setOnClickListener {
            expanded = !expanded
            refresh()
            if (expanded) scrollToSection(setupToggle, setup)
        }
        auto.show(BuildConfig.APP_ROUTES)
        auto.setOnClickListener {
            settings.autoStart = auto.isChecked
            refresh()
        }
        enabled.setOnCheckedChangeListener { _, _ ->
            if (!restoring && Link.provider == null) refresh()
        }
        enabled.setOnClickListener { if (enabled.isChecked) scrollToSection(enabled, fields) }
        mode.setOnClickListener {
            if (selected) {
                settings.useRegular()
                clearPin()
                enabled.isChecked = false
                minutes.error = null
            } else {
                settings.request()
            }
            expanded = false
            refresh()
        }
        forget.setOnClickListener {
            try {
                codes().forgetPin()
                if (settings.requested) settings.request()
                clearPin()
                refresh()
            } catch (_: Exception) {
                pin.error = activity.getString(R.string.timer_pin_error)
            }
        }
        apply.setOnClickListener {
            val value = readMinutes() ?: return@setOnClickListener
            if (alarmAllowed()) Link.changeTimer?.invoke(value)
        }
        disable.setOnClickListener {
            minutes.error = null
            Link.changeTimer?.invoke(0)
        }
    }

    private fun restoreDuration() {
        val value = settings.minutes
        restoring = true
        enabled.isChecked = value > 0
        restoring = false
        if (value > 0) minutes.setText(String.format(Locale.ROOT, "%d", value))
    }

    private fun scrollToSection(header: View, panel: View) {
        controls.post {
            if (Link.provider == null && panel.isShown) {
                activity.findViewById<ScrollView>(R.id.options_scroll)
                    .smoothScrollTo(0, controls.top + header.top)
            }
        }
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun recovering() = when (Link.message) {
        R.string.timer_relay_error, R.string.timer_pin_error, R.string.timer_relay_lost -> settings.requested
        R.string.termux_permission, R.string.termux_unavailable,
        R.string.termux_launch_failed, R.string.termux_timeout, R.string.termux_busy -> autoStart
        else -> false
    }

    private fun renderMode(saved: Boolean) {
        val managed = selected
        val automatic = autoStart
        setupToggle.setText(when {
            !managed -> R.string.timer_regular_status
            !settings.verified || !saved || rejectedPin || pin.length() > 0 || recovering() -> R.string.timer_setup_status
            automatic -> R.string.timer_auto_status
            else -> R.string.timer_controlled_status
        })
        mode.show(managed || saved)
        mode.setText(if (managed) R.string.timer_regular else R.string.timer_use_saved)
        // Keep the interactive launcher for first use. Explicit mode flags
        // also update the saved manual mode in Termux.
        commandTitle.setText(if (automatic) R.string.timer_setup_once else R.string.timer_before_sharing)
        val script = activity.getString(when {
            automatic -> R.string.timer_auto_command
            managed -> R.string.timer_managed_command
            saved -> R.string.timer_regular_command
            else -> R.string.timer_command
        })
        if (command.text.toString() != script) command.text = script
        python.show(managed && (!saved || !settings.verified || Link.message == R.string.termux_timeout))
        autoWarning.show(automatic)
    }

    fun render(available: Boolean, running: Boolean) {
        val live = available && running && Link.changeTimer != null
        val idle = available && !running
        if (live) wasLive = true
        if (!running && wasLive) {
            wasLive = false
            restoreDuration()
        }
        controls.show(idle || live)
        enabled.show(idle)
        setupToggle.show(idle)
        if (idle) {
            val saved = codes().hasPin()
            // Opening the timer alone should not unfold the relay settings.
            // prepare() still opens and focuses a missing PIN before sharing.
            val required = recovering() || ((settings.requested || autoStart) && !saved)
            if (required && !needsSetup) expanded = true
            needsSetup = required
            renderMode(saved)
            auto.isChecked = autoStart
            pin.setHint(if (saved) R.string.timer_pin_saved else R.string.timer_pin_hint)
            forget.show(saved)
            setupToggle.isSelected = expanded
            setupToggle.stateDescription = activity.getString(
                if (expanded) R.string.relay_expanded else R.string.relay_collapsed)
        } else {
            expanded = false
            needsSetup = false
            clearPin()
        }
        if (!live && !idle) dismiss()
        val showTimer = live || (idle && enabled.isChecked)
        fields.show(showTimer)
        duration.show(showTimer)
        setup.show(idle && expanded)
        durationLabel.setText(if (live) R.string.timer_duration_live else R.string.timer_duration)
        status.show(live && Link.timerPending)
        actions.show(live)
        val timed = Link.deadlineMs != null
        apply.setText(if (timed) R.string.timer_apply else R.string.timer_start)
        disable.show(timed)
        for (view in listOf(minutes, apply, disable) + presets.keys) view.isEnabled = !Link.timerPending
    }

    fun clearPin() {
        rejectedPin = false
        pin.text.clear()
        pin.error = null
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    private fun readMinutes(): Int? {
        val value = minutes.text.toString().toIntOrNull()
        if (value == null || value !in 1..ShareTimer.MAX_MINUTES) {
            minutes.requestFocus()
            minutes.error = activity.getString(R.string.timer_duration_invalid)
            return null
        }
        return value
    }

    fun prepare(intent: Intent): Boolean {
        val value = if (enabled.isChecked) readMinutes() ?: return false else 0
        val digits = pin.text.toString()
        val useSaved = digits.isEmpty() && codes().hasPin()
        if (rejectedPin || (!useSaved && !codes().validPin(digits))) {
            expanded = true
            refresh()
            pin.requestFocus()
            pin.error = activity.getString(R.string.timer_pin_invalid)
            return false
        }
        if (value > 0 && !alarmAllowed()) return false
        try {
            if (!useSaved) codes().savePin(digits)
            if (!useSaved || !settings.requested) settings.request()
        } catch (_: Exception) {
            expanded = true
            refresh()
            pin.error = activity.getString(R.string.timer_pin_error)
            return false
        }
        intent.putExtra(ShareTimer.MINUTES, value)
        if (settings.autoStart) intent.putExtra(TermuxRelay.AUTO, true)
        return true
    }

    private fun alarmAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 31 ||
            activity.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true) return true
        val settings = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${activity.packageName}"))
        dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.timer_label)
            .setMessage(R.string.timer_alarm_reason)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.timer_alarm_settings) { _, _ ->
                try {
                    activity.startActivity(settings)
                } catch (_: RuntimeException) {
                    minutes.error = activity.getString(R.string.timer_alarm_unavailable)
                }
            }.show()
        return false
    }
}
