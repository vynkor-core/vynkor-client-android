package dev.vynkor.agent

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.CalendarContract
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import com.google.android.material.chip.Chip
import dev.vynkor.agent.HomeTalk.Stage
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.AiModel
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.HostSkills
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.agent.Speakable
import dev.vynkor.agent.databinding.ActivityHomeBinding
import dev.vynkor.agent.databinding.ItemHomeRowBinding
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.linkify.LinkifyPlugin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** The first screen: talk to the computer right here, and what the day looks like. */
class HomeActivity : AppCompatActivity() {
    private lateinit var binding: ActivityHomeBinding
    private lateinit var talk: HomeTalk
    private val connection = HostConnectionStarter(this)
    private var autoConnectedProfile: String? = null
    private lateinit var appliedAccent: String
    private var hostModels: List<AiModel> = emptyList()
    private var shownStage = Stage.IDLE
    private var shownAnswer: Pair<String, Boolean>? = null
    private val smoothQuestion by lazy { SmoothText(binding.talkQuestion) }
    private val smoothAnswer by lazy { SmoothText(binding.talkAnswer) }
    private val markdown by lazy {
        Markwon.builder(this)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(this))
            .usePlugin(LinkifyPlugin.create())
            .build()
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) talk.tap() else snack(R.string.mic_permission_denied)
    }
    private val calendarPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // asked and refused: do not keep asking on every visit
        if (!granted) AppPrefs.hideCalendarHint(this)
        renderToday()
    }

    /** Back leaves the conversation first, then the app. */
    private val backFromTalk = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = talk.close()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedAccent = AppPrefs.accent(this)
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        dev.vynkor.agent.agent.SpeechModel.dropOld(this)
        dev.vynkor.agent.agent.PhoneVoices.warm(this)
        // a selectable text scrolls inside itself as it grows, cutting off its first line
        binding.talkAnswer.setOnScrollChangeListener { v, _, y, _, _ -> if (y != 0) v.scrollTo(0, 0) }
        applyHomeLayout()
        bindPrimaryNavigation(binding.root, binding.primaryNavigation.root, R.id.home_current)
        talk = HomeTalk(this, { hostModels }, ::renderTalk)
        onBackPressedDispatcher.addCallback(this, backFromTalk)

        binding.voice.loudness = { talk.loudness }
        binding.voice.setOnClickListener { onOrb() }
        binding.talkOpen.setOnClickListener { openTalkInChats() }
        binding.talkClose.setOnClickListener { talk.close() }
        binding.connectAction.setOnClickListener { openHosts() }
        binding.accountAction.setOnClickListener {
            if (AppLock.unlocked) startActivity(Intent(this, AccountActivity::class.java))
        }
        binding.hostCard.setOnClickListener { onHostPill() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AgentHolder.hostStatus.collect {
                    renderHost(linkStatus())
                    if (it is HostStatus.Connected) learnHost()
                }
            }
        }
        binding.updateAction.setOnClickListener { onUpdateTap() }
        binding.updateLater.setOnClickListener {
            AppUpdates.postponed = offeredUpdate()?.versionCode ?: 0
            renderUpdate()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { AppUpdates.state.collect { renderUpdate() } }
        }
        CloudChat.enroll(this)
        savedInstanceState?.getString(STATE_CHAT)?.let(talk::restore)
        if (savedInstanceState == null && !AppPrefs.wizardCompleted(this) && ProfileStore.list(this).isEmpty()) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    /** Another one to talk to was chosen: show who it is, not the place scrolled to before. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0) binding.homeScroll.scrollTo(0, 0)
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
        binding.root.isVisible = AppLock.unlocked
    }

    override fun onResume() {
        super.onResume()
        binding.root.isVisible = AppLock.unlocked
        if (!AppLock.unlocked) return
        if (AppPrefs.accent(this) != appliedAccent) {
            recreate()
            return
        }
        val profile = ProfileStore.active(this)
        binding.homeTitle.text = greeting()
        renderHost(linkStatus())
        renderSuggestions()
        renderToday()
        renderRecent()
        AppUpdates.onAppOpen(this)
        talk.onResume()
        if (profile != null && !profile.cloud && profile.id != autoConnectedProfile && AgentHolder.agent == null) {
            autoConnectedProfile = profile.id
            connection.start(explicit = false)
        }
        if (profile == null) autoConnectedProfile = null
    }

    override fun onStop() {
        super.onStop()
        talk.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        talk.destroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (talk.open) outState.putString(STATE_CHAT, talk.savedChatId)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        connection.onPermissionResult(requestCode)
    }

    private fun applyHomeLayout() {
        if (!resources.getBoolean(R.bool.home_side_by_side)) return
        binding.homeContent.orientation = LinearLayout.HORIZONTAL
        binding.homeVoiceSection.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f,
        )
        binding.homeTodaySection.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ).apply {
            marginStart = resources.getDimensionPixelSize(R.dimen.home_column_gap)
        }
    }

    private fun offeredUpdate() = when (val state = AppUpdates.state.value) {
        is AppUpdates.State.Ready -> state.release
        is AppUpdates.State.Available -> state.release
        else -> null
    }

    /** Never over a conversation: installing closes the app. */
    private fun renderUpdate() {
        val release = offeredUpdate()
        binding.updateBanner.isVisible = release != null && !talk.open && release.versionCode != AppUpdates.postponed
        if (release == null) return
        val ready = AppUpdates.state.value is AppUpdates.State.Ready
        binding.updateTitle.text =
            if (ready) getString(R.string.update_banner_ready_fmt, release.versionName)
            else getString(R.string.update_banner_available_fmt, release.versionName, Formatter.formatShortFileSize(this, release.apk.size))
        binding.updateAction.setText(if (ready) R.string.update_install else R.string.download)
    }

    // ------------------------------------------------------- conversation

    private fun onOrb() {
        if (!AppLock.unlocked) return
        binding.voice.nudge()
        when {
            ProfileStore.active(this) == null -> openHosts()
            !talk.open && linkStatus() !is HostStatus.Connected -> reconnect()
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED &&
                talk.stage in setOf(Stage.IDLE, Stage.ANSWERED) -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
            else -> talk.tap()
        }
    }

    private fun renderTalk() {
        val stage = talk.stage
        val before = shownStage
        if (stage != shownStage) {
            // one cut off halfway leaves what it was hiding on the screen
            TransitionManager.endTransitions(binding.homeContent)
            TransitionManager.beginDelayedTransition(binding.homeContent, AutoTransition().setDuration(220))
            if (AppPrefs.hapticsEnabled(this) && stage in setOf(Stage.LISTENING, Stage.RECOGNIZING)) {
                binding.voice.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            if (shownStage == Stage.IDLE) binding.homeScroll.smoothScrollTo(0, 0)
        }
        shownStage = stage
        val open = talk.open
        backFromTalk.isEnabled = open
        binding.root.keepScreenOn = open && stage != Stage.ANSWERED
        binding.voice.mode = when (stage) {
            Stage.IDLE, Stage.ANSWERED -> HomeVoiceButton.Mode.IDLE
            Stage.PREPARING, Stage.RECOGNIZING -> HomeVoiceButton.Mode.WAITING
            Stage.LISTENING -> HomeVoiceButton.Mode.LISTENING
            Stage.THINKING -> HomeVoiceButton.Mode.THINKING
            Stage.SPEAKING -> HomeVoiceButton.Mode.SPEAKING
        }
        binding.homeTitle.isVisible = !open
        renderUpdate()
        binding.homeSuggestions.isVisible = !open && ProfileStore.active(this) != null
        binding.homeTodaySection.isVisible = !open
        binding.talkPanel.isVisible = open
        binding.talkQuestion.isVisible = talk.question.isNotBlank()
        if (binding.talkQuestion.text.toString() != talk.question) {
            binding.talkQuestion.setText(talk.question, TextView.BufferType.SPANNABLE)
            // a new question starts from nothing, a dictated one grows
            if (stage == Stage.PREPARING || talk.question.isEmpty()) smoothQuestion.forget() else smoothQuestion.track(QUESTION)
        }
        binding.talkAnswer.isVisible = talk.answer.isNotBlank()
        // set only when it changed, so a selection survives a change of stage
        val shown = talk.answer to talk.failed
        if (shown != shownAnswer) {
            shownAnswer = shown
            if (talk.failed) binding.talkAnswer.text = talk.answer
            else markdown.setMarkdown(binding.talkAnswer, talk.answer)
            when {
                talk.failed || talk.answer.isEmpty() -> smoothAnswer.forget()
                // an old conversation brought back is simply there
                stage == Stage.THINKING || before == Stage.THINKING -> smoothAnswer.track(ANSWER)
                else -> smoothAnswer.show()
            }
        }
        binding.talkAnswer.setBackgroundResource(if (talk.failed) R.drawable.bubble_error else R.drawable.bg_banner)
        binding.talkOpen.isVisible = stage != Stage.LISTENING && stage != Stage.PREPARING && talk.question.isNotBlank()
        renderVoiceLabel()
        if (!open) renderRecent()
    }

    private fun renderVoiceLabel() {
        val status = linkStatus()
        val label = when (talk.stage) {
            Stage.IDLE -> when {
                ProfileStore.active(this) == null -> getString(R.string.home_subtitle_no_host)
                status is HostStatus.Unreachable -> getString(R.string.status_unreachable_fmt, status.reason)
                status is HostStatus.Connected -> getString(R.string.home_subtitle)
                status is HostStatus.Idle -> getString(R.string.home_subtitle_offline)
                else -> getString(R.string.status_connecting)
            }
            Stage.PREPARING -> getString(R.string.talk_preparing)
            Stage.LISTENING -> getString(R.string.talk_listening)
            Stage.RECOGNIZING -> getString(R.string.talk_recognizing)
            Stage.THINKING -> getString(R.string.talk_thinking)
            Stage.SPEAKING -> getString(R.string.talk_speaking)
            Stage.ANSWERED -> getString(R.string.talk_answered)
        }
        binding.voiceLabel.text = label
        binding.voiceLabel.gravity = if (talk.open) android.view.Gravity.CENTER_HORIZONTAL else android.view.Gravity.START
        binding.voice.contentDescription = when {
            ProfileStore.active(this) == null -> getString(R.string.home_link_host)
            talk.stage == Stage.IDLE -> getString(R.string.home_voice)
            else -> label
        }
    }

    private fun openTalkInChats() {
        val intent = ChatActivity.open(this)
        val saved = talk.savedChatId
        if (saved != null) {
            intent.putExtra(ChatActivity.EXTRA_CHAT_ID, saved)
        } else {
            intent.putExtra(ChatActivity.EXTRA_NEW_CHAT, true).putExtra(ChatActivity.EXTRA_PROMPT, talk.question)
        }
        talk.close()
        startActivity(intent)
    }

    // -------------------------------------------------------- suggestions

    /** Asks the computer what it can do and which models it has. */
    private fun learnHost() {
        val agent = AgentHolder.agent ?: return
        val profile = ProfileStore.active(this) ?: return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { HostSkills.refresh(applicationContext, agent, profile.id) }
            if (ProfileStore.active(this@HomeActivity)?.id != profile.id) return@launch
            renderSuggestions()
            if (profile.usesAgent) return@launch
            hostModels = withContext(Dispatchers.IO) { runCatching { AiClient.listModels(agent) }.getOrDefault(emptyList()) }
        }
    }

    private fun renderSuggestions() {
        val profile = ProfileStore.active(this)
        binding.homeSuggestions.isVisible = profile != null && !talk.open
        if (profile == null) return
        val now = Calendar.getInstance()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val picked = Suggestions.pick(
            HostSkills.known(this, profile.id),
            profile.usesAgent,
            hour,
            seed = now.get(Calendar.DAY_OF_YEAR) * 24L + hour,
        )
        if (binding.homeSuggestions.tag == picked) return
        binding.homeSuggestions.tag = picked
        binding.homeSuggestions.removeAllViews()
        picked.forEach { suggestion ->
            val chip = layoutInflater.inflate(R.layout.item_suggestion_chip, binding.homeSuggestions, false) as Chip
            chip.setText(suggestion.text)
            chip.setChipIconResource(suggestion.icon)
            chip.chipIconSize = 18 * resources.displayMetrics.density
            chip.chipIconTint = ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    chip, com.google.android.material.R.attr.colorOnSurfaceVariant,
                ),
            )
            chip.isChipIconVisible = true
            chip.setOnClickListener { if (AppLock.unlocked) talk.ask(getString(suggestion.text)) }
            binding.homeSuggestions.addView(chip)
        }
    }

    // -------------------------------------------------------------- today

    private fun renderToday() {
        val hasHost = ProfileStore.active(this) != null
        binding.connectCard.isVisible = !hasHost
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "dMMMM")
        binding.todayTitle.text = getString(R.string.home_today_fmt, DateFormat.format(pattern, Date()))
        if (!TodayEvents.allowed(this)) {
            binding.todayBlock.isVisible = !AppPrefs.calendarHintHidden(this)
            binding.todayRows.removeAllViews()
            row(binding.todayRows, null, R.drawable.ic_calendar_today, getString(R.string.home_calendar_ask),
                getString(R.string.home_calendar_ask_hint), onDismiss = {
                    AppPrefs.hideCalendarHint(this)
                    renderToday()
                }) { calendarPermission.launch(Manifest.permission.READ_CALENDAR) }
            return
        }
        binding.todayBlock.isVisible = true
        lifecycleScope.launch {
            val events = withContext(Dispatchers.IO) {
                runCatching { TodayEvents.load(applicationContext) }.getOrDefault(emptyList())
            }
            binding.todayRows.removeAllViews()
            if (events.isEmpty()) {
                row(binding.todayRows, null, R.drawable.ic_check_circle, getString(R.string.home_free_day), "") {
                    openDay()
                }
            }
            val time = DateFormat.getTimeFormat(this@HomeActivity)
            events.forEach { event ->
                val until = if (event.allDay) getString(R.string.home_all_day)
                else getString(R.string.home_until_fmt, time.format(Date(event.end)))
                row(
                    binding.todayRows,
                    if (event.allDay) null else time.format(Date(event.start)),
                    R.drawable.ic_calendar_today,
                    event.title.ifBlank { getString(R.string.home_untitled_event) },
                    listOf(until, event.place).filter { it.isNotBlank() }.joinToString(" · "),
                ) { view(Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id))
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.start)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.end)) }
            }
        }
    }

    private fun openDay() = view(
        Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(
            CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(), System.currentTimeMillis(),
        )),
    )

    private fun view(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            snack(R.string.home_no_calendar_app)
        }
    }

    private fun renderRecent() {
        val profile = ProfileStore.active(this)
        val chats = profile?.let { ChatStore.list(this, it.id) }.orEmpty()
            .filter { it.messages.isNotEmpty() }
            .sortedByDescending { it.updatedAt }
            .take(3)
        binding.recentBlock.isVisible = chats.isNotEmpty()
        binding.recentRows.removeAllViews()
        chats.forEach { chat ->
            val now = System.currentTimeMillis()
            val ago = if (now - chat.updatedAt < DateUtils.MINUTE_IN_MILLIS) getString(R.string.just_now)
            else DateUtils.getRelativeTimeSpanString(chat.updatedAt, now, DateUtils.MINUTE_IN_MILLIS)
            val last = Speakable.of(chat.messages.last().content.take(200)).replace('\n', ' ')
            row(
                binding.recentRows, null, R.drawable.ic_chat,
                chat.title.ifBlank { getString(R.string.new_chat) },
                listOf(ago, last).filter { it.isNotBlank() }.joinToString(" · "),
            ) {
                startActivity(ChatActivity.open(this).putExtra(ChatActivity.EXTRA_CHAT_ID, chat.id))
            }
        }
    }

    private fun row(
        parent: ViewGroup,
        time: String?,
        icon: Int,
        title: String,
        subtitle: String,
        onDismiss: (() -> Unit)? = null,
        onClick: () -> Unit,
    ) {
        val row = ItemHomeRowBinding.inflate(layoutInflater, parent, true)
        row.rowTime.isVisible = time != null
        row.rowTime.text = time
        row.rowIcon.isVisible = time == null
        row.rowIcon.setImageResource(icon)
        row.rowTitle.text = title
        row.rowSubtitle.text = subtitle
        row.rowSubtitle.isVisible = subtitle.isNotBlank()
        row.rowDismiss.isVisible = onDismiss != null
        row.rowDismiss.setOnClickListener { onDismiss?.invoke() }
        row.root.setOnClickListener { if (AppLock.unlocked) onClick() }
    }

    // ----------------------------------------------------------- computer

    private fun openHosts() {
        if (AppLock.unlocked) startActivity(Intent(this, HostsActivity::class.java))
    }

    private fun onHostPill() {
        if (!AppLock.unlocked) return
        when (linkStatus()) {
            is HostStatus.Connected, HostStatus.Connecting -> openHosts()
            else -> if (ProfileStore.active(this) == null) openHosts() else reconnect()
        }
    }

    private fun linkStatus() = ProfileStore.active(this).link(AgentHolder.hostStatus.value)

    private fun reconnect() {
        val status = linkStatus()
        if (status is HostStatus.Connecting) return
        connection.start(retry = status is HostStatus.Unreachable || status is HostStatus.Reconnecting)
    }

    private fun renderHost(status: HostStatus) {
        val profile: HostProfile? = ProfileStore.active(this)
        binding.hostCard.isVisible = profile != null
        val name = profile?.name?.ifBlank { null } ?: getString(R.string.unnamed_profile)
        val state = when (status) {
            HostStatus.Connected -> null
            HostStatus.Connecting -> getString(R.string.status_connecting)
            HostStatus.Reconnecting -> getString(R.string.status_reconnecting)
            is HostStatus.Unreachable -> getString(R.string.retry)
            HostStatus.Idle -> getString(R.string.connect_button)
        }
        binding.hostTitle.text = listOfNotNull(name, state).joinToString(" · ")
        binding.hostCard.contentDescription =
            "$name, ${if (state == null) getString(R.string.status_connected) else state}"
        val color = when (status) {
            is HostStatus.Connected -> R.color.connected
            is HostStatus.Connecting, HostStatus.Reconnecting -> R.color.connecting
            is HostStatus.Unreachable -> R.color.unreachable
            else -> R.color.disconnected
        }
        binding.hostDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, color))
        binding.voice.connected = profile != null && status is HostStatus.Connected
        renderVoiceLabel()
    }

    private companion object {
        const val STATE_CHAT = "home_chat"
        const val QUESTION = "question"
        const val ANSWER = "answer"
    }
}
