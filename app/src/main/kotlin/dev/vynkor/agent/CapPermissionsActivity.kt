package dev.vynkor.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.databinding.ActivityCapPermissionsBinding
import dev.vynkor.agent.databinding.ItemCapabilityBinding

/**
 * Capabilities-permissions screen: sensitive runtime grants are requested
 * here, on demand — never at service start (the start-time set stays minimal).
 * Each switch shows the live grant state; special grants (WRITE_SETTINGS,
 * DND policy) deep-link into their system screens.
 */
class CapPermissionsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCapPermissionsBinding

    private data class Row(
        val icon: Int,
        val titleRes: Int,
        val subtitleRes: Int,
        val permissions: List<String>,
        val minSdk: Int = 26,
        /** Non-null → row opens a system screen instead of a runtime dialog. */
        val specialIntent: ((Context) -> Intent)? = null,
        /** Grant check for [specialIntent] rows (they have no runtime permissions). */
        val specialGranted: ((Context) -> Boolean)? = null,
    )

    private var pendingRow: Int? = null

    private val visibleRowIndexes = mutableListOf<Int>()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val row = pendingRow?.let { rows[it] }
            pendingRow = null
            refresh()
            row?.permissions?.lastOrNull()?.takeIf { !row.granted(this) }?.let(::offerAppSettings)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityCapPermissionsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        buildRows()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun buildRows() {
        visibleRowIndexes.clear()
        rows.forEachIndexed { index, row ->
            if (Build.VERSION.SDK_INT < row.minSdk) return@forEachIndexed
            visibleRowIndexes.add(index)
            val item = ItemCapabilityBinding.inflate(layoutInflater, binding.rows, false)
            item.capIcon.setImageResource(row.icon)
            item.capTitle.setText(row.titleRes)
            item.capSubtitle.setText(row.subtitleRes)
            item.root.setOnClickListener { onRowTap(index) }
            binding.rows.addView(item.root)
        }
    }

    private fun onRowTap(index: Int) {
        val row = rows[index]
        row.specialIntent?.let { maker ->
            startActivity(maker(this))
            return
        }
        val missing = row.permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            // Android takes a permission back only on its own page
            AgentPermissions.openAppSettings(this)
            return
        }
        pendingRow = index
        permissionLauncher.launch(missing.toTypedArray())
    }

    private fun refresh() {
        visibleRowIndexes.forEachIndexed { childPos, rowIndex ->
            val row = rows[rowIndex]
            val item = ItemCapabilityBinding.bind(binding.rows.getChildAt(childPos))
            item.capSwitch.isChecked = row.granted(this)
        }
    }

    companion object {
        private val rows = listOf(
            // Android 17: the host link itself (NEARBY_DEVICES group).
            Row(
                R.drawable.ic_hosts, R.string.wizard_perm_lan_title, R.string.wizard_perm_lan_subtitle,
                listOf(AgentPermissions.ACCESS_LOCAL_NETWORK),
                minSdk = 37,
            ),
            Row(
                R.drawable.ic_place, R.string.perm_location_title, R.string.perm_location_subtitle,
                listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            ),
            Row(
                R.drawable.ic_person, R.string.perm_contacts_title, R.string.perm_contacts_subtitle,
                listOf(Manifest.permission.READ_CONTACTS),
            ),
            Row(
                R.drawable.ic_mic, R.string.perm_mic_title, R.string.perm_mic_subtitle,
                listOf(Manifest.permission.RECORD_AUDIO),
            ),
            Row(
                R.drawable.ic_mail_outline, R.string.perm_sms_title, R.string.perm_sms_subtitle,
                listOf(Manifest.permission.READ_SMS),
            ),
            Row(
                R.drawable.ic_send, R.string.perm_sms_send_title, R.string.perm_sms_send_subtitle,
                listOf(Manifest.permission.SEND_SMS),
            ),
            Row(
                R.drawable.ic_history, R.string.perm_calls_title, R.string.perm_calls_subtitle,
                listOf(Manifest.permission.READ_CALL_LOG),
            ),
            Row(
                R.drawable.ic_call, R.string.perm_call_title, R.string.perm_call_subtitle,
                listOf(Manifest.permission.CALL_PHONE),
            ),
            Row(
                R.drawable.ic_calendar_today, R.string.perm_calendar_title, R.string.perm_calendar_subtitle,
                listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
            ),
            Row(
                R.drawable.ic_bluetooth, R.string.perm_bluetooth_title, R.string.perm_bluetooth_subtitle,
                listOf(Manifest.permission.BLUETOOTH_CONNECT),
                minSdk = Build.VERSION_CODES.S,
            ),
            Row(
                R.drawable.ic_tune, R.string.perm_write_settings_title, R.string.perm_write_settings_subtitle,
                emptyList(),
                specialIntent = { Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).let { i ->
                    i.data = Uri.fromParts("package", it.packageName, null)
                    i
                } },
                specialGranted = { Settings.System.canWrite(it) },
            ),
            Row(
                R.drawable.ic_dnd, R.string.perm_dnd_title, R.string.perm_dnd_subtitle,
                emptyList(),
                specialIntent = { Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS) },
                specialGranted = {
                    (it.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                        ?.isNotificationPolicyAccessGranted == true
                },
            ),
        )

        /** Special rows have no runtime permissions: their own check decides. */
        private fun Row.granted(context: Context): Boolean = specialGranted?.invoke(context) ?: permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

        /** How many are allowed, out of how many this phone has. */
        fun count(context: Context): Pair<Int, Int> {
            val here = rows.filter { Build.VERSION.SDK_INT >= it.minSdk }
            return here.count { it.granted(context) } to here.size
        }
    }
}
