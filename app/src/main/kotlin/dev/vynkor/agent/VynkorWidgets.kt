package dev.vynkor.agent

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.LocaleList
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatDelegate
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore

/**
 * Home-screen widgets. RemoteViews cannot observe flows: every lifecycle
 * change pushes a snapshot via [pushAll]; [onUpdate] covers fresh placement
 * and launcher restores.
 */
abstract class VynkorWidget : AppWidgetProvider() {

    internal abstract fun render(context: Context): RemoteViews

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        manager.updateAppWidget(appWidgetIds, render(localized(context)))
    }

    companion object {
        private val all = listOf(AgentStatusWidget(), VoiceWidget(), AskWidget(), PanelWidget())

        /** Re-renders every placed widget from [AgentHolder]'s live state. */
        fun pushAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            all.forEach { widget ->
                val ids = manager.getAppWidgetIds(ComponentName(context, widget.javaClass))
                if (ids.isNotEmpty()) widget.onUpdate(context, manager, ids)
            }
        }

        /** Strings follow the in-app language at once, not after the next launcher restore. */
        private fun localized(context: Context): Context {
            val locales = AppCompatDelegate.getApplicationLocales()
            if (locales.isEmpty) return context
            val config = Configuration(context.resources.configuration)
            config.setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
            return context.createConfigurationContext(config)
        }
    }
}

/** Computer, connection and a power button. Keeps its old name: placed widgets are bound to it. */
class AgentStatusWidget : VynkorWidget() {

    override fun render(context: Context) = RemoteViews(context.packageName, R.layout.widget_status).apply {
        bindStatus(context, WidgetPalette.of(context))
        setOnClickPendingIntent(android.R.id.background, openChat(context, null))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_TOGGLE) {
            if (AgentHolder.agent != null) AgentService.stop(context) else AgentService.start(context)
        }
    }

    internal companion object {
        const val ACTION_TOGGLE = "dev.vynkor.agent.widget.TOGGLE"
    }
}

/** The Home orb: one tap starts a new chat by voice. */
class VoiceWidget : VynkorWidget() {

    override fun render(context: Context) = RemoteViews(context.packageName, R.layout.widget_voice).apply {
        val palette = WidgetPalette.of(context)
        tint(context, R.id.orbRing, palette.container)
        tint(context, R.id.orbCookie, R.color.surface)
        tint(context, R.id.orbKey, palette.primary)
        tint(context, R.id.orbMic, palette.onPrimary)
        setContentDescription(android.R.id.background, context.getString(R.string.widget_voice_name))
        setOnClickPendingIntent(android.R.id.background, openChat(context, ChatActivity.AUTO_VOICE))
    }
}

/** Search-bar style line: type, photograph or say it. */
class AskWidget : VynkorWidget() {

    override fun render(context: Context) = RemoteViews(context.packageName, R.layout.widget_ask).apply {
        val palette = WidgetPalette.of(context)
        bindMark(context, palette)
        setTextViewText(R.id.askHint, context.getString(R.string.widget_ask_hint))
        textColor(context, R.id.askHint, R.color.on_surface_variant)
        bindActions(context, palette)
        setOnClickPendingIntent(android.R.id.background, openChat(context, ChatActivity.AUTO_TYPE))
    }
}

/** Status on top, chat, voice and camera below. */
class PanelWidget : VynkorWidget() {

    override fun render(context: Context) = RemoteViews(context.packageName, R.layout.widget_panel).apply {
        val palette = WidgetPalette.of(context)
        bindStatus(context, palette)
        bindActions(context, palette)
        tint(context, R.id.widgetChatBg, palette.container)
        tint(context, R.id.widgetChatIcon, palette.onContainer)
        label(context, R.id.widgetChatLabel, R.string.widget_tile_chat, palette.onContainer)
        label(context, R.id.widgetVoiceLabel, R.string.widget_tile_voice, palette.onPrimary)
        label(context, R.id.widgetCameraLabel, R.string.widget_tile_camera, palette.onContainer)
        setOnClickPendingIntent(R.id.widgetChat, openChat(context, ChatActivity.AUTO_TYPE))
        setOnClickPendingIntent(android.R.id.background, openChat(context, null))
    }
}

private fun RemoteViews.label(context: Context, view: Int, text: Int, @ColorRes color: Int) {
    setTextViewText(view, context.getString(text))
    textColor(context, view, color)
}

private fun RemoteViews.bindMark(context: Context, palette: WidgetPalette) {
    tint(context, R.id.widgetBg, R.color.surface)
    tint(context, R.id.widgetMark, palette.container)
    tint(context, R.id.widgetMarkDot, palette.primary)
}

/** Voice and camera buttons, shared by the line and the panel. */
private fun RemoteViews.bindActions(context: Context, palette: WidgetPalette) {
    tint(context, R.id.widgetVoiceBg, palette.primary)
    tint(context, R.id.widgetVoiceIcon, palette.onPrimary)
    tint(context, R.id.widgetCameraBg, palette.container)
    tint(context, R.id.widgetCameraIcon, palette.onContainer)
    setContentDescription(R.id.widgetVoice, context.getString(R.string.widget_tile_voice))
    setContentDescription(R.id.widgetCamera, context.getString(R.string.widget_tile_camera))
    setOnClickPendingIntent(R.id.widgetVoice, openChat(context, ChatActivity.AUTO_VOICE))
    setOnClickPendingIntent(R.id.widgetCamera, openChat(context, ChatActivity.AUTO_CAMERA))
}

private fun RemoteViews.bindStatus(context: Context, palette: WidgetPalette) {
    bindMark(context, palette)
    val profile = ProfileStore.active(context)
    // the button follows what a tap does (agent running), not the connection:
    // while reconnecting it must offer to stop
    val running = AgentHolder.agent != null
    val online = running && AgentHolder.connectionState.value
    val host = AgentHolder.hostStatus.value
    val (status, dot) = when {
        profile == null -> R.string.widget_no_host to R.color.disconnected
        profile.cloud -> R.string.cloud_ai_status to R.color.connected
        online -> R.string.widget_online to R.color.connected
        !running -> R.string.widget_offline to R.color.disconnected
        host is HostStatus.Connecting -> R.string.status_connecting to R.color.connecting
        host is HostStatus.Reconnecting -> R.string.status_reconnecting to R.color.connecting
        host is HostStatus.Unreachable -> R.string.widget_unreachable to R.color.unreachable
        else -> R.string.widget_offline to R.color.disconnected
    }
    setTextViewText(R.id.widgetTitle, profile?.name?.ifBlank { null } ?: context.getString(R.string.widget_brand))
    textColor(context, R.id.widgetTitle, R.color.on_surface)
    label(context, R.id.widgetStatus, status, R.color.on_surface_variant)
    tint(context, R.id.widgetDot, dot)
    tint(context, R.id.widgetToggleBg, if (running) palette.container else palette.primary)
    tint(context, R.id.widgetToggleIcon, if (running) palette.onContainer else palette.onPrimary)
    setContentDescription(
        R.id.widgetToggle,
        context.getString(if (running) R.string.widget_stop else R.string.widget_start),
    )
    setOnClickPendingIntent(
        R.id.widgetToggle,
        // nothing to start without a computer: lead to adding one, or to Vynkor AI
        if (profile == null || profile.cloud) openChat(context, null) else PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, AgentStatusWidget::class.java).setAction(AgentStatusWidget.ACTION_TOGGLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ),
    )
}

/** Opens the chat; with [action], a new one that starts with it. Without a computer, Home helps to add one. */
private fun openChat(context: Context, action: String?): PendingIntent {
    val intent = if (ProfileStore.active(context) == null) {
        Intent(context, HomeActivity::class.java)
    } else {
        Intent(context, ChatActivity::class.java).apply {
            if (action != null) {
                putExtra(ChatActivity.EXTRA_NEW_CHAT, true)
                putExtra(ChatActivity.EXTRA_AUTO_ACTION, action)
            }
        }
    }
    // extras do not tell pending intents apart, the request code does
    val code = listOf(null, ChatActivity.AUTO_VOICE, ChatActivity.AUTO_CAMERA, ChatActivity.AUTO_TYPE).indexOf(action)
    return PendingIntent.getActivity(
        context,
        code,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
