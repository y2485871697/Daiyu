package app.daiyu.android.ui.navigation

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PageBackMotionTest {
    @Test fun registeringAnEmptyHomeStackDoesNotRestartTheRouteButRealChildrenDo() {
        val stack = PageBackStackRegistry()
        val home = PageBackStackRegistry.Entry(null)
        val child = PageBackStackRegistry.Entry(home)
        val observer = SnapshotStateObserver { it() }
        var changes = 0
        val changed: (Any) -> Unit = { changes++ }
        fun observe(route: Any, target: Any) = observer.observeReads(stack, changed) {
            val entry = stack.current
            assertEquals(route, stack.routeKey("settings", entry))
            assertEquals(target, stack.targetKey("settings", "chat", entry))
        }
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            observe("settings", "chat")
            stack.entries.add(home)
            Snapshot.sendApplyNotifications()
            assertEquals(0, changes)
            home.path = listOf("access")
            home.child = true
            Snapshot.sendApplyNotifications()
            assertEquals(1, changes)
            val access = PageBackRouteKey("settings", home.path)
            observe(access, "settings")
            child.parentPath = home.path
            child.target = home.path
            child.path = home.path + "detail"
            child.child = true
            stack.entries.add(child)
            Snapshot.sendApplyNotifications()
            assertEquals(2, changes)
            observe(PageBackRouteKey("settings", child.path), access)
            // Same winner, new return target: must still update the gesture.
            child.target = emptyList()
            Snapshot.sendApplyNotifications()
            assertEquals(3, changes)
            observe(PageBackRouteKey("settings", child.path), "settings")
            stack.entries.remove(home)
            Snapshot.sendApplyNotifications()
            assertEquals(4, changes)
            observe("settings", "chat")
            stack.entries.remove(child)
            Snapshot.sendApplyNotifications()
            assertEquals(4, changes)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test fun liveReturnRasterTracksQuarterParallaxToHalfAPixelInBothDirections() {
        for (width in listOf(321f, 720f, 1081f, 1440f)) {
            var previous = Float.POSITIVE_INFINITY
            for (step in 0..2048) {
                val offset = width * 0.25f * (1f - step / 2048f)
                val pixels = liveReturnPixels(offset)
                assertEquals(pixels.toInt().toFloat(), pixels, 0f)
                assertEquals(offset, pixels, .5f)
                assertEquals(-pixels, liveReturnPixels(-offset), 0f)
                assertTrue(pixels <= previous)
                previous = pixels
            }
            assertEquals(0f, previous, 0f)
        }
    }

    @Test fun dragPublishesOnlyTheVisiblePositionAfterClaimAndChecksPreviewOncePerOwner() = runTest {
        var previews = 0
        val state = PageBackGestureState(false, true, 1f, backgroundScope, Any(),
            beginPreview = { ++previews; true }) { _, _, _, _, _, _ -> }
        val owner = Any()
        state.update(owner, 0f, false)
        assertEquals(0, previews)
        for (value in listOf(.1f, .5f, .2f, 0f, .7f, 1f)) {
            state.update(owner, value, false)
            assertEquals(1, previews)
            assertEquals(value.coerceAtMost(.999f), state.progress, 0f)
            assertEquals(state.progress, state.visualProgress, 0f)
            assertEquals(value > 0f, state.gestureVisualActive)
        }
        state.update(Any(), .35f, false, direction = -1f)
        assertEquals(2, previews)
        assertEquals(-1f, state.direction, 0f)
        assertEquals(.35f, state.visualProgress, 0f)
        state.blockPreview()
        assertEquals(0f, state.visualProgress, 0f)
        assertEquals(0f, state.progress, 0f)
        assertFalse(state.gestureVisualActive)
    }

    @Test fun preservesStationaryRelease() = assertEquals(0f, pageBackInitialVelocity(.6f, 0f), .000001f)
    @Test fun preservesMeasuredForwardVelocity() = assertEquals(2f, pageBackInitialVelocity(.6f, 2f), .000001f)
    @Test fun preservesReverseVelocity() = assertEquals(-.8f, pageBackInitialVelocity(.6f, -.8f), .000001f)
    @Test fun capsFastFlingAtCriticalDampingBoundary() = assertEquals(3.0207615f, pageBackInitialVelocity(.75f, 30f), .000001f)
    @Test fun remainingDistanceDefinesVelocityCap() = assertEquals(.12083046f, pageBackInitialVelocity(.99f, 2f), .000001f)
    @Test fun finishedTransitionCannotOvershoot() = assertEquals(0f, pageBackInitialVelocity(1f, 2f), .000001f)

    @Test fun preparedMotionRegistersClockBeforeDestinationAndFirstElapsedFrameAdvances() = runTest {
        val clock = BroadcastFrameClock()
        val motion = PageBackCompletionMotion(CoroutineScope(backgroundScope.coroutineContext + clock), .7f, 2f)
        val animation = motion.animation
        assertTrue("commit registers a frame without destination composition", clock.hasAwaiters)
        assertEquals(.7f, animation.value, .000001f)
        clock.sendFrame(1_000_000_000L)
        runCurrent()
        assertEquals("the one clock origin preserves release position", .7f, animation.value, .000001f)

        // Destination adoption is only a join, never a new animateTo / t=0 callback.
        var completed = false
        val destination = backgroundScope.launch { motion.awaitCompletion(); completed = true }
        runCurrent()
        assertSame(animation, motion.animation)
        assertFalse(completed)
        clock.sendFrame(1_016_000_000L)
        runCurrent()
        assertTrue("first positive time must preserve momentum", animation.value - .7f > .3f * .08f)
        clock.sendFrame(3_000_000_000L)
        runCurrent()
        assertEquals(1f, animation.value, .000001f)
        assertTrue(completed)
        destination.cancel()
    }

    @Test fun stationaryAndReverseReleasesUseTheSameClockWithoutInventingForwardVelocity() = runTest {
        for (velocity in listOf(0f, -.8f)) {
            val clock = BroadcastFrameClock()
            val motion = PageBackCompletionMotion(CoroutineScope(backgroundScope.coroutineContext + clock), .6f, velocity)
            clock.sendFrame(1_000_000_000L)
            runCurrent()
            assertEquals(.6f, motion.animation.value, .000001f)
            assertEquals(velocity, motion.animation.velocity, .000001f)
            clock.sendFrame(1_016_000_000L)
            runCurrent()
            if (velocity < 0f) assertTrue(motion.animation.value < .6f)
            else assertTrue(motion.animation.value > .6f)
            motion.cancel()
            runCurrent()
        }
    }

    @Test fun abandonedMotionCannotAdvanceOrAffectTheNextRequest() = runTest {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(backgroundScope.coroutineContext + clock)
        val abandoned = PageBackCompletionMotion(scope, .7f, 2f)
        abandoned.cancel()
        runCurrent()
        val next = PageBackCompletionMotion(scope, .55f, 1f)
        clock.sendFrame(1_000_000_000L)
        runCurrent()
        clock.sendFrame(1_016_000_000L)
        runCurrent()
        assertEquals(.7f, abandoned.animation.value, .000001f)
        assertTrue(next.animation.value > .55f)
        next.cancel()
        runCurrent()
    }

    @Test fun removedDestinationCancelsOnlyItsOwnCompletion() = runTest {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(backgroundScope.coroutineContext + clock)
        val outgoing = PageBackCompletionMotion(scope, .6f, 1f)
        clock.sendFrame(1_000_000_000L)
        runCurrent()
        outgoing.cancel()
        runCurrent()
        val next = PageBackCompletionMotion(scope, .8f, 1f)
        clock.sendFrame(1_016_000_000L)
        runCurrent()
        outgoing.cancel() // stale owner cleanup must not cancel the newer request
        clock.sendFrame(1_032_000_000L)
        runCurrent()
        assertEquals(.6f, outgoing.animation.value, .000001f)
        assertTrue(next.animation.value > .8f)
        next.cancel()
    }
}
