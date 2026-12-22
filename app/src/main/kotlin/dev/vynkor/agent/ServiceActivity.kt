package dev.vynkor.agent

import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.databinding.ActivityServiceBinding

/** Troubleshooting, kept off the settings list: the foreground notification and the diagnostics report. */
class ServiceActivity : AppCompatActivity() {

    private lateinit var binding: ActivityServiceBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityServiceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.rowNotifLook.bind(R.drawable.ic_notif_style, R.string.notif_look_title) { showNotificationModeDialog() }
        binding.rowNotifLook.subtitle(getString(modeLabel(AppPrefs.notifMode(this))))
        binding.rowShare.bind(R.drawable.ic_share, R.string.service_share) { share() }
        binding.rowShare.subtitle(getString(R.string.service_share_hint))
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
    }

    override fun onResume() {
        super.onResume()
        binding.report.text = Diagnostics.build(this)
    }

    private fun share() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.diagnostics_title))
            putExtra(Intent.EXTRA_TEXT, Diagnostics.build(this@ServiceActivity))
        }
        startActivity(Intent.createChooser(send, getString(R.string.service_share)))
    }

    /** Detailed / minimal / hidden — applies to the running service at once. */
    private fun showNotificationModeDialog() {
        val modes = listOf(AppPrefs.NOTIF_DETAILED, AppPrefs.NOTIF_MINIMAL, AppPrefs.NOTIF_HIDDEN)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.notif_look_title)
            .setSingleChoiceItems(
                modes.map { getString(modeLabel(it)) }.toTypedArray(),
                modes.indexOf(AppPrefs.notifMode(this)).coerceAtLeast(0),
            ) { dialog, which ->
                AppPrefs.setNotifMode(this, modes[which])
                binding.rowNotifLook.subtitle(getString(modeLabel(modes[which])))
                AgentService.refreshNotification(this)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun modeLabel(mode: String): Int = when (mode) {
        AppPrefs.NOTIF_MINIMAL -> R.string.notif_mode_minimal
        AppPrefs.NOTIF_HIDDEN -> R.string.notif_mode_hidden
        else -> R.string.notif_mode_detailed
    }
}
