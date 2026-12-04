package app.daiyu.android.diagnostics

import android.app.Activity
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [26, 35])
class ChatViewPresentationTraceTest {
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    @Test fun nativeDrawsKeepResumeIdentityAndCloseRemovesEveryObserver() {
        RuntimeDiagnostics.install(Files.createTempDirectory("native-presentation").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = false
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val view = FrameLayout(activity)
        activity.setContentView(view)
        assertTrue(view.isAttachedToWindow)
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        val activityVisit = 4_294_967_315L
        val trace = ChatViewPresentationTrace(view, owner, activityVisit, content = true)
        try {
            view.viewTreeObserver.dispatchOnDraw()
            view.viewTreeObserver.dispatchOnDraw()
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
            view.viewTreeObserver.dispatchOnDraw()
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            val draws = (0 until rows.length()).map { rows.getJSONObject(it).getJSONObject("presentation") }
                .filter { it.getString("phase") == "CONTENT_DRAW" }
            assertEquals(2, draws.size)
            assertEquals(listOf(1, 2), draws.map { it.getInt("epoch") })
            assertTrue(draws.all { it.getLong("parent") == activityVisit })
            assertTrue(draws.all { it.getInt("visit") == System.identityHashCode(view) })
            trace.close()
            RuntimeDiagnostics.awaitWrites()
            val count = RuntimeDiagnostics.export().length()
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
            view.viewTreeObserver.dispatchOnDraw()
            view.viewTreeObserver.dispatchOnGlobalLayout()
            RuntimeDiagnostics.awaitWrites()
            assertEquals(count, RuntimeDiagnostics.export().length())
        } finally {
            trace.close()
            controller.pause().stop().destroy()
            RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear()
        }
    }
}
