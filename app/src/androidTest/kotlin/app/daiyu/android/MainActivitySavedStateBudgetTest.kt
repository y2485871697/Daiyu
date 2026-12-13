package app.daiyu.android

import android.os.Bundle
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.ComposeView

@Suppress("DEPRECATION") // Bundle.get reads the heterogeneous Compose provider output.
class MainActivitySavedStateBudgetTest : WiredActivityTestCase() {
    fun testOversizedComposeStateIsTrimmedWithoutTrimmingSmallOrNonComposeState() {
        checkSave(largeText = "x".repeat(783_500), expectLarge = false)
    }

    fun testOrdinaryComposeStateIsKept() {
        checkSave(largeText = "ordinary optional UI state", expectLarge = true)
    }

    private fun checkSave(largeText: String, expectLarge: Boolean) {
        val smallText = "budget-regression-small-state"
        val providerKey = "budget-regression-other-provider"
        lateinit var view: ComposeView
        mainThread {
            activity.savedStateRegistry.registerSavedStateProvider(providerKey) {
                Bundle().apply { putString("receipt", "keep-non-compose") }
            }
            view = ComposeView(activity).apply {
                id = View.generateViewId()
                setContent {
                    rememberSaveable { largeText }
                    rememberSaveable { smallText }
                }
            }
            activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
        }
        try {
            mainThread {
                val state = Bundle()
                instrumentation.callActivityOnSaveInstanceState(activity, state)
                val lifecycle = checkNotNull(state.getBundle("androidx.lifecycle.BundlableSavedStateRegistry.key"))
                assertEquals("keep-non-compose", lifecycle.getBundle(providerKey)?.getString("receipt"))
                assertTrue(state.containsKey("browser-save-next"))
                val compose = checkNotNull(lifecycle.getBundle("SaveableStateRegistry:${view.id}"))
                val values = compose.keySet().flatMap { (compose[it] as? List<*>).orEmpty() }
                assertTrue(values.contains(smallText))
                assertEquals(expectLarge, values.contains(largeText))
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(state)
                    assertTrue("outgoing Activity state is ${parcel.dataSize()} bytes", parcel.dataSize() < 256 * 1024)
                } finally { parcel.recycle() }
            }
        } finally {
            mainThread {
                (view.parent as? ViewGroup)?.removeView(view)
                activity.savedStateRegistry.unregisterSavedStateProvider(providerKey)
            }
        }
    }
}
