package dev.vynkor.agent

import android.content.Intent
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.vynkor.agent.AppLock
import dev.vynkor.agent.agent.SecurityStore
import java.util.concurrent.atomic.AtomicBoolean

internal object AppLock {
    @Volatile
    var unlocked = false

    /** Last [SystemClock.elapsedRealtime] the whole app went to background. */
    @Volatile
    var backgroundedAtMs: Long? = null
}

private val backgroundTrackerRegistered = AtomicBoolean(false)

/**
 * Tracks app-level background transitions once per process. App-level (not
 * activity-level) is deliberate: opening the lock screen itself must not
 * count as «going to background», or a manual Lock would instantly arm the
 * relock timer behind it.
 */
private fun registerBackgroundTracker() {
    if (!backgroundTrackerRegistered.compareAndSet(false, true)) return
    ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            AppLock.backgroundedAtMs = SystemClock.elapsedRealtime()
        }
    })
}

/**
 * Call from the launcher's onStart. Resolves the lock state from
 * [SecurityStore] settings and, when locked, forwards to [LockActivity]:
 *
 * - master switch off → always unlocked;
 * - backgrounded ≥ `relockMinutes` → locked again;
 * - no PIN and no finger to ask for → the lock is switched off, so Security
 *   does not claim a protection that is not there;
 * - otherwise LockActivity takes over (it owns FLAG_SECURE and the prompts).
 */
fun AppCompatActivity.applyBiometricGate() {
    registerBackgroundTracker()

    val settings = SecurityStore.get(this)
    if (!settings.enabled) {
        AppLock.unlocked = true
        return
    }
    val bgAt = AppLock.backgroundedAtMs
    if (bgAt != null && SystemClock.elapsedRealtime() - bgAt >= settings.relockMinutes * 60_000L) {
        AppLock.unlocked = false
    }
    if (AppLock.unlocked) return

    if (!canUseFingerprint() && !settings.hasPin) {
        // Nothing to authenticate with — never brick the user.
        SecurityStore.setEnabled(this, false)
        AppLock.unlocked = true
        return
    }

    startActivity(Intent(this, LockActivity::class.java))
}

internal fun AppCompatActivity.canUseFingerprint(): Boolean = BiometricManager.from(this)
    .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

/** A refusal or a cancel leaves everything as it was. */
internal fun AppCompatActivity.askFingerprint(@StringRes title: Int, onSuccess: () -> Unit) {
    val prompt = BiometricPrompt(
        this,
        ContextCompat.getMainExecutor(this),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
        },
    )
    prompt.authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(title))
            .setNegativeButtonText(getString(R.string.cancel))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .build(),
    )
}
