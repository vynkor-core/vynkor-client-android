package dev.vynkor.agent.agent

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
    fun `a refused permission is not asked for again on connect`() {
        val first = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertTrue(AgentPermissions.requestIfNeeded(first, 1))
        val next = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertFalse(AgentPermissions.requestIfNeeded(next, 1))
    }
}
