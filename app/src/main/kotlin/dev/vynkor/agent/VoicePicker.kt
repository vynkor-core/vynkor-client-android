package dev.vynkor.agent

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import dev.vynkor.agent.agent.PhoneVoice
import dev.vynkor.agent.agent.PhoneVoices
import dev.vynkor.agent.databinding.ItemVoiceBinding
import dev.vynkor.agent.databinding.SheetVoicesBinding
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The voices of the phone, each with a short recording to compare them by, also before
 * anything is downloaded. [onChoose] gets the voice when the button at the bottom is pressed.
 */
internal class VoicePicker(
    private val activity: AppCompatActivity,
    selected: PhoneVoice?,
    downloaded: Boolean,
    private val onChoose: (PhoneVoice) -> Unit,
) {
    private val sheet = BottomSheetDialog(activity)
    private val content = SheetVoicesBinding.inflate(activity.layoutInflater)
    private val rows = LinkedHashMap<PhoneVoice, ItemVoiceBinding>()
    private var choice = selected ?: PhoneVoice.entries.first()
    private var playing: PhoneVoice? = null
    private var loading: Job? = null
    private var player: MediaPlayer? = null

    init {
        content.voicesHint.setText(if (downloaded) R.string.voice_pick_ready else R.string.voice_pick_hint)
        for (voice in PhoneVoice.entries) {
            val row = ItemVoiceBinding.inflate(activity.layoutInflater, content.voicesList, true)
            row.voiceName.setText(voice.title)
            row.voiceBars.setImageDrawable(SoundBarsDrawable(activity))
            val about = activity.getString(voice.about)
            row.voiceAbout.text =
                if (PhoneVoices.installed(activity, voice)) activity.getString(R.string.speech_lang_ready_fmt, about) else about
            row.root.setOnClickListener {
                choice = voice
                refresh()
            }
            row.voicePlay.setOnClickListener { if (playing == voice) quiet() else play(voice) }
            rows[voice] = row
        }
        content.voicesChoose.setOnClickListener {
            sheet.dismiss()
            onChoose(choice)
        }
        sheet.setContentView(content.root)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.setOnDismissListener { quiet() }
        refresh()
    }

    fun show() = sheet.show()

    fun dismiss() = sheet.dismiss()

    /** Stops the recording. */
    fun quiet() {
        loading?.cancel()
        loading = null
        player?.release()
        player = null
        playing = null
        refresh()
    }

    private fun play(voice: PhoneVoice) {
        quiet()
        playing = voice
        refresh()
        val lang = activity.resources.configuration.locales[0].language
        loading = activity.lifecycleScope.launch {
            try {
                start(PhoneVoices.sampleFile(activity, voice, lang))
            } catch (e: IOException) {
                Log.w("VoicePicker", "no recording", e)
                failed()
            }
        }
    }

    private fun start(file: File) {
        val next = MediaPlayer()
        player = next
        next.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        next.setOnCompletionListener { quiet() }
        next.setOnErrorListener { _, _, _ ->
            failed()
            true
        }
        next.setDataSource(file.path)
        next.prepare()
        next.start()
        refresh()
    }

    private fun failed() {
        quiet()
        // a snackbar would be under the sheet
        Toast.makeText(activity, R.string.voice_sample_failed, Toast.LENGTH_SHORT).show()
    }

    private fun refresh() {
        for ((voice, row) in rows) {
            val name = activity.getString(voice.title)
            row.voiceRadio.isChecked = voice == choice
            row.root.isSelected = voice == choice
            ViewCompat.setStateDescription(row.root, if (voice == choice) activity.getString(R.string.voice_selected) else null)
            // only while it sounds, not while it loads
            row.voiceBars.isVisible = voice == playing && player != null
            row.voicePlay.setIconResource(if (voice == playing) R.drawable.ic_stop else R.drawable.ic_play)
            row.voicePlay.contentDescription =
                activity.getString(if (voice == playing) R.string.voice_listen_stop_fmt else R.string.voice_listen_fmt, name)
        }
        content.voicesChoose.text = if (PhoneVoices.installed(activity, choice)) {
            activity.getString(R.string.voice_choose)
        } else {
            activity.getString(
                R.string.voice_download_choose_fmt,
                Formatter.formatShortFileSize(activity, PhoneVoices.downloadSize(activity, choice)),
            )
        }
    }
}
