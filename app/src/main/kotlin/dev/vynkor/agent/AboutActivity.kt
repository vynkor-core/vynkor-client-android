package dev.vynkor.agent

import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.databinding.ActivityAboutBinding
import kotlinx.coroutines.launch

/** What this app is and where to read more. A long press on the version opens the service screen. */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.versionText.text = getString(R.string.about_version_fmt, BuildConfig.VERSION_NAME)
        val openService = View.OnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startActivity(Intent(this, ServiceActivity::class.java))
            true
        }
        binding.versionText.setOnLongClickListener(openService)
        binding.logo.setOnLongClickListener(openService)

        binding.updateCard.isVisible = AppUpdates.supported
        binding.autoUpdateHint.isVisible = AppUpdates.supported
        binding.autoUpdate.isChecked = AppPrefs.autoUpdate(this)
        binding.autoUpdate.setOnCheckedChangeListener { _, checked -> AppPrefs.setAutoUpdate(this, checked) }
        binding.rowUpdate.rowSubtitle.maxLines = 2
        binding.rowUpdate.bind(R.drawable.ic_refresh, R.string.update_row) { onUpdateTap() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppUpdates.state.collect { binding.rowUpdate.subtitle(updateText(it)) }
            }
        }

        fun link(row: dev.vynkor.agent.databinding.ItemSettingsRowBinding, icon: Int, title: Int, hint: String, url: String) {
            row.bind(icon, title) { openLink(url) }
            row.subtitle(hint)
        }
        link(binding.rowSite, R.drawable.ic_home, R.string.about_site, "vynkor.win", SITE)
        link(binding.rowPlugins, R.drawable.ic_apps, R.string.about_plugins,
            getString(R.string.about_plugins_hint), "$SITE/marketplace")
        link(binding.rowChangelog, R.drawable.ic_refresh, R.string.about_changelog,
            getString(R.string.about_changelog_hint), "$SITE/changelog")
        link(binding.rowFaq, R.drawable.ic_help, R.string.about_faq, getString(R.string.about_faq_hint), "$SITE/faq")
        link(binding.rowGithub, R.drawable.ic_code, R.string.about_source, "github.com/vynkor-core", REPO)
        link(binding.rowIssue, R.drawable.ic_mail_outline, R.string.about_issue,
            getString(R.string.about_issue_hint), "$REPO/issues")
        link(binding.rowLicenses, R.drawable.ic_file, R.string.about_licenses,
            getString(R.string.about_licenses_hint), "$REPO#license")
        link(binding.rowPrivacy, R.drawable.ic_lock, R.string.about_privacy, "", "$SITE/privacy")
        link(binding.rowTerms, R.drawable.ic_info, R.string.about_terms, "", "$SITE/terms")
    }

    private companion object {
        const val SITE = "https://vynkor.win"
        const val REPO = "https://github.com/vynkor-core/vynkor-client-android"
    }
}
