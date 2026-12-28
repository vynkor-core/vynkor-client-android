package dev.vynkor.agent

import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.PhoneVoice
import dev.vynkor.agent.agent.PhoneVoices
import dev.vynkor.agent.agent.SpeechModel
import dev.vynkor.agent.agent.VoiceAccount
import dev.vynkor.agent.agent.VoiceProvider
import dev.vynkor.agent.agent.VoiceStore
import dev.vynkor.agent.databinding.ActivityVoiceSettingsBinding
import kotlinx.coroutines.launch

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

        awaited = PhoneVoice.byId(savedInstanceState?.getString(KEY_AWAITED))
        binding.back.setOnClickListener { finish() }
        binding.rowSttSource.bind(R.drawable.ic_mic, R.string.voice_source_stt) { pickSource(VoiceRole.RECOGNIZE) }
        binding.rowTtsSource.bind(R.drawable.ic_volume, R.string.voice_source_tts) { pickSource(VoiceRole.SPEAK) }
        binding.rowSttSetup.bind(R.drawable.ic_tune, R.string.voice_setup_stt) {
            VoiceStore.sttProvider(this)?.let { edit(it, VoiceRole.RECOGNIZE) }
        }
        binding.rowSttLang.bind(R.drawable.ic_language, R.string.speech_lang_row) { pickLang() }
        SpeechModel.refreshCatalog(this)
        binding.rowSttModel.bind(R.drawable.ic_file, R.string.speech_model_row) { onSpeechModel() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { SpeechModel.state.collect { showSpeechModel(it) } }
        }
        binding.rowVoice.bind(R.drawable.ic_mic, R.string.voice_row) { pickVoice() }
        binding.rowVoiceModel.bind(R.drawable.ic_file, R.string.voice_model_row) { onVoiceModel() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { PhoneVoices.state.collect { onVoiceState() } }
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

    override fun onStop() {
        super.onStop()
        picker?.quiet()
    }

    override fun onDestroy() {
        picker?.dismiss()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_AWAITED, awaited?.id)
    }

    /** The voice on the phone in use now: null when Android or a provider reads. */
    private fun voice(): PhoneVoice? = if (VoiceStore.ttsProvider(this) == null) VoiceStore.phoneVoice(this) else null

    private fun showVoice() {
        val voice = voice()
        for (view in listOf(binding.voiceDivider.root, binding.rowVoice.root, binding.voiceModelDivider.root, binding.rowVoiceModel.root)) {
            view.isVisible = voice != null
        }
        if (voice == null) return
        binding.rowVoice.subtitle(voiceLabel(voice))
        val ready = PhoneVoices.installed(this, voice)
        val total = Formatter.formatShortFileSize(
            this, if (ready) PhoneVoices.pack(this, voice).file.size else PhoneVoices.downloadSize(this, voice),
        )
        val state = PhoneVoices.state.value
        binding.rowVoiceModel.subtitle(
            when {
                PhoneVoices.downloading(voice) && state is SpeechModel.State.Downloading ->
                    getString(R.string.download_progress_fmt, Formatter.formatShortFileSize(this, state.done), total)
                ready -> getString(R.string.speech_model_ready_fmt, total)
                else -> getString(R.string.voice_model_missing_fmt, total)
            },
        )
    }

    private fun voiceLabel(voice: PhoneVoice) = "${getString(voice.title)} · ${getString(voice.about)}"

    /** The voice being downloaded to be used; it is chosen only once it is on the phone. */
    private var awaited: PhoneVoice? = null

    private var picker: VoicePicker? = null

    private fun pickVoice(selected: PhoneVoice? = voice(), downloaded: Boolean = false) {
        picker?.dismiss()
        picker = VoicePicker(this, selected, downloaded) { if (PhoneVoices.installed(this, it)) use(it) else fetch(it) }
            .also { it.show() }
    }

    private fun use(voice: PhoneVoice) {
        VoiceStore.setPhoneVoice(this, voice)
        select(VoiceRole.SPEAK, null)
    }

    private fun fetch(voice: PhoneVoice) {
        awaited = voice
        lifecycleScope.launch {
            // a hidden download goes on, and [onVoiceState] still waits for it
            if (!ensureVoice(voice) && !PhoneVoices.downloading(voice)) awaited = null
        }
    }

    private fun onVoiceState() {
        showVoice()
        val voice = awaited?.takeIf { PhoneVoices.installed(this, it) } ?: return
        awaited = null
        use(voice)
        pickVoice(voice, downloaded = true)
    }

    private fun onVoiceModel() {
        val voice = voice() ?: return
        if (!PhoneVoices.installed(this, voice)) return fetch(voice)
        val shared = PhoneVoice.entries.filter { it.pack == voice.pack }.joinToString { getString(it.title) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.voice_delete_title)
            .setMessage(getString(
                R.string.voice_delete_body, shared,
                Formatter.formatShortFileSize(this, PhoneVoices.pack(this, voice).unpacked),
            ))
            .setPositiveButton(R.string.speech_model_delete) { _, _ ->
                PhoneVoices.delete(this, voice)
                showVoice()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
        val voice = voice()
        binding.rowTtsSource.subtitle(
            tts?.let { voiceProviderName(it) } ?: getString(if (voice != null) R.string.voice_vynkor else R.string.voice_android),
        )
        showVoice()
        showSetup(stt, VoiceRole.RECOGNIZE)
        showSetup(tts, VoiceRole.SPEAK)
        binding.sttHint.text =
            if (stt == null) getString(R.string.voice_stt_phone_hint)
            else getString(R.string.voice_stt_provider_hint, voiceProviderName(stt))
        binding.ttsHint.text = when {
            voice != null -> getString(R.string.voice_vynkor_hint)
            tts == null -> getString(R.string.voice_tts_phone_hint)
            !tts.speaksRussian -> getString(R.string.voice_tts_no_russian_hint, voiceProviderName(tts))
            else -> getString(R.string.voice_tts_provider_hint, voiceProviderName(tts))
        }
    }

    private fun pickLang() {
        val langs = SpeechModel.catalog(this).langs
            .map { it to speechLangName(it) }
            .sortedWith(compareByDescending<Pair<String, String>> { SpeechModel.isOnPhone(this, it.first) }.thenBy { it.second })
        val labels = langs.map { (lang, name) ->
            if (SpeechModel.isOnPhone(this, lang)) getString(R.string.speech_lang_ready_fmt, name) else name
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speech_lang_row)
            .setSingleChoiceItems(labels.toTypedArray(), langs.indexOfFirst { it.first == SpeechModel.lang(this) }) { dialog, which ->
                dialog.dismiss()
                SpeechModel.setLang(this, langs[which].first)
                showSpeechModel(SpeechModel.state.value)
                if (!SpeechModel.installed(this)) onSpeechModel()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showSpeechModel(state: SpeechModel.State) {
        binding.rowSttLang.subtitle(speechLangName(SpeechModel.lang(this)))
        val total = Formatter.formatShortFileSize(this, SpeechModel.totalBytes(this))
        binding.rowSttModel.subtitle(
            when {
                state is SpeechModel.State.Downloading ->
                    getString(R.string.download_progress_fmt, Formatter.formatShortFileSize(this, state.done), total)
                SpeechModel.installed(this) -> getString(R.string.speech_model_ready_fmt, total)
                else -> getString(R.string.speech_model_missing_fmt, total)
            },
        )
    }

    private fun onSpeechModel() {
        if (!SpeechModel.installed(this)) {
            lifecycleScope.launch {
                ensureSpeechModel()
                showSpeechModel(SpeechModel.state.value)
            }
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speech_model_delete_title)
            .setMessage(getString(
                R.string.speech_model_delete_body,
                speechLangName(SpeechModel.lang(this)),
                Formatter.formatShortFileSize(this, SpeechModel.totalBytes(this)),
            ))
            .setPositiveButton(R.string.speech_model_delete) { _, _ ->
                SpeechModel.delete(this)
                showSpeechModel(SpeechModel.state.value)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
        // our own voices stand between Android's and the providers
        val own = if (role == VoiceRole.SPEAK && PhoneVoices.supported) listOf(getString(R.string.voice_vynkor)) else emptyList()
        val phone = listOf(getString(if (role == VoiceRole.SPEAK) R.string.voice_android else R.string.voice_on_phone)) + own
        val labels = phone + providers.map {
            when {
                it == VoiceProvider.CUSTOM -> getString(R.string.voice_custom_long)
                role == VoiceRole.SPEAK && !it.speaksRussian -> getString(R.string.voice_no_russian_fmt, it.title)
                else -> it.title
            }
        }
        val current = selected(role)?.let { providers.indexOf(it) + phone.size }
            ?: if (role == VoiceRole.SPEAK && voice() != null) 1 else 0
        MaterialAlertDialogBuilder(this)
            .setTitle(if (role == VoiceRole.RECOGNIZE) R.string.voice_source_stt else R.string.voice_source_tts)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                if (own.isNotEmpty() && which == 1) return@setSingleChoiceItems pickVoice()
                val provider = providers.getOrNull(which - phone.size)
                if (role == VoiceRole.SPEAK && provider == null) VoiceStore.setPhoneVoice(this, null)
                // chosen only once it can work: a provider without a key would fail on first use
                if (provider == null || VoiceStore.account(this, provider).isReady(role)) select(role, provider)
                else edit(provider, role)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun edit(provider: VoiceProvider, role: VoiceRole) =
        startActivity(VoiceProviderActivity.intent(this, provider, role))

    private companion object {
        const val KEY_AWAITED = "awaited_voice"
    }
}
