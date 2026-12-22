package dev.vynkor.agent

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import dev.vynkor.agent.databinding.ItemSettingsRowBinding

/** Icon and title of one settings row; returns the clickable root. */
internal fun ItemSettingsRowBinding.bind(@DrawableRes icon: Int, @StringRes title: Int, onClick: () -> Unit): View {
    rowIcon.setImageResource(icon)
    rowTitle.setText(title)
    root.setOnClickListener { onClick() }
    return root
}

/** Second line of the row; blank hides it. */
internal fun ItemSettingsRowBinding.subtitle(text: CharSequence?) {
    rowSubtitle.text = text
    rowSubtitle.isVisible = !text.isNullOrBlank()
}

internal fun AppCompatActivity.openLink(url: String) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        snack(R.string.no_browser)
    }
}
