package dev.vynkor.agent

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Instances
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** One thing in the phone's calendar for the rest of today. */
internal data class TodayEvent(
    val id: Long,
    val title: String,
    val place: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean,
)

internal object TodayEvents {
    fun allowed(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Blocking: call off the main thread. */
    fun load(context: Context, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): List<TodayEvent> {
        if (!allowed(context)) return emptyList()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val midnight = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = Instances.CONTENT_URI.buildUpon().let {
            ContentUris.appendId(it, now)
            ContentUris.appendId(it, midnight - 1)
            it.build()
        }
        val columns = arrayOf(
            Instances.EVENT_ID, Instances.TITLE, Instances.EVENT_LOCATION, Instances.BEGIN, Instances.END, Instances.ALL_DAY,
        )
        val rows = context.contentResolver.query(uri, columns, "${Instances.VISIBLE} = 1", null, "${Instances.BEGIN} ASC")
            ?.use { c ->
                buildList {
                    while (c.moveToNext() && size < 50) {
                        add(
                            TodayEvent(
                                c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(),
                                c.getLong(3), c.getLong(4), c.getInt(5) == 1,
                            ),
                        )
                    }
                }
            }.orEmpty()
        return relevant(rows, now, today)
    }

    /** All-day events are stored in UTC, so near midnight a neighbour's day leaks in. */
    internal fun relevant(rows: List<TodayEvent>, now: Long, today: LocalDate): List<TodayEvent> = rows
        .filter { event ->
            if (!event.allDay) return@filter event.end > now
            val first = Instant.ofEpochMilli(event.start).atZone(ZoneOffset.UTC).toLocalDate()
            val after = Instant.ofEpochMilli(event.end).atZone(ZoneOffset.UTC).toLocalDate()
            !today.isBefore(first) && today.isBefore(after)
        }
        // the same event often sits in two synced calendars
        .distinctBy { Triple(it.title, it.start, it.end) }
        .sortedWith(compareByDescending<TodayEvent> { it.allDay }.thenBy { it.start })
        .take(4)
}
