package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

internal class ClassicDeviceDialogs(
    private val activity: Activity,
    private val codes: () -> FixedCodes,
    private val refresh: () -> Unit
) {
    private val panel = activity.findViewById<View>(R.id.classic_reconnect_controls)
    private val option = activity.findViewById<CheckBox>(R.id.classic_saved)
    private val hint = activity.findViewById<TextView>(R.id.classic_saved_hint)
    private val row = activity.findViewById<View>(R.id.classic_device_row)
    private val picker = activity.findViewById<Button>(R.id.classic_device_pick)
    private val rename = activity.findViewById<Button>(R.id.classic_device_alias)
    private val remove = activity.findViewById<Button>(R.id.classic_device_delete)
    private val options = activity.getSharedPreferences("choices", Context.MODE_PRIVATE)
    private val memory get() = ClassicMemory(activity, codes())
    private var current: AlertDialog? = null

    init {
        picker.setOnClickListener { pick() }
        activity.findViewById<Button>(R.id.classic_device_add).setOnClickListener { edit(null) }
        rename.setOnClickListener { memory.devices().firstOrNull()?.let(::edit) }
        remove.setOnClickListener { memory.devices().firstOrNull()?.let(::confirmRemoval) }
    }

    fun render(show: Boolean, host: Boolean) {
        panel.visibility = if (show) View.VISIBLE else View.GONE
        if (!show || host) {
            dismiss()
            picker.text = ""
            row.visibility = View.GONE
        }
        if (!show) {
            return
        }
        option.setOnClickListener {
            if (!Link.canEditAppRoutes) return@setOnClickListener
            if (host) options.skipClassicVisibility = option.isChecked
            else memory.useSaved = option.isChecked
        }
        if (host) {
            option.visibility = View.VISIBLE
            option.setText(R.string.bt_skip_visibility)
            option.isChecked = options.skipClassicVisibility
            hint.setText(R.string.bt_skip_visibility_hint)
            return
        }
        val selected = memory.devices().firstOrNull()
        row.visibility = View.VISIBLE
        option.setText(R.string.bt_saved_connect)
        option.isChecked = memory.useSaved
        hint.setText(if (selected == null) R.string.bt_saved_empty else R.string.bt_saved_connect_hint)
        picker.text = selected?.label().orEmpty()
        for (view in listOf(option, picker, rename, remove)) {
            view.visibility = if (selected == null) View.GONE else View.VISIBLE
        }
    }

    fun dismiss() {
        current?.dismiss()
        current = null
    }

    private fun show(dialog: AlertDialog) {
        dismiss()
        current = dialog
        dialog.setOnDismissListener { if (current === dialog) current = null }
        dialog.show()
    }

    private fun update(change: ClassicMemory.() -> Unit) {
        if (!Link.canEditAppRoutes) return
        try {
            memory.change()
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.storage_error, Toast.LENGTH_LONG).show()
            return
        }
        dismiss()
        refresh()
    }

    private fun pick() {
        if (!Link.canEditAppRoutes) return
        val devices = memory.devices()
        if (devices.isEmpty()) return refresh()
        val labels = devices.map { it.label() }.toTypedArray()
        show(AlertDialog.Builder(activity)
            .setTitle(R.string.bt_saved_devices)
            .setSingleChoiceItems(labels, 0) { _, index ->
                update { select(devices[index].address) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create())
    }

    private fun input(label: Int, limit: Int) = EditText(activity).apply {
        setHint(label)
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(InputFilter.LengthFilter(limit))
    }

    private fun edit(device: SavedClassicProvider?) {
        if (!Link.canEditAppRoutes) return
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val address = if (device != null) null else input(R.string.bt_device_address_hint, 17).apply {
            inputType = inputType or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            container.addView(this)
        }
        val alias = input(R.string.bt_device_alias_hint, ClassicMemory.ALIAS_LENGTH).apply {
            setText(device?.alias.orEmpty())
            setSelection(length())
            container.addView(this)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (device == null) R.string.bt_device_add else R.string.bt_device_alias)
            .setMessage(device?.address)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .create()
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = alias.text.toString()
            if (device != null) {
                update { rename(device.address, name) }
            } else {
                val normalized = requireNotNull(address).text.toString().trim().uppercase()
                if (!BluetoothAdapter.checkBluetoothAddress(normalized)) {
                    address.error = activity.getString(R.string.bt_device_address_invalid)
                    return@setOnClickListener
                }
                update { add(normalized, name) }
            }
        }
    }

    private fun confirmRemoval(device: SavedClassicProvider) {
        if (!Link.canEditAppRoutes) return
        show(AlertDialog.Builder(activity)
            .setTitle(R.string.bt_device_delete)
            .setMessage(activity.getString(R.string.bt_device_delete_confirm, device.label()))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.bt_device_delete) { _, _ -> update { remove(device.address) } }
            .create())
    }
}
