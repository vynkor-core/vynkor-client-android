package dev.vynkor.agent.agent

import org.json.JSONException
import org.json.JSONObject

/** One published version of the app, as `latest.json` describes it for this phone. */
internal data class AppRelease(val versionCode: Long, val versionName: String, val apk: RemoteFile) {
    companion object {
        private val SHA256 = Regex("[0-9a-f]{64}")
        private const val MAX_BYTES = 500L * 1024 * 1024

        /**
         * Null when the manifest offers nothing this phone can use: written before
         * updates existed, no APK for its processor, or a link outside [origin].
         */
        fun parse(json: String, abis: List<String>, origin: String): AppRelease? {
            return try {
                val o = JSONObject(json)
                val apks = o.getJSONObject("apks")
                val key = (abis + "universal").firstOrNull(apks::has) ?: return null
                val apk = apks.getJSONObject(key)
                val file = RemoteFile(apk.getString("url"), apk.getLong("size"), apk.getString("sha256").lowercase())
                AppRelease(o.getLong("versionCode"), o.getString("version"), file).takeIf {
                    file.url.startsWith("$origin/") && file.size in 1..MAX_BYTES && SHA256.matches(file.sha256)
                }
            } catch (_: JSONException) {
                null
            }
        }
    }
}
