package dev.vynkor.agent

import android.content.Context
import dev.vynkor.agent.agent.VoiceException
import dev.vynkor.agent.agent.VoiceProvider

internal fun Context.voiceProviderName(provider: VoiceProvider): String =
    provider.title.ifBlank { getString(R.string.voice_custom) }

/** One line: who failed, why, and the provider's own words when they add something. */
internal fun Context.voiceErrorText(provider: VoiceProvider, error: VoiceException): String {
    val reason = getString(
        when (error.kind) {
            VoiceException.Kind.BAD_KEY -> R.string.voice_error_key
            VoiceException.Kind.NO_CREDIT -> R.string.voice_error_credit
            VoiceException.Kind.BUSY -> R.string.voice_error_busy
            VoiceException.Kind.NETWORK -> R.string.voice_error_network
            VoiceException.Kind.REJECTED -> R.string.voice_error_rejected
        },
    )
    val detail = if (error.kind == VoiceException.Kind.REJECTED && error.detail.isNotBlank()) ": ${error.detail}" else ""
    return "${voiceProviderName(provider)} — $reason$detail"
}
