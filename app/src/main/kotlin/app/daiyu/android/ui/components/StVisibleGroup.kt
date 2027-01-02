package app.daiyu.android.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** Composition alone includes prefetched rows. Only a visible label (or its open sheet)
 * may drive ST group requests, and never while the activity or retained page is paused. */
@Composable
internal fun StVisibleGroup(list: LazyListState, itemKey: String, binding: Any, sheetOpen: Boolean = false,
    follow: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, list, itemKey, binding, sheetOpen) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { sheetOpen || list.layoutInfo.visibleItemsInfo.any { it.key == itemKey } }
                .collectLatest { visible ->
                    if (visible) {
                        delay(150) // Skip headers passing through during a fling.
                        follow()
                    }
                }
        }
    }
}
