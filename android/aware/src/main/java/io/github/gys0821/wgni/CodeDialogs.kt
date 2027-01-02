package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView

internal class CodeDialogs(private val activity: Activity, private val codes: FixedCodes) {
    private var current: AlertDialog? = null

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

    private fun title(host: Boolean) = if (host) R.string.host_code else R.string.receiver_code

    fun reveal(host: Boolean) {
        val code = try {
            codes.read(host)
        } catch (_: Exception) {
            show(AlertDialog.Builder(activity).setMessage(R.string.storage_error)
                .setPositiveButton(android.R.string.ok, null).create())
            return
        }
        show(AlertDialog.Builder(activity).setTitle(title(host))
            .setMessage(code.chunked(4).joinToString(" "))
            .setPositiveButton(android.R.string.ok, null).create())
    }

    fun forget(host: Boolean) {
        val prompt = activity.getString(R.string.forget_confirm, activity.getString(title(host)))
        val dialog = AlertDialog.Builder(activity).setTitle(prompt)
        if (!host && ClassicMemory(activity, codes).devices().isNotEmpty()) dialog.setMessage(R.string.forget_help)
        show(dialog
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.forget) { _, _ ->
                if (Link.provider == null) {
                    val removed = runCatching { codes.forget(host) }.isSuccess
                    Link.show(if (removed) R.string.idle else R.string.storage_error)
                }
            }.create())
    }

    fun edit(host: Boolean) {
        val view = activity.layoutInflater.inflate(R.layout.code_editor, null, false)
        view.findViewById<TextView>(R.id.code_notice).setText(if (host) R.string.fixed_notice else R.string.receiver_safety)
        val input = view.findViewById<EditText>(R.id.fixed_input)
        val visible = view.findViewById<CheckBox>(R.id.show_input)
        visible.setOnCheckedChangeListener { _, checked ->
            input.transformationMethod = if (checked) null else PasswordTransformationMethod.getInstance()
            input.setSelection(input.length())
        }
        view.findViewById<Button>(R.id.generate).apply {
            visibility = if (host) View.VISIBLE else View.GONE
            setOnClickListener {
                input.setText(PairCode.generate())
                input.setSelection(input.length())
                visible.isChecked = true
            }
        }
        val dialog = AlertDialog.Builder(activity).setTitle(title(host))
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null).create()
        show(dialog)
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        input.limitCode(view.findViewById(R.id.fixed_count), PairCode.LENGTH, R.string.fixed_invalid,
            allowLetters = true) { save.isEnabled = it == CodeState.COMPLETE }
        save.setOnClickListener {
            if (!save.isEnabled || Link.provider != null) return@setOnClickListener
            val code = PairCode.parseFixed(input.text.toString())
            if (code == null) {
                input.error = activity.getString(R.string.fixed_invalid)
                return@setOnClickListener
            }
            try {
                codes.save(host, code)
            } catch (_: Exception) {
                input.error = activity.getString(R.string.storage_error)
                return@setOnClickListener
            }
            input.text.clear()
            dismiss()
            Link.show(R.string.idle)
        }
    }
}
