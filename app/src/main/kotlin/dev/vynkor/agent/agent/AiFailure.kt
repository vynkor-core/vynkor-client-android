package dev.vynkor.agent.agent

import dev.vynkor.agent.R

/**
 * What went wrong with an answer, sorted out of the raw text of the computer
 * or the AI provider, so the chat says what to do instead of quoting JSON.
 * The raw text stays one tap away (ChatMessage.details).
 */
enum class AiFailure(val text: Int) {
    Quota(R.string.ai_err_quota),
    TooOften(R.string.ai_err_too_often),
    Key(R.string.ai_err_key),
    Picture(R.string.ai_err_picture),
    TooLong(R.string.ai_err_too_long),
    Model(R.string.ai_err_model),
    TimedOut(R.string.ai_err_timed_out),
    Provider(R.string.ai_err_provider),
    Offline(R.string.not_connected),
    NoInternet(R.string.ai_err_no_internet),
    Unknown(R.string.ai_error);

    companion object {
        fun classify(raw: String): AiFailure {
            val s = raw.lowercase()
            fun has(vararg parts: String) = parts.any { it in s }
            fun code(vararg codes: Int) = codes.any { Regex("(?<!\\d)$it(?!\\d)").containsMatchIn(s) }
            return when {
                // the computer or server Vynkor runs on, not the phone
                has("failed to resolve host", "dns error", "name resolution", "network is unreachable") -> NoInternet
                has("quota", "insufficient credit", "insufficient balance", "billing", "payment required") || code(402) -> Quota
                has("rate limit", "rate_limit", "too many requests") || code(429) -> TooOften
                has("api key", "api_key", "apikey", "unauthorized", "authentication", "invalid key") || code(401, 403) -> Key
                has("image", "vision", "multimodal") -> Picture
                has("context length", "context_length", "maximum context", "too many tokens", "prompt is too long",
                    "payload too large", "frame too large") || code(413) -> TooLong
                has("model") && (has("not found", "does not exist", "unknown", "not_found") || code(404)) -> Model
                has("timed out", "timeout", "no reply from host", "deadline") || code(408, 504) -> TimedOut
                has("overloaded", "unavailable", "bad gateway", "internal server error") || code(500, 502, 503, 529) -> Provider
                has("not connected", "disconnected", "connection closed", "agent stopped") -> Offline
                else -> Unknown
            }
        }
    }
}
