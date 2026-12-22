package dev.vynkor.agent

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** RemoteViews fails only when the launcher inflates it, so inflate every widget here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class VynkorWidgetsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun show(widget: VynkorWidget): View = widget.render(context).apply(context, FrameLayout(context))

    @Test
    fun `every widget inflates and opens the app`() {
        listOf(AgentStatusWidget(), VoiceWidget(), AskWidget(), PanelWidget()).forEach { widget ->
            val root = show(widget).findViewById<View>(android.R.id.background)
            assertTrue(widget.javaClass.simpleName, root.hasOnClickListeners())
        }
    }

    @Test
    fun `without a computer the status says so`() {
        val view = show(AgentStatusWidget())
        assertEquals(
            context.getString(R.string.widget_no_host),
            view.findViewById<TextView>(R.id.widgetStatus).text.toString(),
        )
        assertTrue(view.findViewById<View>(R.id.widgetToggle).hasOnClickListeners())
    }
}
