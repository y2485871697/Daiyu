package app.daiyu.android.ui.navigation

import app.daiyu.android.diagnostics.synchronousTrace
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner

internal val LocalPageContentActive = compositionLocalOf { true }
internal val LocalPageInputOwned = compositionLocalOf { true }

@Stable
private class RetainedContentSlot(initial: @Composable (Boolean) -> Unit) {
    var content: @Composable (Boolean) -> Unit = initial
}

private class RetainedPageLifecycle : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    private var closed = false
    override val lifecycle: Lifecycle get() = registry
    fun update(parent: Lifecycle.State, active: Boolean) {
        if (closed) return
        val target = if (active) parent else minOf(parent, Lifecycle.State.CREATED)
        if (target == Lifecycle.State.INITIALIZED && registry.currentState != Lifecycle.State.INITIALIZED) return
        synchronousTrace("daiyu.retained.lifecycle-set") { registry.currentState = target }
    }
    fun close() {
        if (closed) return
        closed = true
        if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            synchronousTrace("daiyu.retained.lifecycle-close") { registry.currentState = Lifecycle.State.DESTROYED }
        }
    }
}

/** Keep the visited composition, but do not measure, place, or start it while covered. */
@Composable
internal fun PageRetainedContent(visible: Boolean, active: Boolean, inputOwned: Boolean = active, content: @Composable (Boolean) -> Unit) {
    var visited by remember { mutableStateOf(false) }
    SideEffect { if (visible) visited = true }
    if (!visible && !visited) return
    val parent = LocalLifecycleOwner.current
    val currentActive = rememberUpdatedState(active)
    val owner = remember(parent) { RetainedPageLifecycle().also { it.update(parent.lifecycle.currentState, active) } }
    DisposableEffect(parent, owner) {
        owner.update(parent.lifecycle.currentState, currentActive.value)
        val observer = LifecycleEventObserver { _, _ -> owner.update(parent.lifecycle.currentState, currentActive.value) }
        parent.lifecycle.addObserver(observer)
        onDispose { parent.lifecycle.removeObserver(observer) }
    }
    SideEffect { owner.update(parent.lifecycle.currentState, active) }
    DisposableEffect(owner) { onDispose { owner.close() } }
    // The parent destination is rebuilt while a retained page is covered. Keep a
    // stable composition entry so the hidden page can be skipped instead of
    // re-entering its entire chat tree on every destination update. The holder is
    // deliberately non-state: the latest lambda is consumed when the page becomes
    // active again, without disposing the retained nodes or their remember state.
    val contentSlot = remember { RetainedContentSlot(content) }
    contentSlot.content = content
    val stableContent = remember(contentSlot) {
        @Composable { currentActive: Boolean -> contentSlot.content(currentActive) }
    }
    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalPageContentActive provides active,
        LocalPageInputOwned provides inputOwned) {
        Box(Modifier.fillMaxSize().focusProperties { canFocus = inputOwned }
            .then(if (visible) Modifier else Modifier.clearAndSetSemantics {})
            .layout { measurable, constraints ->
                if (!visible) {
                    layout(constraints.minWidth, constraints.minHeight) {}
                } else {
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }
            }) { stableContent(active) }
    }
}
