package dev.vynkor.agent.agent

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

/**
 * CD-01: trades a single-use pairing ticket for this device's credential at
 * `POST /devices/consume`. The endpoint is unauthenticated on purpose — the
 * ticket is the credential — so the only secret on the wire is the ticket,
 * and the answer is the same v2 payload a `vyn device connect` link carries.
 *
 * Blocking; call off the main thread.
 */
object TicketExchange {

    class ExchangeException(message: String) : Exception(message)

    private const val TIMEOUT_MS = 15_000
    private const val MAX_BODY_BYTES = 256 * 1024

    private val relayPath = Regex("""(/r/[a-f0-9]{64})/ws""")

    /** Resolve the consume endpoint, keeping the route prefix for a Vynkor relay. */
    fun consumeUrl(ws: String): String {
        val uri = URI(ws.trim())
        val scheme = when (uri.scheme?.lowercase()) {
            "wss", "https" -> "https"
            "ws", "http" -> "http"
            else -> throw ExchangeException("unsupported host URL")
        }
        val authority = uri.rawAuthority ?: throw ExchangeException("host URL has no host")
        val relay = relayPath.matchEntire(uri.rawPath.orEmpty())
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            (uri.path.orEmpty().startsWith("/r/") && relay == null)
        ) throw ExchangeException("invalid pairing host or relay route")
        if (relay != null) {
            if (scheme != "https" || uri.rawQuery != null || uri.rawFragment != null) {
                throw ExchangeException("invalid secure relay URL")
            }
            return "$scheme://$authority${relay.groupValues[1]}/devices/consume"
        }
        return "$scheme://$authority/devices/consume"
    }

    fun consume(ticket: PairingPayload.Result.Ticket): HostProfile {
        val body = JSONObject().put("ticket", ticket.ticket)
        val secure = consumeUrl(ticket.ws).startsWith("https://")
        if (secure) body.put("renewable", true)
        val text = post(ticket.ws, ticket.certPem, body)
        val profile = when (val r = PairingPayload.fromPayloadJson(text)) {
            is PairingPayload.Result.Ok -> r.profile
            is PairingPayload.Result.Invalid -> throw ExchangeException(r.reason)
            is PairingPayload.Result.Ticket -> throw ExchangeException("host answered with another ticket")
        }
        if (!secure || !JSONObject(text).has("refresh_token")) return profile
        // Bind the long-lived credential to the original TLS endpoint, including relay route.
        return session(profile.copy(hostUrl = ticket.ws, certPem = ticket.certPem), JSONObject(text))
    }

    internal fun session(profile: HostProfile, reply: JSONObject): HostProfile {
        val access = reply.optString("jwt_token")
        val refresh = reply.optString("refresh_token")
        val ttl = reply.optLong("expires_in")
        if (profile.deviceId.isBlank() || reply.optString("device_id") != profile.deviceId ||
            access.isBlank() || !refresh.matches(Regex("[0-9a-f]{64}")) || ttl !in 60L..86400L
        ) throw ExchangeException("invalid session response")
        return profile.copy(jwtToken = access, refreshToken = refresh,
            renewAtMs = System.currentTimeMillis() + ttl * 800L)
    }

    fun renew(profile: HostProfile): HostProfile {
        require(consumeUrl(profile.hostUrl).startsWith("https://") && profile.refreshToken.isNotBlank())
        val body = JSONObject().put("device_id", profile.deviceId).put("refresh_token", profile.refreshToken)
        return session(profile, JSONObject(post(profile.hostUrl, profile.certPem, body)))
    }

    private fun post(ws: String, cert: String, request: JSONObject): String {
        val endpoint = consumeUrl(ws)
        if (cert.isNotBlank() && relayPath.matches(URI(ws).rawPath.orEmpty())) {
            return dev.vynkor.agent.privateExchange(ws, cert, request.toString())
                ?: throw ExchangeException("private relay exchange failed")
        }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            if (conn is HttpsURLConnection && cert.isNotBlank()) pin(conn, cert)
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = request.toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val text = readCapped(if (status in 200..299) conn.inputStream else conn.errorStream)
            if (status !in 200..299) {
                val reason = runCatching { JSONObject(text).optString("message") }.getOrNull()
                    ?.ifBlank { null } ?: "HTTP $status"
                throw ExchangeException("host refused the ticket: $reason")
            }
            return text
        } catch (e: ExchangeException) {
            throw e
        } catch (e: Exception) {
            throw ExchangeException("cannot reach the host: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    private fun readCapped(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        stream.use {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_BODY_BYTES) throw ExchangeException("host answer too large")
            }
            return out.toString("UTF-8")
        }
    }

    /**
     * Trust exactly the cert the QR carried (self-signed kernel cert), under
     * any host name — the same pinning rule the Rust transport applies to wss.
     */
    private fun pin(conn: HttpsURLConnection, pem: String) {
        val certs = CertificateFactory.getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII)))
            .filterIsInstance<X509Certificate>()
        if (certs.isEmpty()) throw ExchangeException("cert_pem contained no certificates")
        val pinned = certs.map { it.encoded.toList() }.toSet()
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw java.security.cert.CertificateException("client auth not supported")

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw java.security.cert.CertificateException("empty chain")
                if (leaf.encoded.toList() !in pinned) {
                    throw java.security.cert.CertificateException("server cert does not match the pinned cert")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(tm), null)
        conn.sslSocketFactory = ctx.socketFactory
        // identity is the pinned cert itself, not a CA-issued name
        conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
    }
}
