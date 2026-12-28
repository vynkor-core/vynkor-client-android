package dev.vynkor.agent.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemovedHostsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun host(url: String, id: String) = HostProfile(id = id, name = "PC", hostUrl = url, deviceId = "phone-1")

    @Test
    fun `the same computer gets its old id back, another one does not`() {
        RemovedHosts.remember(context, host("wss://192.168.1.5:18888", "old"))
        assertEquals("other", RemovedHosts.reclaim(context, host("wss://192.168.1.6:18888", "other")).id)
        assertEquals("old", RemovedHosts.reclaim(context, host("ws://192.168.1.5:18888/x", "new")).id)
        assertEquals("new2", RemovedHosts.reclaim(context, host("wss://192.168.1.5:18888", "new2")).id)
    }

    @Test
    fun `the address is not kept`() {
        RemovedHosts.remember(context, host("wss://my-pc.local:18888", "old"))
        val stored = context.getSharedPreferences("vynkor_removed_hosts", Context.MODE_PRIVATE).all.toString()
        assertFalse(stored, stored.contains("my-pc"))
    }
}
