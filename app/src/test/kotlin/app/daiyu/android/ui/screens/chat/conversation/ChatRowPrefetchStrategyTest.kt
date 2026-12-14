@file:Suppress("DEPRECATION")

package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalFoundationApi::class)
class ChatRowPrefetchStrategyTest {
    @Test fun onlyTheVisitedTailGetsAGraceWindowAcrossThePreviousQuestion() {
        assertEquals(ReplyPinWindow.VISIBLE, replyPinWindow(true, 5, 5))
        assertEquals(ReplyPinWindow.NEAR, replyPinWindow(false, 4, 5))
        assertEquals(ReplyPinWindow.NEAR, replyPinWindow(false, 3, 5))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, 2, 5))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, -1, 0))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, 5, 5))
    }

    private inline fun <reified T> stub(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
        T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            invoke(method.name, args.orEmpty())
        })

    private fun item(index: Int, offset: Int) = stub<LazyListItemInfo> { name, _ ->
        when (name) {
            "getIndex" -> index
            "getOffset" -> offset
            "getSize" -> 100
            else -> error(name)
        }
    }

    private fun layout(first: Int, total: Int = 8) = stub<LazyListLayoutInfo> { name, _ ->
        when (name) {
            "getVisibleItemsInfo" -> listOf(item(first, -20), item(first + 1, 80))
            "getTotalItemsCount" -> total
            "getViewportStartOffset", "getMainAxisItemSpacing" -> 0
            "getViewportEndOffset" -> 150
            else -> error(name)
        }
    }

    private inner class Probe {
        val scheduled = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        private val scope = stub<LazyListPrefetchScope> { name, args ->
            check(name == "schedulePrefetch") { name }
            val index = args.first() as Int
            scheduled += index
            stub<LazyLayoutPrefetchState.PrefetchHandle> { method, _ ->
                when (method) {
                    "cancel" -> cancelled.add(index)
                    "markAsUrgent" -> Unit
                    else -> error(method)
                }
                null
            }
        }
        val strategy = ChatRowPrefetchStrategy()
        fun scroll(delta: Float, layout: LazyListLayoutInfo) = with(strategy) { scope.onScroll(delta, layout) }
        fun changed(layout: LazyListLayoutInfo) = with(strategy) { scope.onVisibleItemsUpdated(layout) }
    }

    @Test fun liveReplyCancelsPendingWorkAndKeepsBothScrollDirectionsFreeOfPrefetch() {
        val p = Probe()
        p.scroll(-10f, layout(3))
        p.strategy.setLiveReply(true)
        p.scroll(-10f, layout(3)); p.scroll(10f, layout(3)); p.changed(layout(2))
        assertEquals(listOf(5), p.scheduled)
        assertEquals(listOf(5), p.cancelled)
        p.strategy.setLiveReply(false)
        p.scroll(10f, layout(3))
        assertEquals(listOf(5, 2), p.scheduled)
    }

    @Test fun idlePrefetchRetainsOneAdjacentRequestAndCancelsWhenItIsNoLongerAdjacent() {
        val p = Probe()
        p.scroll(-10f, layout(3)); p.scroll(-10f, layout(3))
        p.scroll(10f, layout(3))
        p.changed(layout(0)); p.scroll(10f, layout(0))
        assertEquals(listOf(5, 2), p.scheduled)
        assertEquals(listOf(5, 2), p.cancelled)
    }
}
