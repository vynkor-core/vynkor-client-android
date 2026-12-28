package dev.vynkor.agent

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.snackbar.Snackbar
import dev.vynkor.agent.AppLock
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.SecurityStore
import dev.vynkor.agent.databinding.ActivityLockBinding

/**
 * Full-screen lock: shown by the gate whenever the app is locked. Offers the
 * PIN and/or the fingerprint. Back = move to background,
 * not exit; five wrong PINs close the app.
 */
class LockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLockBinding
    private var failedAttempts = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityLockBinding.inflate(layoutInflater)
        enableEdgeToEdge()
        setContentView(binding.root)
        applyInsetPadding()

        val settings = SecurityStore.get(this)
        if (!settings.enabled) {
            // Stale launch while the feature was being turned off.
            AppLock.unlocked = true
            finish()
            return
        }
        val canFingerprint = canUseFingerprint()

        binding.pinLayout.visibility =
            if (settings.hasPin) android.view.View.VISIBLE else android.view.View.GONE
        binding.unlockButton.visibility = binding.pinLayout.visibility
        binding.fingerprintButton.visibility =
            if (canFingerprint) android.view.View.VISIBLE else android.view.View.GONE

        binding.lockPrompt.setText(
            when {
                !canFingerprint -> R.string.pin_unlock_prompt
                !settings.hasPin -> R.string.finger_prompt
                else -> R.string.locked_subtitle
            },
        )

        binding.unlockButton.setOnClickListener { verifyPin() }
        binding.pinInput.setOnEditorActionListener { _, _, _ ->
            verifyPin(); true
        }
        binding.fingerprintButton.setOnClickListener { launchFingerprint() }

        // No PIN configured → behave like before: prompt for the finger right away.
        if (!settings.hasPin && canFingerprint) {
            launchFingerprint()
        } else if (!settings.hasPin) {
            // Nothing to authenticate with — should not happen (the gate passes
            // through), but never brick the user behind a dead lock screen.
            onSuccess()
        }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })
    }

    private fun verifyPin() {
        val waitMs = SecurityStore.lockoutRemainingMs(this)
        if (waitMs > 0) {
            binding.pinInput.setText("")
            Snackbar.make(
                binding.root,
                getString(R.string.pin_locked_wait_fmt, (waitMs + 999) / 1000),
                Snackbar.LENGTH_LONG,
            ).show()
            return
        }
        val pin = binding.pinInput.text?.toString().orEmpty()
        if (SecurityStore.verify(this, pin)) {
            onSuccess()
            return
        }
        failedAttempts++
        val lockedUntil = SecurityStore.registerFailure(this)
        binding.errorText.visibility = android.view.View.VISIBLE
        binding.pinInput.setText("")
        if (lockedUntil > 0 || failedAttempts >= MAX_ATTEMPTS) {
            Snackbar.make(binding.root, R.string.too_many_attempts, Snackbar.LENGTH_LONG).show()
            finishAffinity()
        }
    }

    private fun launchFingerprint() = askFingerprint(R.string.biometric_unlock_title) { onSuccess() }

    private fun onSuccess() {
        SecurityStore.registerSuccess(this)
        AppLock.unlocked = true
        AppLock.backgroundedAtMs = null
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        finish()
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
    }
}
