package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder

/** Keep warm visits without collecting their child state into the Activity Bundle. */
@Composable
internal fun InMemoryChatVisitState(content: @Composable (SaveableStateHolder) -> Unit) {
    val activityRegistry = LocalSaveableStateRegistry.current
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        val holder = rememberSaveableStateHolder()
        // Unrelated screens continue to use the platform registry. The holder owns only chat visits.
        CompositionLocalProvider(LocalSaveableStateRegistry provides activityRegistry) { content(holder) }
    }
}
