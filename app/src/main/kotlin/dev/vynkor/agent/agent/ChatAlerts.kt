package dev.vynkor.agent.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.vynkor.agent.ChatActivity
import dev.vynkor.agent.R

/**
 * Tells the user what happened in a chat while they were elsewhere: the
 * answer is ready, or the assistant waits for a permission. One notification
 * per chat; opening the chat removes it.
 */
object ChatAlerts {
    private const val CHANNEL = "vynkor_chat_alerts"
    private const val ID = 0x6B0000
    private const val PREVIEW = 300

    fun inBackground(): Boolean =
        !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun answered(context: Context, profileId: String, chatId: String, text: String) {
        val title = ChatStore.load(context, profileId, chatId)?.title.orEmpty()
        post(
            context, chatId,
            title.ifBlank { context.getString(R.string.app_name) },
            Speakable.of(text.take(PREVIEW)).trim(),
        )
    }

    fun approvalNeeded(context: Context, chatId: String) = post(
        context, chatId,
        context.getString(R.string.alert_approval_title),
        context.getString(R.string.alert_approval_text),
    )

    /** The chat is on screen. */
    fun seen(context: Context, chatId: String) = NotificationManagerCompat.from(context).cancel(chatId, ID)

    private fun post(context: Context, chatId: String, title: String, text: String) {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled() ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33
        ) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.alert_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context, chatId.hashCode(),
            ChatActivity.open(context).putExtra(ChatActivity.EXTRA_CHAT_ID, chatId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // behind the app lock the words stay behind it too
        val locked = SecurityStore.get(context).enabled
        val hidden = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_vynkor)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.alert_hidden))
            .setContentIntent(open)
            .setGroup(chatId) // or Android folds it together with the connection one
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        val shown = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_vynkor)
            .setColor(ContextCompat.getColor(context, R.color.primary))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden.build())
            .setContentIntent(open)
            .setGroup(chatId)
            .setAutoCancel(true)
        @Suppress("MissingPermission") // checked above
        nm.notify(chatId, ID, (if (locked) hidden else shown).build())
    }
}
