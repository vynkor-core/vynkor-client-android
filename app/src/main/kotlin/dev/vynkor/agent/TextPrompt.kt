package dev.vynkor.agent

import android.app.Activity
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** One-field dialog; [onOk] gets the trimmed text, blank included. */
internal fun Activity.askText(
    @StringRes title: Int,
    @StringRes hint: Int,
    value: String = "",
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    onOk: (String) -> Unit,
) {
    val input = EditText(this)
    input.setHint(hint)
    input.inputType = inputType
    input.setText(value)
    input.setSelection(input.text.length)
    val holder = FrameLayout(this)
    val pad = (24 * resources.displayMetrics.density).toInt()
    holder.setPadding(pad, pad, pad, 0)
    holder.addView(input)
    MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setView(holder)
        .setPositiveButton(android.R.string.ok) { _, _ -> onOk(input.text.toString().trim()) }
        .setNegativeButton(R.string.cancel, null)
        .show()
}
