package dev.vynkor.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.DeviceIdentity
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.PairingPayload
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.databinding.ActivityHostsBinding
import dev.vynkor.agent.databinding.SheetPairGuideBinding

/**
 * Hosts management: the profile list, QR pairing and manual add/edit.
 * Split out of Settings so Settings stays a clean section list (ui-reference).
 */
class HostsActivity : AppCompatActivity() {

    private lateinit var adapter: ProfileAdapter
    private lateinit var binding: ActivityHostsBinding
    private var pendingServiceStart = false

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents == null) {
            Toast.makeText(this, R.string.scan_cancelled, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        binding.root.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        onPairingPayload(result.contents!!, external = false)
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchScanner()
            } else {
                Snackbar.make(
                    findViewById(android.R.id.content),
                    R.string.camera_denied,
                    Snackbar.LENGTH_LONG,
                ).setAction(R.string.open_settings) {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(
                            Uri.fromParts("package", packageName, null),
                        ),
                    )
                }.show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityHostsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.scan.setOnClickListener { scan() }
        binding.whereQr.setOnClickListener { showGuide() }
        binding.guide.start(this)

        adapter = ProfileAdapter(
            onSelect = { profile ->
                if (ProfileStore.active(this)?.id != profile.id) {
                    ProfileStore.setActive(this, profile.id)
                    AgentService.restartIfRunning(this)
                }
                refresh()
            },
            onEdit = { profile ->
                startActivity(
                    Intent(this, ProfileActivity::class.java)
                        .putExtra(ProfileActivity.EXTRA_PROFILE_ID, profile.id)
                )
            },
            onDelete = { profile ->
                val wasActive = ProfileStore.active(this)?.id == profile.id
                ProfileStore.delete(this, profile.id)
                if (wasActive) AgentService.restartIfRunning(this)
                refresh()
            },
        )
        binding.profiles.layoutManager = LinearLayoutManager(this)
        binding.profiles.adapter = adapter

        binding.addProfile.setOnClickListener {
            startActivity(Intent(this, ProfileActivity::class.java))
        }

        handlePairIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairIntent(intent)
    }

    // external vynkor://pair links (camera tap, browser, adb) land here;
    // R-02: they go through the confirm dialog before anything applies
    private fun handlePairIntent(i: Intent?) {
        val raw = i?.dataString ?: return
        if (!raw.startsWith("${PairingPayload.SCHEME}://")) return
        i.data = null // re-delivery guard: apply once per intent
        onPairingPayload(raw, external = true)
    }

    override fun onStart() {
        super.onStart()
        // Exported for vynkor://pair links, and it lists host credentials —
        // the app lock must hold here too, not only on the chat screen.
        applyBiometricGate()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun scan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchScanner()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showGuide() {
        val sheet = BottomSheetDialog(this)
        val content = SheetPairGuideBinding.inflate(layoutInflater)
        content.guide.start(this)
        content.sheetScan.setOnClickListener {
            sheet.dismiss()
            scan()
        }
        sheet.setContentView(content.root)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.show()
    }

    private fun launchScanner() {
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(getString(R.string.scan_prompt))
                .setBeepEnabled(false)
                .setOrientationLocked(true),
        )
    }

    /**
     * R-02: in-app scans apply directly, VIEW-intents go through the shared
     * confirm dialog (PairingApplier).
     */
    private fun onPairingPayload(raw: String, external: Boolean) {
        when (val decision = PairingApplier.handle(this, raw, external) { applied ->
            refresh()
            Toast.makeText(
                this,
                getString(R.string.paired_and_connected, applied.name),
                Toast.LENGTH_SHORT,
            ).show()
            // A running agent is still bound to the previous credentials;
            // without a restart the new pairing never took effect.
            if (AgentHolder.agent == null) {
                startServiceAfterPermissions()
            } else {
                AgentService.restartIfRunning(this)
            }
        }) {
            is PairingApplier.Decision.Applied -> Unit
            is PairingApplier.Decision.PendingConfirmation -> Unit
            // E-01: v1 payloads carry the host master secret — the reason
            // says exactly that instead of a generic "invalid"
            is PairingApplier.Decision.Rejected ->
                Toast.makeText(this, decision.reason, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * R-10: the service starts only after the permission dialog has been
     * resolved (not fire-and-forget alongside it).
     */
    private fun startServiceAfterPermissions() {
        if (AgentPermissions.requestIfNeeded(this, REQUEST_CODE_PERMS)) {
            pendingServiceStart = true
        } else {
            AgentService.start(this)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMS && pendingServiceStart) {
            pendingServiceStart = false
            AgentService.start(this)
        }
    }

    private fun refresh() {
        val active = ProfileStore.active(this)
        CloudChat.enroll(this)
        val hosts = ProfileStore.list(this)
        adapter.submit(hosts, active?.id)
        // the first visit starts with where to find the code
        binding.profiles.isVisible = hosts.isNotEmpty()
        binding.noHosts.isVisible = hosts.isEmpty()
        binding.whereQr.isVisible = hosts.isNotEmpty()
    }

    companion object {
        private const val REQUEST_CODE_PERMS = 43
    }
}
