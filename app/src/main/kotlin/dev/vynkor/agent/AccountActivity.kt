package dev.vynkor.agent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.PairingPayload
import dev.vynkor.agent.databinding.ActivityAccountBinding
import dev.vynkor.agent.databinding.ItemSettingsRowBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Currency
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The Vynkor account inside the app: plan, credits, what they went on, devices, top-ups. */
class AccountActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAccountBinding
    private val api by lazy { CloudApi(this) }
    private var loading: Job? = null
    private var signIn: Job? = null
    private var loadedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityAccountBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsetPadding()

        binding.back.setOnClickListener { finish() }
        binding.signIn.setOnClickListener { if (signIn?.isActive == true) stopSignIn() else startSignIn() }
        binding.retry.setOnClickListener { load() }
        binding.refresh.setOnClickListener { load() }
        binding.rowTalk.bind(R.drawable.ic_spark, R.string.account_talk) { talk() }
        binding.rowTalk.subtitle(getString(R.string.account_talk_hint))
        binding.rowServer.bind(R.drawable.ic_hosts, R.string.account_server) { openLink("${CloudApi.ORIGIN}/server") }
        binding.rowSite.bind(R.drawable.ic_settings, R.string.account_on_site) { openLink("${CloudApi.ORIGIN}/account") }
        binding.rowSite.subtitle(getString(R.string.account_on_site_hint))
        binding.rowHelp.bind(R.drawable.ic_help, R.string.account_help) { openLink("${CloudApi.ORIGIN}/faq") }
        binding.rowHelp.subtitle(getString(R.string.account_help_hint))
        binding.rowSignOut.bind(R.drawable.ic_power, R.string.cloud_logout) { confirmSignOut() }
        binding.rowSignOut.subtitle(null)
    }

    override fun onStart() {
        super.onStart()
        applyBiometricGate()
    }

    override fun onResume() {
        super.onResume()
        binding.root.isVisible = AppLock.unlocked
        if (!AppLock.unlocked || signIn?.isActive == true) return
        // also covers the way back from the payment page
        if (api.token == null) showSignedOut() else if (SystemClock.elapsedRealtime() - loadedAt > FRESH_MS) load()
    }

    private fun only(shown: View) {
        listOf(binding.signedOut, binding.problem, binding.progress, binding.content).forEach { it.isVisible = it === shown }
        binding.refresh.isVisible = shown === binding.content
    }

    // ------------------------------------------------------------ sign-in

    private fun showSignedOut(message: Int? = null) {
        only(binding.signedOut)
        binding.signIn.setText(R.string.account_sign_in)
        binding.signInStatus.isVisible = message != null
        message?.let(binding.signInStatus::setText)
    }

    private fun stopSignIn() {
        signIn?.cancel()
        showSignedOut()
    }

    /** Confirmed in the browser, where the Google session already is. */
    private fun startSignIn() {
        signIn = lifecycleScope.launch {
            binding.signIn.setText(R.string.cancel)
            binding.signInStatus.isVisible = true
            binding.signInStatus.setText(R.string.cloud_loading)
            try {
                val start = api.request("/api/device/start", JSONObject().put("name", "Vynkor Android · " + android.os.Build.MODEL))
                val uri = Uri.parse(start.getString("verification_url_complete"))
                require(uri.scheme == "https" && uri.authority == "vynkor.win" && uri.path == "/link")
                val code = JSONObject().put("device_code", start.getString("device_code"))
                binding.signInStatus.setText(R.string.cloud_waiting)
                openLink(uri.toString())
                val end = SystemClock.elapsedRealtime() + start.getLong("expires_in") * 1000
                while (true) {
                    delay(start.optLong("interval", 3).coerceIn(3, 30) * 1000)
                    if (SystemClock.elapsedRealtime() >= end) throw CloudApi.SignedOut()
                    val reply = api.request("/api/device/poll", code)
                    when (reply.getString("status")) {
                        "pending" -> continue
                        "ok" -> {
                            api.save(reply.getString("token"), reply.getString("email"))
                            CloudChat.enroll(this@AccountActivity)
                        }
                        else -> throw CloudApi.SignedOut()
                    }
                    break
                }
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showSignedOut(if (e is CloudApi.SignedOut) R.string.cloud_expired else R.string.cloud_error)
            }
        }
    }

    private fun confirmSignOut() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.account_sign_out_title)
            .setMessage(R.string.account_sign_out_body)
            .setPositiveButton(R.string.cloud_logout) { _, _ -> signOut() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun signOut() = act {
        api.call("/api/logout", JSONObject())
        api.clear()
        CloudChat.leave(this)
        showSignedOut()
    }

    /** One call to the account with the usual ways to fail. */
    private fun act(block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: CloudApi.SignedOut) {
                api.clear()
                showSignedOut(R.string.account_session_over)
            } catch (e: CloudApi.Refused) {
                snack(e.message.orEmpty())
            } catch (_: Exception) {
                snack(R.string.cloud_error)
            }
        }
    }

    // ------------------------------------------------------------ content

    private fun load() {
        if (loading?.isActive == true) return
        if (!binding.content.isVisible) only(binding.progress)
        binding.updating.isVisible = binding.content.isVisible
        loading = lifecycleScope.launch {
            try {
                val zone = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
                val (me, usage, devices) = coroutineScope {
                    val me = async { CloudMe.parse(api.call("/api/me")) }
                    val usage = async { CloudUsage.parse(api.call("/api/usage?days=$DAYS&tz=$zone")) }
                    val devices = async { CloudDevice.parse(api.call("/api/account/devices")) }
                    Triple(me.await(), usage.await(), devices.await())
                }
                loadedAt = SystemClock.elapsedRealtime()
                showAccount(me)
                showUsage(usage)
                showDevices(devices)
                only(binding.content)
            } catch (e: CancellationException) {
                throw e
            } catch (_: CloudApi.SignedOut) {
                api.clear()
                showSignedOut(R.string.account_session_over)
            } catch (_: Exception) {
                if (binding.content.isVisible) snack(R.string.cloud_error) else only(binding.problem)
            } finally {
                binding.updating.isVisible = false
            }
        }
    }

    /** Makes Vynkor AI the one to talk to and goes Home, where the orb is. */
    private fun talk() {
        CloudChat.choose(this)
        startActivity(
            Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    private fun showAccount(me: CloudMe) {
        CloudChat.enroll(this)
        val server = when (me.server) {
            CloudServer.NONE -> null
            CloudServer.INCLUDED -> R.string.account_server_included
            CloudServer.STOPPED -> R.string.account_server_stopped
            CloudServer.RUNNING -> R.string.account_server_running
        }
        binding.rowServer.root.isVisible = server != null
        binding.serverDivider.root.isVisible = server != null
        server?.let { binding.rowServer.subtitle(getString(it)) }
        val shown = me.name.ifBlank { me.email }
        binding.avatar.text = shown.take(1).uppercase()
        binding.name.text = shown
        binding.email.text = me.email
        binding.email.isVisible = me.name.isNotBlank()

        binding.planTitle.text = me.planTitle
        binding.credits.text = number(me.credits)
        binding.creditsHint.text = getString(R.string.account_answers_fmt, number(me.answersLeft))
        val total = me.planCreditsTotal
        binding.planBar.isVisible = total > 0
        binding.planBar.max = 1000
        binding.planBar.progress = if (total > 0) (me.planCredits * 1000 / total).toInt() else 0
        binding.planLeft.isVisible = total > 0
        binding.planLeft.text = getString(R.string.account_plan_left_fmt, number(me.planCredits), number(total))
        binding.planEnd.isVisible = me.periodEnd > 0
        val date = DateFormat.getMediumDateFormat(this).format(Date(me.periodEnd * 1000))
        binding.planEnd.text = getString(if (me.active) R.string.account_until_fmt else R.string.account_ended_fmt, date)
        binding.wallet.isVisible = me.walletCredits > 0
        binding.wallet.text = getString(R.string.account_wallet_fmt, number(me.walletCredits))
        binding.blocked.isVisible = me.blocked != null
        binding.blocked.text = me.blocked

        binding.offersTitle.isVisible = me.offers.isNotEmpty()
        binding.offersCard.isVisible = me.offers.isNotEmpty()
        binding.offers.removeAllViews()
        me.offers.forEach { offer ->
            val row = row(binding.offers, if (offer.kind == "plan") R.drawable.ic_spark else R.drawable.ic_add)
            row.rowTitle.text = getString(R.string.account_offer_fmt, offer.title, dollars(offer.priceUsd))
            row.subtitle(
                if (offer.kind == "plan") getString(R.string.account_offer_plan_fmt, number(offer.credits), offer.days)
                else getString(R.string.account_offer_topup_fmt, number(offer.answers)),
            )
            row.root.setOnClickListener { buy(offer, me.paymentsOpen) }
        }
    }

    /** The price is confirmed on the payment page; the app never sees the payment. */
    private fun buy(offer: CloudOffer, open: Boolean) {
        if (!open) {
            openLink("${CloudApi.ORIGIN}/account")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.account_offer_fmt, offer.title, dollars(offer.priceUsd)))
            .setMessage(R.string.account_buy_body)
            .setPositiveButton(R.string.account_buy_open) { _, _ ->
                act {
                    val url = api.call("/api/checkout", JSONObject().put("kind", offer.kind).put("id", offer.id)).getString("url")
                    require(Uri.parse(url).scheme == "https")
                    loadedAt = 0
                    openLink(url)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showUsage(usage: CloudUsage) {
        fun total() {
            binding.usageValue.text = getString(R.string.account_usage_fmt, number(usage.credits), number(usage.calls))
            binding.usageWhen.text = getString(R.string.account_usage_days_fmt, DAYS)
        }
        total()
        val dayFormat = DateFormat.getBestDateTimePattern(Locale.getDefault(), "dMMMM")
        binding.bars.show(usage.days.map { it.credits })
        binding.bars.onPick = { index ->
            val day = index?.let(usage.days::getOrNull)
            if (day == null) total() else {
                binding.usageValue.text = getString(R.string.account_usage_fmt, number(day.credits), number(day.calls))
                binding.usageWhen.text = DateFormat.format(dayFormat, Date(day.day * 1000))
            }
        }
        val span = usage.days.takeIf { it.isNotEmpty() }
        binding.barsStart.text = span?.let { DateFormat.format(dayFormat, Date(it.first().day * 1000)) }
        binding.barsEnd.setText(R.string.home_today)

        binding.recentEmpty.isVisible = usage.recent.isEmpty()
        binding.recent.removeAllViews()
        usage.recent.forEach { call ->
            val row = row(binding.recent, R.drawable.ic_chat)
            row.rowTitle.text = getString(R.string.account_call_fmt, number(call.credits))
            val at = DateUtils.formatDateTime(
                this, call.at * 1000,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
            )
            row.subtitle(listOf(at, call.device).filter { it.isNotBlank() }.joinToString(" · "))
            row.root.setOnClickListener {
                snack(getString(R.string.account_tokens_fmt, number(call.inputTokens), number(call.outputTokens)))
            }
        }
    }

    // ------------------------------------------------------------ devices

    private fun showDevices(devices: List<CloudDevice>) {
        binding.devices.removeAllViews()
        devices.forEach { device ->
            val row = row(binding.devices, if (device.current) R.drawable.ic_check_circle else R.drawable.ic_hosts)
            row.rowTitle.text = device.name
            val connectable = device.online && !device.current
            row.subtitle(
                when {
                    device.current -> getString(R.string.account_this_phone)
                    connectable -> getString(R.string.account_device_online)
                    else -> getString(R.string.account_device_offline)
                },
            )
            if (connectable) row.root.setOnClickListener { pair(device.id) } else row.root.isClickable = false
        }
    }

    private fun pair(host: Long) {
        val recipient = PairEnvelope()
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.account_pair_title)
            .setMessage(getString(R.string.cloud_compare, recipient.code))
            .setNegativeButton(R.string.cancel, null).show()
        val task = lifecycleScope.launch {
            try {
                if (!pairWith(host, recipient)) declined()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                declined()
            } finally {
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { task.cancel() }
    }

    private suspend fun pairWith(host: Long, recipient: PairEnvelope): Boolean {
        val path = "/api/account/pair"
        val start = JSONObject().put("op", "request").put("host", host)
            .put("key", Base64.encodeToString(recipient.bytes, Base64.NO_WRAP))
        val id = api.call(path, start).getString("id")
        repeat(40) {
            delay(3000)
            val result = api.call(path, JSONObject().put("op", "poll").put("id", id))
            if (!result.has("payload")) return@repeat
            val sealed = result.getString("payload")
            if (sealed.isEmpty()) return false
            val link = recipient.open(id, Base64.decode(sealed, Base64.DEFAULT))
            val parsed = PairingPayload.parseWithReason(link)
            require(parsed is PairingPayload.Result.Ticket &&
                parsed.ws.matches(Regex("wss://relay[.]vynkor[.]win/r/[a-f0-9]{64}/ws")))
            PairingApplier.handle(this, link, external = true) { AgentService.restartIfRunning(this) }
            return true
        }
        return false
    }

    private fun declined() = snack(R.string.cloud_declined)

    // ------------------------------------------------------------ helpers

    private fun row(parent: ViewGroup, icon: Int): ItemSettingsRowBinding {
        if (parent.childCount > 0) layoutInflater.inflate(R.layout.settings_divider, parent, true)
        val row = ItemSettingsRowBinding.inflate(layoutInflater, parent, true)
        row.rowIcon.setImageResource(icon)
        return row
    }

    private fun number(value: Long): String = NumberFormat.getIntegerInstance().format(value)

    private fun dollars(value: Double): String = NumberFormat.getCurrencyInstance(Locale.US).apply {
        currency = Currency.getInstance("USD")
        maximumFractionDigits = if (value % 1.0 == 0.0) 0 else 2
    }.format(value)

    private companion object {
        const val DAYS = 14
        const val FRESH_MS = 60_000L
    }
}
