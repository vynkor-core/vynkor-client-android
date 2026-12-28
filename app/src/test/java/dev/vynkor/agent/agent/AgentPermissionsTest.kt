package dev.vynkor.agent.agent

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.robolectric.Shadows.shadowOf
import android.app.Activity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentPermissionsTest {

    @Test
    fun `notifications are asked for once`() {
        val first = Robolectric.buildActivity(Activity::class.java).setup().get()
        AgentPermissions.askNotifications(first)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(first).lastRequestedPermission.requestedPermissions.toList())
        val next = Robolectric.buildActivity(Activity::class.java).setup().get()
        AgentPermissions.askNotifications(next)
        assertNull(shadowOf(next).lastRequestedPermission)
    }

    @Test
    fun `only a computer at home needs the local network`() {
        listOf("wss://192.168.1.5:18888", "ws://10.0.2.2:1", "wss://my-pc.local:18888", "wss://100.100.1.2:1", "wss://home.example.com")
            .forEach { assertTrue(it, AgentPermissions.onLocalNetwork(it)) }
        listOf("wss://relay.vynkor.win/r/abc", "wss://8.8.8.8:18888", "wss://172.32.0.1")
            .forEach { assertFalse(it, AgentPermissions.onLocalNetwork(it)) }
    }
}
