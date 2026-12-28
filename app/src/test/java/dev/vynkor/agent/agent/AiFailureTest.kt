package dev.vynkor.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AiFailureTest {
    @Test
    fun `raw provider errors are sorted`() {
        mapOf(
            "provider returned HTTP 429: {\"error\":{\"message\":\"Rate limit reached\"}}" to AiFailure.TooOften,
            "HTTP 429: insufficient_quota" to AiFailure.Quota,
            "HTTP 401: Incorrect API key provided" to AiFailure.Key,
            "api_key_env 'X' is not allowed" to AiFailure.Key,
            "This model does not support image input" to AiFailure.Picture,
            "This model's maximum context length is 8192 tokens" to AiFailure.TooLong,
            "model 'llama9' not found" to AiFailure.Model,
            "no reply from host for 60s" to AiFailure.TimedOut,
            "HTTP 503 Service Unavailable" to AiFailure.Provider,
            "network plugin error: failed to resolve host vynkor.win: failed to lookup address information" to AiFailure.NoInternet,
            "something else 14290" to AiFailure.Unknown,
        ).forEach { (raw, expected) -> assertEquals(raw, expected, AiFailure.classify(raw)) }
    }
}
