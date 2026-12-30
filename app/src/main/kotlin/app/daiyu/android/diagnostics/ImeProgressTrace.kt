package app.daiyu.android.diagnostics

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.annotation.RequiresApi

/** A zero-sized sibling, not a replacement for the platform/Compose listeners on the content path.
 * The platform callback value is not a measurement of the IME surface. No input is inspected. */
internal class ImeProgressTrace {
    private var probe: View? = null

    fun observe(window: android.view.Window, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < 30) return
        val previous = probe
        if (!enabled) {
            if (previous != null) {
                previous.setWindowInsetsAnimationCallback(null)
                (previous.parent as? ViewGroup)?.removeView(previous)
                probe = null
            }
            return
        }
        if (previous?.parent != null) return
        val content = window.findViewById<ViewGroup>(android.R.id.content) ?: return
        val child = View(content.context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            setWillNotDraw(true)
            setWindowInsetsAnimationCallback(Progress())
        }
        content.addView(child, 0, 0)
        probe = child
        ChatGeometryTrace.sample("ime_platform_probe", "attached" to true)
    }

    @RequiresApi(30)
    private class Progress : WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
        private val mask = WindowInsets.Type.ime()
        private val pending = java.util.WeakHashMap<WindowInsetsAnimation, Run>()
        private class Run {
            val id = ChatGeometryTrace.newId()
            var count = 0
            var changes = 0
            var last = -1
            var low = -1
            var high = -1
            var intermediate = 0
        }

        override fun onPrepare(animation: WindowInsetsAnimation) {
            if (animation.typeMask and mask == 0) return
            val run = Run()
            pending[animation] = run
            ChatGeometryTrace.sample("ime_platform_prepare", "motion" to run.id,
                "duration_ms" to animation.durationMillis)
        }

        override fun onStart(animation: WindowInsetsAnimation, bounds: WindowInsetsAnimation.Bounds): WindowInsetsAnimation.Bounds {
            if (animation.typeMask and mask != 0) {
                val run = pending.getOrPut(animation) { Run() }
                run.low = bounds.lowerBound.bottom
                run.high = bounds.upperBound.bottom
                ChatGeometryTrace.sample("ime_platform_start", "motion" to run.id,
                    "lower_px" to run.low, "upper_px" to run.high)
            }
            return bounds
        }

        override fun onProgress(insets: WindowInsets, runningAnimations: MutableList<WindowInsetsAnimation>): WindowInsets {
            for (animation in runningAnimations) {
                if (animation.typeMask and mask == 0) continue
                val run = pending.getOrPut(animation) { Run() }
                val height = insets.getInsets(mask).bottom
                if (run.count > 0 && height != run.last) run.changes++
                if (height > run.low && height < run.high) run.intermediate++
                run.last = height
                run.count++
                ChatGeometryTrace.sample("ime_platform_progress", "motion" to run.id,
                    "ordinal" to run.count, "ime_inset_px" to height,
                    "fraction" to animation.fraction, "interpolated" to animation.interpolatedFraction)
            }
            return insets
        }

        override fun onEnd(animation: WindowInsetsAnimation) {
            if (animation.typeMask and mask == 0) return
            val run = pending.remove(animation) ?: return
            ChatGeometryTrace.sample("ime_platform_end", "motion" to run.id,
                "progress_count" to run.count, "height_changes" to run.changes,
                "intermediate_count" to run.intermediate, "last_px" to run.last)
        }
    }
}
