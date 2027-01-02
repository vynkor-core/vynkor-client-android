package dev.vynkor.agent

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import org.json.JSONArray
import org.json.JSONObject

/**
 * What exactly the agent asks to do, for the approval dialog: a name people
 * understand and every argument of the call. Nothing is left out — an unknown
 * argument is shown under its own name, a long one says how much was cut.
 */
internal object ApprovalText {
    private const val VALUE_MAX = 1500

    private val TITLES = mapOf(
        "email_send" to R.string.tool_email_send,
        "email_move" to R.string.tool_email_move,
        "fs_write" to R.string.tool_fs_write,
        "fs_delete" to R.string.tool_fs_delete,
        "launch_command" to R.string.tool_launch_command,
        "event_delete" to R.string.tool_event_delete,
        "google_event_create" to R.string.tool_event_create,
        "google_event_update" to R.string.tool_event_update,
        "google_event_delete" to R.string.tool_event_delete,
        "clipboard_read" to R.string.tool_clipboard_read,
        "clipboard_history" to R.string.tool_clipboard_history,
        "phone_photo" to R.string.tool_phone_photo,
        "phone_stream_start" to R.string.tool_phone_stream,
        "note_delete" to R.string.tool_note_delete,
        "chat_delete" to R.string.tool_chat_delete,
        "sys_lock" to R.string.tool_sys_lock,
        "home_set_confirmed" to R.string.tool_home_set,
        "browser_close_tab" to R.string.tool_browser_close_tab,
        "plugin_settings_set" to R.string.tool_plugin_settings,
        "automation_event_allow" to R.string.tool_event_allow,
    )

    /** In the order they are read: who, what, where, when. */
    private val LABELS = linkedMapOf(
        "to" to R.string.arg_to,
        "cc" to R.string.arg_cc,
        "bcc" to R.string.arg_bcc,
        "subject" to R.string.arg_subject,
        "title" to R.string.arg_title,
        "summary" to R.string.arg_title,
        "name" to R.string.arg_title,
        "path" to R.string.arg_path,
        "command" to R.string.arg_command,
        "args" to R.string.arg_args,
        "url" to R.string.arg_url,
        "start" to R.string.arg_start,
        "end" to R.string.arg_end,
        "location" to R.string.arg_location,
        "attachments" to R.string.arg_attachments,
        "body" to R.string.arg_text,
        "text" to R.string.arg_text,
        "content" to R.string.arg_content,
        "description" to R.string.arg_description,
        "plugin" to R.string.arg_plugin,
        "changes" to R.string.arg_changes,
        "event_type" to R.string.arg_event,
    )

    fun title(context: Context, tool: String): String =
        TITLES[tool]?.let(context::getString) ?: context.getString(R.string.agent_confirm_other, clean(tool))

    /** [params] as the host keeps them; null when it did not tell. */
    fun body(context: Context, tool: String, params: String?): CharSequence {
        val out = SpannableStringBuilder()
        fun add(label: String, value: String) {
            if (out.isNotEmpty()) out.append("\n\n")
            val from = out.length
            out.append(label)
            // only our labels are bold, so a value cannot pass for one
            out.setSpan(StyleSpan(Typeface.BOLD), from, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.append("\n").append(value)
        }
        val fields = params?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (fields == null) {
            add(context.getString(R.string.agent_confirm_no_details), context.getString(R.string.agent_confirm_no_details_hint))
        } else {
            val keys = fields.keys().asSequence().toList()
            val known = LABELS.keys.filter { it in keys }
            for (key in known + (keys - known.toSet())) {
                val value = clean(changes(context, key, fields.opt(key)) ?: show(fields.opt(key)))
                if (value.isBlank()) continue
                val label = LABELS[key]?.let(context::getString) ?: clean(key)
                val hidden = value.length - VALUE_MAX
                add(label, if (hidden <= 0) value else value.take(VALUE_MAX) + "… " + context.getString(R.string.agent_confirm_cut, hidden))
            }
        }
        add(context.getString(R.string.agent_confirm_tool), clean(tool))
        return out
    }

    /** «setting: old → new» for a list of changes; null when it holds anything else, which is then shown as it is. */
    private fun changes(context: Context, key: String, value: Any?): String? {
        if (key != "changes" || value !is JSONArray || value.length() == 0) return null
        return (0 until value.length()).map { i ->
            val change = value.optJSONObject(i) ?: return null
            if (change.keys().asSequence().toSet() != setOf("key", "from", "to")) return null
            val (name, from, to) = listOf("key", "from", "to").map { part ->
                val text = change.opt(part).takeIf { it is String || it is Number || it is Boolean || it == JSONObject.NULL } ?: return null
                if (text == JSONObject.NULL || text == "") context.getString(R.string.arg_not_set) else text.toString()
            }
            if (listOf(name, from, to).any { '\n' in it || '→' in it }) return null
            "$name: $from → $to"
        }.joinToString("\n")
    }

    private fun show(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is JSONArray -> (0 until value.length()).joinToString("\n") { show(value.opt(it)) }
        is JSONObject -> value.toString(2)
        else -> value.toString()
    }

    /** Characters that hide or reorder what is written are dropped. */
    internal fun clean(text: String): String = text.filterNot { c ->
        c != '\n' && c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt()
    }.trim()
}
