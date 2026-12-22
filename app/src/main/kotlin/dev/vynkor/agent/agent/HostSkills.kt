package dev.vynkor.agent.agent

import android.content.Context
import dev.vynkor.agent.ActionReplyStatus
import dev.vynkor.agent.Agent
import org.json.JSONArray

/**
 * What the computer can do: the actions of its plugins, from the kernel's
 * `list_plugins`. The last answer is kept per computer so Home knows it before
 * the connection is up.
 */
object HostSkills {
    private const val PREFS = "host_skills"
    private const val TIMEOUT_MS = 6_000u

    /** Null: never asked, or the computer does not tell this phone. */
    fun known(context: Context, profileId: String): Set<String>? =
        prefs(context).getStringSet(profileId, null)?.toSet()

    /** Blocking: call off the main thread. */
    fun refresh(context: Context, agent: Agent, profileId: String): Set<String>? {
        val reply = agent.kernelCommand("list_plugins", TIMEOUT_MS)
        return when (reply.status) {
            ActionReplyStatus.OK -> runCatching { parse(String(reply.dataJson, Charsets.UTF_8)) }.getOrNull()
                ?.also { prefs(context).edit().putStringSet(profileId, it).apply() }
                ?: known(context, profileId)
            // a guest phone may not look; do not keep promising what it once saw
            ActionReplyStatus.PERMISSION_DENIED -> {
                prefs(context).edit().remove(profileId).apply()
                null
            }
            else -> known(context, profileId)
        }
    }

    internal fun parse(json: String): Set<String> = buildSet {
        val plugins = JSONArray(json)
        for (i in 0 until plugins.length()) {
            val plugin = plugins.optJSONObject(i) ?: continue
            // no filter by state: a "dormant" plugin wakes up when called
            val actions = plugin.optJSONArray("actions") ?: continue
            for (j in 0 until actions.length()) actions.optString(j).takeIf { it.isNotBlank() }?.let(::add)
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
