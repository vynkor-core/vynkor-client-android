package dev.vynkor.agent

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.SecurityStore
import dev.vynkor.agent.databinding.ActivitySecurityBinding

/**
 * «Безопасность»: app lock, its PIN and the time to the next request.
 *
 * The lock always has a PIN: it cannot be switched on without one, and only
 * the one who knows it (or has the finger) can switch it off or change it.
 */
class SecurityActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySecurityBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySecurityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.relockSlider.value = SecurityStore.get(this).relockMinutes.coerceIn(1, 60).toFloat()
        binding.relockSlider.setLabelFormatter { getString(R.string.minutes_fmt, it.toInt()) }
        render()

        binding.appLockSwitch.setOnClickListener {
            val on = binding.appLockSwitch.isChecked
            // the switch follows the lock, not the finger: the question may be cancelled
            render()
            if (on) choosePin { turnOn(it) } else authorize { turnOff() }
        }
        binding.changePin.setOnClickListener {
            authorize {
                choosePin {
                    SecurityStore.setPin(this, it)
                    render()
                    snack(R.string.pin_saved)
                }
            }
        }
        binding.relockSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) SecurityStore.setRelockMinutes(this, value.toInt())
        }
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
        render()
    }

    private fun render() {
        val settings = SecurityStore.get(this)
        binding.appLockSwitch.isChecked = settings.enabled
        binding.lockOptions.visibility = if (settings.enabled) View.VISIBLE else View.GONE
        binding.pinState.setText(if (settings.hasPin) R.string.pin_state_set else R.string.pin_state_absent)
        binding.changePin.setText(if (settings.hasPin) R.string.pin_change else R.string.pin_set)
    }

    private fun turnOn(pin: String) {
        SecurityStore.setPin(this, pin)
        SecurityStore.setEnabled(this, true)
        AppLock.unlocked = true // the one who set it is already in
        render()
        snack(R.string.lock_enabled)
    }

    private fun turnOff() {
        SecurityStore.setEnabled(this, false)
        // the next lock starts with a new PIN, not with a forgotten one
        SecurityStore.setPin(this, null)
        AppLock.unlocked = true
        render()
    }

    /** Runs [then] once the current PIN is entered or the finger recognized. */
    private fun authorize(then: () -> Unit) {
        val settings = SecurityStore.get(this)
        val finger = canUseFingerprint()
        if (!settings.hasPin) {
            // a lock from before the PIN became required
            if (finger) askFingerprint(R.string.security_confirm, then) else then()
            return
        }
        val pin = pinField(R.string.pin_current_hint)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_confirm)
            .setView(column(pin))
            .setPositiveButton(R.string.continue_button, null)
            .setNegativeButton(R.string.cancel, null)
            .apply { if (finger) setNeutralButton(R.string.use_fingerprint) { _, _ -> askFingerprint(R.string.security_confirm, then) } }
            .create()
        dialog.showChecked {
            val wait = SecurityStore.lockoutRemainingMs(this)
            when {
                wait > 0 -> pin.error = getString(R.string.pin_locked_wait_fmt, (wait + 999) / 1000)
                SecurityStore.verify(this, pin.text()) -> {
                    SecurityStore.registerSuccess(this)
                    dialog.dismiss()
                    then()
                }
                else -> {
                    SecurityStore.registerFailure(this)
                    pin.editText?.setText("")
                    pin.error = getString(R.string.pin_wrong)
                }
            }
        }
    }

    private fun choosePin(onChosen: (String) -> Unit) {
        val first = pinField(R.string.pin_new_hint)
        val second = pinField(R.string.pin_repeat_hint)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_choose_title)
            .setMessage(R.string.pin_choose_message)
            .setView(column(first, second))
            .setPositiveButton(R.string.pin_save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.showChecked {
            first.error = if (first.text().length < MIN_PIN_LENGTH) getString(R.string.pin_too_short) else null
            second.error = if (first.text() != second.text()) getString(R.string.pin_mismatch) else null
            if (first.error == null && second.error == null) {
                dialog.dismiss()
                onChosen(first.text())
            }
        }
    }

    /** The positive button checks the input and leaves the dialog open when it is wrong. */
    private fun AlertDialog.showChecked(onOk: () -> Unit) {
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        show()
        getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { onOk() }
    }

    private fun pinField(hintRes: Int) = TextInputLayout(this).apply {
        hint = getString(hintRes)
        addView(
            TextInputEditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_PIN_LENGTH))
            },
        )
    }

    private fun TextInputLayout.text() = editText?.text?.toString().orEmpty()

    private fun column(vararg fields: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 3, pad, 0)
        fields.forEach { addView(it) }
    }

    private companion object {
        const val MIN_PIN_LENGTH = 4
        const val MAX_PIN_LENGTH = 16
    }
}
