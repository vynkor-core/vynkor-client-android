package dev.vynkor.agent.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Computers taken off the list. Their chats stay on the phone under the old
 * profile id, so pairing the same computer again gets that id back and the
 * chats with it. Only a hash of the address is kept.
 */
object RemovedHosts {
    private const val PREFS = "vynkor_removed_hosts"
    private const val KEY = "hosts"

    private data class Entry(val id: String, val host: String, val device: String)

    fun remember(context: Context, profile: HostProfile) {
        if (profile.cloud || profile.hostUrl.isBlank()) return
        val entry = Entry(profile.id, hash(profile.hostUrl), profile.deviceId)
        write(context, read(context).filterNot { it.id == entry.id } + entry)
    }

    /** Profile ids whose chats may still be on the phone. */
    fun ids(context: Context): List<String> = read(context).map { it.id }

    /** [profile] under the id it had before it was removed, if it was. */
    fun reclaim(context: Context, profile: HostProfile): HostProfile {
        val host = hash(profile.hostUrl)
        val known = read(context).filter { it.host == host }
        // a new pairing may bring a new device id; the latest removal is the best guess then
        val match = known.lastOrNull { it.device == profile.deviceId } ?: known.lastOrNull() ?: return profile
        forget(context, listOf(match.id))
        return profile.copy(id = match.id)
    }

    fun forget(context: Context, ids: Collection<String>) {
        write(context, read(context).filterNot { it.id in ids })
    }

    /** What identifies a computer in its address: host:port, plus the route on a relay. */
    fun hostKey(url: String): String {
        val address = url.trim().substringAfter("://")
        val route = address.substringAfter('/', "")
        return address.substringBefore('/').lowercase() + if (route.startsWith("r/")) "/$route" else ""
    }

    private fun hash(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(hostKey(url).toByteArray()).joinToString("") { "%02x".format(it) }

    private fun read(context: Context): List<Entry> = runCatching {
        val arr = JSONArray(prefs(context).getString(KEY, null) ?: return emptyList())
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { Entry(it.getString("id"), it.getString("host"), it.optString("device")) }
    }.getOrDefault(emptyList())

    private fun write(context: Context, entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("id", it.id).put("host", it.host).put("device", it.device)) }
        prefs(context).edit().putString(KEY, arr.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
