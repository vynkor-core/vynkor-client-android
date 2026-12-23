package dev.vynkor.agent.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.vynkor.agent.ActionReplyStatus
import dev.vynkor.agent.Agent
import dev.vynkor.agent.ChatActivity
import dev.vynkor.agent.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * What the computer showed as a notification (a reminder, a finished task) is
 * shown on the phone too. The host's `notify` plugin keeps a feed; we ask for
 * what is new while connected and remember where we stopped, per host.
 */
object HostNotices {
    data class Notice(val title: String, val text: String)

    /** [older]: how many more there were than are shown one by one. */
    data class Page(val cursor: String, val shown: List<Notice>, val older: Int)

    private const val PREFS = "vynkor_host_notices"
    private const val CHANNEL = "vynkor_host_notices"
    private const val EVERY_MS = 20_000L

    /** A host without the feed (an old `notify`) is asked rarely. */
    private const val RETRY_MS = 5 * 60_000L
    private const val TIMEOUT_MS = 15_000u
    private const val MAX_SHOWN = 3

    /** Ids after the service's own (1) and before ConfirmGate's (0x7C0000). */
    private const val FIRST_ID = 0x5A0000
    private const val IDS = 0x10000

    fun parse(json: String): Page {
        val reply = JSONObject(json)
        val list = reply.getJSONArray("notifications")
        val all = (0 until list.length()).map { list.getJSONObject(it) }
            .map { Notice(it.optString("title").trim(), it.optString("message").trim()) }
            .filter { it.title.isNotEmpty() || it.text.isNotEmpty() }
        return Page(
            cursor = reply.getString("cursor"),
            shown = all.takeLast(MAX_SHOWN),
            older = reply.optInt("more") + maxOf(0, all.size - MAX_SHOWN),
        )
    }

    /** Runs until its coroutine is cancelled with the connection it belongs to. */
    suspend fun follow(context: Context, agent: Agent, profileId: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        while (true) {
            if (!AgentHolder.connectionState.value || !allowed(context)) {
                delay(EVERY_MS)
                continue
            }
            val after = prefs.getString(profileId, "").orEmpty()
            val page = withContext(Dispatchers.IO) { runCatching { ask(agent, after) }.getOrNull() }
            if (page == null) {
                delay(RETRY_MS)
                continue
            }
            if (page.cursor != after) {
                // Saved first: one lost in a crash is better than the same one again.
                prefs.edit().putString(profileId, page.cursor).commit()
                show(context, page)
            }
            delay(EVERY_MS)
        }
    }

    private fun ask(agent: Agent, after: String): Page? {
        val params = JSONObject().put("after", after).toString().toByteArray()
        val reply = agent.request("kernel", "notify_feed", params, TIMEOUT_MS)
        if (reply.status != ActionReplyStatus.OK) return null
        return parse(String(reply.dataJson, Charsets.UTF_8))
    }

    private fun allowed(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun show(context: Context, page: Page) {
        val nm = NotificationManagerCompat.from(context)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.host_notices_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val earlier = page.older.takeIf { it > 0 }?.let {
            Notice("", context.resources.getQuantityString(R.plurals.host_notices_earlier, it, it))
        }
        val open = PendingIntent.getActivity(
            context, 2, Intent(context, ChatActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        (listOfNotNull(earlier) + page.shown).forEachIndexed { i, notice ->
            // The newest ones keep their own place in the shade.
            val id = FIRST_ID + ((page.cursor.hashCode() and 0xFFFF) + i) % IDS
            @Suppress("MissingPermission") // see allowed()
            nm.notify(
                id,
                NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_vynkor)
                    .setColor(ContextCompat.getColor(context, R.color.primary))
                    .setContentTitle(notice.title.ifEmpty { context.getString(R.string.app_name) })
                    .setContentText(notice.text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }
}
