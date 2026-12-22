package dev.vynkor.agent

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.databinding.ActivityHomeBinding
import kotlinx.coroutines.launch

class HomeActivity : AppCompatActivity() {
    private lateinit var binding: ActivityHomeBinding
    private val connection = HostConnectionStarter(this)
    private var autoConnectedProfile: String? = null
    private lateinit var appliedAccent: String

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedAccent = AppPrefs.accent(this)
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyHomeLayout()
        bindPrimaryNavigation(binding.root, binding.primaryNavigation.root, R.id.home_current)

        binding.voice.setOnClickListener {
            if (!AppLock.unlocked) return@setOnClickListener
            if (ProfileStore.active(this) == null) {
                openHosts()
            } else {
                startActivity(Intent(this, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_NEW_CHAT, true)
                    .putExtra(ChatActivity.EXTRA_AUTO_ACTION, ChatActivity.AUTO_VOICE))
            }
        }
        binding.suggestToday.setOnClickListener { openSuggestion(R.string.home_suggest_today) }
        binding.suggestMail.setOnClickListener { openSuggestion(R.string.home_suggest_mail) }
        binding.hostCard.setOnClickListener { openHosts() }
        binding.hostAction.setOnClickListener {
            if (!AppLock.unlocked) return@setOnClickListener
            val status = AgentHolder.hostStatus.value
            if (ProfileStore.active(this) == null || status is HostStatus.Connected) {
                openHosts()
            } else if (status !is HostStatus.Connecting) {
                connection.start(retry = status is HostStatus.Unreachable || status is HostStatus.Reconnecting)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AgentHolder.hostStatus.collect { renderHost(it) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
        binding.root.isVisible = AppLock.unlocked
    }

    override fun onResume() {
        super.onResume()
        binding.root.isVisible = AppLock.unlocked
        if (!AppLock.unlocked) return
        if (AppPrefs.accent(this) != appliedAccent) {
            recreate()
            return
        }
        val profile = ProfileStore.active(this)
        binding.homeTitle.text = greeting()
        renderHost(AgentHolder.hostStatus.value)
        if (profile != null && profile.id != autoConnectedProfile && AgentHolder.agent == null) {
            autoConnectedProfile = profile.id
            connection.start()
        }
        if (profile == null) autoConnectedProfile = null
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        connection.onPermissionResult(requestCode)
    }

    private fun applyHomeLayout() {
        if (!resources.getBoolean(R.bool.home_side_by_side)) return
        binding.homeContent.orientation = LinearLayout.HORIZONTAL
        binding.homeVoiceSection.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f,
        )
        binding.homeTodaySection.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ).apply {
            marginStart = resources.getDimensionPixelSize(R.dimen.home_column_gap)
        }
    }

    /** Suggestion chips prefill a new chat; the user still presses send. */
    private fun openSuggestion(prompt: Int) {
        if (!AppLock.unlocked) return
        if (ProfileStore.active(this) == null) {
            openHosts()
            return
        }
        startActivity(Intent(this, ChatActivity::class.java)
            .putExtra(ChatActivity.EXTRA_NEW_CHAT, true)
            .putExtra(ChatActivity.EXTRA_PROMPT, getString(prompt)))
    }

    private fun openHosts() {
        if (AppLock.unlocked) startActivity(
            Intent(this, HostsActivity::class.java),
        )
    }

    private fun renderHost(status: HostStatus) {
        val profile = ProfileStore.active(this)
        binding.hostTitle.text = profile?.name?.ifBlank { getString(R.string.unnamed_profile) }
            ?: getString(R.string.home_link_host)
        binding.hostStatus.text = if (profile == null) {
            getString(R.string.no_profile)
        } else {
            when (status) {
                HostStatus.Connected -> getString(R.string.status_connected)
                HostStatus.Connecting -> getString(R.string.status_connecting)
                HostStatus.Reconnecting -> getString(R.string.status_reconnecting)
                is HostStatus.Unreachable -> getString(R.string.status_unreachable_fmt, status.reason)
                HostStatus.Idle -> getString(R.string.status_disconnected)
            }
        }
        binding.hostAction.setText(
            when {
                profile == null -> R.string.home_pair_host
                status is HostStatus.Connected -> R.string.hosts_manage_row
                status is HostStatus.Connecting -> R.string.status_connecting
                status is HostStatus.Reconnecting || status is HostStatus.Unreachable -> R.string.retry
                else -> R.string.connect_button
            },
        )
        binding.hostAction.isEnabled = profile == null || status !is HostStatus.Connecting
        val statusColor = when {
            profile == null -> R.color.disconnected
            status is HostStatus.Connected -> R.color.connected
            status is HostStatus.Connecting || status is HostStatus.Reconnecting -> R.color.connecting
            status is HostStatus.Unreachable -> R.color.unreachable
            else -> R.color.disconnected
        }
        binding.hostDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, statusColor))
        val voiceLabel = if (profile == null) R.string.home_link_host else R.string.home_voice
        binding.voice.contentDescription = getString(voiceLabel)
        binding.voice.connected = profile != null && status is HostStatus.Connected
        binding.voiceLabel.setText(if (profile == null) R.string.home_subtitle_no_host else R.string.home_subtitle)
    }
}
