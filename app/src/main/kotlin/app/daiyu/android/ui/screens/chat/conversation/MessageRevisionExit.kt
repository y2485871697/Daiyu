package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** One visual exit for the original suffix; storage and request admission remain independent. */
internal class MessageRevisionExit(val key: String, val target: String, val original: List<ChatTurnUi>,
    val regeneration: Boolean) {
    val alpha = Animatable(1f)
    var finished by mutableStateOf(false)
        private set
    val suffix = original.dropWhile { !it.matchesKey(target) }.mapTo(hashSetOf()) { it.listKey }
    suspend fun finish(active: Boolean) {
        if (active) alpha.animateTo(0f, tween(180, easing = LinearEasing)) else alpha.snapTo(0f)
        finished = true
    }
}

@Composable
internal fun rememberMessageRevisionExit(turns: List<ChatTurnUi>, preview: ChatSubmissionPreview?,
    active: Boolean): MessageRevisionExit? {
    var retained by remember { mutableStateOf<MessageRevisionExit?>(null) }
    // Only read on a new revision whose target has already been replaced. Keep the
    // last committed list by reference; structural equality walks every tool detail.
    var previousTurns by remember { mutableStateOf(turns, referentialEqualityPolicy()) }
    val request = preview?.takeIf { it.replaceFromKey != null }
    val created = remember(request?.key) {
        request?.let {
            val target = checkNotNull(it.replaceFromKey)
            val original = turns.takeIf { rows -> rows.any { row -> row.matchesKey(target) } } ?: previousTurns
            original.takeIf { rows -> rows.any { row -> row.matchesKey(target) } }?.let { rows ->
                MessageRevisionExit(it.key, target, rows.toList(), regeneration = it.text == null)
            }
        }
    }
    SideEffect {
        if (created != null && retained !== created) retained = created
        if (request == null) {
            previousTurns = turns
            if (retained?.let { it.finished || turns.any { row -> row.matchesKey(it.target) } } == true)
                retained = null
        }
    }
    // Keep a regeneration receipt through the first composition without the preview so its
    // accepted reply can use the same landing, even if admission beat the fade.
    val exit = created ?: retained?.takeIf { old ->
        (old.regeneration || !old.finished) && turns.none { it.matchesKey(old.target) }
    }
    LaunchedEffect(exit, active) { if (exit != null && !exit.finished) exit.finish(active) }
    return exit?.takeUnless { it.finished && !it.regeneration }
}
