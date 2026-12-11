package dev.vynkor.agent.agent

import dev.vynkor.agent.R

/**
 * Why the host could not be reached, sorted out of the raw transport error
 * so status lines read as a short reason instead of a socket message. The
 * raw text still goes to the event log (Diagnostics).
 */
enum class HostError(val reason: Int) {
    NameNotFound(R.string.host_err_name_not_found),
    Refused(R.string.host_err_refused),
    TimedOut(R.string.host_err_timed_out),
    NoRoute(R.string.host_err_no_route),
    Certificate(R.string.host_err_certificate),
    Rejected(R.string.host_err_rejected),
    BadAddress(R.string.host_err_bad_address),
    Unknown(R.string.host_err_unknown);

    companion object {
        fun classify(raw: String): HostError {
            val s = raw.lowercase()
            fun has(vararg parts: String) = parts.any { it in s }
            return when {
                has("failed to lookup address", "no address associated", "name or service not known",
                    "nodename nor servname", "temporary failure in name resolution") -> NameNotFound
                has("connection refused") -> Refused
                has("timed out", "timeout", "no answer from") -> TimedOut
                has("network is unreachable", "no route to host", "host is unreachable") -> NoRoute
                has("certificate", "cert pem", "tls config", "unknownissuer") -> Certificate
                has("401", "403", "unauthorized", "forbidden") -> Rejected
                has("url error", "relative url", "invalid url", "empty host", "invalid port") -> BadAddress
                else -> Unknown
            }
        }
    }
}
