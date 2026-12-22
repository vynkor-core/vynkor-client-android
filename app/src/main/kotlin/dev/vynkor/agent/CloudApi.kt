package dev.vynkor.agent

import android.content.Context
import dev.vynkor.agent.agent.ProfileCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** The account session of this phone and the calls it can make. It never grants control of a kernel. */
internal class CloudApi(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cloud_session", 0)

    class SignedOut : Exception()

    /** The server's own words, already meant for people. */
    class Refused(message: String) : Exception(message)

    val email: String? get() = prefs.getString("email", null)

    val token: String? get() = prefs.getString("session", null)?.let { ProfileCrypto.decrypt(it) }

    fun save(token: String, email: String) {
        val sealed = requireNotNull(ProfileCrypto.encrypt(token))
        prefs.edit().putString("session", sealed).putString("email", email).apply()
    }

    fun clear() = prefs.edit().clear().apply()

    /** Signed-in call; throws [SignedOut] when the session is gone. */
    suspend fun call(path: String, body: JSONObject? = null): JSONObject =
        request(path, body, token ?: throw SignedOut())

    suspend fun request(path: String, body: JSONObject? = null, token: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val conn = URL(ORIGIN + path).openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    conn.doOutput = true
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                when (val code = conn.responseCode) {
                    200 -> JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    204 -> JSONObject()
                    401 -> throw SignedOut()
                    else -> {
                        val text = runCatching {
                            JSONObject(conn.errorStream.bufferedReader().use { it.readText() })
                                .getJSONObject("error").getString("message")
                        }.getOrNull()
                        if (code in 400..499 && !text.isNullOrBlank()) throw Refused(text)
                        error("cloud unavailable: $code")
                    }
                }
            } finally {
                conn.disconnect()
            }
        }

    companion object {
        const val ORIGIN = "https://vynkor.win"
    }
}

internal data class CloudOffer(
    val kind: String,
    val id: String,
    val title: String,
    val priceUsd: Double,
    val credits: Long,
    val answers: Long,
    /** 0 for a top-up: it does not expire with a period. */
    val days: Int,
)

/** `/api/me`: who this is and what is left. */
internal data class CloudMe(
    val email: String,
    val name: String,
    val planId: String,
    val planTitle: String,
    val active: Boolean,
    /** Seconds; 0 when the plan has no end. */
    val periodEnd: Long,
    val planCredits: Long,
    val planCreditsTotal: Long,
    val walletCredits: Long,
    val credits: Long,
    val answersLeft: Long,
    val periodCalls: Long,
    val periodCredits: Long,
    /** Why requests are refused right now, in the server's words. */
    val blocked: String?,
    val paymentsOpen: Boolean,
    val server: CloudServer,
    val offers: List<CloudOffer>,
) {
    companion object {
        fun parse(o: JSONObject): CloudMe {
            val used = o.optJSONObject("period_usage")
            return CloudMe(
                email = o.optString("email"),
                name = o.text("name").orEmpty(),
                planId = o.optString("plan"),
                planTitle = o.optString("plan_title"),
                active = o.optBoolean("active"),
                periodEnd = o.optLong("period_end"),
                planCredits = o.optLong("plan_credits"),
                planCreditsTotal = o.optLong("plan_credits_total"),
                walletCredits = o.optLong("wallet_credits"),
                credits = o.optLong("credits"),
                answersLeft = o.optLong("answers_left"),
                periodCalls = used?.optLong("calls") ?: 0,
                periodCredits = used?.optLong("credits") ?: 0,
                blocked = o.text("blocked"),
                paymentsOpen = o.optBoolean("payments_open"),
                server = CloudServer.parse(o.optJSONObject("hosting")),
                offers = offers("plan", o.optJSONArray("plans")) + offers("topup", o.optJSONArray("topups")),
            )
        }

        private fun offers(kind: String, items: JSONArray?) = items.objects().map {
            CloudOffer(
                kind, it.getString("id"), it.optString("title"), it.optDouble("price_usd", 0.0),
                it.optLong("credits"), it.optLong("answers"), it.optInt("days"),
            )
        }
    }
}

/** The person's own always-on kernel. It is made, paired and managed on the site only. */
internal enum class CloudServer {
    NONE, INCLUDED, STOPPED, RUNNING;

    companion object {
        fun parse(hosting: JSONObject?): CloudServer {
            val server = hosting?.optJSONObject("server")
            return when {
                server != null -> if (server.optString("state") == "running") RUNNING else STOPPED
                hosting?.optJSONObject("included") != null -> INCLUDED
                else -> NONE
            }
        }
    }
}

internal data class CloudDay(val day: Long, val calls: Long, val credits: Long)

internal data class CloudCall(val at: Long, val device: String, val inputTokens: Long, val outputTokens: Long, val credits: Long)

/** `/api/usage`: spending by day and the latest requests. */
internal data class CloudUsage(val days: List<CloudDay>, val recent: List<CloudCall>) {
    val calls: Long get() = days.sumOf { it.calls }
    val credits: Long get() = days.sumOf { it.credits }

    companion object {
        fun parse(o: JSONObject) = CloudUsage(
            days = o.optJSONArray("days").objects().map { CloudDay(it.optLong("day"), it.optLong("calls"), it.optLong("credits")) },
            recent = o.optJSONArray("recent").objects().map {
                CloudCall(
                    it.optLong("at"), it.text("device").orEmpty(), it.optLong("input_tokens"),
                    it.optLong("output_tokens"), it.optLong("credits"),
                )
            },
        )
    }
}

internal data class CloudDevice(val id: Long, val name: String, val online: Boolean, val current: Boolean) {
    companion object {
        fun parse(o: JSONObject): List<CloudDevice> = o.optJSONArray("devices").objects().map {
            CloudDevice(it.getLong("id"), it.optString("name"), it.optBoolean("online"), it.optBoolean("current"))
        }
    }
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** optString turns JSON null into "null". */
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
