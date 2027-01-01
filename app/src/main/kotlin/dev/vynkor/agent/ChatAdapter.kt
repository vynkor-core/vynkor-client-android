package dev.vynkor.agent

import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import android.view.View
import android.widget.FrameLayout
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Gravity
import android.annotation.SuppressLint
import android.content.res.ColorStateList
import dev.vynkor.agent.agent.AttachmentStore
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.databinding.ItemMessageBinding
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.linkify.LinkifyPlugin
import io.noties.markwon.syntax.Prism4jThemeDarkula
import io.noties.markwon.syntax.Prism4jThemeDefault
import io.noties.markwon.syntax.SyntaxHighlightPlugin
import io.noties.prism4j.Prism4j

/**
 * R-16: [ListAdapter] + DiffUtil — inserts animate, scroll position holds,
 * and only changed rows rebind (no more full `notifyDataSetChanged`).
 * Stable ids come from [ChatMessage.id] (R-25).
 *
 * The words of a new answer fade in ([startTyping], [SmoothText]): the full
 * text is already persisted and set, only its look changes.
 */
class ChatAdapter(
    /** Asked for the menu of a message; the view is its bubble. */
    private val onMenu: (ChatMessage, View) -> Unit,
    private val onCopy: (ChatMessage) -> Unit,
    private val onSpeak: (ChatMessage) -> Unit,
    private val onTypingTap: (() -> Unit)? = null,
    private val onAttachmentTap: ((String, dev.vynkor.agent.agent.Attachment) -> Unit)? = null,
    private val onRetry: ((ChatMessage) -> Unit)? = null,
    private val onDetails: ((ChatMessage) -> Unit)? = null,
) : ListAdapter<ChatMessage, ChatAdapter.Holder>(DIFF) {

    /** Chat id owning the current list; used to resolve attachment paths. */
    var chatId: String = ""

    /** Id of the CD-03 streaming bubble: its text is still growing, so it
     *  gets no copy/more/speak footer until the final reply replaces it. */
    var liveId: String? = null

    private var speaking: ChatMessage? = null

    /** Answers whose plugins are shown with what they did. */
    private val opened = mutableSetOf<String>()

    /** Whether new words fade in at all. */
    var fades: () -> Boolean = { true }

    /** The message just sent: its bubble grows from the send button. */
    private var flyingId: String? = null

    private var typingId: String? = null
    private var typingFrom = 0

    /** How much of the growing answer was visible when it was replaced. */
    var liveShown = 0
        private set
    private var liveText: SmoothText? = null

    /**
     * The list last handed to [submitList]. [currentList] lags behind it
     * until the async diff lands, so building on [currentList] resurrects
     * rows a newer submit already dropped — the CD-03 live bubble showed up
     * twice when [append] followed the submit that removed it.
     */
    private var latest: List<ChatMessage> = emptyList()

    fun submit(messages: List<ChatMessage>, onShown: () -> Unit = {}) {
        if (messages.none { it.id == liveId }) {
            liveText?.let { liveShown = it.shown }
            liveText = null
        }
        latest = messages.toList()
        // Last row rebinds so Retry tracks which error is the latest turn.
        submitList(latest) {
            if (itemCount > 0) notifyItemChanged(itemCount - 1)
            onShown()
        }
        typingId = null
        speaking = null
    }

    /** [onCommitted] runs once the row is actually in the list (the diff
     *  is async), e.g. to scroll to it. */
    fun append(message: ChatMessage, onCommitted: (() -> Unit)? = null) {
        if (message.role == "user") flyingId = message.id
        val prevLast = latest.lastIndex
        latest = latest + message
        // The old last row may be an error showing Retry — rebind it so the
        // button goes away once it is no longer the latest turn.
        submitList(latest) {
            if (prevLast >= 0) notifyItemChanged(prevLast)
            onCommitted?.invoke()
        }
    }

    /** Retry fits only the latest turn: an error right after the user's ask. */
    private fun isRetryable(position: Int): Boolean =
        onRetry != null &&
            position == itemCount - 1 &&
            getItem(position).role == "error" &&
            position > 0 && getItem(position - 1).role == "user"

    fun clear() {
        latest = emptyList()
        submitList(latest)
        typingId = null
        speaking = null
    }

    /** Marks [message] as currently spoken (or none) and refreshes the
     * affected rows so the speak button reflects the toggle state. */
    fun setSpeaking(message: ChatMessage?) {
        if (speaking == message) return
        val prev = speaking
        speaking = message
        prev?.let { p -> currentList.indexOf(p).takeIf { it >= 0 }?.let { notifyItemChanged(it) } }
        message?.let { m -> currentList.indexOf(m).takeIf { it >= 0 }?.let { notifyItemChanged(it) } }
    }

    /** The words of [message] fade in one after another instead of standing there at once. */
    fun startTyping(message: ChatMessage, from: Int = 0) {
        finishTyping()
        typingId = message.id
        typingFrom = from
        currentList.indexOfFirst { it.id == message.id }
            .takeIf { it >= 0 }
            ?.let { notifyItemChanged(it) }
    }

    fun finishTyping() {
        val id = typingId ?: return
        typingId = null
        currentList.indexOfFirst { it.id == id }
            .takeIf { it >= 0 }
            ?.let { notifyItemChanged(it) }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onViewRecycled(holder: Holder) = holder.recycled()

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position), speaking == getItem(position), isRetryable(position))
    }

    inner class Holder(private val binding: ItemMessageBinding) :
        RecyclerView.ViewHolder(binding.root) {
        private val ctx = binding.root.context
        private var markwon: Markwon? = null
        private var shownId: String? = null
        private val smooth = SmoothText(binding.messageText, waits = { itemView.alpha < 0.9f }) { if (shownId == typingId) typingId = null }

        fun recycled() {
            if (shownId == typingId) typingId = null
            smooth.forget()
            shownId = null
            BubbleMotion.reset(binding.bubble)
        }

        /** The finger is still down after a long press: its lifting must not open a link. */
        private var held = false

        private fun menuOnLongPress(message: ChatMessage) {
            val listener = View.OnLongClickListener {
                held = true
                binding.messageText.isPressed = false
                onMenu(message, binding.bubble)
                true
            }
            itemView.setOnLongClickListener(listener)
            // the text takes touches itself because of its links
            binding.messageText.setOnLongClickListener(listener)
        }

        init {
            @SuppressLint("ClickableViewAccessibility")
            binding.messageText.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) held = false
                held
            }
        }
        private val userContentColor = com.google.android.material.color.MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnPrimaryContainer,
        )


        fun bind(message: ChatMessage, isSpeaking: Boolean, retryable: Boolean = false) {
            if (message.id != shownId) smooth.forget()
            shownId = message.id
            val lp = binding.bubble.layoutParams as FrameLayout.LayoutParams
            renderAttachments(message)
            renderUsed(message)
            binding.retryAction.visibility = View.GONE // recycled rows
            binding.detailsAction.visibility = View.GONE
            // Answers read like a page: full width, no bubble. Bubbles are for people and errors.
            val isAnswer = message.role != "user" && message.role != "error"
            lp.width = if (isAnswer) FrameLayout.LayoutParams.MATCH_PARENT else WRAP_CONTENT
            binding.messageText.maxWidth = itemView.resources.getDimensionPixelSize(
                if (isAnswer) R.dimen.chat_answer_max_width else R.dimen.chat_message_max_width,
            )
            val density = itemView.resources.displayMetrics.density
            val side = ((if (isAnswer) 4 else 16) * density).toInt()
            val edge = ((if (isAnswer) 4 else 11) * density).toInt()
            when (message.role) {
                "user" -> {
                    lp.gravity = Gravity.END
                    binding.bubble.setBackgroundResource(R.drawable.bubble_user)
                    markwon().setMarkdown(binding.messageText, marked(message))
                    binding.messageText.setTextColor(userContentColor)
                    binding.footerRow.visibility = View.GONE
                    onTap(null)
                    menuOnLongPress(message)
                    if (message.id == flyingId) {
                        flyingId = null
                        BubbleMotion.fly(binding.bubble)
                    }
                }
                "error" -> {
                    lp.gravity = Gravity.CENTER
                    binding.bubble.setBackgroundResource(R.drawable.bubble_error)
                    binding.messageText.text = message.content
                    binding.messageText.setTextColor(color(R.color.error))
                    binding.footerRow.visibility = View.GONE
                    binding.retryAction.visibility = if (retryable) View.VISIBLE else View.GONE
                    binding.retryAction.setOnClickListener { onRetry?.invoke(message) }
                    binding.detailsAction.visibility =
                        if (onDetails != null && message.details.isNotEmpty()) View.VISIBLE else View.GONE
                    binding.detailsAction.setOnClickListener { onDetails?.invoke(message) }
                    onTap(null)
                    // Error text is what a bug report needs — make it copyable.
                    val copy = View.OnLongClickListener {
                        onCopy(message)
                        true
                    }
                    itemView.setOnLongClickListener(copy)
                    binding.messageText.setOnLongClickListener(copy)
                }
                else -> {
                    lp.gravity = Gravity.START
                    binding.bubble.background = null
                    renderAssistantText(message)
                    binding.messageText.setTextColor(color(R.color.on_surface))
                    binding.footerRow.visibility =
                        if (message.id == liveId) View.GONE else View.VISIBLE
                    val tint = color(R.color.on_surface_variant)
                    val activeTint = if (isSpeaking) {
                        com.google.android.material.color.MaterialColors.getColor(
                            itemView,
                            androidx.appcompat.R.attr.colorPrimary,
                        )
                    } else {
                        tint
                    }
                    listOf(
                        binding.copyAction,
                        binding.moreAction,
                        binding.speakAction,
                    ).forEach {
                        it.imageTintList = ColorStateList.valueOf(tint)
                        it.visibility = View.VISIBLE
                    }
                    if (isSpeaking) binding.speakAction.setImageDrawable(SoundBarsDrawable(ctx))
                    else binding.speakAction.setImageResource(R.drawable.ic_volume)
                    binding.speakAction.imageTintList = ColorStateList.valueOf(activeTint)
                    binding.speakAction.contentDescription = ctx.getString(
                        if (isSpeaking) R.string.stop_speak else R.string.speak_message,
                    )
                    binding.copyAction.setOnClickListener { onCopy(message) }
                    binding.moreAction.setOnClickListener { onMenu(message, binding.bubble) }
                    binding.speakAction.setOnClickListener { onSpeak(message) }
                    if (message.id == liveId) {
                        itemView.setOnLongClickListener(null)
                        binding.messageText.setOnLongClickListener(null)
                    } else {
                        menuOnLongPress(message)
                    }
                }
            }
            // after the background: a drawable may bring its own padding
            binding.bubble.setPadding(side, edge, side, edge)
            binding.bubble.layoutParams = lp
        }

        private fun renderAssistantText(message: ChatMessage) {
            markwon().setMarkdown(binding.messageText, marked(message))
            when {
                message.id == typingId -> smooth.track(message.id, typingFrom)
                message.id == liveId && fades() -> {
                    liveText = smooth
                    smooth.track(message.id)
                }
                else -> smooth.forget()
            }
            onTap(if (message.id == typingId) View.OnClickListener { onTypingTap?.invoke() } else null)
        }

        private fun onTap(listener: View.OnClickListener?) {
            itemView.setOnClickListener(listener)
            binding.messageText.setOnClickListener(listener)
        }

        private fun renderUsed(message: ChatMessage) {
            val used = if (message.role == "assistant") PluginsUsed.of(ctx, message.tools) else emptyList()
            binding.usedRow.visibility = if (used.isEmpty()) View.GONE else View.VISIBLE
            binding.usedChips.removeAllViews()
            if (used.isEmpty()) return
            binding.usedDetails.text = used.joinToString("\n") { it.line }
            fun show() {
                binding.usedDetails.visibility = if (message.id in opened) View.VISIBLE else View.GONE
            }
            show()
            val density = ctx.resources.displayMetrics.density
            val background = com.google.android.material.color.MaterialColors.getColor(
                itemView,
                com.google.android.material.R.attr.colorSurfaceContainerHigh,
            )
            used.forEach { plugin ->
                val tint = ColorStateList.valueOf(color(if (plugin.failed) R.color.error else R.color.on_surface_variant))
                binding.usedChips.addView(
                    com.google.android.material.chip.Chip(ctx).apply {
                        text = plugin.name
                        contentDescription = plugin.line
                        setTextColor(tint)
                        setChipIconResource(plugin.icon)
                        chipIconTint = tint
                        chipIconSize = 16 * density
                        iconStartPadding = 4 * density
                        chipMinHeight = 30 * density
                        shapeAppearanceModel = shapeAppearanceModel.withCornerSize(15 * density)
                        setEnsureMinTouchTargetSize(true)
                        chipStrokeWidth = 0f
                        chipBackgroundColor = ColorStateList.valueOf(background)
                        setOnClickListener {
                            if (!opened.remove(message.id)) opened += message.id
                            show()
                        }
                    },
                )
            }
        }

        private fun renderAttachments(message: ChatMessage) {
            val row = binding.attachmentsRow
            row.removeAllViews()
            val attachments = message.attachments
            relayoutForAttachments(attachments.isNotEmpty())
            if (attachments.isEmpty()) {
                row.visibility = View.GONE
                return
            }
            row.visibility = View.VISIBLE
            val density = ctx.resources.displayMetrics.density
            attachments.forEach { attachment ->
                val card = com.google.android.material.card.MaterialCardView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        bottomMargin = (6 * density).toInt()
                    }
                    radius = 12 * density
                    strokeWidth = 0
                    cardElevation = 0f
                    setCardBackgroundColor(
                        com.google.android.material.color.MaterialColors.getColor(
                            itemView,
                            com.google.android.material.R.attr.colorSurfaceContainerHigh,
                        ),
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAttachmentTap?.invoke(chatId, attachment) }
                }
                if (attachment.isImage) {
                    card.addView(ImageView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams((220 * density).toInt(), (150 * density).toInt())
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        contentDescription = ctx.getString(R.string.attachment_image_desc, attachment.name)
                        clipToOutline = true
                        decodeThumb(chatId, attachment)?.let { bitmap ->
                            setImageBitmap(bitmap)
                        } ?: setImageResource(R.drawable.ic_file)
                    })
                } else {
                    val line = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(10 * density.toInt(), 8 * density.toInt(), 10 * density.toInt(), 8 * density.toInt())
                    }
                    line.addView(ImageView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams((22 * density).toInt(), (22 * density).toInt())
                        setImageResource(R.drawable.ic_file)
                        imageTintList = ColorStateList.valueOf(
                            color(R.color.on_surface),
                        )
                    })
                    line.addView(TextView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginStart = 8 * density.toInt()
                        }
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        maxWidth = (200 * density).toInt()
                        text = "${attachment.name} · ${attachment.humanSize()}" +
                            if (attachment.isVideo) " · ${ctx.getString(R.string.attachment_video_badge)}" else ""
                        setTextColor(
                            color(R.color.on_surface),
                        )
                    })
                    card.addView(line)
                }
                row.addView(card)
            }
            binding.messageText.visibility =
                if (message.content.isBlank() && message.role == "user") View.GONE else View.VISIBLE
        }

        private fun relayoutForAttachments(hasAttachments: Boolean) {
            val lp = binding.messageText.layoutParams as ConstraintLayout.LayoutParams
            if (hasAttachments) {
                lp.topToTop = ConstraintLayout.LayoutParams.UNSET
                lp.topToBottom = binding.attachmentsRow.id
            } else {
                lp.topToBottom = ConstraintLayout.LayoutParams.UNSET
                lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            }
            binding.messageText.layoutParams = lp
        }

        private fun decodeThumb(
            chatId: String,
            attachment: dev.vynkor.agent.agent.Attachment,
        ): android.graphics.Bitmap? {
            val path = AttachmentStore.fileFor(ctx, chatId, attachment).absolutePath
            // Rebinds (scroll, typewriter, edits) used to hit the disk and
            // the decoder on the UI thread every time.
            thumbCache.get(path)?.let { return it }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 440 || bounds.outHeight / (sample * 2) >= 300) {
                sample *= 2
            }
            return BitmapFactory.decodeFile(
                path,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )?.also { thumbCache.put(path, it) }
        }

        private fun marked(message: ChatMessage) = withCopyMarkers(message.content, ctx.getString(R.string.copy_code))

        private fun markwon(): Markwon = markwon ?: createMarkwon(ctx).also { markwon = it }

        private fun color(resId: Int): Int = ContextCompat.getColor(ctx, resId)
    }

    companion object {
        /** Decoded attachment thumbnails, bounded by bytes (~16 MB). */
        private val thumbCache = object : android.util.LruCache<String, android.graphics.Bitmap>(16 * 1024 * 1024) {
            override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
        }

        /**
         * Fenced code blocks get a "[⧉ Copy](vynkor-copy://N)" line right
         * after the closing fence; the custom link resolver turns a tap on
         * it into "copy block to clipboard". Blocks are stashed in
         * [pendingCodeBlocks] at transform time and looked up on click.
         */
        private val pendingCodeBlocks = java.util.concurrent.ConcurrentHashMap<Int, String>()

        /** Appends a copy-marker link after every fenced block. */
        internal fun withCopyMarkers(markdown: String, label: String): String {
            val rx = java.util.regex.Pattern.compile("```[^\n]*\n(.*?)```", java.util.regex.Pattern.DOTALL)
            val m = rx.matcher(markdown)
            if (!m.find()) return markdown
            // not a StringBuilder: Matcher takes one only since Android 14
            val sb = StringBuffer()
            m.reset()
            while (m.find()) {
                // Keyed by content: every rebind re-registers the same key
                // instead of growing the map, and the link keeps working
                // after the first copy.
                val code = m.group(1).orEmpty()
                val idx = code.hashCode()
                pendingCodeBlocks[idx] = code
                m.appendReplacement(
                    sb,
                    java.util.regex.Matcher.quoteReplacement(
                        m.group() + "\n[⧉ $label](vynkor-copy://$idx)",
                    ),
                )
            }
            m.appendTail(sb)
            return sb.toString()
        }

        private fun copyCode(view: android.view.View, link: String) {
            val idx = link.removePrefix("vynkor-copy://").toIntOrNull() ?: return
            val code = pendingCodeBlocks[idx] ?: return
            val cm = view.context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("code", code))
            // Android 13+ confirms clipboard writes itself.
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
                android.widget.Toast.makeText(
                    view.context,
                    dev.vynkor.agent.R.string.copied,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }

        private fun createMarkwon(ctx: android.content.Context): Markwon {
            val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val prismTheme =
                if (night) Prism4jThemeDarkula.create() else Prism4jThemeDefault.create()
            return Markwon.builder(ctx)
                // Models write poems, addresses and lists as single-newline
                // lines; CommonMark would join them into one paragraph.
                .usePlugin(io.noties.markwon.SoftBreakAddsNewLinePlugin.create())
                .usePlugin(TablePlugin.create(ctx))
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(LinkifyPlugin.create())
                .usePlugin(SyntaxHighlightPlugin.create(Prism4j(ChatGrammarLocator()), prismTheme))
                .usePlugin(object : io.noties.markwon.AbstractMarkwonPlugin() {
                    override fun configureConfiguration(configuration: io.noties.markwon.MarkwonConfiguration.Builder) {
                        configuration.linkResolver { view, link ->
                            if (link.startsWith("vynkor-copy://")) {
                                copyCode(view, link)
                            } else {
                                io.noties.markwon.LinkResolverDef().resolve(view, link)
                            }
                        }
                    }
                })
                .build()
        }

        private val DIFF = object : DiffUtil.ItemCallback<ChatMessage>() {
            override fun areItemsTheSame(oldItem: ChatMessage, newItem: ChatMessage) =
                oldItem.id == newItem.id

            // Attachment is a data class, so its list compares by value
            @SuppressLint("DiffUtilEquals")
            override fun areContentsTheSame(oldItem: ChatMessage, newItem: ChatMessage) =
                oldItem.role == newItem.role &&
                    oldItem.content == newItem.content &&
                    oldItem.timestamp == newItem.timestamp &&
                    oldItem.attachments == newItem.attachments
        }
    }
}
