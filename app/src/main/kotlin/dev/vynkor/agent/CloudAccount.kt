package dev.vynkor.agent

import android.content.Intent
import android.net.Uri
import android.util.Base64
import dev.vynkor.agent.agent.AgentService
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.ProfileCrypto
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** A separate Cloud device session. A linked account never grants control of a kernel. */
internal class CloudAccount(private val activity: AppCompatActivity, private val refresh: () -> Unit) {
    private val prefs = activity.getSharedPreferences("cloud_session", 0)
    private val origin = "https://vynkor.win"
    private var job: Job? = null

    fun subtitle(): String = prefs.getString("email", null) ?: activity.getString(R.string.cloud_signin)

    private suspend fun request(path: String, body: JSONObject? = null, token: String? = null) =
        withContext(Dispatchers.IO) {
            val conn = URL(origin + path).openConnection() as HttpsURLConnection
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
                when (conn.responseCode) {
                    200 -> JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    204 -> JSONObject()
                    401 -> throw SignedOut()
                    else -> error("cloud unavailable")
                }
            } finally { conn.disconnect() }
        }

    private class SignedOut : Exception()

    fun open() {
        if (job?.isActive == true) return
        job = activity.lifecycleScope.launch {
            val progress = MaterialAlertDialogBuilder(activity).setTitle(R.string.cloud_title)
                .setMessage(R.string.cloud_loading).setNegativeButton(R.string.cancel, null).show()
            progress.setOnCancelListener { job?.cancel() }
            progress.setOnDismissListener { if (isActive) job?.cancel() }
            try {
                val encrypted = prefs.getString("session", null)
                var token = encrypted?.let { ProfileCrypto.decrypt(it) }
                if (token == null) {
                    val start = request("/api/device/start", JSONObject().put("name", "Vynkor Android · " + android.os.Build.MODEL))
                    val uri = Uri.parse(start.getString("verification_url_complete"))
                    require(uri.scheme == "https" && uri.authority == "vynkor.win" && uri.path == "/link")
                    val code = JSONObject().put("device_code", start.getString("device_code"))
                    progress.setMessage(activity.getString(R.string.cloud_waiting))
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    val end = android.os.SystemClock.elapsedRealtime() + start.getLong("expires_in") * 1000
                    while (token == null) {
                        delay(start.optLong("interval", 3).coerceIn(3, 30) * 1000)
                        if (android.os.SystemClock.elapsedRealtime() >= end) throw SignedOut()
                        val reply = request("/api/device/poll", code)
                        when (reply.getString("status")) {
                            "pending" -> continue
                            "ok" -> {
                                token = reply.getString("token")
                                val sealed = requireNotNull(ProfileCrypto.encrypt(token))
                                prefs.edit().putString("session", sealed).putString("email", reply.getString("email")).apply()
                                refresh()
                            }
                            else -> throw SignedOut()
                        }
                    }
                }
                val current = requireNotNull(token)
                val devices = request("/api/account/devices", token = current).getJSONArray("devices")
                val rows = (0 until devices.length()).map { index ->
                    val item = devices.getJSONObject(index)
                    item.getString("name") + when {
                        item.optBoolean("current") -> activity.getString(R.string.cloud_current)
                        item.optBoolean("online") -> activity.getString(R.string.cloud_connect)
                        else -> ""
                    }
                }
                MaterialAlertDialogBuilder(activity).setTitle(subtitle())
                    .setItems(rows.toTypedArray()) { _, index ->
                        val selected = devices.getJSONObject(index)
                        if (selected.optBoolean("online") && !selected.optBoolean("current")) {
                            pair(current, selected.getLong("id"))
                        } else activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$origin/account")))
                    }
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.cloud_manage) { _, _ ->
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$origin/account")))
                    }
                    .setNegativeButton(R.string.cloud_logout) { _, _ -> logout(current) }.show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SignedOut) clear()
                errorDialog(if (e is SignedOut) R.string.cloud_expired else R.string.cloud_error)
            } finally {
                progress.setOnDismissListener(null)
                progress.dismiss()
            }
        }
    }

    private fun pair(token: String, host: Long) {
        val recipient = PairEnvelope()
        val dialog = MaterialAlertDialogBuilder(activity).setTitle(R.string.cloud_devices)
            .setMessage(activity.getString(R.string.cloud_compare, recipient.code))
            .setNegativeButton(R.string.cancel, null).show()
        val task = activity.lifecycleScope.launch {
            try {
                val path = "/api/account/pair"
                val start = JSONObject().put("op", "request").put("host", host)
                    .put("key", Base64.encodeToString(recipient.bytes, Base64.NO_WRAP))
                val id = request(path, start, token).getString("id")
                repeat(40) {
                    delay(3000)
                    val result = request(path, JSONObject().put("op", "poll").put("id", id), token)
                    if (result.has("payload")) {
                        val sealed = result.getString("payload")
                        if (sealed.isEmpty()) {
                            errorDialog(R.string.cloud_declined)
                            return@launch
                        }
                        val link = recipient.open(id, Base64.decode(sealed, Base64.DEFAULT))
                        val parsed = dev.vynkor.agent.agent.PairingPayload.parseWithReason(link)
                        require(parsed is dev.vynkor.agent.agent.PairingPayload.Result.Ticket &&
                            parsed.ws.matches(Regex("wss://relay[.]vynkor[.]win/r/[a-f0-9]{64}/ws")))
                        PairingApplier.handle(activity, link, external = true) {
                            AgentService.restartIfRunning(activity)
                            refresh()
                        }
                        return@launch
                    }
                }
                errorDialog(R.string.cloud_declined)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorDialog(R.string.cloud_declined)
            } finally { dialog.dismiss() }
        }
        dialog.setOnDismissListener { task.cancel() }
    }

    private fun clear() {
        prefs.edit().clear().apply()
        refresh()
    }

    private fun logout(token: String) {
        activity.lifecycleScope.launch {
            try {
                request("/api/logout", JSONObject(), token)
                clear()
            } catch (e: SignedOut) {
                clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorDialog(R.string.cloud_error)
            }
        }
    }

    private fun errorDialog(message: Int) {
        MaterialAlertDialogBuilder(activity).setTitle(R.string.cloud_title).setMessage(message)
            .setPositiveButton(R.string.retry) { _, _ -> open() }.setNegativeButton(R.string.cancel, null).show()
    }
}
