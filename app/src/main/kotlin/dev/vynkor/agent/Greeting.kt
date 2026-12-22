package dev.vynkor.agent

import android.content.Context
import java.util.Calendar

/** Greeting for the current hour, shared by Home and an empty chat. */
internal fun Context.greeting(): String = getString(
    when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
        in 5..11 -> R.string.greeting_morning
        in 12..17 -> R.string.greeting_afternoon
        in 18..22 -> R.string.greeting_evening
        else -> R.string.greeting_night
    },
)
