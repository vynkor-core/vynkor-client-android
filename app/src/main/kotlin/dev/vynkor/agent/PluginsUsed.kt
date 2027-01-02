package dev.vynkor.agent

import android.content.Context
import androidx.annotation.DrawableRes
import dev.vynkor.agent.agent.UsedTool

/**
 * Which plugins an answer came from: the calls kept with the message, a line for each
 * plugin, in the order they were first used. The desktop app shows the same
 * (`tools_used.rs`).
 */
internal object PluginsUsed {
    data class Plugin(val id: String, val name: String, @param:DrawableRes val icon: Int, val line: String, val failed: Boolean)

    /** What this phone offers the model, without a device name in front. */
    private val PHONE = setOf(
        "flashlight", "calls", "sms", "contacts", "calendar", "launcher", "ringer", "dnd",
        "brightness", "clipboard", "battery", "geo", "wifi", "bluetooth", "device",
    )

    fun of(context: Context, tools: List<UsedTool>): List<Plugin> =
        tools.groupBy { pluginOf(it.name).let { id -> id to name(context, id, it.name) } }.map { (key, calls) ->
            val (id, name) = key
            val did = calls.map { call ->
                val bare = call.name.substringAfterLast('.')
                DID[bare]?.let(context::getString) ?: ApprovalText.clean(bare)
            }.distinct().joinToString()
            val failed = calls.none { it.ok }
            val line = context.getString(if (failed) R.string.used_failed else R.string.used_line, name, did)
            Plugin(id, name, ICONS[id] ?: R.drawable.ic_used_extension, line, failed)
        }

    /** The actions of a plugin share their first word. */
    internal fun pluginOf(tool: String): String {
        if ('.' in tool || tool in PHONE) return "phone"
        if (tool == "home_get" || tool == "home_arrange" || tool.startsWith("plugin_settings_")) return "desktop"
        return when (val first = tool.substringBefore('_')) {
            "look", "block", "automation" -> "desktop"
            "alarm", "timer" -> "timers"
            "bt", "wifi" -> "connectivity"
            "budget", "currency", "expense", "unit" -> "money"
            "chat" -> "chats"
            "cloud" -> "cloud-sync"
            "contact" -> "contacts"
            "container" -> "docker"
            "db" -> "database"
            "document", "images" -> "pdf"
            "event", "google" -> "calendar"
            "fs" -> "filesystem"
            "gh" -> "github"
            "goal", "memory", "owner", "routine" -> "agent"
            "http" -> "network"
            "index" -> "indexer"
            "launch" -> "launcher"
            "map", "place", "places", "route" -> "maps"
            "note" -> "notes"
            "push" -> "notify"
            "rule" -> "automations"
            "schedule" -> "scheduler"
            "secret" -> "secrets"
            "stt", "tts" -> "speech"
            "sys" -> "system"
            "task" -> "tasks"
            "tg" -> "telegram"
            "tgbot" -> "telegram-bot"
            "vec" -> "vector-db"
            "web", "wiki" -> "search"
            else -> first
        }
    }

    private fun name(context: Context, id: String, tool: String): String = when (id) {
        "phone" -> tool.substringBeforeLast('.', "").let(ApprovalText::clean).ifEmpty { context.getString(R.string.plugin_phone) }
        "desktop" -> "Vynkor"
        "docker" -> "Docker"
        "github" -> "GitHub"
        "mcp" -> "MCP"
        "mqtt" -> "MQTT"
        "pdf" -> "PDF"
        "telegram" -> "Telegram"
        "telegram-bot" -> "Telegram Bot"
        "youtube" -> "YouTube"
        else -> NAMES[id]?.let(context::getString) ?: ApprovalText.clean(id)
    }

    private val NAMES = mapOf(
        "a11y" to R.string.plugin_a11y,
        "agent" to R.string.plugin_agent,
        "automations" to R.string.plugin_automations,
        "backup" to R.string.plugin_backup,
        "browser" to R.string.plugin_browser,
        "calendar" to R.string.plugin_calendar,
        "capture" to R.string.plugin_capture,
        "chats" to R.string.plugin_chats,
        "clipboard" to R.string.plugin_clipboard,
        "connectivity" to R.string.plugin_connectivity,
        "contacts" to R.string.plugin_contacts,
        "email" to R.string.plugin_email,
        "filesystem" to R.string.plugin_filesystem,
        "home" to R.string.plugin_home,
        "input" to R.string.plugin_input,
        "launcher" to R.string.plugin_launcher,
        "library" to R.string.plugin_library,
        "maps" to R.string.plugin_maps,
        "media" to R.string.plugin_media,
        "metrics" to R.string.plugin_metrics,
        "money" to R.string.plugin_money,
        "network" to R.string.plugin_network,
        "notes" to R.string.plugin_notes,
        "notify" to R.string.plugin_notify,
        "rss" to R.string.plugin_rss,
        "scheduler" to R.string.plugin_scheduler,
        "search" to R.string.plugin_search,
        "sound" to R.string.plugin_sound,
        "speech" to R.string.plugin_speech,
        "system" to R.string.plugin_system,
        "tasks" to R.string.plugin_tasks,
        "timers" to R.string.plugin_timers,
        "uptime" to R.string.plugin_uptime,
        "weather" to R.string.plugin_weather,
        "window" to R.string.plugin_window,
    )

    private val ICONS = mapOf(
        "weather" to R.drawable.ic_weather,
        "notes" to R.drawable.ic_used_note,
        "tasks" to R.drawable.ic_used_checklist,
        "calendar" to R.drawable.ic_calendar_today,
        "email" to R.drawable.ic_mail_outline,
        "contacts" to R.drawable.ic_person,
        "presence" to R.drawable.ic_person,
        "telegram" to R.drawable.ic_send,
        "telegram-bot" to R.drawable.ic_send,
        "media" to R.drawable.ic_play,
        "youtube" to R.drawable.ic_play,
        "library" to R.drawable.ic_image,
        "capture" to R.drawable.ic_image,
        "system" to R.drawable.ic_used_computer,
        "window" to R.drawable.ic_used_computer,
        "launcher" to R.drawable.ic_apps,
        "clipboard" to R.drawable.ic_copy,
        "filesystem" to R.drawable.ic_folder,
        "pdf" to R.drawable.ic_file,
        "home" to R.drawable.ic_used_bulb,
        "mqtt" to R.drawable.ic_used_sensors,
        "rss" to R.drawable.ic_used_rss,
        "scheduler" to R.drawable.ic_used_schedule,
        "timers" to R.drawable.ic_used_schedule,
        "automations" to R.drawable.ic_flash,
        "search" to R.drawable.ic_search,
        "network" to R.drawable.ic_language,
        "browser" to R.drawable.ic_language,
        "github" to R.drawable.ic_code,
        "metrics" to R.drawable.ic_data,
        "uptime" to R.drawable.ic_data,
        "notify" to R.drawable.ic_notifications,
        "sound" to R.drawable.ic_volume,
        "speech" to R.drawable.ic_mic,
        "connectivity" to R.drawable.ic_hosts,
        "maps" to R.drawable.ic_place,
        "chats" to R.drawable.ic_chat,
        "agent" to R.drawable.ic_spark,
        "desktop" to R.drawable.ic_palette,
        "phone" to R.drawable.ic_used_smartphone,
        "backup" to R.drawable.ic_history,
    )

    private val DID = mapOf(
        "contact_list" to R.string.did_contact_list,
        "contact_resolve" to R.string.did_contact_list,
        "contact_get" to R.string.did_contact_list,
        "contact_create" to R.string.did_contact_create,
        "contact_update" to R.string.did_contact_update,
        "contact_birthdays" to R.string.did_contact_birthdays,
        "tg_send_message" to R.string.did_tg_send_message,
        "tg_get_history" to R.string.did_tg_get_history,
        "tg_get_message" to R.string.did_tg_get_history,
        "tg_get_unread" to R.string.did_tg_get_history,
        "tg_list_unread" to R.string.did_tg_get_history,
        "tg_search" to R.string.did_tg_search,
        "tg_list_dialogs" to R.string.did_tg_list_dialogs,
        "home_set" to R.string.did_home_set,
        "home_set_confirmed" to R.string.did_home_set,
        "home_devices" to R.string.did_home_devices,
        "home_state" to R.string.did_home_state,
        "home_telemetry" to R.string.did_home_state,
        "home_history" to R.string.did_home_state,
        "home_scene_run" to R.string.did_home_scene_run,
        "home_scenes" to R.string.did_home_scenes,
        "web_search" to R.string.did_web_search,
        "wiki_search" to R.string.did_web_search,
        "web_read" to R.string.did_web_read,
        "wiki_read" to R.string.did_web_read,
        "http_request" to R.string.did_web_read,
        "email_list" to R.string.did_email_list,
        "email_read" to R.string.did_email_read,
        "email_attachment" to R.string.did_email_read,
        "email_send" to R.string.did_email_send,
        "email_reply" to R.string.did_email_send,
        "email_draft" to R.string.did_email_draft,
        "event_create" to R.string.did_event_create,
        "google_event_create" to R.string.did_event_create,
        "event_list" to R.string.did_event_list,
        "event_get" to R.string.did_event_list,
        "event_upcoming" to R.string.did_event_list,
        "google_event_list" to R.string.did_event_list,
        "google_event_get" to R.string.did_event_list,
        "google_calendar_free_busy" to R.string.did_event_list,
        "event_update" to R.string.did_event_update,
        "google_event_update" to R.string.did_event_update,
        "event_delete" to R.string.did_event_delete,
        "google_event_delete" to R.string.did_event_delete,
        "media_play" to R.string.did_media_play,
        "media_play_pause" to R.string.did_media_play,
        "media_pause" to R.string.did_media_pause,
        "media_stop" to R.string.did_media_pause,
        "media_next" to R.string.did_media_next,
        "media_prev" to R.string.did_media_next,
        "media_volume" to R.string.did_media_volume,
        "media_status" to R.string.did_media_status,
        "media_list_players" to R.string.did_media_status,
        "fs_list" to R.string.did_fs_list,
        "fs_search" to R.string.did_fs_list,
        "fs_read" to R.string.did_fs_read,
        "fs_write" to R.string.did_fs_write,
        "fs_move" to R.string.did_fs_move,
        "fs_rename" to R.string.did_fs_move,
        "fs_delete" to R.string.did_fs_delete,
        "launch" to R.string.did_launch,
        "launch_command" to R.string.did_launch_command,
        "launch_list" to R.string.did_launch_list,
        "timer_set" to R.string.did_timer_set,
        "alarm_set" to R.string.did_alarm_set,
        "timer_list" to R.string.did_timer_list,
        "timer_cancel" to R.string.did_timer_cancel,
        "timer_stop" to R.string.did_timer_cancel,
        "place_search" to R.string.did_place_search,
        "places_nearby" to R.string.did_place_search,
        "place_reverse" to R.string.did_place_search,
        "route_plan" to R.string.did_route_plan,
        "currency_convert" to R.string.did_currency_convert,
        "currency_rates" to R.string.did_currency_convert,
        "unit_convert" to R.string.did_unit_convert,
        "expense_add" to R.string.did_expense_add,
        "expense_list" to R.string.did_expense_list,
        "expense_summary" to R.string.did_expense_list,
        "budget_status" to R.string.did_expense_list,
        "browser_open" to R.string.did_browser_open,
        "browser_navigate" to R.string.did_browser_open,
        "browser_page_text" to R.string.did_browser_page_text,
        "browser_active_tab" to R.string.did_browser_page_text,
        "browser_tabs" to R.string.did_browser_page_text,
        "clipboard_read" to R.string.did_clipboard_read,
        "clipboard_history" to R.string.did_clipboard_read,
        "clipboard_write" to R.string.did_clipboard_write,
        "window_focus" to R.string.did_window_focus,
        "window_close" to R.string.did_window_close,
        "window_list" to R.string.did_window_list,
        "window_active" to R.string.did_window_list,
        "capture_screenshot" to R.string.did_capture_screenshot,
        "capture_ocr" to R.string.did_capture_ocr,
        "notify_send" to R.string.did_notify_send,
        "push_send" to R.string.did_notify_send,
        "rss_articles" to R.string.did_rss_articles,
        "rss_fetch" to R.string.did_rss_articles,
        "rss_fetch_all" to R.string.did_rss_articles,
        "rss_list" to R.string.did_rss_articles,
        "youtube_search" to R.string.did_youtube_search,
        "youtube_info" to R.string.did_youtube_search,
        "youtube_transcript" to R.string.did_youtube_transcript,
        "youtube_play" to R.string.did_youtube_play,
        "chat_search" to R.string.did_chat_search,
        "chat_session_read" to R.string.did_chat_search,
        "chat_sessions_list" to R.string.did_chat_search,
        "flashlight" to R.string.did_flashlight,
        "calls" to R.string.did_calls,
        "sms" to R.string.did_sms,
        "contacts" to R.string.did_contacts,
        "calendar" to R.string.did_calendar,
        "launcher" to R.string.did_launcher,
        "ringer" to R.string.did_ringer,
        "dnd" to R.string.did_dnd,
        "brightness" to R.string.did_brightness,
        "clipboard" to R.string.did_clipboard,
        "battery" to R.string.did_battery,
        "geo" to R.string.did_geo,
        "wifi" to R.string.did_wifi,
        "bluetooth" to R.string.did_bluetooth,
        "device" to R.string.did_device,
        "note_create" to R.string.did_note_create,
        "note_update" to R.string.did_note_update,
        "note_delete" to R.string.did_note_delete,
        "note_list" to R.string.did_note_list,
        "note_search" to R.string.did_note_list,
        "note_get" to R.string.did_note_get,
        "note_tags" to R.string.did_note_tags,
        "task_create" to R.string.did_task_create,
        "task_update" to R.string.did_task_update,
        "task_done" to R.string.did_task_done,
        "task_delete" to R.string.did_task_delete,
        "task_list" to R.string.did_task_list,
        "task_get" to R.string.did_task_get,
        "schedule_set" to R.string.did_schedule_set,
        "schedule_delete" to R.string.did_schedule_delete,
        "schedule_list" to R.string.did_schedule_list,
        "schedule_get" to R.string.did_schedule_get,
        "rule_set" to R.string.did_rule_set,
        "rule_delete" to R.string.did_rule_delete,
        "rule_enable" to R.string.did_rule_enable,
        "rule_list" to R.string.did_rule_list,
        "look_get" to R.string.did_look_get,
        "look_change" to R.string.did_look_change,
        "home_get" to R.string.did_home_get,
        "home_arrange" to R.string.did_home_arrange,
        "look_undo" to R.string.did_look_undo,
        "block_list" to R.string.did_block_list,
        "block_get" to R.string.did_block_get,
        "block_put" to R.string.did_block_put,
        "block_add" to R.string.did_block_add,
        "block_remove" to R.string.did_block_remove,
        "block_refresh" to R.string.did_block_refresh,
        "block_update" to R.string.did_block_update,
        "block_presets" to R.string.did_block_presets,
        "block_sources" to R.string.did_block_sources,
        "block_guide" to R.string.did_block_guide,
        "sys_info" to R.string.did_sys_info,
        "sys_battery" to R.string.did_sys_battery,
        "sys_procs" to R.string.did_sys_procs,
        "sys_volume" to R.string.did_sys_volume,
        "sys_volume_set" to R.string.did_media_volume,
        "sys_volume_mute" to R.string.did_sys_volume_mute,
        "sys_brightness" to R.string.did_sys_brightness,
        "sys_brightness_set" to R.string.did_sys_brightness_set,
        "sys_lock" to R.string.did_sys_lock,
        "weather_now" to R.string.did_weather_now,
        "weather_forecast" to R.string.did_weather_forecast,
        "automation_event_allow" to R.string.did_automation_event_allow,
        "plugin_settings_get" to R.string.did_plugin_settings_get,
        "plugin_settings_set" to R.string.did_plugin_settings_set,
    )
}
