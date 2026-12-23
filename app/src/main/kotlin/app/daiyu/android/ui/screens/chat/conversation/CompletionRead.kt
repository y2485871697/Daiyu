package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ConversationCompletionMarkers.Receipt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

internal data class CompletionReadOwner(
    val conversationId: ConversationId,
    val generation: Long,
    val revision: Long,
    val completed: Set<Pair<String, String>>,
)

/** Only the host that captured an exact receipt can identify the lifetime of
 * its observation. This instance changes with the receipt, editor or final
 * segment, not whenever the surrounding action bundle is rebuilt. It grants
 * no write by itself: the host still rechecks the current receipt and page. */
internal class CompletionReadAction(private val acknowledge: (Set<String>) -> Unit) : (Set<String>) -> Unit {
    override fun invoke(keys: Set<String>) = acknowledge(keys)
}

/** One receipt for the current terminal snapshot; text deltas do not re-enter SQLite. */
@Composable
internal fun rememberCompletionReceipt(owner: CompletionReadOwner?, read: suspend (ConversationId) -> Receipt?): MutableState<Receipt?> {
    val receipt = remember(owner) { mutableStateOf<Receipt?>(null) }
    val currentRead by rememberUpdatedState(read)
    LaunchedEffect(owner) {
        if (owner == null) return@LaunchedEffect
        val reader = currentRead
        receipt.value = try {
            withContext(Dispatchers.IO) { reader(owner.conversationId) }
                ?.takeIf { it.conversationId == owner.conversationId.value && (it.messageId to it.runId) in owner.completed }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    return receipt
}

/** Main-confined. Different read tokens never share a write, even for restored message IDs. */
internal class CompletionReadWrites {
    private val pending = mutableMapOf<Receipt, Deferred<Boolean>>()

    fun submit(scope: CoroutineScope, receipt: Receipt, write: () -> Boolean,
        onSuccess: () -> Unit, onFailure: (Exception) -> Unit): Deferred<Boolean> {
        pending[receipt]?.let { return it }
        val task = scope.async(start = CoroutineStart.LAZY) {
            try {
                val removed = withContext(Dispatchers.IO) { write() }
                if (removed) onSuccess()
                removed
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { onFailure(failure); false }
            finally { pending.remove(receipt) }
        }
        pending[receipt] = task
        if (!task.start()) pending.remove(receipt)
        return task
    }
}
