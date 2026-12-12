package app.daiyu.android.haptics

import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import app.daiyu.android.domain.haptics.*
import java.util.Collections
import java.util.IdentityHashMap

/** 宿主和流式事件生产者共用一个进程内实例，统一管理触感会话和设置。 */
class HapticsRuntime internal constructor(
    val store: LocalHapticSettingsStore,
    private val portFactory: (View) -> HapticPort,
) : AutoCloseable {
    constructor(store: LocalHapticSettingsStore) : this(store, ::AndroidHapticPort)

    private val handler = Handler(Looper.getMainLooper())
    private val engine = HapticEngine(HapticClock(SystemClock::uptimeMillis))
    private var closed = false
    private val tick = Runnable { if (!closed) { engine.drain(); schedule() } }
    // Ordinary UI controls share the same confirmed settings, but never claim a chat conversation.
    private var activeUiPort: HapticPort? = null
    // The engine only arbitrates its Sessions. UI playback must share the same motor owner.
    private var latestPlaybackToken: Any? = null
    // Playback and capability revocation share a lock. Engine/View work stays on main, while
    // a controller stop on any thread can reject queued ticks and cancel only its own motor.
    private val playbackLock = Any()

    private fun ownedPort(view: View, allowed: () -> Boolean = { true }): HapticPort {
        val delegate = portFactory(view)
        return object : HapticPort {
            private var token: Any? = null

            override fun play(request: HapticRequest): HapticDelivery = synchronized(playbackLock) {
                if (!allowed()) return@synchronized HapticDelivery.UNAVAILABLE
                val result = delegate.play(request)
                if (result == HapticDelivery.PLAYED) {
                    token = Any()
                    latestPlaybackToken = token
                }
                result
            }

            override fun cancel() = synchronized(playbackLock) {
                val owned = token ?: return@synchronized
                token = null
                if (latestPlaybackToken !== owned) return@synchronized
                // Revoke before calling the device, even if cancellation throws. cancel() does
                // not access the View, and may also be called by a background controller stop.
                latestPlaybackToken = null
                delegate.cancel()
            }
        }
    }
    private val subscription = store.observe { value -> dispatch {
        if (!value.touch) cancelUi()
        engine.updateSettings(value)
    } }
    private var foregroundAdapter: ForegroundAdapter? = null

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) {
        "Haptics lifecycle and View calls must run on the main thread"
    }
    private fun dispatch(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!closed) { block(); schedule() }
        } else handler.post { if (!closed) { block(); schedule() } }
    }
    private fun schedule() {
        handler.removeCallbacks(tick)
        engine.nextDueMillis()?.let { handler.postAtTime(tick, it) }
    }

    /** Confirmed click callbacks only. This path cannot emit generation or bypass app/system gates. */
    fun uiTouch(view: View, kind: HapticKind): HapticDelivery? {
        checkMain()
        val windowType = (view.rootView.layoutParams as? android.view.WindowManager.LayoutParams)?.type
        val ownedOverlay = windowType == android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY ||
            windowType == android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        if (closed || (!engine.foreground && !ownedOverlay) || !store.read().touch || !view.isAttachedToWindow ||
            view.windowVisibility != View.VISIBLE) return null
        val port = ownedPort(view)
        return port.play(HapticRequest(kind, store.read().intensity)).also {
            if (it == HapticDelivery.PLAYED) activeUiPort = port
        }
    }

    private fun cancelUi() { activeUiPort?.cancel(); activeUiPort = null }

    /** Attach once per host instance; duplicate screens must not share a Session. */
    fun attach(view: View, conversationId: String, resumed: Boolean = false): Session {
        checkMain()
        check(!closed)
        return Session(view, conversationId, resumed)
    }

    inner class Session internal constructor(view: View, conversationId: String, resumed: Boolean) : AutoCloseable {
        @Volatile private var disposed = false
        private val port = ownedPort(view) { !disposed }
        private val owner = engine.attach(conversationId, port, resumed)
        fun lifecycle(resumed: Boolean, visibleOutput: Boolean, enabled: Boolean = true) {
            checkMain()
            if (!disposed && !closed) {
                engine.lifecycle(owner, resumed, visibleOutput, enabled)
                schedule()
            }
        }
        fun touch(kind: HapticKind = HapticKind.CLICK): HapticDelivery? {
            checkMain()
            return if (disposed || closed) null else engine.touch(owner, kind)
        }
        fun preview(intensity: HapticIntensity): HapticDelivery? {
            checkMain()
            return if (disposed || closed) null else engine.preview(owner, intensity)
        }
        fun agentAction(action: HapticAgentAction): HapticDelivery? {
            checkMain()
            return if (disposed || closed) null else engine.agentAction(owner, action)
        }
        fun selectionStart() { checkMain(); if (!disposed && !closed) engine.selectionStart(owner) }
        /** UI reveal clock only; network chunks must use backgroundOutput instead. */
        fun visibleAdvance() {
            checkMain()
            if (disposed || closed) { HapticTrace.mark(HC.SESSION_CLOSED); return }
            val result = engine.visibleAdvance(owner) { reason -> HapticTrace.mark(when (reason) {
                HapticEngine.TickSkip.NO_OWNER -> HC.NO_OWNER
                HapticEngine.TickSkip.NOT_VISIBLE -> HC.NOT_VISIBLE
                HapticEngine.TickSkip.NOT_ALLOWED -> HC.NOT_ALLOWED
                HapticEngine.TickSkip.THROTTLED -> HC.THROTTLED
                HapticEngine.TickSkip.NOT_PACED -> HC.BACKGROUND_NOT_PACED
                HapticEngine.TickSkip.FOREGROUND -> HC.BACKGROUND_FOREGROUND
            }) } ?: return
            HapticTrace.mark(when (result) {
                HapticDelivery.PLAYED -> HC.VISIBLE_HAPTIC_SUBMITTED
                HapticDelivery.SYSTEM_DISABLED -> HC.MOTOR_SYSTEM_DISABLED
                HapticDelivery.UNAVAILABLE -> HC.MOTOR_UNAVAILABLE
                HapticDelivery.PERMISSION_DENIED -> HC.MOTOR_PERMISSION_DENIED
                HapticDelivery.FAILED -> HC.MOTOR_FAILED
            })
        }
        fun pacedOutput(enabled: Boolean) = dispatch { if (!disposed) engine.pacedOutput(owner, enabled) }
        fun pacedAdvance(reasoning: Boolean) = dispatch {
            if (disposed) HapticTrace.mark(HC.SESSION_CLOSED)
            else engine.pacedAdvance(owner, reasoning) { reason -> HapticTrace.mark(when (reason) {
                HapticEngine.TickSkip.NO_OWNER -> HC.NO_OWNER
                HapticEngine.TickSkip.NOT_VISIBLE -> HC.NOT_VISIBLE
                HapticEngine.TickSkip.NOT_ALLOWED -> HC.NOT_ALLOWED
                HapticEngine.TickSkip.THROTTLED -> HC.THROTTLED
                HapticEngine.TickSkip.NOT_PACED -> HC.BACKGROUND_NOT_PACED
                HapticEngine.TickSkip.FOREGROUND -> HC.BACKGROUND_FOREGROUND
            }) }
        }
        fun backgroundOutput(graphemes: Int, reasoning: Boolean = false) = dispatch {
            if (!disposed) engine.backgroundOutput(owner, graphemes, reasoning)
        }
        internal fun backgroundOutput(reasoning: Boolean = false, graphemes: () -> Int) = dispatch {
            if (!disposed) engine.backgroundOutput(owner, reasoning, graphemes)
        }
        fun toolAppeared(id: String) = dispatch {
            if (!disposed) {
                HapticTrace.mark(HC.TOOL_CARD_ARRIVAL)
                engine.backgroundToolAppeared(owner, id)
            }
        }
        fun toolCardDrawn(id: String) = dispatch {
            if (disposed) return@dispatch
            val result = engine.toolCardDrawn(owner, id)
            when (result) {
                HapticDelivery.PLAYED -> HapticTrace.mark(HC.TOOL_CARD_MOTOR)
                null -> HapticTrace.mark(HC.TOOL_CARD_MOTOR_SKIPPED)
                else -> HapticTrace.mark(HC.TOOL_CARD_MOTOR_REJECTED, result.ordinal)
            }
        }
        fun reasoningCompleted(id: String) = dispatch {
            if (!disposed) {
                HapticTrace.mark(HC.REASONING_COMPLETE_HAPTIC)
                engine.reasoningCompleted(owner, id)
            }
        }
        override fun close() {
            synchronized(playbackLock) {
                if (disposed) return
                disposed = true
                try { port.cancel() } catch (_: Exception) { /* Revocation still wins. */ }
            }
            // Logical cancellation above is synchronous even if an already queued drain runs
            // before this main-thread removal. Its port can no longer play.
            dispatch { engine.detach(owner) }
        }
    }

    /** Installs primary-display visibility tracking; uninstalled runtimes retain foreground=true. */
    fun installForeground(application: Application) {
        checkMain()
        check(!closed)
        if (foregroundAdapter != null) return
        foregroundAdapter = ForegroundAdapter(application).also { it.install() }
    }

    private inner class ForegroundAdapter(private val app: Application) : Application.ActivityLifecycleCallbacks {
        private val visible = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
        fun install() {
            engine.setForeground(false)
            app.registerActivityLifecycleCallbacks(this)
        }
        fun uninstall() { app.unregisterActivityLifecycleCallbacks(this); visible.clear() }
        private fun publish() {
            if (visible.isEmpty()) cancelUi()
            engine.setForeground(visible.isNotEmpty())
            schedule()
        }
        override fun onActivityStarted(activity: Activity) {
            @Suppress("DEPRECATION")
            val id = if (Build.VERSION.SDK_INT >= 30) activity.display?.displayId
                else activity.windowManager.defaultDisplay.displayId
            if (id == null || id == Display.DEFAULT_DISPLAY) visible.add(activity)
            publish()
        }
        override fun onActivityStopped(activity: Activity) { visible.remove(activity); publish() }
        override fun onActivityDestroyed(activity: Activity) { visible.remove(activity); publish() }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    override fun close() {
        checkMain()
        if (closed) return
        closed = true
        subscription.close()
        cancelUi()
        foregroundAdapter?.uninstall()
        handler.removeCallbacksAndMessages(null)
        engine.close()
    }
}
