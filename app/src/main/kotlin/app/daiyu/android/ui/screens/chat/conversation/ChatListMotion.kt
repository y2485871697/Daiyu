package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState

/** Capabilities for one physical list. Followers cannot start animations, dispatch
 * raw deltas, interrupt gestures or schedule a request at the next measurement. */
internal interface FollowTrack {
    val layoutInfo: LazyListLayoutInfo
    val canScrollForward: Boolean
    suspend fun scrollToItem(index: Int, offset: Int = 0)
    suspend fun scrollBy(delta: Float): Float
}

internal fun interface MessageStepTrack {
    suspend fun animateScrollToItem(index: Int)
}

internal interface PlacementTrack : FollowTrack, MessageStepTrack {
    val isScrollInProgress: Boolean
}

internal interface CorrectionTrack {
    val layoutInfo: LazyListLayoutInfo
    val firstVisibleItemIndex: Int
    val canScrollForward: Boolean
    fun dispatchRawDelta(delta: Float): Float
}

/** Single outer-list actuator. No owner choice, intent, frame clock, queue or job.
 * In particular request, synchronous correction, seek and animation are NOT interchangeable. */
@OptIn(ExperimentalFoundationApi::class)
internal class ChatListMotion(private val list: LazyListState) : PlacementTrack, CorrectionTrack {
    override val firstVisibleItemIndex get() = list.firstVisibleItemIndex
    override val layoutInfo get() = list.layoutInfo
    override val canScrollForward get() = list.canScrollForward
    override val isScrollInProgress get() = list.isScrollInProgress
    override suspend fun scrollToItem(index: Int, offset: Int) = list.scrollToItem(index, offset)
    override suspend fun scrollBy(delta: Float) = list.scrollBy(delta)
    override suspend fun animateScrollToItem(index: Int) = list.animateScrollToItem(index)
    suspend fun stopScroll(priority: MutatePriority) = list.stopScroll(priority)
    override fun dispatchRawDelta(delta: Float) = list.dispatchRawDelta(delta)
    fun requestScrollToItem(index: Int, offset: Int = 0) = list.requestScrollToItem(index, offset)
}
