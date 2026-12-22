package dev.vynkor.agent

import androidx.appcompat.app.AppCompatActivity
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.ProfileStore

/** Starts the foreground service after its runtime permission prompt resolves. */
internal class HostConnectionStarter(private val activity: AppCompatActivity) {
    var isAwaitingPermissions = false
        private set
    private var restartAfterPermission = false

    fun start(retry: Boolean = false) {
        if (isAwaitingPermissions || ProfileStore.active(activity)?.cloud == true) return
        restartAfterPermission = retry
        isAwaitingPermissions = AgentPermissions.requestIfNeeded(activity, REQUEST_PERMISSIONS)
        if (!isAwaitingPermissions) AgentService.start(activity, restart = retry)
    }

    fun onPermissionResult(requestCode: Int): Boolean {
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
