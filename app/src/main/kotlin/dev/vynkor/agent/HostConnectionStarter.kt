package dev.vynkor.agent

import androidx.appcompat.app.AppCompatActivity
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.ProfileStore

/**
 * Starts the foreground service after its runtime permission prompt resolves.
 * An automatic start (not [start]'s `explicit`) never undoes the user's Disconnect.
 */
internal class HostConnectionStarter(private val activity: AppCompatActivity) {
    var isAwaitingPermissions = false
        private set
    private var restartAfterPermission = false

    fun start(retry: Boolean = false, explicit: Boolean = true) {
        if (isAwaitingPermissions || ProfileStore.active(activity)?.cloud == true) return
        if (!explicit && AppPrefs.stayDisconnected(activity)) return
        restartAfterPermission = retry
        isAwaitingPermissions = AgentPermissions.requestIfNeeded(activity, REQUEST_PERMISSIONS, explicit)
        if (!isAwaitingPermissions) AgentService.start(activity, restart = retry)
    }

    fun onPermissionResult(requestCode: Int): Boolean {
        // the service may run already, its notification was dropped until now
        if (requestCode == AgentPermissions.NOTIFICATIONS_REQUEST) AgentService.refreshNotification(activity)
        if (requestCode != REQUEST_PERMISSIONS) return false
        isAwaitingPermissions = false
        AgentService.start(activity, restart = restartAfterPermission)
        restartAfterPermission = false
        return true
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 42
    }
}
