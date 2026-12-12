package app.daiyu.android.diagnostics

import android.util.Log
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** No draft text, paths or attachment identifiers. Run the frame observer only during a draft preview. */
internal object DraftAttachmentImeTrace {
    private const val TAG = "DaiyuAttachmentIme"

    private fun state(view: View): String {
        val ime = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())
        val editor = view.rootView.findFocus()?.onCheckIsTextEditor() == true
        return "windowFocus=${view.hasWindowFocus()} ime=$ime editor=$editor"
    }

    private fun bounds(view: View): String {
        if (!view.isLaidOut) return "unlaid"
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        return "${origin[0]},${origin[1]},${view.width},${view.height}"
    }

    fun record(event: String, view: View) = Log.d(TAG, "$event ${state(view)}")

    fun observePreview(host: View, dialog: View, kind: String): () -> Unit {
        record("preview_open kind=$kind host", host)
        var previous: String? = null
        var samples = 0
        val tree = host.viewTreeObserver
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            if (samples < 12) {
                val next = "host[${state(host)} frame=${bounds(host.rootView)}] " +
                    "dialog[${state(dialog)} frame=${bounds(dialog.rootView)} content=${bounds(dialog)}]"
                if (next != previous) {
                    previous = next
                    samples++
                    Log.d(TAG, "preview_frame kind=$kind $next")
                }
            }
            true
        }
        tree.addOnPreDrawListener(listener)
        return {
            val activeTree = if (tree.isAlive) tree else host.viewTreeObserver
            if (activeTree.isAlive) activeTree.removeOnPreDrawListener(listener)
            record("preview_close kind=$kind host", host)
            Unit
        }
    }
}
