package dev.vynkor.agent.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.R

/**
 * Runtime grants asked for on the way to a connection (R-10). Only what the
 * connection itself needs: the microphone, contacts and the rest are asked
 * for where they are used, or on the Capabilities screen.
 *
 * Android 17 (API 37): a LAN host is only reachable with
 * `ACCESS_LOCAL_NETWORK` (NEARBY_DEVICES group). Without it the socket is
 * silently black-holed — the connect just times out — so the service start
 * must request it and the UI must name it when a connect fails.
 */
object AgentPermissions {

    /** `Manifest.permission.ACCESS_LOCAL_NETWORK`, spelled out for older compile SDKs. */
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** First API level that enforces the local-network grant for our target. */
    private const val LOCAL_NETWORK_API = 37

    /** False only where the platform enforces the grant and it is absent. */
    fun hasLocalNetwork(context: Context): Boolean =
        Build.VERSION.SDK_INT < LOCAL_NETWORK_API || granted(context, ACCESS_LOCAL_NETWORK)

    /** True when [profile] cannot be reached because the grant is absent. */
    fun lacksLocalNetwork(context: Context, profile: HostProfile?): Boolean =
        profile != null && !profile.cloud && onLocalNetwork(profile.hostUrl) && !hasLocalNetwork(context)

    /** A relay or a public address is reached over the internet, anything else may be at home. */
    internal fun onLocalNetwork(url: String): Boolean {
        val address = url.trim().substringAfter("://")
        if (address.substringAfter('/', "").startsWith("r/")) return false
        val ip = address.substringBefore('/').substringBefore(':').split('.').map { it.toIntOrNull() ?: return true }
        if (ip.size != 4) return true
        val (a, b) = ip
        return a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b in 16..31 ||
            a == 169 && b == 254 || a == 100 && b in 64..127
    }

    /**
     * Asks for the one grant a connection cannot do without, after saying why.
     * True when a question is on screen — the caller then starts the service
     * from its onRequestPermissionsResult for [requestCode].
     *
     * A refusal is an answer: it is asked for again only when the user tries
     * to connect themselves ([explicit]).
     */
    fun requestIfNeeded(activity: Activity, requestCode: Int, explicit: Boolean = false): Boolean {
        if (!lacksLocalNetwork(activity, ProfileStore.active(activity))) return false
        val asked = ACCESS_LOCAL_NETWORK in AppPrefs.askedPermissions(activity)
        if (asked && !explicit) return false
        val refused = asked && !ActivityCompat.shouldShowRequestPermissionRationale(activity, ACCESS_LOCAL_NETWORK)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.local_network_title)
            .setMessage(R.string.local_network_why)
        if (refused) {
            // Android no longer shows its own question
            dialog.setPositiveButton(R.string.open_app_settings) { _, _ -> openAppSettings(activity) }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return false
        }
        dialog.setCancelable(false)
            .setPositiveButton(R.string.continue_button) { _, _ ->
                AppPrefs.addAskedPermissions(activity, listOf(ACCESS_LOCAL_NETWORK))
                ActivityCompat.requestPermissions(activity, arrayOf(ACCESS_LOCAL_NETWORK), requestCode)
            }
            .show()
        return true
    }

    /**
     * The same for a computer that is not paired yet: its one-time code is
     * traded over the home network. [then] runs whatever the answer is.
     */
    fun beforePairing(activity: AppCompatActivity, url: String, then: () -> Unit) {
        if (hasLocalNetwork(activity) || !onLocalNetwork(url)) return then()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.local_network_title)
            .setMessage(R.string.local_network_why)
            .setCancelable(false)
            .setPositiveButton(R.string.continue_button) { _, _ ->
                AppPrefs.addAskedPermissions(activity, listOf(ACCESS_LOCAL_NETWORK))
                var launcher: ActivityResultLauncher<String>? = null
                launcher = activity.activityResultRegistry.register(
                    "local-network-${System.nanoTime()}", ActivityResultContracts.RequestPermission(),
                ) {
                    launcher?.unregister()
                    then()
                }
                launcher.launch(ACCESS_LOCAL_NETWORK)
            }
            .show()
    }

    /** Asked once, with the first message: that is when there is something to tell about. */
    fun askNotifications(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (granted(activity, permission) || permission in AppPrefs.askedPermissions(activity)) return
        AppPrefs.addAskedPermissions(activity, listOf(permission))
        ActivityCompat.requestPermissions(activity, arrayOf(permission), NOTIFICATIONS_REQUEST)
    }

    fun openAppSettings(context: Context) {
        val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        runCatching { context.startActivity(page) }
    }

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    internal const val NOTIFICATIONS_REQUEST = 43
}
