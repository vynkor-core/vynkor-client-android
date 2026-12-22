package dev.vynkor.agent

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.VoiceAccount
import dev.vynkor.agent.agent.VoiceProvider
import dev.vynkor.agent.agent.VoiceStore
import dev.vynkor.agent.databinding.ActivityVoiceSettingsBinding

internal enum class VoiceRole { RECOGNIZE, SPEAK }

internal fun VoiceAccount.isReady(role: VoiceRole) = if (role == VoiceRole.RECOGNIZE) canRecognize else canSpeak

/** Who recognizes dictation and who reads replies aloud: the phone or a provider with the user's key. */
class VoiceSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityVoiceSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.rowSttSource.bind(R.drawable.ic_mic, R.string.voice_source_stt) { pickSource(VoiceRole.RECOGNIZE) }
        binding.rowTtsSource.bind(R.drawable.ic_volume, R.string.voice_source_tts) { pickSource(VoiceRole.SPEAK) }
        binding.rowSttSetup.bind(R.drawable.ic_tune, R.string.voice_setup_stt) {
            VoiceStore.sttProvider(this)?.let { edit(it, VoiceRole.RECOGNIZE) }
        }
        binding.rowTtsSetup.bind(R.drawable.ic_tune, R.string.voice_setup_tts) {
            VoiceStore.ttsProvider(this)?.let { edit(it, VoiceRole.SPEAK) }
        }
        binding.convModeToggle.isChecked = AppPrefs.convMode(this)
        binding.convModeToggle.setOnCheckedChangeListener { _, checked -> AppPrefs.setConvMode(this, checked) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
    }

    private fun selected(role: VoiceRole): VoiceProvider? =
        if (role == VoiceRole.RECOGNIZE) VoiceStore.sttProvider(this) else VoiceStore.ttsProvider(this)

    private fun select(role: VoiceRole, provider: VoiceProvider?) {
        if (role == VoiceRole.RECOGNIZE) VoiceStore.setSttProvider(this, provider)
        else VoiceStore.setTtsProvider(this, provider)
        refresh()
    }

    private fun refresh() {
        val stt = VoiceStore.sttProvider(this)
        val tts = VoiceStore.ttsProvider(this)
        binding.rowSttSource.subtitle(stt?.let { voiceProviderName(it) } ?: getString(R.string.voice_on_phone))
        binding.rowTtsSource.subtitle(tts?.let { voiceProviderName(it) } ?: getString(R.string.voice_on_phone))
        showSetup(stt, VoiceRole.RECOGNIZE)
        showSetup(tts, VoiceRole.SPEAK)
        binding.sttHint.text =
            if (stt == null) getString(R.string.voice_stt_phone_hint)
            else getString(R.string.voice_stt_provider_hint, voiceProviderName(stt))
        binding.ttsHint.text = when {
            tts == null -> getString(R.string.voice_tts_phone_hint)
            !tts.speaksRussian -> getString(R.string.voice_tts_no_russian_hint, voiceProviderName(tts))
            else -> getString(R.string.voice_tts_provider_hint, voiceProviderName(tts))
        }
    }

    private fun showSetup(provider: VoiceProvider?, role: VoiceRole) {
        val row = if (role == VoiceRole.RECOGNIZE) binding.rowSttSetup else binding.rowTtsSetup
        row.root.isVisible = provider != null
        (if (role == VoiceRole.RECOGNIZE) binding.sttDivider else binding.ttsDivider).root.isVisible = provider != null
        if (provider == null) return
        val account = VoiceStore.account(this, provider)
        val model = if (role == VoiceRole.RECOGNIZE) account.sttModel else account.ttsModel
        row.subtitle(
            if (!account.isReady(role)) getString(R.string.voice_setup_needed)
            else listOf(model, if (role == VoiceRole.SPEAK) account.voice else "")
                .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { getString(R.string.voice_setup_done) },
        )
    }

    private fun pickSource(role: VoiceRole) {
        val providers = VoiceProvider.entries.filter { if (role == VoiceRole.RECOGNIZE) it.recognizes else it.speaks }
        val labels = listOf(getString(R.string.voice_on_phone)) + providers.map {
            when {
                it == VoiceProvider.CUSTOM -> getString(R.string.voice_custom_long)
                role == VoiceRole.SPEAK && !it.speaksRussian -> getString(R.string.voice_no_russian_fmt, it.title)
                else -> it.title
            }
        }
        val current = selected(role)?.let { providers.indexOf(it) + 1 } ?: 0
        MaterialAlertDialogBuilder(this)
            .setTitle(if (role == VoiceRole.RECOGNIZE) R.string.voice_source_stt else R.string.voice_source_tts)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                val provider = providers.getOrNull(which - 1)
                // chosen only once it can work: a provider without a key would fail on first use
                if (provider == null || VoiceStore.account(this, provider).isReady(role)) select(role, provider)
                else edit(provider, role)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun edit(provider: VoiceProvider, role: VoiceRole) =
        startActivity(VoiceProviderActivity.intent(this, provider, role))
}
