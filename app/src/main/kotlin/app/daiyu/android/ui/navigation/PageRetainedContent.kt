package app.daiyu.android.ui.navigation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.synchronousTrace
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.WindowFramePerformance
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner

internal val LocalPageContentActive = compositionLocalOf { true }
internal val LocalPageInputOwned = compositionLocalOf { true }

private class RetainedPageLifecycle : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    private var closed = false
    override val lifecycle: Lifecycle get() = registry
    fun update(parent: Lifecycle.State, active: Boolean) {
        if (closed) return
        val target = if (active) parent else minOf(parent, Lifecycle.State.CREATED)
        if (target == registry.currentState) return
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

// Create a new tracked lambda only when one of its non-snapshot inputs changes.
// Remembering an already-created composable lambda is too late: the caller can
// update its block in place and invalidate the hidden consumer before we run.
@Composable
internal fun rememberRetainedRootContent(
    vararg inputs: Any?,
    create: () -> (@Composable (Boolean) -> Unit),
): @Composable (Boolean) -> Unit = remember(*inputs) { create() }

// Compose may drain queued measures before it runs the new placement block.
// Finish only this host's empty placement on the cover edge, so direct page
// roots have already lost their previous placement when that queue is drained.
private class RetainedPageGate : RemeasurementModifier {
    private var host: Remeasurement? = null
    private var wasVisible = false

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        host = remeasurement
    }

    fun commit(visible: Boolean) {
        val covering = wasVisible && !visible
        wasVisible = visible
        if (covering) host?.forceRemeasure()
    }
}

/** Keep the visited composition, but do not measure, place, or start it while covered. */
@Composable
internal fun PageRetainedContent(visible: Boolean, active: Boolean, inputOwned: Boolean = active, content: @Composable (Boolean) -> Unit) {
    var visited by remember { mutableStateOf(false) }
    SideEffect { if (visible) visited = true }
    if (!visible && !visited) return
    val gate = remember { RetainedPageGate() }
    val hostView = LocalView.current
    val timing = remember(hostView) { WindowFramePerformance.forContext(hostView.context)?.navigationWork }
    val parent = LocalLifecycleOwner.current
    val currentActive = rememberUpdatedState(active)
    val owner = remember(parent) { RetainedPageLifecycle().also { it.update(parent.lifecycle.currentState, active) } }
    DisposableEffect(parent, owner) {
        owner.update(parent.lifecycle.currentState, currentActive.value)
        val observer = LifecycleEventObserver { _, _ -> owner.update(parent.lifecycle.currentState, currentActive.value) }
        parent.lifecycle.addObserver(observer)
        onDispose { parent.lifecycle.removeObserver(observer) }
    }
    SideEffect {
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.GATE_COMMIT) {
            gate.commit(visible)
            owner.update(parent.lifecycle.currentState, active)
        }
    }
    DisposableEffect(owner) { onDispose { owner.close() } }
    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalPageContentActive provides active,
        LocalPageInputOwned provides inputOwned) {
        // A layout modifier can skip its own inner coordinator while leaving the
        // same node placed. Use a separate parent so the whole child is unplaced.
        Layout(
            modifier = Modifier.then(gate).fillMaxSize().focusProperties { canFocus = inputOwned }
                .then(if (visible) Modifier else Modifier.clearAndSetSemantics {}),
            // A wrapping Box would keep a stale child measurement dependency until
            // placement. The visibility gate must itself own the page measurables.
            content = { content(active) },
        ) { children, constraints ->
            if (!visible) {
                layout(constraints.minWidth, constraints.minHeight) {}
            } else {
                // Inclusive of child measurements, not placement or layer capture.
                val measurement = timing?.begin(NavigationStage.RETAINED_MEASURE)
                // Activation is a composition/input edge, not a size input. Do not
                // replace this measure policy (or subscribe it to lifecycle churn)
                // just to label an actual measurement for the frame recorder.
                val flags = if (measurement != null && Snapshot.withoutReadObservation { currentActive.value }) 1 else 0
                // Same loose minimums and logical top-start as a fillMaxSize Box.
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                if (children.size == 1) {
                    val page = ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_MEASURE) { children.single().measure(loose) }
                    measurement?.finish(flags)
                    layout(maxOf(constraints.minWidth, page.width), maxOf(constraints.minHeight, page.height)) {
                        ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_PLACE) { page.placeRelative(0, 0) }
                    }
                } else {
                    val pages = ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_MEASURE) { children.map { it.measure(loose) } }
                    measurement?.finish(flags)
                    val width = maxOf(constraints.minWidth, pages.maxOfOrNull { it.width } ?: 0)
                    val height = maxOf(constraints.minHeight, pages.maxOfOrNull { it.height } ?: 0)
                    layout(width, height) {
                        ReplayFrameProbe.timed(ReplayFrameProbe.Area.PAGE_PLACE) { pages.forEach { it.placeRelative(0, 0) } }
                    }
                }
            }
        }
    }
}
