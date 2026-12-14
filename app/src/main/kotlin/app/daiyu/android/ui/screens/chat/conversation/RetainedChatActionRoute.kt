package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy

/** Only a chat visit can mint entry callbacks. Covered routes share no entry authority,
 * but the compression dialog still needs its distinct message-action appearance. */
internal data class RetainedChatActionRoute(val entryEpoch: Long?, val behindCompressionDialog: Boolean)

internal fun retainedChatActionRoute(page: () -> String, epoch: () -> Long) =
    derivedStateOf(structuralEqualityPolicy()) {
        val current = page()
        RetainedChatActionRoute(if (current == "chat") epoch() else null, current == "context-management")
    }
