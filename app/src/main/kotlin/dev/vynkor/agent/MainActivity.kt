package dev.vynkor.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.ChatBackup
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.agent.SecurityStore
import dev.vynkor.agent.agent.VoiceStore
import dev.vynkor.agent.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings hub: the connection card on top, then what the user looks for, by
 * topic. Troubleshooting lives on [ServiceActivity], a long press on About.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val connection = HostConnectionStarter(this)

    /**
     * First launch with no host profile → onboarding wizard.
     * Skipped permanently once a profile exists or the user opted out.
     */
    private fun maybeLaunchWizard() {
        if (!AppPrefs.wizardCompleted(this) && ProfileStore.list(this).isEmpty()) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    private fun scanOptions() = com.journeyapps.barcodescanner.ScanOptions()
        .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
        .setPrompt(getString(R.string.scan_prompt))
        .setBeepEnabled(false)
        .setOrientationLocked(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        WidgetSync.pushAll(this)
        // First launch with no profile -> wizard (kept after super so
        // startActivity sees an attached activity).
        maybeLaunchWizard()
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        bindPrimaryNavigation(binding.root, binding.primaryNavigation.root, R.id.home_settings)

        fun open(screen: Class<*>) = startActivity(Intent(this, screen))
        binding.rowHosts.bind(R.drawable.ic_hosts, R.string.hosts_title) { open(HostsActivity::class.java) }
        binding.rowCaps.bind(R.drawable.ic_apps, R.string.caps_permissions_title) {
            open(CapPermissionsActivity::class.java)
        }
        binding.rowNotifications.bind(R.drawable.ic_notifications, R.string.notifications_title) {
            open(NotificationFilterActivity::class.java)
        }
        binding.rowCloud.bind(R.drawable.ic_brand_mark, R.string.cloud_title) { cloud.open() }
        binding.rowChat.bind(R.drawable.ic_chat, R.string.chat_behavior_title) { open(ChatSettingsActivity::class.java) }
        binding.rowVoice.bind(R.drawable.ic_mic, R.string.voice_title) { open(VoiceSettingsActivity::class.java) }
        binding.rowAppearance.bind(R.drawable.ic_palette, R.string.appearance_title) { showAppearanceDialog() }
        binding.rowLanguage.bind(R.drawable.ic_language, R.string.language_title) { showLanguageDialog() }
        binding.rowSecurity.bind(R.drawable.ic_lock, R.string.security_title) { open(SecurityActivity::class.java) }
        binding.rowData.bind(R.drawable.ic_data, R.string.data_title) { showDataDialog() }
        binding.rowAbout.bind(R.drawable.ic_info, R.string.about_row) { open(AboutActivity::class.java) }
            .setOnLongClickListener {
                // service tools stay out of the list; support can point here
                open(ServiceActivity::class.java)
                true
            }

        binding.connect.setOnClickListener {
            when (AgentHolder.hostStatus.value) {
                is HostStatus.Connected -> AgentService.stop(this)
                is HostStatus.Unreachable, HostStatus.Reconnecting -> connection.start(retry = true)
                else -> if (ProfileStore.active(this) == null) open(HostsActivity::class.java) else connection.start()
            }
        }
        binding.stopTrying.setOnClickListener { AgentService.stop(this) }

        lifecycleScope.launch {
            AgentHolder.hostStatus.collect { st ->
                val (textRes, colorRes) = when (st) {
                    is HostStatus.Connected ->
                        R.string.status_connected to R.color.connected
                    is HostStatus.Connecting ->
                        R.string.status_connecting to R.color.connecting
                    is HostStatus.Reconnecting ->
                        R.string.status_reconnecting to R.color.connecting
                    is HostStatus.Unreachable ->
                        R.string.status_unreachable_fmt to R.color.unreachable
                    is HostStatus.Idle ->
                        R.string.status_disconnected to R.color.disconnected
                }
                binding.statusDot.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, colorRes))
                binding.statusText.text =
                    if (st is HostStatus.Unreachable) getString(textRes, st.reason)
                    else getString(textRes)
                renderConnectButton(st)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
    }

    /** The button does what the user wants next; giving up is the quiet link under it. */
    private fun renderConnectButton(status: HostStatus) {
        val waiting = status is HostStatus.Unreachable || status is HostStatus.Reconnecting
        binding.connect.setText(
            when {
                ProfileStore.active(this) == null -> R.string.home_pair_host
                status is HostStatus.Connected -> R.string.disconnect_button
                status is HostStatus.Connecting -> R.string.status_connecting
                waiting -> R.string.retry
                else -> R.string.connect_button
            },
        )
        binding.connect.isEnabled = status !is HostStatus.Connecting
        binding.stopTrying.isVisible = waiting || status is HostStatus.Connecting
        val connected = status is HostStatus.Connected
        fun color(attr: Int) = android.content.res.ColorStateList.valueOf(
            com.google.android.material.color.MaterialColors.getColor(binding.connect, attr),
        )
        // connected is the normal state, so its button steps back
        binding.connect.backgroundTintList = when {
            connected -> color(com.google.android.material.R.attr.colorSecondaryContainer)
            !binding.connect.isEnabled -> color(com.google.android.material.R.attr.colorSurfaceContainerHigh)
            else -> color(androidx.appcompat.R.attr.colorPrimary)
        }
        binding.connect.setTextColor(
            when {
                connected -> color(com.google.android.material.R.attr.colorOnSecondaryContainer)
                !binding.connect.isEnabled -> color(com.google.android.material.R.attr.colorOnSurfaceVariant)
                else -> color(com.google.android.material.R.attr.colorOnPrimary)
            },
        )
    }

    private val cloud by lazy { CloudAccount(this) { refresh() } }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val active = ProfileStore.active(this)
        binding.activeName.text =
            active?.name?.ifBlank { getString(R.string.unnamed_profile) } ?: getString(R.string.no_profile)
        renderConnectButton(AgentHolder.hostStatus.value)
        binding.rowCloud.subtitle(cloud.subtitle())
        binding.rowHosts.subtitle(getString(R.string.hosts_count_fmt, ProfileStore.list(this).size))
        binding.rowNotifications.subtitle(notificationSubtitle())
        binding.rowCaps.subtitle(capsSubtitle())
        binding.rowAppearance.subtitle(themeSubtitle())
        binding.rowLanguage.subtitle(languageSubtitle())
        binding.rowChat.subtitle(active?.let { chatSubtitle(it) })
        binding.rowVoice.subtitle(voiceSubtitle())
        binding.rowSecurity.subtitle(securitySubtitle())
        binding.rowData.subtitle(getString(R.string.data_subtitle))
        binding.rowAbout.subtitle(getString(R.string.about_version_fmt, BuildConfig.VERSION_NAME))
    }

    private fun notificationSubtitle(): String {
        val muted = AppPrefs.mutedPackages(this).size
        return if (muted == 0) getString(R.string.notif_filter_all_forwarded)
        else getString(R.string.notif_filter_muted_fmt, muted)
    }

    private fun capsSubtitle(): String {
        val runtimeCaps = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
        )
        val on = runtimeCaps.count {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        return getString(R.string.caps_subtitle_fmt, on, runtimeCaps.size)
    }

    /** Current in-app language or "system default". */
    private fun languageSubtitle(): String {
        val appLocales = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        return if (appLocales.isEmpty) {
            getString(R.string.language_system)
        } else {
            // Native name ("Русский"), matching how OS pickers label locales.
            appLocales[0]?.getDisplayName(appLocales[0])
                ?: appLocales.toLanguageTags()
        }
    }

    /**
     * Per-app language via AppCompatDelegate (native on API 33+, backported
     * below via autoStoreLocales). Changing recreates all activities.
     */
    private fun showLanguageDialog() {
        val tags = listOf("", "en", "ru")
        val labels = arrayOf(
            getString(R.string.language_system),
            getString(R.string.language_english),
            getString(R.string.language_russian),
        )
        val current = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        val currentTag = current.toLanguageTags()
        val checked = when {
            currentTag.startsWith("ru") -> 2
            currentTag.startsWith("en") -> 1
            else -> 0
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val target = if (tags[which].isEmpty()) {
                    androidx.core.os.LocaleListCompat.getEmptyLocaleList()
                } else {
                    androidx.core.os.LocaleListCompat.forLanguageTags(tags[which])
                }
                if (target != current) {
                    androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(target)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun themeSubtitle(): String = getString(
        when (AppPrefs.theme(this)) {
            AppPrefs.THEME_LIGHT -> R.string.theme_light
            AppPrefs.THEME_DARK -> R.string.theme_dark
            else -> R.string.theme_system
        },
    )

    /** Where messages go; the model id says more than "typing, vibration" did. */
    private fun chatSubtitle(profile: HostProfile): String? =
        if (profile.usesAgent) getString(R.string.chat_target_agent) else profile.aiModel.ifBlank { null }

    private fun voiceSubtitle(): String {
        val stt = VoiceStore.sttProvider(this)
        val tts = VoiceStore.ttsProvider(this)
        if (stt == null && tts == null) return getString(R.string.voice_on_phone)
        return listOf(stt, tts).map { it?.let { p -> voiceProviderName(p) } ?: getString(R.string.voice_on_phone) }
            .distinct().joinToString(" · ")
    }

    // ---------------------------------------------------------------- data

    @Volatile
    private var pendingExportJson: String? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val json = pendingExportJson
        pendingExportJson = null
        if (uri == null || json == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } != null
                }.getOrDefault(false)
            }
            Snackbar.make(
                findViewById(android.R.id.content),
                getString(if (ok) R.string.data_saved else R.string.data_export_failed),
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) readBackupAndRestore(uri)
    }

    private fun showDataDialog() {
        val options = arrayOf(
            getString(R.string.data_export),
            getString(R.string.data_import),
            getString(R.string.data_clear_history),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.data_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startExport()
                    1 -> importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    2 -> confirmClearHistory()
                }
            }
            .show()
    }

    private fun startExport() {
        askPassword { password ->
            lifecycleScope.launch {
                pendingExportJson = withContext(Dispatchers.IO) {
                    runCatching {
                        ChatBackup.encryptToJson(ChatBackup.buildJson(this@MainActivity), password.toCharArray())
                    }.getOrNull()
                }
                if (pendingExportJson == null) {
                    Snackbar.make(
                        findViewById(android.R.id.content),
                        R.string.data_export_failed,
                        Snackbar.LENGTH_LONG,
                    ).show()
                } else {
                    val stamp = java.text.SimpleDateFormat(
                        "yyyyMMdd-HHmm",
                        java.util.Locale.US,
                    ).format(java.util.Date())
                    exportLauncher.launch("vynkor-backup-$stamp.json")
                }
            }
        }
    }

    private fun readBackupAndRestore(uri: android.net.Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                toast(R.string.data_import_bad_file)
                return@launch
            }
            askPassword { password ->
                lifecycleScope.launch {
                    val decrypted = withContext(Dispatchers.IO) {
                        ChatBackup.decryptToJson(text, password.toCharArray())
                    }
                    if (decrypted == null) {
                        toast(R.string.data_import_wrong_password)
                        return@launch
                    }
                    val stats = ChatBackup.peekStats(decrypted) ?: run {
                        toast(R.string.data_import_bad_file)
                        return@launch
                    }
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.data_import)
                        .setMessage(
                            getString(
                                R.string.data_restore_confirm_fmt,
                                stats.profiles,
                                stats.chats,
                                stats.projects,
                            ),
                        )
                        .setPositiveButton(R.string.replace_button) { _, _ ->
                            lifecycleScope.launch {
                                val done = withContext(Dispatchers.IO) {
                                    ChatBackup.restore(this@MainActivity, decrypted) != null
                                }
                                if (!done) {
                                    toast(R.string.data_import_bad_file)
                                    return@launch
                                }
                                // New profile set — drop the live connection.
                                AgentService.stop(this@MainActivity)
                                refresh()
                                toast(R.string.data_restored)
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
        }
    }

    private fun confirmClearHistory() {
        val profiles = ProfileStore.list(this)
        val chats = profiles.sumOf { ChatStore.list(this, it.id).size }
        if (chats == 0) {
            toast(R.string.data_history_empty)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.data_clear_history)
            .setMessage(getString(R.string.data_clear_confirm_fmt, chats))
            .setPositiveButton(R.string.delete_chat) { _, _ ->
                profiles.forEach { ChatStore.clear(this, it.id) }
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askPassword(onOk: (String) -> Unit) {
        val input = EditText(this)
        input.hint = getString(R.string.password_hint)
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val holder = FrameLayout(this)
        val pad = (24 * resources.displayMetrics.density).toInt()
        holder.setPadding(pad, pad / 2, pad, 0)
        holder.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_title)
            .setView(holder)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (input.text.length >= MIN_BACKUP_PASSWORD) onOk(input.text.toString())
                else toast(R.string.data_short_password)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toast(res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    private fun securitySubtitle(): String {
        val s = SecurityStore.get(this)
        if (!s.enabled) return getString(R.string.security_subtitle_off)
        return getString(if (s.hasPin) R.string.security_subtitle_pin else R.string.security_subtitle_bio)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        connection.onPermissionResult(requestCode)
    }

    companion object {
        private const val MIN_BACKUP_PASSWORD = 4
    }
}
