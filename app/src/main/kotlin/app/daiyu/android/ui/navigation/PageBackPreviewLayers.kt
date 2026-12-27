package app.daiyu.android.ui.navigation

import androidx.compose.runtime.getValue
import app.daiyu.android.diagnostics.JankDiagnostics
import app.daiyu.android.diagnostics.BackPerformance
import app.daiyu.android.diagnostics.BackPerformanceRecorder
import app.daiyu.android.diagnostics.captureBackPerformanceToken
import app.daiyu.android.diagnostics.synchronousTrace
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Historical previews own pixels captured at navigation freeze, never speculative warm copies. */
internal class PageBackPreviewLayers(private val context: GraphicsContext, private val scope: CoroutineScope,
    private val contextChangeReason: Int = 0,
    private val snapshot: suspend (Frame) -> ImageBitmap = { frame -> frame.layer.toImageBitmap() }) {
    internal class GestureRedraw(val generation: Long, val recorded: () -> Unit)

    // A draw-only bridge for the still-visible parent. It is not a historical snapshot.
    internal class ChildRead(val job: Job, val generation: Long, val size: IntSize,
        val previewEpoch: Long, val captureEpoch: Long)

    internal class Frame(val key: Any, createLayer: () -> GraphicsLayer, var sourceKey: Any = key, var contentKey: Any = key) {
        // A returning visit can draw inherited pixels without recording a new layer yet.
        private val recordingLayer = lazy(LazyThreadSafetyMode.NONE) {
            check(!releaseRequested)
            createLayer()
        }
        val layer: GraphicsLayer get() = recordingLayer.value
        val hasRecordingLayer get() = recordingLayer.isInitialized()
        val layerReleased get() = hasRecordingLayer && layer.isReleased
        var size = IntSize.Zero
        var generation = 0L
        var captureEpoch = 0L
        var readyGeneration = -1L
        var readySize = IntSize.Zero
        var childChangeCaptured: Boolean? = null
        var holdingForChild by mutableStateOf(false)
        var backTargetKey: Any? = null
        var returnDirection = 1f
        var animateReturn = false
        var frozen = false
        var navigationFrozen = false
        var releaseRequested = false
        val canDrawPreview: Boolean get() = image?.let { it.width == size.width && it.height == size.height } == true
        var ready: ImageBitmap? = null
        var inheritedImage: ImageBitmap? = null
        var image by mutableStateOf<ImageBitmap?>(null)
        // Read in draw, not composition. A takeover must invalidate even if the
        // cancelled owner's bitmap was still pending (image was already null).
        var gestureRedraw by mutableStateOf<GestureRedraw?>(null)
        val imageForGesture get() = if (gestureRedraw == null) image else null
        var capture: Job? = null
        var pendingChildRead by mutableStateOf<ChildRead?>(null)
        // Each launched job is registered at most once. Only suspended reads need storage.
        val captures = ArrayList<Job>()

        fun recorded(size: IntSize) {
            this.size = size
            generation++
            // A live recording supersedes both inherited pixels and a cancelled gesture's
            // last copy. Keep the generation for diagnostics; frozen owners are independent.
            if (!frozen && ready != null) ready = null
            inheritedImage = null
            gestureRedraw?.let { if (generation == it.generation + 1L) it.recorded() }
        }
    }
    internal class Departure(val frame: Frame, val target: Any, val progress: Float,
        val predictive: Boolean, val direction: Float, val forward: Boolean = false,
        val velocity: Float = 0f, targetImage: ImageBitmap? = null,
        val motion: PageBackCompletionMotion? = null) {
        var targetImage: ImageBitmap? = targetImage
            private set
        // The host remembers the departure even after both owners have been detached.
        val needsPopCleanup get() = !forward && (targetImage != null || !frame.releaseRequested)
        fun detachTarget() { targetImage = null }
        var forwardSkipped by mutableStateOf(false)
        var returnSkipped by mutableStateOf(false)
        // Draw-time flags, not Compose state. Never rebind a late draw to the next swipe.
        private var recordedDraw = false
        private var recordedMidLayer = false
        fun recordReturnDraw() {
            if (recordedDraw || motion == null) return
            recordedDraw = true
            BackPerformance.mark(BackPerformanceRecorder.Event.RETURN_DRAW, motion.diagnosticToken)
        }
        fun recordIntermediateLayer(value: Float) {
            if (recordedMidLayer || motion == null || value <= progress || value >= 1f) return
            recordedMidLayer = true
            BackPerformance.mark(BackPerformanceRecorder.Event.RETURN_MID_LAYER, motion.diagnosticToken,
                (value * 1000).toInt())
        }
    }

    private val frames = LinkedHashMap<Any, Frame>()
    private var pending: Departure? = null
    private var closed = false
    private var active = false
    private var previewEpoch = 0L
    private var resumedSinceGesture = false
    var currentKey: Any? = null
        private set

    fun enter(key: Any, contentKey: Any = key, nextBackTarget: Any? = null): Departure? {
        val previous = frames[currentKey]?.takeIf { currentKey != key }
        val returning = pending?.let { it.target == key && it.frame === previous } == true || previous?.backTargetKey == key
        if (currentKey != key) frames[currentKey]?.let {
            // Neither uncovering the same root nor pushing a child of that root can
            // display the discarded overlay. A pop, a local stack or a route targeting
            // the drawer itself must still freeze the exact outgoing visit.
            val uncoveringRoot = nextBackTarget == null && key == it.sourceKey && contentKey == key
            val pushingFromRoot = it.sourceKey == nextBackTarget && key != nextBackTarget
            val discardedOverlay = !returning && pending == null && it.backTargetKey == null &&
                it.key != it.sourceKey && it.contentKey == it.sourceKey && (uncoveringRoot || pushingFromRoot) &&
                !it.holdingForChild && it.childChangeCaptured == null
            if (!discardedOverlay) JankDiagnostics.section("daiyu.back-preview=route-change") {
                if (returning) freeze(it) else freezeForNavigation(it)
            }
        }
        currentKey = key
        val departure = pending
        pending = null
        val accepted = departure?.takeIf { it.target == key && it.frame === previous }
        departure?.motion?.let { motion ->
            BackPerformance.mark(if (accepted == null) BackPerformanceRecorder.Event.MOTION_REJECTED
                else BackPerformanceRecorder.Event.MOTION_ACCEPTED, motion.diagnosticToken)
        }
        if (accepted == null) departure?.motion?.cancel()
        return accepted
            ?: previous?.takeIf { it.animateReturn && it.backTargetKey == key && it.size != IntSize.Zero }
                ?.let { Departure(it, key, 0f, predictive = false, direction = it.returnDirection, targetImage = frames[key]?.image) }
    }

    // A scope change under an open drawer drops the old root along with its pixels.
    // Record the real body in the new scope, never the drawer and never a second composition.
    fun rootBehindOverlay(key: Any): Frame? = (frames[key] ?: frame(key)).takeUnless { it.frozen }

    fun transition(key: Any, backTargetKey: Any?, animateEnter: Boolean, size: IntSize, contentKey: Any = key): Departure? {
        return synchronousTrace("daiyu.back.layers.transition") {
            val previous = frames[currentKey]?.takeIf { currentKey != key }
            val departure = enter(key, contentKey, nextBackTarget = backTargetKey)
            if (departure != null) return@synchronousTrace departure
            if (!animateEnter || previous == null || !previous.animateReturn ||
                previous.sourceKey != backTargetKey || previous.childChangeCaptured == false) return@synchronousTrace null
            // The root may have been drawn only behind the overlay, without its own route change.
            // Freeze it at this boundary; an already frozen predecessor stays untouched.
            if (previous.sourceKey != previous.key) {
                frames[previous.sourceKey]?.takeIf { !it.frozen && it.animateReturn && it.size == size && it.generation > 0L }
                    ?.let { freezeForNavigation(it) }
            }
            val source = frames[previous.sourceKey]?.takeIf {
                it.animateReturn && size != IntSize.Zero && it.size == size && it.canDrawPreview
            } ?: return@synchronousTrace null
            Departure(source, key, 0f, predictive = false, direction = previous.returnDirection, forward = true)
        }
    }

    // Only the very same current visit can show its recording during a suspended
    // child copy. A covered page, gesture, departed layer or failed read never
    // supplies these pixels to transition(), find() or the historical back stack.
    fun pendingChildLayer(frame: Frame, size: IntSize): GraphicsLayer? {
        val read = frame.pendingChildRead ?: return null
        if (!active || closed || pending != null || frames[currentKey] !== frame || frame.key != frame.sourceKey ||
            !frame.holdingForChild || frame.childChangeCaptured != true || !frame.navigationFrozen || !frame.frozen ||
            frame.capture !== read.job || !read.job.isActive || frame.generation != read.generation ||
            previewEpoch != read.previewEpoch || frame.captureEpoch != read.captureEpoch ||
            frame.size != size || read.size != size || frame.releaseRequested || !frame.hasRecordingLayer ||
            frame.layerReleased || frame.layer.size != size) return null
        return frame.layer
    }

    fun freezeCurrent(targetKey: Any? = null) {
        frames[currentKey]?.let {
            if (targetKey != null && it.backTargetKey == targetKey) {
                freeze(it)
            } else {
                it.childChangeCaptured = it.animateReturn && it.size != IntSize.Zero
                it.holdingForChild = it.childChangeCaptured == true
                JankDiagnostics.section("daiyu.back-preview=child-change") { freezeForNavigation(it) }
            }
        }
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (!value) {
            resumedSinceGesture = true
            pending?.motion?.cancel()
            pending = null
            frames.values.forEach { frame ->
                // A covered ancestor's final read was submitted before its content left.
                // Let that immutable read drain; only the live page expires.
                if (frame.key == currentKey || !frame.navigationFrozen) {
                    frame.captureEpoch++
                    frame.captures.toList().forEach { it.cancel() }
                }
            }
            // Ancestors cannot redraw while covered. Keep their immutable target pixels.
            frames[currentKey]?.let { frame ->
                frame.gestureRedraw = null
                frame.image = null
                frame.ready = null
                frame.inheritedImage = null
                frame.readyGeneration = -1L
                frame.holdingForChild = false
                frame.childChangeCaptured = null
                frame.frozen = false
                frame.navigationFrozen = false
            }
        }
    }

    private fun observeCaptures(sourceToken: BackPerformanceRecorder.Token?) {
        BackPerformance.safely {
            val count = frames.values.sumOf { frame -> frame.captures.count { !it.isCompleted } }
            if (count > 0) BackPerformance.mark(BackPerformanceRecorder.Event.OBSERVED_CAPTURE_IN_FLIGHT, sourceToken, count)
        }
    }

    // Fixed diagnostic codes; no route keys or pixels enter the performance record.
    fun missingTargetReason(key: Any?, size: IntSize): Int {
        if (key == null) return 1
        val target = frames[key] ?: return 2
        if (size == IntSize.Zero) return 3
        if (target.size != size) return 4
        if (target.captures.any { !it.isCompleted }) return 5
        return if (target.canDrawPreview) 0 else 6
    }

    fun beginGesture(frame: Frame, target: Frame?, missingTargetReason: Int = 0): Boolean {
        val token = captureBackPerformanceToken()
        if (resumedSinceGesture) {
            BackPerformance.mark(BackPerformanceRecorder.Event.PREVIEW_AFTER_RESUME, token)
            resumedSinceGesture = false
        }
        if (target == null) {
            observeCaptures(token)
            BackPerformance.mark(BackPerformanceRecorder.Event.PREVIEW_TARGET_MISSING, token, missingTargetReason)
            if (contextChangeReason != 0) {
                BackPerformance.mark(BackPerformanceRecorder.Event.PREVIEW_CONTEXT_CHANGED, token, contextChangeReason)
            }
            return false
        }
        if (target.readyGeneration >= 0 && target.readyGeneration < target.generation) {
            BackPerformance.mark(BackPerformanceRecorder.Event.PREVIEW_TARGET_STALE, token,
                (target.generation - target.readyGeneration).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        // Only this overload represents a newly claimed pointer/prediction. If the
        // cancel spring still owns the outgoing surface, a second gesture must not
        // borrow its pixels. Never thaw a departure, a retained parent or an
        // inherited visit which hasn't recorded its own content yet.
        if (active && !closed && frames[currentKey] === frame && frame.frozen &&
            pending == null && !frame.holdingForChild && frame.childChangeCaptured == null &&
            frame.generation > 0L && !frame.releaseRequested && !frame.layerReleased &&
            frame.size != IntSize.Zero && frame.size == target.size) {
            retakeAfterDraw(frame)
        }
        return beginGesture(frame)
    }

    private fun retakeAfterDraw(frame: Frame) {
        val epoch = ++frame.captureEpoch
        frame.captures.toList().forEach { it.cancel() }
        frame.frozen = false
        frame.navigationFrozen = false
        frame.image = null
        frame.ready = null
        frame.readyGeneration = -1L
        frame.readySize = IntSize.Zero
        val size = frame.size
        frame.gestureRedraw = GestureRedraw(frame.generation) {
            // Never start a GPU read inside the recording pass. A synchronous pop
            // after that pass can take the same recording first via freeze().
            scope.launch {
                if (active && !closed && frames[currentKey] === frame && !frame.releaseRequested &&
                    frame.captureEpoch == epoch && frame.gestureRedraw != null && frame.size == size) {
                    freeze(frame)
                }
            }
        }
    }

    fun beginGesture(frame: Frame): Boolean {
        val token = captureBackPerformanceToken()
        observeCaptures(token)
        val canBegin = active && !closed && frames[frame.key] === frame && frame.size != IntSize.Zero &&
            (frame.generation > 0L || frame.inheritedImage != null) && !frame.releaseRequested && !frame.layerReleased
        if (frame.readyGeneration >= 0 && frame.readyGeneration < frame.generation) {
            BackPerformance.mark(BackPerformanceRecorder.Event.PREVIEW_SOURCE_STALE, token,
                (frame.generation - frame.readyGeneration).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        freeze(frame)
        BackPerformance.mark(if (canBegin) BackPerformanceRecorder.Event.PREVIEW_READY
            else BackPerformanceRecorder.Event.PREVIEW_SOURCE_MISSING, token)
        // A fresh copy can still be draining. Until then the same live page remains visible.
        return canBegin
    }

    fun resume(frame: Frame) {
        if (frames[currentKey] !== frame || frame.holdingForChild || pending?.frame === frame) return
        frame.gestureRedraw = null
        if (!frame.frozen) return
        frame.frozen = false
        frame.navigationFrozen = false
        frame.image = null
    }

    private fun freeze(frame: Frame) {
        if (frame.frozen) return
        // Child graphics layers can change without advancing the outer recording generation.
        // Freeze the pixels visible now, never a warm bitmap from a previous tab or layout.
        freezeForNavigation(frame)
    }

    private fun freezeForNavigation(frame: Frame) {
        if (frame.navigationFrozen) return
        frame.gestureRedraw?.let { request ->
            // Release before the next draw cannot make stale content current.
            if (frame.generation == request.generation) return
            frame.gestureRedraw = null
        }
        frame.navigationFrozen = true
        frame.frozen = true
        // Descendant layers can move without recording the outer layer again. A warm bitmap
        // is not the final position; submit this copy before the outgoing content is disposed.
        val inherited = frame.inheritedImage?.takeIf {
            frame.generation == 0L && it.width == frame.size.width && it.height == frame.size.height
        }
        frame.image = inherited
        frame.ready = null
        frame.readyGeneration = -1L
        frame.readySize = IntSize.Zero
        frame.captures.toList().forEach { it.cancel() }
        if (inherited == null) capture(frame, captureBackPerformanceToken())
    }

    private fun capture(frame: Frame, sourceToken: BackPerformanceRecorder.Token?) {
        if (closed || !active || frame.releaseRequested || frame.size == IntSize.Zero || frame.layerReleased ||
            !frame.frozen || frame.generation == 0L ||
            frame.captures.any { !it.isCompleted && !it.isCancelled }) return
        // Submit the final read while the source is alive; cancelled reads drain separately.
        val epoch = previewEpoch
        val captureEpoch = frame.captureEpoch
        val generation = frame.generation
        val size = frame.size
        JankDiagnostics.section("daiyu.back-preview=freeze-start") {
            // The undispatched prefix can synchronously create a hardware bitmap.
            // Time the launch only, not suspended work or later completion callbacks.
            val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
            val startedNs = if (trace.active) System.nanoTime() else null
            val capture = synchronousTrace("daiyu.back.capture-launch", sourceToken) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val wall = BackPerformance.beginCapture(sourceToken)
                    var result = BackPerformanceRecorder.CaptureResult.FAILED
                    val traceCookie = System.identityHashCode(frame)
                    JankDiagnostics.beginPhase("daiyu.back-preview=freeze", traceCookie)
                    try {
                        // API26 must finish its submitted Surface copy before releasing the source layer.
                        val image = withContext(NonCancellable) { snapshot(frame) }
                        result = if (isActive) BackPerformanceRecorder.CaptureResult.DISCARDED
                            else BackPerformanceRecorder.CaptureResult.CANCELLED
                        val coveredFinalRead = frame.key != currentKey && frame.navigationFrozen
                        if (isActive && (active || coveredFinalRead) && !closed && !frame.releaseRequested &&
                            previewEpoch == epoch && frame.captureEpoch == captureEpoch &&
                            frame.frozen && frame.generation == generation &&
                            frames[frame.key] === frame && frame.size == size && image.width == size.width && image.height == size.height) {
                            frame.readyGeneration = generation
                            frame.readySize = size
                            frame.ready = image
                            frame.image = image
                            result = BackPerformanceRecorder.CaptureResult.STORED
                        }
                    } catch (cancelled: CancellationException) {
                        result = BackPerformanceRecorder.CaptureResult.CANCELLED
                        throw cancelled
                    } catch (failure: Exception) {
                        result = BackPerformanceRecorder.CaptureResult.FAILED
                        android.util.Log.w("DaiyuBackPreview", "freeze failed type=${failure.javaClass.simpleName}")
                    } finally {
                        JankDiagnostics.endPhase("daiyu.back-preview=freeze", traceCookie)
                        BackPerformance.completeCapture(wall, result)
                    }
                }
            }
            if (startedNs != null) trace.sample("back_preview_launch",
                "start_ns" to startedNs, "elapsed_ns" to (System.nanoTime() - startedNs),
                "complete_at_return" to capture.isCompleted)
            frame.capture = capture
            // Keep the latest job for toolbar handoff, but skip add + immediate
            // completion callback + remove for an already drained snapshot.
            if (!capture.isCompleted || frame.releaseRequested) {
                frame.captures.add(capture)
                if (frame.holdingForChild && capture.isActive) {
                    frame.pendingChildRead = ChildRead(capture, generation, size, epoch, captureEpoch)
                }
                capture.invokeOnCompletion {
                    // Also invalidate a pending draw when the read fails without publishing an image.
                    if (frame.pendingChildRead?.job === capture) frame.pendingChildRead = null
                    frame.captures.remove(capture)
                    if (frame.releaseRequested && frame.captures.isEmpty() && frame.hasRecordingLayer) context.releaseGraphicsLayer(frame.layer)
                }
            }
        }
    }

    fun frame(key: Any, sourceKey: Any = key, contentKey: Any = key): Frame {
        return synchronousTrace("daiyu.back.layers.frame") {
            val previous = frames.remove(key)
            Frame(key, { context.createGraphicsLayer() }, sourceKey, contentKey).also { frame ->
                if (previous != null && !previous.releaseRequested && previous.sourceKey == sourceKey && previous.contentKey == contentKey) {
                    // Recorded geometry is independent of whether this visit has frozen pixels.
                    frame.size = previous.size
                    (previous.image ?: previous.ready?.takeIf { previous.readySize == previous.size })?.takeIf {
                        it.width == previous.size.width && it.height == previous.size.height }?.let { image ->
                        // The returning visit may still be covered by its child's departure.
                        // Keep its prepared pixels, not the old layer or its recording generation.
                        frame.readySize = previous.size
                        frame.ready = image
                        frame.inheritedImage = previous.image?.takeIf { it === image }
                    }
                }
                previous?.let { release(it) }
                frames[key] = frame
            }
        }
    }

    private fun release(frame: Frame) {
        if (frame.releaseRequested) return
        frame.releaseRequested = true
        frame.gestureRedraw = null
        frame.image = null
        frame.ready = null
        frame.inheritedImage = null
        if (frame.captures.isEmpty()) {
            if (frame.hasRecordingLayer) context.releaseGraphicsLayer(frame.layer)
        }
        else frame.captures.toList().forEach { it.cancel() }
    }

    fun find(key: Any?, size: IntSize): Frame? = synchronousTrace("daiyu.back.layers.find") {
        frames[key]?.takeIf {
            size != IntSize.Zero && it.size == size && it.canDrawPreview
        }
    }

    fun prepare(frame: Frame, target: Any, progress: Float, predictive: Boolean, direction: Float, velocity: Float = 0f): Departure {
        return synchronousTrace("daiyu.back.prepare") {
            observeCaptures(captureBackPerformanceToken())
            freeze(frame)
            pending?.motion?.cancel()
            Departure(frame, target, progress, predictive, direction, velocity = velocity,
                targetImage = frames[target]?.image,
                motion = PageBackCompletionMotion(scope, progress, velocity)).also { pending = it }
        }
    }

    fun prepareToolbarReturn(frame: Frame, target: Any): Departure {
        pending?.motion?.cancel()
        return Departure(frame, target, 0f, predictive = false, direction = frame.returnDirection,
            targetImage = frames[target]?.image).also {
            pending = it
            freeze(frame)
        }
    }

    fun ownsToolbarReturn(departure: Departure): Boolean = active && !closed && pending === departure &&
        frames[currentKey] === departure.frame && !departure.frame.releaseRequested

    // Nested content can pop before its visual route publishes the departure.
    fun pendingReturnImage(frame: Frame): ImageBitmap? = frame.image?.takeIf {
        active && !closed && pending?.frame === frame && frames[currentKey] === frame && frame.canDrawPreview
    }

    suspend fun awaitToolbarReturn(departure: Departure) {
        departure.frame.capture?.join()
    }

    fun abandon(departure: Departure) {
        if (pending === departure) {
            BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_APPLIED, departure.motion?.diagnosticToken)
            departure.motion?.cancel()
            pending = null
            // The visible cancel settle still owns this image; resume unlocks it at rest.
        } else BackPerformance.mark(BackPerformanceRecorder.Event.ABANDON_NOT_PENDING, departure.motion?.diagnosticToken)
    }

    // A completed pop cannot show its outgoing visit again. Checked by identity:
    // a quick push of the same key must never release the replacement frame.
    fun finishPop(pop: Departure, current: Frame, target: Frame?, ancestors: Set<Any>) {
        if (closed || pop.forward || pop.target != current.key || frames[currentKey] !== current) return
        pop.detachTarget()
        val old = pop.frame
        if (frames[old.key] !== old || old === current || old === target || old.key in ancestors ||
            old.key == current.sourceKey || old === pending?.frame || pending?.target == old.key) return
        frames.remove(old.key)
        release(old)
    }

    val needsTrim get() = frames.size > 8

    fun trim(current: Frame, target: Frame?, departure: Departure?, ancestors: Set<Any>) {
        val iterator = frames.entries.iterator()
        while (needsTrim && iterator.hasNext()) {
            val frame = iterator.next().value
            if (frame.key in ancestors || frame === current || frame.key == current.sourceKey ||
                frame === target || frame === departure?.frame || frame.captures.any { it.isActive }) continue
            iterator.remove()
            release(frame)
        }
    }

    fun clearPreviews() {
        previewEpoch++
        pending?.motion?.cancel()
        pending = null
        frames.values.forEach {
            it.captures.toList().forEach { capture -> capture.cancel() }
            it.gestureRedraw = null
            it.image = null
            it.ready = null
            it.inheritedImage = null
            it.readyGeneration = -1L
            it.holdingForChild = false
            it.childChangeCaptured = null
            it.frozen = false
            it.navigationFrozen = false
        }
    }

    fun close() {
        closed = true
        active = false
        pending?.motion?.cancel()
        pending = null
        frames.values.forEach { release(it) }
        frames.clear()
    }
}
