package io.github.gys0821.wgni

import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.widget.EditText
import android.widget.TextView

internal enum class CodeState { INCOMPLETE, COMPLETE, REJECTED }

internal fun EditText.limitCode(
    counter: TextView, limit: Int, invalid: Int, allowLetters: Boolean = false, onChange: (CodeState) -> Unit
) {
    var rejection: String? = null
    fun update() {
        val count = length()
        val state = when {
            rejection != null -> CodeState.REJECTED
            count == limit -> CodeState.COMPLETE
            else -> CodeState.INCOMPLETE
        }
        val complete = state == CodeState.COMPLETE
        counter.text = context.getString(R.string.input_count, count, limit)
        counter.contentDescription = context.getString(R.string.input_progress, count, limit)
        counter.setTextColor(context.getColor(when (state) {
            CodeState.COMPLETE -> R.color.focus
            CodeState.INCOMPLETE -> R.color.secondary
            CodeState.REJECTED -> R.color.danger
        }))
        counter.setCompoundDrawablesRelativeWithIntrinsicBounds(if (complete) R.drawable.ic_check else 0, 0, 0, 0)
        rejection?.let { error = it }
        onChange(state)
    }

    val validate = InputFilter { source, start, end, dest, from, to ->
        val input = source.subSequence(start, end)
        val compact = if (allowLetters && ' ' in input) input.toString().replace(" ", "") else input
        val available = limit - (dest.length - (to - from))
        val valid = if (allowLetters) compact.all(PairCode::isCodeChar) else compact.all { it in '0'..'9' }
        when {
            // Never truncate a pasted credential or submit the previous one.
            // Rejecting an insertion may leave the text untouched and skip TextWatcher.
            !valid || (compact.length > available && compact.length > 1) -> {
                rejection = if (valid) context.getString(R.string.input_too_long, limit) else context.getString(invalid)
                update()
                dest.subSequence(from, to)
            }
            input.isNotEmpty() && compact.isEmpty() -> dest.subSequence(from, to)
            else -> {
                if (compact.length <= available && rejection != null) {
                    rejection = null
                    error = null
                }
                if (compact.length != input.length) compact else null
            }
        }
    }
    filters = arrayOf(validate, InputFilter.LengthFilter(limit))
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = update()
    })
    update()
}
