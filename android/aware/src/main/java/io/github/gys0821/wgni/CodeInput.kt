package io.github.gys0821.wgni

import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.widget.EditText
import android.widget.TextView

// Reject an oversized paste as a whole. Silently saving just its prefix would
// leave the peer or the Termux relay using a different credential.
internal fun EditText.limitCode(counter: TextView, limit: Int, invalid: Int,
                                allowLetters: Boolean = false, onChange: (Boolean) -> Unit = {}) {
    val validate = InputFilter { source, start, end, dest, from, to ->
        val input = source.subSequence(start, end)
        val compact = if (allowLetters && ' ' in input) input.toString().replace(" ", "") else input
        val available = limit - (dest.length - (to - from))
        val valid = if (allowLetters) compact.all(PairCode::isCodeChar) else compact.all { it in '0'..'9' }
        when {
            !valid || (compact.length > available && compact.length > 1) -> {
                error = context.getString(invalid)
                dest.subSequence(from, to)
            }
            compact.length != input.length -> compact
            else -> null
        }
    }
    filters = arrayOf(validate, InputFilter.LengthFilter(limit))
    fun update() {
        val count = length()
        val complete = count == limit
        counter.text = context.getString(R.string.input_count, count, limit)
        counter.contentDescription = context.getString(R.string.input_progress, count, limit)
        counter.setTextColor(context.getColor(if (complete) R.color.focus else R.color.secondary))
        counter.setCompoundDrawablesRelativeWithIntrinsicBounds(if (complete) R.drawable.ic_check else 0, 0, 0, 0)
        onChange(complete)
    }
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = update()
    })
    update()
}
