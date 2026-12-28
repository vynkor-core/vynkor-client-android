package dev.vynkor.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.databinding.ActivitySetupBinding
import dev.vynkor.agent.databinding.ItemWizardPermBinding
import kotlinx.coroutines.launch

/**
 * First-launch wizard: welcome → where the QR code
 * is → pair via QR or a pasted link → the few permissions worth asking for now → live first connection.
 * Auto-shown by HomeActivity while no host profile exists and the wizard
 * was not completed or skipped; every step says what stays optional.
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupBinding

    /** Only what the first conversation needs; the rest is on the Capabilities screen. */
    private val permRows: List<PermRow>
        get() = listOfNotNull(
            // Android 17: without it the host on the LAN is unreachable at all.
            PermRow(
                AgentPermissions.ACCESS_LOCAL_NETWORK,
                R.string.wizard_perm_lan_title,
                R.string.wizard_perm_lan_subtitle,
            ).takeIf {
                Build.VERSION.SDK_INT >= 37 && ProfileStore.active(this)?.let { p -> AgentPermissions.onLocalNetwork(p.hostUrl) } == true
            },
            PermRow(
                Manifest.permission.RECORD_AUDIO,
                R.string.wizard_perm_mic_title,
                R.string.wizard_perm_mic_subtitle,
            ),
            PermRow(
                Manifest.permission.POST_NOTIFICATIONS,
                R.string.wizard_perm_notif_title,
                R.string.wizard_perm_notif_subtitle,
            ).takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU },
        )

    private val connection = HostConnectionStarter(this)

    private data class PermRow(val perm: String, val title: Int, val subtitle: Int)

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents == null) return@registerForActivityResult
        when (val decision = PairingApplier.handle(this, result.contents, external = false) {
            onProfileReady()
        }) {
            is PairingApplier.Decision.Applied -> Unit
            is PairingApplier.Decision.PendingConfirmation -> Unit
            is PairingApplier.Decision.Rejected ->
                Snackbar.make(binding.root, decision.reason, Snackbar.LENGTH_LONG).show()
        }
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            scanLauncher.launch(scanOptions())
        } else {
            // the link under the button works without a camera
            Snackbar.make(binding.root, R.string.camera_denied, Snackbar.LENGTH_LONG)
                .setAction(R.string.open_settings) { AgentPermissions.openAppSettings(this) }
                .show()
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        renderPermissionRows()
        if (!granted) offerAppSettings(askedPermission)
    }

    private var askedPermission = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        enableEdgeToEdge()
        setContentView(binding.root)
        applyInsetPadding()

        // The wizard only makes sense for a blank slate; otherwise it would
        // fight the normal Hosts management flow.
        // A recreated wizard goes on where it was: the computer may be its own.
        if (savedInstanceState == null && ProfileStore.list(this).isNotEmpty()) {
            finish()
            return
        }

        binding.guide.start(this)
        binding.wizardAccount.setOnClickListener { startActivity(Intent(this, AccountActivity::class.java)) }
        binding.wizardStart.setOnClickListener { showStep(STEP_GUIDE) }
        binding.guideBack.setOnClickListener { showStep(STEP_WELCOME) }
        binding.wizardScan.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                scanLauncher.launch(scanOptions())
            } else {
                cameraLauncher.launch(Manifest.permission.CAMERA)
            }
        }
        binding.wizardLink.setOnClickListener { askPairingLink { onProfileReady() } }
        binding.wizardSkip.setOnClickListener { skip() }

        binding.permsContinue.setOnClickListener { startConnection() }
        renderPermissionRows()

        binding.connectOpen.setOnClickListener {
            // Home is underneath; the first conversation starts there
            finish()
        }
        binding.connectBack.setOnClickListener { showStep(STEP_PERMS) }

        onBackPressedDispatcher.addCallback(this, backToStart)
        observeConnection()
        showStep(savedInstanceState?.getInt(STATE_STEP) ?: STEP_WELCOME)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, binding.wizardFlipper.displayedChild)
    }

    override fun onResume() {
        super.onResume()
        // added by hand on the developers' form
        if (ProfileStore.active(this)?.cloud == false && binding.wizardFlipper.displayedChild == STEP_GUIDE) onProfileReady()
        // signed in instead of pairing: there is someone to talk to already
        if (ProfileStore.list(this).any { it.cloud } && binding.wizardFlipper.displayedChild == STEP_WELCOME) {
            AppPrefs.setWizardCompleted(this)
            finish()
        }
    }

    private fun scanOptions() = ScanOptions()
        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        .setPrompt(getString(R.string.scan_prompt))
        .setBeepEnabled(false)
        .setOrientationLocked(true)

    /** A profile exists from here on — permissions and connection follow. */
    private fun onProfileReady() {
        AppPrefs.setWizardCompleted(this)
        renderPermissionRows()
        showStep(STEP_PERMS)
    }

    private fun skip() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wizard_skip_confirm_title)
            .setMessage(R.string.wizard_skip_confirm_body)
            .setPositiveButton(R.string.wizard_skip_yes) { _, _ ->
                AppPrefs.setWizardCompleted(this)
                finish()
            }
            .setNegativeButton(R.string.wizard_skip_no, null)
            .show()
    }

    // -------------------------------------------------------- permissions

    private fun renderPermissionRows() {
        binding.permsRows.removeAllViews()
        val inflater = LayoutInflater.from(this)
        permRows.forEach { row ->
            val item = ItemWizardPermBinding.inflate(inflater, binding.permsRows, false)
            item.permTitle.setText(row.title)
            item.permSubtitle.setText(row.subtitle)
            val granted = ContextCompat.checkSelfPermission(this, row.perm) ==
                PackageManager.PERMISSION_GRANTED
            item.permState.setText(
                if (granted) R.string.wizard_perm_granted else R.string.wizard_perm_missing,
            )
            // Every permission is optional: a missing one is an invitation
            // (primary), not an error; granted ones step back.
            item.permState.setTextColor(
                MaterialColors.getColor(
                    item.permState,
                    if (granted) {
                        com.google.android.material.R.attr.colorOnSurfaceVariant
                    } else {
                        androidx.appcompat.R.attr.colorPrimary
                    },
                ),
            )
            if (!granted) {
                item.root.setOnClickListener {
                    askedPermission = row.perm
                    permLauncher.launch(row.perm)
                }
            } else {
                item.root.isClickable = false
            }
            binding.permsRows.addView(item.root)
        }
    }

    // ------------------------------------------------------------ connect

    private fun startConnection() {
        showStep(STEP_CONNECT)
        connection.start(retry = AgentHolder.agent != null)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        connection.onPermissionResult(requestCode)
    }

    private fun observeConnection() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AgentHolder.hostStatus.collect { status ->
                    val host = ProfileStore.active(this@SetupActivity)?.name
                        ?.ifBlank { null }
                        ?: getString(R.string.unnamed_profile)
                    val (text, colorRes, success) = when (status) {
                        is HostStatus.Idle ->
                            Triple(getString(R.string.status_disconnected), R.color.on_surface_variant, false)
                        is HostStatus.Connecting ->
                            Triple(getString(R.string.status_connecting), R.color.on_surface_variant, false)
                        is HostStatus.Reconnecting ->
                            Triple(getString(R.string.status_reconnecting), R.color.on_surface_variant, false)
                        is HostStatus.Unreachable ->
                            Triple(getString(R.string.status_unreachable_fmt, status.reason), R.color.error, false)
                        is HostStatus.Connected ->
                            Triple(getString(R.string.setup_connected_to, host), R.color.primary, true)
                    }
                    binding.connectStatus.text = text
                    binding.connectStatus.setTextColor(ContextCompat.getColor(this@SetupActivity, colorRes))
                    binding.connectProgress.visibility = if (success) View.GONE else View.VISIBLE
                    binding.connectSuccess.visibility = if (success) View.VISIBLE else View.GONE
                }
            }
        }
    }

    // -------------------------------------------------------------- steps

    /** System back walks the steps before pairing instead of leaving the wizard. */
    private val backToStart = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showStep(STEP_WELCOME)
    }

    private fun showStep(step: Int) {
        binding.wizardFlipper.displayedChild = step
        backToStart.isEnabled = step == STEP_GUIDE
    }

    private companion object {
        const val STATE_STEP = "state_step"
        const val STEP_WELCOME = 0
        const val STEP_PERMS = 1
        const val STEP_CONNECT = 2
        const val STEP_GUIDE = 3
    }
}
