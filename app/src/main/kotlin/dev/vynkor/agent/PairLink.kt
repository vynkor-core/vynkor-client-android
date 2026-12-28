package dev.vynkor.agent

import android.content.Intent
import android.text.InputType
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.PairingPayload

/**
 * Pairing without a camera: the link the computer copies next to its QR code.
 * A pasted link comes from outside, so it is confirmed like a tapped one. The
 * form with keys and tokens is for people who set up a host by hand.
 */
internal fun AppCompatActivity.askPairingLink(onApplied: (HostProfile) -> Unit) {
    val field = TextInputLayout(this).apply {
        hint = getString(R.string.pair_link_hint)
        addView(TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        })
    }
    val holder = FrameLayout(this).apply {
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 3, pad, 0)
        addView(field)
    }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.pair_link_title)
        .setMessage(R.string.pair_link_message)
        .setView(holder as View)
        .setPositiveButton(R.string.connect_button, null)
        .setNegativeButton(R.string.cancel, null)
        .setNeutralButton(R.string.for_developers) { _, _ ->
            startActivity(Intent(this, ProfileActivity::class.java))
        }
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val link = field.editText?.text?.toString()?.trim().orEmpty()
        if (!link.startsWith("${PairingPayload.SCHEME}://")) {
            field.error = getString(R.string.pair_link_wrong)
            return@setOnClickListener
        }
        when (val decision = PairingApplier.handle(this, link, external = true, onApplied)) {
            is PairingApplier.Decision.Rejected -> field.error = decision.reason
            else -> dialog.dismiss()
        }
    }
}
