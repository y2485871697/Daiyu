package app.daiyu.android.diagnostics

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/** Native traversal/submission evidence, not proof of visible display pixels. Never requests a frame. */
internal class ChatViewPresentationTrace(
    private val view: View,
    private val owner: LifecycleOwner,
    private val activityVisit: Int,
    private val content: Boolean = false,
) : AutoCloseable {
    private val trace = ChatPresentationTrace(if (content) System.identityHashCode(view) else activityVisit)
    private val statePhase = if (content) ChatPresentationPhase.CONTENT_STATE else ChatPresentationPhase.WINDOW_STATE
    private val drawPhase = if (content) ChatPresentationPhase.CONTENT_DRAW else ChatPresentationPhase.WINDOW_DRAW
    private val commitPhase = if (content) ChatPresentationPhase.CONTENT_COMMIT else ChatPresentationPhase.WINDOW_COMMIT
    private var epoch = 0
    private var closed = false
    private var tree: ViewTreeObserver? = null
    private var pendingCommit: Runnable? = null
    private var submitted: ChatPresentationSnapshot? = null
    private fun snapshot(): ChatPresentationSnapshot {
        // attached/shown/window-visible/focused/hardware/resumed/alpha/nonzero-layout.
        val flags = (if (view.isAttachedToWindow) 1L else 0L) or (if (view.isShown) 2L else 0L) or
            (if (view.windowVisibility == View.VISIBLE) 4L else 0L) or (if (view.hasWindowFocus()) 8L else 0L) or
            (if (view.isHardwareAccelerated) 16L else 0L) or
            (if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) 32L else 0L) or
            (if (view.alpha > 0f) 64L else 0L) or (if (view.width > 0 && view.height > 0) 128L else 0L)
        return ChatPresentationSnapshot(flags, rows = (view as? ViewGroup)?.childCount ?: 0,
            width = view.width, height = view.height, epoch = epoch, parent = activityVisit)
    }
    private fun state() { if (!closed) trace.record(statePhase, snapshot()) }
    private val layout = ViewTreeObserver.OnGlobalLayoutListener { state() }
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { state() }
    private val draw = ViewTreeObserver.OnDrawListener { if (!closed) trace.record(drawPhase, snapshot()) }
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        val current = snapshot()
        val observer = tree
        if (!closed && Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated &&
            observer?.isAlive == true && pendingCommit == null && submitted != current) {
            val callback = object : Runnable {
                override fun run() {
                    val completed = this
                    view.post {
                        if (!closed && pendingCommit === completed) {
                            pendingCommit = null
                            trace.record(commitPhase, current)
                        }
                    }
                }
            }
            pendingCommit = callback
            submitted = current
            observer.registerFrameCommitCallback(callback)
        }
        true
    }
    private fun cancelCommit() {
        if (Build.VERSION.SDK_INT >= 29) {
            pendingCommit?.let { callback -> tree?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(callback) }
        }
        pendingCommit = null
        submitted = null
    }
    private fun detachTree() {
        cancelCommit()
        tree?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layout)
            it.removeOnWindowFocusChangeListener(focus)
            it.removeOnDrawListener(draw)
            it.removeOnPreDrawListener(preDraw)
        }
        tree = null
    }
    private fun attachTree() {
        detachTree()
        tree = view.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layout)
            it.addOnWindowFocusChangeListener(focus)
            it.addOnDrawListener(draw)
            it.addOnPreDrawListener(preDraw)
        }
        state()
    }
    private val attach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { if (!closed) attachTree() }
        override fun onViewDetachedFromWindow(v: View) { state(); detachTree() }
    }
    private val lifecycle: LifecycleEventObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) epoch++
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) cancelCommit()
        state()
        if (event == Lifecycle.Event.ON_DESTROY) close()
    }
    init {
        view.addOnAttachStateChangeListener(attach)
        if (view.isAttachedToWindow) attachTree()
        owner.lifecycle.addObserver(lifecycle)
    }
    override fun close() {
        if (closed) return
        closed = true
        owner.lifecycle.removeObserver(lifecycle)
        view.removeOnAttachStateChangeListener(attach)
        detachTree()
    }
}
