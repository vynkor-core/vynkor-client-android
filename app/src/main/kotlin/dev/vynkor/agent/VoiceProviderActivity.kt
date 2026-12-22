package dev.vynkor.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.ProviderSpeaker
import dev.vynkor.agent.agent.VoiceAccount
import dev.vynkor.agent.agent.VoiceClient
import dev.vynkor.agent.agent.VoiceException
import dev.vynkor.agent.agent.VoiceProvider
import dev.vynkor.agent.agent.VoiceStore
import dev.vynkor.agent.agent.VoiceUrl
import dev.vynkor.agent.agent.WavFile
import dev.vynkor.agent.databinding.ActivityVoiceProviderBinding
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Key, model and voice of one provider. Saving also selects it for the job it was opened for. */
class VoiceProviderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceProviderBinding
    private lateinit var provider: VoiceProvider
    private lateinit var role: VoiceRole
    private lateinit var saved: VoiceAccount
    private var check: Job? = null
    private var speaker: ProviderSpeaker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // the key must not land in a screenshot or the recents preview
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        provider = VoiceProvider.byId(intent.getStringExtra(EXTRA_PROVIDER)) ?: return finish()
        role = if (intent.getBooleanExtra(EXTRA_SPEAK, false)) VoiceRole.SPEAK else VoiceRole.RECOGNIZE
        binding = ActivityVoiceProviderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        saved = VoiceStore.account(this, provider)
        binding.back.setOnClickListener { finish() }
        binding.title.text = voiceProviderName(provider)
        binding.about.setText(R.string.voice_form_hint)
        binding.baseUrlLayout.isVisible = provider == VoiceProvider.CUSTOM
        binding.baseUrlLayout.helperText = getString(R.string.voice_field_url_hint)
        binding.modelLayout.isVisible = provider.hasModels
        binding.voiceLayout.isVisible = role == VoiceRole.SPEAK
        when (provider) {
            VoiceProvider.DEEPSEEK -> binding.voiceLayout.helperText = "stella, tide"
            VoiceProvider.ELEVENLABS -> binding.voiceLayout.helperText = getString(R.string.voice_field_voice_id_hint)
            else -> Unit
        }
        if (savedInstanceState == null) {
            binding.baseUrl.setText(saved.baseUrl)
            binding.key.setText(saved.key)
            binding.model.setText(if (role == VoiceRole.RECOGNIZE) saved.sttModel else saved.ttsModel)
            binding.voice.setText(saved.voice)
        }
        binding.getKey.isVisible = provider.keysUrl.isNotBlank()
        binding.getKey.setOnClickListener { openLink(provider.keysUrl) }
        binding.save.setOnClickListener { save() }
        binding.check.setOnClickListener { check() }
        binding.forget.isVisible = saved != VoiceAccount(provider)
        binding.forget.setOnClickListener {
            VoiceStore.forget(this, provider)
            finish()
        }
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
    }

    override fun onStop() {
        super.onStop()
        check?.cancel()
        speaker?.stop()
    }

    private fun typed(): VoiceAccount {
        val model = binding.model.text.toString().trim()
        return saved.copy(
            key = binding.key.text.toString().trim(),
            baseUrl = binding.baseUrl.text.toString().trim(),
            sttModel = if (role == VoiceRole.RECOGNIZE) model else saved.sttModel,
            ttsModel = if (role == VoiceRole.SPEAK) model else saved.ttsModel,
            voice = binding.voice.text.toString().trim(),
        )
    }

    /** Marks what is missing; true when nothing is. */
    private fun validate(account: VoiceAccount): Boolean {
        fun need(ok: Boolean, message: Int): String? = if (ok) null else getString(message)
        binding.baseUrlLayout.error = need(VoiceUrl.isAllowed(account.baseUrl), R.string.voice_need_url)
        binding.keyLayout.error =
            need(account.key.isNotBlank() || provider == VoiceProvider.CUSTOM, R.string.voice_need_value)
        binding.modelLayout.error =
            need(!provider.hasModels || !binding.model.text.isNullOrBlank(), R.string.voice_need_value)
        binding.voiceLayout.error =
            need(role != VoiceRole.SPEAK || account.voice.isNotBlank(), R.string.voice_need_value)
        return account.isReady(role)
    }

    private fun save() {
        val account = typed()
        if (!validate(account)) return
        if (!VoiceStore.save(this, account)) {
            report(getString(R.string.voice_not_saved))
            return
        }
        if (role == VoiceRole.RECOGNIZE) VoiceStore.setSttProvider(this, provider)
        else VoiceStore.setTtsProvider(this, provider)
        finish()
    }

    /** Spends a second of audio to prove that the key, the model and the voice work. */
    private fun check() {
        val account = typed()
        if (!validate(account)) return
        check?.cancel()
        speaker?.stop()
        // the verdict appears under the buttons
        WindowCompat.getInsetsController(window, binding.root).hide(WindowInsetsCompat.Type.ime())
        report(getString(R.string.voice_checking))
        if (role == VoiceRole.SPEAK) {
            speaker = ProviderSpeaker(
                context = this,
                scope = lifecycleScope,
                account = account,
                onDone = { report(getString(R.string.voice_check_ok)) },
                onError = { report(voiceErrorText(provider, it)) },
            ).also { it.speak(if (provider.speaksRussian) getString(R.string.voice_sample) else ENGLISH_SAMPLE) }
        } else {
            check = lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { VoiceClient(account).transcribe(tone()) }
                    report(getString(R.string.voice_check_ok))
                } catch (e: VoiceException) {
                    report(voiceErrorText(provider, e))
                }
            }
        }
    }

    private fun report(text: String) {
        binding.result.text = text
        binding.result.isVisible = true
    }

    /** One second of a quiet tone: tests the key without using the microphone. */
    private fun tone(): ByteArray {
        val rate = 16_000
        return WavFile.encode(ShortArray(rate) { (sin(2 * PI * 220 * it / rate) * 1500).toInt().toShort() }, rate)
    }

    internal companion object {
        private const val EXTRA_PROVIDER = "provider"
        private const val EXTRA_SPEAK = "speak"
        private const val ENGLISH_SAMPLE = "Hello! This is how Vynkor will read replies aloud."

        fun intent(context: Context, provider: VoiceProvider, role: VoiceRole): Intent =
            Intent(context, VoiceProviderActivity::class.java)
                .putExtra(EXTRA_PROVIDER, provider.id)
                .putExtra(EXTRA_SPEAK, role == VoiceRole.SPEAK)
    }
}
