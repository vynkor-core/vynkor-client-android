package dev.vynkor.agent

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlin.random.Random

/** One ready question on Home. */
internal data class Suggestion(
    @StringRes val text: Int,
    @DrawableRes val icon: Int,
    /** Any one of these plugin actions answers it; empty: the model alone is enough. */
    val needs: Set<String> = emptySet(),
    /** Hours when it is worth asking. */
    val hours: IntRange = 0..23,
)

internal object Suggestions {
    private val MORNING = 5..11
    private val DAY = 5..17
    private val EVENING = 17..23
    private val CALENDAR = setOf("event_upcoming", "event_list", "google_event_list")
    private val WEATHER = setOf("weather_forecast", "weather_now")

    val all = listOf(
        Suggestion(R.string.suggest_today, R.drawable.ic_calendar_today, CALENDAR, DAY),
        Suggestion(R.string.suggest_tomorrow, R.drawable.ic_calendar_today, CALENDAR, EVENING),
        Suggestion(R.string.suggest_mail, R.drawable.ic_mail_outline, setOf("email_list")),
        Suggestion(R.string.suggest_weather, R.drawable.ic_weather, WEATHER, DAY),
        Suggestion(R.string.suggest_weather_tomorrow, R.drawable.ic_weather, setOf("weather_forecast"), EVENING),
        Suggestion(R.string.suggest_tasks, R.drawable.ic_check_circle, setOf("task_list")),
        Suggestion(R.string.suggest_notes, R.drawable.ic_edit, setOf("note_list")),
        Suggestion(R.string.suggest_feeds, R.drawable.ic_notifications, setOf("rss_articles")),
        Suggestion(R.string.suggest_news, R.drawable.ic_search, setOf("web_search")),
        Suggestion(R.string.suggest_computer, R.drawable.ic_hosts, setOf("sys_info")),
        Suggestion(R.string.suggest_playing, R.drawable.ic_volume, setOf("media_status")),
        Suggestion(R.string.suggest_house, R.drawable.ic_home, setOf("home_devices")),
        Suggestion(R.string.suggest_plan_day, R.drawable.ic_spark, hours = MORNING),
        Suggestion(R.string.suggest_dinner, R.drawable.ic_spark, hours = 15..20),
        Suggestion(R.string.suggest_film, R.drawable.ic_spark, hours = EVENING),
        Suggestion(R.string.suggest_fact, R.drawable.ic_spark),
        Suggestion(R.string.suggest_letter, R.drawable.ic_edit, hours = DAY),
        Suggestion(R.string.suggest_abilities, R.drawable.ic_help),
    )

    /**
     * Only what this computer can answer. [skills]: actions of its plugins,
     * null when unknown; [tools]: whether messages go to the agent, since a
     * bare model cannot call plugins. [seed] changes the mix from hour to hour.
     */
    fun pick(skills: Set<String>?, tools: Boolean, hour: Int, seed: Long, count: Int = 4): List<Suggestion> {
        val random = Random(seed)
        val fitting = all.filter { hour in it.hours }.shuffled(random)
        val (general, personal) = fitting.partition { it.needs.isEmpty() }
        val able = if (tools && skills != null) personal.filter { s -> s.needs.any(skills::contains) } else emptyList()
        // one general question stays, so the list never looks like a plugin catalog
        return (able.take(count - 1) + general).take(count)
    }
}
