package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.dismissDesktopEducationTooltip
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.*
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.daiyu.android.ui.app.AgentAppTheme
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private class WorkflowTestScale : MotionDurationScale {
    var factor = 1f
    override val scaleFactor get() = factor
}

class WorkflowNodeMotionTest private constructor(private val scale: WorkflowTestScale) : WiredActivityTestCase(scale) {
    constructor() : this(WorkflowTestScale())
    override val requiresWindowDraw: Boolean = true
    private val first = WorkStepUi("motion-a", "first", "", WorkStepState.PENDING)
    private val second = WorkStepUi("motion-b", "second", "", WorkStepState.OK)
    private var rows by mutableStateOf(listOf(first))
    private lateinit var density: Density
    private var background = Color.Unspecified
    private var lineContrast = 0f
    private var success = Color.Unspecified
    private var error = Color.Unspecified
    private var flowRunning by mutableStateOf(true)
    private var reasoning by mutableStateOf(ReportedReasoning("motion-r", "thinking", 0L, 1L))
    private var mounted by mutableStateOf(true)
    private var motionEnabled by mutableStateOf(true)
    private var narrationText by mutableStateOf<String?>(null)
    private var narrationAfter by mutableStateOf(0)
    private var nextAdmitted by mutableStateOf(true)
    private val visibleAdvances = java.util.concurrent.atomic.AtomicInteger()

    private fun content(): List<MessageContentUi> = buildList {
        rows.forEachIndexed { index, step ->
            add(MessageContentUi.Tool(step))
            if (index == narrationAfter) narrationText?.let { add(MessageContentUi.Text("motion-narration", it)) }
        }
    }

    // Sample the real layout after apply, not a second copy of the gate algorithm.
    private var observedArrival: WorkflowItemLayout? = null
    private val arrivalEntry: @Composable (String, @Composable () -> Unit) -> Unit = { key, body ->
        if (key == "tool:motion-b") {
            val item = LocalWorkflowItemLayout.current
            androidx.compose.runtime.SideEffect { observedArrival = item }
        }
        body()
    }

    private fun logArrival(stage: String) {
        val preparing = ui.onAllNodesWithText("准备中", useUnmergedTree = true).fetchSemanticsNodes()
        val executing = ui.onAllNodesWithText("执行中", useUnmergedTree = true).fetchSemanticsNodes()
        val time = ui.mainClock.currentTime
        instrumentation.runOnMainSync {
            val layout = observedArrival
            val line = layout?.motion
            val appearance = layout?.appearance
            android.util.Log.i("DaiyuToolArrival", "$stage t=$time gate=${line?.preparingAtGate} " +
                "incoming=${line?.incoming?.fraction()} arrived=${appearance?.arrived} settled=${appearance?.settled} " +
                "alpha=${appearance?.progress?.value} allocated=${layout?.allocatedHeight} " +
                "prep=${preparing.size} run=${executing.size} bounds=${preparing.firstOrNull()?.boundsInRoot}")
        }
    }

    private fun show(thought: Boolean = false, incoming: State<Float>? = null, baseline: Boolean = true,
        entryBody: @Composable (String, @Composable () -> Unit) -> Unit = { _, body -> body() }) {
        val initial = if (thought) listOf(MessageContentUi.Reasoning(reasoning)) else content()
        val motions = WorkflowNodeMotions(if (baseline) initial else emptyList())
        val visualScope = WorkflowVisualScope(baseline)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            density = LocalDensity.current
            background = conversationColors().surface.copy(alpha = 1f)
            lineContrast = distance(conversationColors().line.compositeOver(background), background)
            success = conversationColors().success
            error = conversationColors().error
            Column(Modifier.safeDrawingPadding().then(if (incoming != null) Modifier.fillMaxHeight() else Modifier)) {
                Box(Modifier.width(300.dp).background(background).testTag("motion-raster")) {
                    CompositionLocalProvider(LocalWorkflowNodeMotions provides motions, LocalWorkflowNodeMotionEnabled provides motionEnabled,
                        LocalWorkflowVisualScope provides visualScope) {
                        if (mounted) {
                            if (thought) WorkflowLineScope(incoming?.let { WorkflowLineMotion(incoming = WorkflowLinePart(it, 1, 2)) }, 0.dp) {
                                ReasoningStepRow("motion", reasoning, allowLiveTiming = flowRunning,
                                    generationComplete = !flowRunning, stopped = !flowRunning,
                                    onVisibleAdvance = { visibleAdvances.incrementAndGet() })
                            } else if (incoming != null) WorkflowLineScope(WorkflowLineMotion(incoming = WorkflowLinePart(incoming, 1, 2)), 0.dp) {
                                WorkStepRow(rows.first(), flowRunning = flowRunning)
                            } else MessageContent(content(), null,
                                markdown = false, flowRunning = flowRunning, workflowTimeline = true,
                                entryBody = entryBody, entryVisible = { it != "tool:motion-b" || nextAdmitted })
                        }
                    }
                }
                Box(Modifier.width(1.dp).height(1.dp).testTag("motion-following"))
                if (incoming != null) {
                    Box(Modifier.weight(1f))
                    Box(Modifier.width(32.dp).height(32.dp).testTag("workflow-education-blank").pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    })
                }
            }
        } } }
        ui.waitForIdle()
        if (incoming != null && android.os.Build.VERSION.SDK_INT >= 36) {
            dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("workflow-education-blank"))
        }
    }

    private fun change(value: List<WorkStepUi>) {
        instrumentation.runOnMainSync { rows = value }
        repeat(2) { ui.mainClock.advanceTimeByFrame() }
        ui.waitForIdle()
    }

    private fun SemanticsNode.physicalBounds(): Rect {
        val coordinates = layoutInfo.coordinates
        val top = coordinates.positionInRoot()
        return Rect(top.x, top.y, top.x + coordinates.size.width, top.y + coordinates.size.height)
    }

    private fun pixel(p: PixelMap, x: Int, y: Int): Color =
        if (x in 0 until p.width && y in 0 until p.height) p[x, y] else background

    private fun pixels() = ui.onNodeWithTag("motion-raster").captureToImage().toPixelMap()
    private fun heldPixels(name: String, advance: Boolean = true): PixelMap {
        val image = captureScreenNode(ui.onNodeWithTag("motion-raster"), advanceAnimationClock = advance)
        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
        java.io.File(directory, "$name.png").outputStream().use {
            image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        return image.toPixelMap()
    }

    private fun distance(a: Color, b: Color) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))
    private fun green(p: PixelMap) = coverage(p, success)
    private fun coverage(p: PixelMap, color: Color, tag: String = "tool-step:motion-a"): Float {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
        val x = row.left - raster.left
        val y = row.top - raster.top + with(density) { 17.dp.toPx() }
        val size = with(density) { 10.dp.toPx() }
        var count = 0f
        for (j in ceil(y).toInt() until floor(y + size).toInt())
            for (i in ceil(x).toInt() until floor(x + size).toInt())
                count += (1f - distance(pixel(p, i, j), color) / distance(background, color)).coerceIn(0f, 1f)
        return count
    }

    private fun bodyInk(p: PixelMap, tag: String = "tool-step:motion-b"): Float {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
        val timeline = ui.onAllNodesWithTag("workflow-timeline-extent").fetchSemanticsNodes()
            .singleOrNull()?.physicalBounds()
        val clip = timeline?.intersect(raster) ?: raster
        val left = ceil(maxOf(row.left + with(density) { 18.dp.toPx() }, clip.left) - raster.left)
            .toInt().coerceAtLeast(0)
        val right = floor(minOf(row.right, clip.right) - raster.left).toInt().coerceAtMost(p.width)
        val top = ceil(maxOf(row.top, clip.top) - raster.top).toInt().coerceAtLeast(0)
        val bottom = floor(minOf(row.bottom, clip.bottom) - raster.top).toInt().coerceAtMost(p.height)
        var ink = 0f
        for (y in top until bottom) for (x in left until right) ink += distance(pixel(p, x, y), background)
        return ink
    }

    private fun operationY(p: PixelMap): Float {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag("tool-step:motion-b").fetchSemanticsNode().physicalBounds()
        val left = ceil(row.left - raster.left + with(density) { 18.dp.toPx() }).toInt()
        val right = floor(row.left - raster.left + with(density) { 36.dp.toPx() }).toInt()
        val top = ceil(row.top - raster.top).toInt()
        val bottom = floor(row.bottom - raster.top).toInt().coerceAtMost(p.height)
        var ink = 0f
        var weightedY = 0f
        for (y in top until bottom) for (x in left until right) {
            val amount = distance(pixel(p, x, y), background)
            ink += amount
            weightedY += amount * (y - top)
        }
        return if (ink > .03f) weightedY / ink else 0f
    }

    private fun operationPixels(p: PixelMap, tag: String = "tool-step:motion-b"): List<Color> {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
        val left = ceil(row.left - raster.left + with(density) { 18.dp.toPx() }).toInt()
        val right = floor(row.left - raster.left + with(density) { 36.dp.toPx() }).toInt()
        val top = ceil(row.top - raster.top).toInt()
        val bottom = floor(row.bottom - raster.top).toInt().coerceAtMost(p.height)
        return (top until bottom).flatMap { y -> (left until right).map { x -> pixel(p, x, y) } }
    }

    private fun line(p: PixelMap, fromTag: String = "tool-step:motion-a", toTag: String = "tool-step:motion-b"): List<Float> {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val a = ui.onNodeWithTag(fromTag).fetchSemanticsNode().physicalBounds()
        val b = ui.onNodeWithTag(toTag).fetchSemanticsNode().physicalBounds()
        val x = a.left - raster.left + with(density) { 5.dp.toPx() }
        val from = ceil(a.top - raster.top + with(density) { 28.dp.toPx() }).toInt()
        val to = floor(b.top - raster.top + with(density) { 16.dp.toPx() }).toInt()
        val stroke = with(density) { 1.dp.toPx() }
        val timeline = ui.onNodeWithTag("workflow-timeline-extent").fetchSemanticsNode().physicalBounds()
        return (from..to).map { y ->
            // The shell's bottom border is not a rail past the clipped timeline frontier.
            if (raster.top + y >= timeline.bottom) 0f else
                (floor(x - stroke / 2f).toInt()..ceil(x + stroke / 2f).toInt())
                    .sumOf { i -> distance(pixel(p, i, y), background).toDouble() }.toFloat() / stroke
        }
    }

    fun testCompletedGlyphHasIntermediateAndFinalPixels() {
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(listOf(first.copy(state = WorkStepState.OK, activity = ToolActivityUi.from(WorkStepState.OK))))
            ui.mainClock.advanceTimeBy(48)
            val middle = green(pixels())
            ui.mainClock.advanceTimeBy(1_000)
            val complete = green(pixels())
            assertTrue("completed glyph must be green", complete > 0)
            assertTrue("green glyph must visibly pop in, middle=$middle final=$complete", middle > 0f && middle < complete)
            ui.mainClock.advanceTimeBy(64)
            assertEquals(complete, green(pixels()), .01f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testAppendedToolGrowsContinuousLineWithoutChangingRowHeight() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            val height = ui.onNodeWithTag("tool-step:motion-a").fetchSemanticsNode().physicalBounds().height
            change(rows + second)
            ui.mainClock.advanceTimeBy(48)
            val middle = line(pixels())
            ui.mainClock.advanceTimeBy(64)
            val later = line(pixels())
            ui.mainClock.advanceTimeBy(1_000)
            val end = line(pixels())
            val bodyEnd = operationPixels(pixels())
            assertTrue("final connector is continuous", end.isNotEmpty() && end.all { it > .005f })
            fun mask(sample: List<Float>) = sample.zip(end).map { (now, full) -> now > full * .35f }
            val partial = mask(middle)
            val count = partial.count { it }
            assertTrue("line must have a partial frame", count in 1 until partial.size)
            val last = partial.indexOfLast { it }
            assertTrue("line must grow downward without gaps", partial.take((last - 2).coerceAtLeast(0)).all { it })
            assertTrue("endpoint must advance downward", mask(later).count { it } > count)
            assertEquals(height, ui.onNodeWithTag("tool-step:motion-a").fetchSemanticsNode().physicalBounds().height, 0f)
            instrumentation.runOnMainSync { mounted = false }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            instrumentation.runOnMainSync { mounted = true }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.waitForIdle()
            assertEquals("remount must not replay connection", end, line(pixels()))
            assertFalse("remount must not replay tool body", changed(bodyEnd, operationPixels(pixels())))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testAppendedSuccessWaitsForIncomingConnector() = verifyAppendedTerminalWaitsForConnector(false)

    fun testAppendedFailureWaitsForIncomingConnector() = verifyAppendedTerminalWaitsForConnector(true)

    private data class ArrivalSample(val connector: List<Float>, val ink: Float, val body: Float, val bodyY: Float)

    private data class PhysicalSample(
        val bottom: Float, val following: Float, val frontier: Float, val body: Float, val reached: Boolean,
        val anchor: Float, val targetAnchor: Float, val targetBottom: Float, val bottomBandBlank: Boolean,
    )

    private fun physicalSample(p: PixelMap, fromTag: String, toTag: String): PhysicalSample {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val source = ui.onNodeWithTag(fromTag).fetchSemanticsNode().physicalBounds()
        val target = ui.onNodeWithTag(toTag).fetchSemanticsNode().physicalBounds()
        val rail = line(p, fromTag, toTag)
        val last = rail.indexOfLast { it > lineContrast * .35f }
        val start = ceil(source.top - raster.top + with(density) { 28.dp.toPx() })
        val anchor = source.top + with(density) { 27.dp.toPx() }
        val frontier = if (last < 0) anchor else raster.top + start + last + 1f
        val following = ui.onNodeWithTag("motion-following").fetchSemanticsNode().physicalBounds().top
        val reached = rail.isNotEmpty() && rail.all { it >= lineContrast * .9f }
        val timeline = ui.onNodeWithTag("workflow-timeline-extent").fetchSemanticsNode().physicalBounds()
        val x = source.left - raster.left + with(density) { 5.dp.toPx() }
        val xs = floor(x - .5f).toInt()..ceil(x + .5f).toInt()
        val ys = ceil(timeline.bottom - raster.top - with(density) { 8.dp.toPx() }).toInt() until
            floor(timeline.bottom - raster.top - 1f).toInt()
        assertTrue("bottom inset pixels must exist inside the actual bitmap", !ys.isEmpty() &&
            ys.first >= 0 && ys.last < p.height && xs.first >= 0 && xs.last < p.width)
        // Sample the real image, without line()'s timeline-bottom masking or pixel()'s fallback.
        val bottomBandBlank = ys.all { y -> xs.all { i -> distance(p[i, y], background) < lineContrast * .1f } }
        return PhysicalSample(raster.bottom, following, minOf(frontier, target.top + with(density) { 17.dp.toPx() }),
            bodyInk(p, toTag), reached, anchor, target.top + with(density) { 17.dp.toPx() }, target.bottom, bottomBandBlank)
    }

    private fun assertPhysicalArrival(beforeBottom: Float, samples: List<PhysicalSample>, fullBody: Float, tailPadding: Float = 0f) {
        val waiting = samples.filter { !it.reached }
        val hidden = samples.filter { it.body <= maxOf(.03f, fullBody * .01f) }
        val tolerance = with(density) { 2.dp.toPx() }
        waiting.forEachIndexed { frame, sample ->
            val travel = ((sample.frontier - sample.anchor) / (sample.targetAnchor - sample.anchor)).coerceIn(0f, 1f)
            val expected = beforeBottom + (sample.targetBottom + tailPadding - beforeBottom) * travel
            assertEquals("border and painted line must grow together at $frame: $sample before=$beforeBottom",
                expected, sample.bottom, tolerance)
            val minimumInset = minOf(beforeBottom - sample.anchor,
                sample.targetBottom + tailPadding - sample.targetAnchor)
            assertTrue("growing connector must retain the measured bottom inset at $frame: $sample",
                sample.bottom - sample.frontier >= minimumInset - 2f)
            assertTrue("raw bottom gutter must stay blank while the connector grows at $frame: $sample", sample.bottomBandBlank)
        }
        samples.forEach { sample ->
            assertEquals("following content must see the same physical extent", sample.bottom, sample.following, 1f)
        }
        assertTrue("must observe an intermediate physical extension while the target is still hidden: before=$beforeBottom tail=$tailPadding fullBody=$fullBody samples=$samples",
            hidden.any { it.bottom > beforeBottom + tolerance && it.frontier > beforeBottom + tolerance })
    }


    private fun terminalInk(p: PixelMap, color: Color): Float {
        val red = (color.red - color.green) - (background.red - background.green)
        val blue = (color.blue - color.green) - (background.blue - background.green)
        val norm = red * red + blue * blue
        assertTrue("terminal color must differ from neutral connector ink", norm > .001f)
        return glyph(p, "tool-step:motion-b").sumOf { pixel ->
            val r = (pixel.red - pixel.green) - (background.red - background.green)
            val b = (pixel.blue - pixel.green) - (background.blue - background.green)
            val amount = (r * red + b * blue) / norm
            val residual = maxOf(abs(r - amount * red), abs(b - amount * blue))
            if (amount > .02f && residual < .04f) amount.coerceIn(0f, 1f).toDouble() else 0.0
        }.toFloat()
    }

    private fun verifyAppendedTerminalWaitsForConnector(failed: Boolean) {
        rows = listOf(first.copy(state = WorkStepState.OK))
        val terminal = if (failed) second.copy(state = WorkStepState.FAILED, activity = ToolActivityUi.FAILED) else second
        ui.mainClock.autoAdvance = false
        try {
            show()
            val beforeBottom = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom
            instrumentation.runOnMainSync { rows = rows + terminal }
            val physical = mutableListOf<PhysicalSample>()
            val color = if (failed) error else success
            val samples = mutableListOf<ArrivalSample>()
            repeat(64) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val frame = pixels()
                physical += physicalSample(frame, "tool-step:motion-a", "tool-step:motion-b")
                samples += ArrivalSample(line(frame), terminalInk(frame, color), bodyInk(frame), operationY(frame))
            }
            ui.mainClock.advanceTimeBy(1_000)
            val complete = pixels()
            val end = line(complete)
            val finalInk = terminalInk(complete, color)
            val finalBody = bodyInk(complete)
            val finalY = operationY(complete)
            assertPhysicalArrival(beforeBottom, physical, finalBody)
            assertTrue("tool body must be visible after arrival", finalBody > 1f)
            assertTrue("final connector must reach the target", end.isNotEmpty() && end.all { it > .005f })
            assertTrue("terminal glyph must appear after connector arrival", finalInk > 1f)
            fun arrived(sample: ArrivalSample) = sample.connector.size == end.size &&
                sample.connector.zip(end).all { (now, full) -> now >= full * .9f }
            val epsilon = maxOf(.03f, finalInk * .01f)
            val arrivalFrame = samples.indexOfFirst(::arrived)
            val glyphFrame = samples.indexOfFirst { it.ink > epsilon }
            val bodyEpsilon = maxOf(.03f, finalBody * .01f)
            val bodyFrame = samples.indexOfFirst { it.body > bodyEpsilon }
            assertTrue("must observe connector arrival", arrivalFrame >= 0)
            assertTrue("glyph must enter no earlier than connector arrival", glyphFrame >= arrivalFrame)
            assertTrue("tool body must enter no earlier than connector arrival", bodyFrame >= arrivalFrame)
            assertTrue("tool body and terminal glyph must start together", abs(bodyFrame - glyphFrame) <= 1)
            assertTrue("line must visibly grow before the target appears", samples.any { sample ->
                !arrived(sample) && sample.connector.zip(end).any { (now, full) -> now > full * .35f }
            })
            samples.forEachIndexed { frame, sample ->
                if (!arrived(sample)) {
                    assertTrue("target glyph overtook incoming connector at frame $frame", sample.ink <= epsilon)
                    assertTrue("tool body overtook incoming connector at frame $frame", sample.body <= bodyEpsilon)
                }
            }
            assertTrue("connector arrival must start a visible glyph entrance", samples.drop(arrivalFrame).any {
                it.ink > epsilon && it.ink < finalInk * .98f
            })
            assertTrue("tool body must fade in after arrival", samples.drop(arrivalFrame).any {
                it.body > bodyEpsilon && it.body < finalBody * .98f
            })
            samples.filter { it.body > finalBody * .05f }.forEach {
                assertEquals("tool fade must not slide its ink through the timeline bottom", finalY, it.bodyY, 1f)
            }
            ui.mainClock.advanceTimeBy(64)
            assertEquals(finalInk, terminalInk(pixels(), color), .03f)
            assertEquals(finalBody, bodyInk(pixels()), .03f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testPendingToolEntersWithinTwoFramesWithoutBottomClipping() =
        verifyToolHandoff(second.copy(state = WorkStepState.PENDING, activity = ToolActivityUi.PENDING))

    fun testTerminalToolEntersWithinTwoFramesWithoutBottomClipping() = verifyToolHandoff(second)

    private data class ToolHandoffSample(
        val time: Long, val reached: Boolean, val ink: Float, val lowerInk: Float,
        val bodyBottom: Float, val timelineBottom: Float,
    )

    private fun lowerOperationInk(p: PixelMap): Float {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag("tool-step:motion-b").fetchSemanticsNode().physicalBounds()
        val left = ceil(row.left - raster.left + with(density) { 18.dp.toPx() }).toInt()
        val right = floor(row.left - raster.left + with(density) { 36.dp.toPx() }).toInt()
        val top = ceil(row.top - raster.top + with(density) { 22.dp.toPx() }).toInt()
        val bottom = floor(row.top - raster.top + with(density) { 31.dp.toPx() }).toInt()
        var ink = 0f
        for (y in top until bottom) for (x in left until right) ink += distance(pixel(p, x, y), background)
        return ink
    }

    private fun verifyToolHandoff(target: WorkStepUi) {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            val beforeBottom = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom
            instrumentation.runOnMainSync { rows = rows + target }
            val physical = mutableListOf<PhysicalSample>()
            val samples = mutableListOf<ToolHandoffSample>()
            var arrivalImage: androidx.compose.ui.graphics.ImageBitmap? = null
            var entryImage: androidx.compose.ui.graphics.ImageBitmap? = null
            repeat(48) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val time = ui.mainClock.currentTime
                val image = ui.onNodeWithTag("motion-raster").captureToImage()
                assertEquals("sampling must not advance the animation clock", time, ui.mainClock.currentTime)
                val frame = image.toPixelMap()
                val rail = line(frame)
                val reached = rail.isNotEmpty() && rail.all { it >= lineContrast * .9f }
                val ink = bodyInk(frame)
                physical += physicalSample(frame, "tool-step:motion-a", "tool-step:motion-b")
                samples += ToolHandoffSample(time, reached, ink, lowerOperationInk(frame),
                    ui.onNodeWithTag("tool-step-body:motion-b").fetchSemanticsNode().physicalBounds().bottom,
                    ui.onNodeWithTag("workflow-timeline-extent").fetchSemanticsNode().physicalBounds().bottom)
                if (reached && arrivalImage == null) arrivalImage = image
                if (ink > .03f && entryImage == null) entryImage = image
            }
            ui.mainClock.advanceTimeBy(1_000)
            val endImage = ui.onNodeWithTag("motion-raster").captureToImage()
            val end = endImage.toPixelMap()
            val fullInk = bodyInk(end)
            val fullLowerInk = lowerOperationInk(end)
            val epsilon = maxOf(.03f, fullInk * .01f)
            val arrived = samples.indexOfFirst { it.reached }
            val visible = samples.indexOfFirst { it.ink > epsilon }
            val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
            val name = "handoff-${target.state}"
            for ((suffix, image) in listOf("arrival" to arrivalImage, "entry" to entryImage, "final" to endImage)) {
                image?.let { bitmap -> java.io.File(directory, "$name-$suffix.png").outputStream().use {
                    bitmap.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                } }
            }
            java.io.File(directory, "$name.txt").writeText("fullInk=$fullInk fullLowerInk=$fullLowerInk\n" + samples.joinToString("\n"))
            java.io.File(directory, "$name-clearance.txt").writeText("beforeBottom=$beforeBottom\n" + physical.joinToString("\n"))
            assertPhysicalArrival(beforeBottom, physical, fullInk)
            assertTrue("final tool and lower operation pixels must be nonempty", fullInk > 1f && fullLowerInk > 1f)
            assertTrue("must observe both connector arrival and tool entry: $samples", arrived >= 0 && visible >= 0)
            val frameMillis = samples[1].time - samples[0].time
            assertTrue("tool must paint within two frames of connector arrival: $samples",
                visible >= arrived && samples[visible].time - samples[arrived].time <= 2 * frameMillis)
            samples.filter { it.ink > epsilon }.forEach { sample ->
                assertTrue("visible tool must fit above the timeline bottom: $sample",
                    sample.bodyBottom <= sample.timelineBottom + 1f)
                assertTrue("first visible tool must include its lower operation pixels: $sample full=$fullLowerInk",
                    sample.lowerInk > fullLowerInk * .01f)
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testFirstFreshNodeReleasesHeightWithItsOwnEntrance() {
        ui.mainClock.autoAdvance = false
        try {
            show(baseline = false)
            val heights = mutableListOf<Float>()
            repeat(48) {
                heights += ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().height
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
            }
            val full = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().height
            assertTrue("a fresh first node must not reserve its full body before entering", heights.first() < full)
            assertTrue("first-node height must have an intermediate entrance frame", heights.any { it > 0f && it < full - 1f })
            assertEquals("following content must receive the released height",
                ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom,
                ui.onNodeWithTag("motion-following").fetchSemanticsNode().physicalBounds().top, 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testQueuedNodePreventsFollowingNarrationFromReservingHeight() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            val beforeBottom = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom
            instrumentation.runOnMainSync {
                narrationAfter = 1
                narrationText = "Narration behind a queued tool.\nIt must not reserve the lower rows early."
                rows = rows + second + second.copy(id = "motion-c", renderKey = "motion-c")
            }
            val samples = mutableListOf<PhysicalSample>()
            repeat(64) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                samples += physicalSample(pixels(), "tool-step:motion-a", "tool-step:motion-b")
            }
            assertPhysicalArrival(beforeBottom, samples, bodyInk(pixels()))
            ui.onNodeWithTag("message-content-text:2").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testPreparingHeaderSurvivesConnectorOnlyForSamePendingEntry() {
        val arrival = mutableStateOf(.99f)
        val pending = first.copy(owner = WorkStepOwnerUi("chat", "run", "message"), activity = ToolActivityUi.PREPARING)
        val executing = pending.copy(activity = ToolActivityUi.RUNNING)
        rows = listOf(pending)
        ui.mainClock.autoAdvance = false
        try {
            show(incoming = arrival, baseline = false)
            change(listOf(executing))
            ui.mainClock.advanceTimeBy(500)
            assertEquals("no ink ahead of incoming", 0f, bodyInk(heldPixels("before-preparing"), "tool-step:motion-a"), .03f)
            instrumentation.runOnMainSync { arrival.value = 1f }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(112)
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertIsDisplayed()
            val entry = heldPixels("preparing")
            assertTrue("header ink must be visible", bodyInk(entry, "tool-step:motion-a") > 1f)
            assertEquals(ToolActivityUi.RUNNING, rows.single().activity)
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(bodyInk(heldPixels("executing"), "tool-step:motion-a") > 1f)
            change(listOf(executing.copy(state = WorkStepState.OK, activity = ToolActivityUi.SUCCESS)))
            ui.onNodeWithText("成功", useUnmergedTree = true).assertIsDisplayed()
            ui.mainClock.advanceTimeBy(1_000)
            assertTrue(bodyInk(heldPixels("success"), "tool-step:motion-a") > 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testPreparingBeforeAdmissionReachesOnlyItsOwnIncomingHeader() {
        val pending = second.copy(owner = WorkStepOwnerUi("chat", "run", "message"),
            state = WorkStepState.PENDING, activity = ToolActivityUi.PREPARING)
        val executing = pending.copy(activity = ToolActivityUi.RUNNING)
        nextAdmitted = false
        ui.mainClock.autoAdvance = false
        try {
            show(entryBody = arrivalEntry)
            change(listOf(first, pending))
            change(listOf(first, executing))
            ui.mainClock.advanceTimeBy(500)
            ui.onNodeWithTag("tool-step:motion-b").assertDoesNotExist()
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            instrumentation.runOnMainSync { nextAdmitted = true }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(112)
            assertEquals("no ink during connector", 0f, bodyInk(pixels()), .03f)
            logArrival("admission-preparing-line")
            ui.mainClock.advanceTimeBy(300)
            val label = ui.onNodeWithText("准备中", useUnmergedTree = true)
            logArrival("admission-preparing")
            val image = heldPixels("admission-preparing")
            label.assertIsDisplayed()
            val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
            val bounds = label.fetchSemanticsNode().physicalBounds().intersect(raster)
            var ink = 0f
            for (y in ceil(bounds.top - raster.top).toInt() until floor(bounds.bottom - raster.top).toInt())
                for (x in ceil(bounds.left - raster.left).toInt() until floor(bounds.right - raster.left).toInt())
                    ink += distance(pixel(image, x, y), background)
            assertTrue("status label itself must have ink", ink > 1f)
            assertEquals(ToolActivityUi.RUNNING, rows.last().activity)
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertIsDisplayed()
            heldPixels("admission-running")
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testBatchBetweenPublicationsUsesOnlyAnAlreadyMountedEntrance() {
        val live = second.copy(owner = WorkStepOwnerUi("chat", "run", "message"),
            state = WorkStepState.PENDING, activity = ToolActivityUi.RUNNING)
        val older = live.copy(id = "motion-c", renderKey = "motion-c", batchPreparationNs = System.nanoTime())
        ui.mainClock.autoAdvance = false
        try {
            show(entryBody = arrivalEntry)
            // Both edges occur after attachment and before the next composition.
            change(listOf(first, live.copy(batchPreparationNs = System.nanoTime())))
            ui.mainClock.advanceTimeBy(112)
            assertEquals("no ink during connector", 0f, bodyInk(pixels()), .03f)
            logArrival("between-publications-line")
            ui.mainClock.advanceTimeBy(300)
            val label = ui.onNodeWithText("准备中", useUnmergedTree = true)
            logArrival("between-publications")
            val image = heldPixels("between-publications")
            label.assertIsDisplayed()
            val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
            val bounds = label.fetchSemanticsNode().physicalBounds().intersect(raster)
            var ink = 0f
            for (y in ceil(bounds.top - raster.top).toInt() until floor(bounds.bottom - raster.top).toInt())
                for (x in ceil(bounds.left - raster.left).toInt() until floor(bounds.right - raster.left).toInt())
                    ink += distance(pixel(image, x, y), background)
            assertTrue("the actual status label must have ink", ink > 1f)
            assertEquals(ToolActivityUi.RUNNING, rows.last().activity)
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertIsDisplayed()
            heldPixels("between-running")
            change(listOf(first, second, older))
            ui.mainClock.advanceTimeBy(412)
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertIsDisplayed()
            heldPixels("prior-batch")
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testGatedPreparationDoesNotSurvivePause() {
        val pending = second.copy(owner = WorkStepOwnerUi("chat", "run", "message"),
            state = WorkStepState.PENDING, activity = ToolActivityUi.PREPARING)
        nextAdmitted = false
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(listOf(first, pending))
            change(listOf(first, pending.copy(activity = ToolActivityUi.PAUSED)))
            change(listOf(first, pending.copy(activity = ToolActivityUi.RUNNING)))
            instrumentation.runOnMainSync { nextAdmitted = true }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(412)
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testPreparingEntranceNeverHoldsControlStateOrResult() {
        val arrival = mutableStateOf(.5f)
        val pending = first.copy(owner = WorkStepOwnerUi("chat", "run", "message"), activity = ToolActivityUi.PREPARING)
        rows = listOf(pending)
        ui.mainClock.autoAdvance = false
        try {
            show(incoming = arrival, baseline = false)
            change(listOf(pending.copy(activity = ToolActivityUi.RUNNING)))
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertExists()
            change(listOf(pending.copy(activity = ToolActivityUi.PAUSING)))
            ui.onNodeWithText("暂停中", useUnmergedTree = true).assertExists()
            change(listOf(pending.copy(activity = ToolActivityUi.RUNNING)))
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertExists()
            // Re-enter with the same call ID, then change only its owner while the edge is pending.
            val next = pending.copy(owner = WorkStepOwnerUi("chat", "next", "message"))
            change(listOf(next))
            change(listOf(next.copy(activity = ToolActivityUi.RUNNING)))
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertExists()
            change(listOf(pending.copy(activity = ToolActivityUi.RUNNING)))
            ui.onNodeWithText("执行中", useUnmergedTree = true).assertExists()
            change(listOf(next))
            change(listOf(next.copy(state = WorkStepState.FAILED, activity = ToolActivityUi.FAILED)))
            ui.onNodeWithText("失败", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("准备中", useUnmergedTree = true).assertDoesNotExist()
            instrumentation.runOnMainSync { arrival.value = 1f }
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithText("失败", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(bodyInk(heldPixels("failure"), "tool-step:motion-a") > 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testNewPendingToolAndFastCompletionShareActualArrival() {
        val arrival = mutableStateOf(.99f)
        ui.mainClock.autoAdvance = false
        try {
            show(incoming = arrival, baseline = false)
            ui.mainClock.advanceTimeBy(1_000)
            val pending = heldPixels("held-pending")
            assertEquals(.99f, arrival.value, 0f)
            assertEquals("pending tool body cannot overtake its line", 0f, bodyInk(pending, "tool-step:motion-a"), .03f)
            val pendingGlyph = glyph(pending)
            assertFalse("pending spinner cannot overtake its line", changed(
                pendingGlyph, List(pendingGlyph.size) { background }))
            change(listOf(first.copy(state = WorkStepState.OK, activity = ToolActivityUi.from(WorkStepState.OK))))
            ui.mainClock.advanceTimeBy(1_000)
            val completed = heldPixels("held-fast-completion")
            assertEquals(.99f, arrival.value, 0f)
            assertEquals("fast completion must remain behind actual incoming", 0f, green(completed), .03f)
            assertEquals(0f, bodyInk(completed, "tool-step:motion-a"), .03f)
            instrumentation.runOnMainSync { arrival.value = 1f }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(48)
            val middle = pixels()
            val middleGlyph = green(middle)
            val middleBody = bodyInk(middle, "tool-step:motion-a")
            ui.mainClock.advanceTimeBy(1_000)
            val end = pixels()
            assertTrue("glyph must pop in with body", middleGlyph > 0 && middleGlyph < green(end))
            assertTrue("body must fade in with glyph", middleBody > 0 && middleBody < bodyInk(end, "tool-step:motion-a"))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLateTerminalReadDoesNotClipAlreadyPaintedCommand() {
        val history = first.copy(name = "读取历史原文", state = WorkStepState.OK, activity = second.activity)
        val read = second.copy(name = "读取命令输出", category = "terminal", toolName = "terminal_read",
            state = WorkStepState.PENDING, activity = ToolActivityUi.RUNNING, operationGlyph = "output")
        val label = "Debian • root"
        val command = read.copy(id = "motion-c", renderKey = "motion-c", name = "执行命令 · $label",
            toolName = "terminal_exec", executionTargetLabel = label, operationGlyph = "terminal")
        val resolved = read.copy(name = "读取命令输出 · $label", executionTargetLabel = label,
            state = WorkStepState.OK, activity = ToolActivityUi.OUTPUT_READ)
        val done = command.copy(state = WorkStepState.OK, activity = second.activity)
        val tag = "tool-step:motion-c"
        rows = listOf(history)
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(listOf(history, read, command))
            ui.mainClock.advanceTimeBy(1_000)
            ui.waitForIdle()
            ui.onNodeWithTag("tool-step:motion-b").assertDoesNotExist()
            val before = bodyInk(heldPixels("terminal-before"), tag)
            assertTrue(before > 1f)
            instrumentation.runOnMainSync { rows = listOf(history, resolved, done) }
            repeat(44) { frame ->
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val p = if (frame == 1 || frame == 9 || frame == 43) heldPixels("terminal-$frame", advance = false) else pixels()
                assertTrue("command clipped at frame $frame", bodyInk(p, tag) > before * .5f)
                if (frame == 43) assertTrue("missing late read", bodyInk(p) > 1f)
            }
            // A genuine append must still wait behind its own new connector.
            change(rows + done.copy(id = "motion-d", renderKey = "motion-d"))
            assertTrue(bodyInk(pixels(), "tool-step:motion-d") < 1f)
            ui.mainClock.advanceTimeBy(1_000)
            assertTrue(bodyInk(pixels(), "tool-step:motion-d") > 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testExistingToolReceiptUpdateDoesNotReplayItsBody() {
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(rows + second.copy(state = WorkStepState.PENDING, activity = ToolActivityUi.RUNNING))
            ui.mainClock.advanceTimeBy(1_000)
            val before = operationPixels(pixels())
            instrumentation.runOnMainSync { rows = listOf(first, second) }
            repeat(8) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                assertFalse("receipt update may animate glyph but not the existing body", changed(before, operationPixels(pixels())))
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testNarrationWaitDoesNotDrawADanglingLineOrExposeTheNextTool() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            instrumentation.runOnMainSync {
                narrationText = "Narration first line.\nA second stable line.\nA final line before the next tool."
                nextAdmitted = false
            }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(1_000)
            val heightWithoutSuccessor = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().height
            instrumentation.runOnMainSync { rows = rows + second }
            repeat(8) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                assertEquals("unadmitted successor must not reserve a bottom gap", heightWithoutSuccessor,
                    ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().height, 1f)
            }
            ui.onNodeWithTag("tool-step:motion-b").assertDoesNotExist()
            val textBefore = ui.onNodeWithTag("message-content-text:1").fetchSemanticsNode().physicalBounds()
            val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
            val a = ui.onNodeWithTag("tool-step:motion-a").fetchSemanticsNode().physicalBounds()
            val p = pixels()
            val x = a.left - raster.left + with(density) { 5.dp.toPx() }
            val from = ceil(a.top - raster.top + with(density) { 28.dp.toPx() }).toInt()
            val to = p.height
            for (y in from until to) for (i in floor(x - 1).toInt()..ceil(x + 1).toInt()) {
                assertTrue("waiting for a tool must not leave a dangling line", distance(pixel(p, i, y), background) < .005f)
            }
            instrumentation.runOnMainSync { nextAdmitted = true }
            val samples = mutableListOf<ArrivalSample>()
            val frames = mutableListOf<androidx.compose.ui.graphics.ImageBitmap>()
            repeat(64) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val image = ui.onNodeWithTag("motion-raster").captureToImage()
                frames += image
                val frame = image.toPixelMap()
                samples += ArrivalSample(line(frame), terminalInk(frame, success), bodyInk(frame), operationY(frame))
                assertEquals("tool entrance must not move already displayed narration", textBefore,
                    ui.onNodeWithTag("message-content-text:1").fetchSemanticsNode().physicalBounds())
            }
            ui.mainClock.advanceTimeBy(1_000)
            val endImage = ui.onNodeWithTag("motion-raster").captureToImage()
            val end = endImage.toPixelMap()
            val fullLine = line(end)
            val fullBody = bodyInk(end)
            assertTrue(fullLine.isNotEmpty() && fullLine.all { it > .005f })
            val waiting = samples.filter { sample -> sample.connector.size == fullLine.size &&
                sample.connector.any { it < lineContrast * .9f } }
            assertTrue("must observe a line crossing completed narration", waiting.isNotEmpty())
            val failureIndex = samples.indexOfFirst { sample -> sample in waiting &&
                (sample.body > fullBody * .01f || sample.ink > .03f) }
            if (failureIndex >= 0) {
                val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
                for ((name, image) in listOf("narration-frame$failureIndex" to frames[failureIndex], "narration-final" to endImage)) {
                    java.io.File(directory, "$name.png").outputStream().use {
                        image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                java.io.File(directory, "narration-frame$failureIndex.txt").writeText(buildString {
                    appendLine("density=${density.density} background=$background raster=$raster first=$a narration=$textBefore")
                    appendLine("target=${ui.onNodeWithTag("tool-step:motion-b").fetchSemanticsNode().physicalBounds()} fullBody=$fullBody lineContrast=$lineContrast")
                    samples.forEachIndexed { index, sample ->
                        val missing = sample.connector.zip(fullLine).mapIndexedNotNull { row, (now, full) ->
                            if (now < lineContrast * .9f) "$row:$now/$full" else null
                        }
                        appendLine("frame=$index body=${sample.body} ink=${sample.ink} lineSize=${sample.connector.size} missing=${missing.joinToString()}")
                    }
                })
            }
            waiting.forEach { sample ->
                assertTrue("body must wait until the line crosses narration", sample.body <= fullBody * .01f)
                assertTrue("glyph must wait until the line crosses narration", sample.ink <= .03f)
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testReasoningCompletionWaitsForActualArrivalThenPopsIn() = verifyHeldReasoningArrival(true)

    private fun nodeInk(p: PixelMap, tag: String): Float =
        glyph(p, tag).sumOf { distance(it, background).toDouble() }.toFloat()

    fun testNewActiveReasoningWaitsForActualArrival() = verifyHeldReasoningArrival(false)

    fun testEmptyReasoningFinalTextWaitsForArrivalAndTypes() = verifyHeldReasoningArrival(true, emptyStart = true)

    private fun verifyHeldReasoningArrival(terminal: Boolean, emptyStart: Boolean = false) {
        val bufferedText = "thinking" + " buffered".repeat(12)
        runBlocking {
            for (text in listOf("", bufferedText)) {
                projectMarkdown(listOf(text))
                projectMarkdown(listOf(text), parser = streamingMarkdownParser)
            }
        }
        instrumentation.runOnMainSync { reasoning = reasoning.copy(text = if (emptyStart) "" else bufferedText) }
        val arrival = mutableStateOf(.99f)
        val tag = "work-reasoning:motion-r"
        ui.mainClock.autoAdvance = false
        try {
            show(thought = true, incoming = arrival, baseline = false)
            fun assertHeld() {
                ui.mainClock.advanceTimeBy(1_000)
                val p = heldPixels(if (terminal) "reasoning-terminal" else "reasoning-active")
                assertEquals(.99f, arrival.value, 0f)
                assertEquals("typewriter must not advance before arrival", 0, visibleAdvances.get())
                assertEquals("all node colors must wait for incoming", 0f, nodeInk(p, tag), .1f)
                assertEquals("brain, status and summary must wait for incoming", 0f, bodyInk(p, tag), .03f)
            }
            assertHeld()
            if (terminal) {
                instrumentation.runOnMainSync { reasoning = reasoning.copy(text = bufferedText, activeSinceNanos = null) }
                repeat(2) { ui.mainClock.advanceTimeByFrame() }
                assertHeld()
            }
            instrumentation.runOnMainSync { arrival.value = 1f }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(48)
            val middle = coverage(pixels(), success, tag)
            val contentTag = "reported-reasoning-content:motion:reasoning:motion-r"
            val displayed = ui.onAllNodes((hasTestTag(contentTag) or hasAnyAncestor(hasTestTag(contentTag))) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .joinToString("") { it.text }
            assertTrue("queued live text must resume as a partial source prefix after arrival",
                displayed.isNotEmpty() && displayed.length < reasoning.text.length && reasoning.text.startsWith(displayed))
            awaitNativeWindowDraw(activity.window.decorView)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                visibleAdvances.get() > 0
            }
            assertTrue("arrival must resume visible typewriter feedback", visibleAdvances.get() > 0)
            ui.mainClock.advanceTimeBy(1_000)
            val end = pixels()
            assertTrue("arrival must expose the node", nodeInk(end, tag) > 1f)
            assertTrue("arrival must expose the header", bodyInk(end, tag) > 1f)
            if (terminal) assertTrue("arrival must start the completion spring",
                middle > 0f && middle < coverage(end, success, tag))
            else ui.onNodeWithTag("workflow-waiting:reasoning:motion-r").assertExists()

        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testMixedLiveToolReasoningToolReasoningWaitsForEachFrontier() = verifyLiveChain(false)

    fun testLegacyLiveToolReasoningToolReasoningWaitsForEachFrontier() = verifyLiveChain(true)

    private fun verifyLiveChain(legacy: Boolean) {
        fun tool(id: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "lookup", "{}"), "done")
        val r1 = ReportedReasoning("live-r1", "甲", 0L, 1L, blockOffset = 1)
        val r2 = ReportedReasoning("live-r2", "丙", 0L, 1L, blockOffset = 2)
        var source by mutableStateOf(Message(MessageId("motion-live"), ConversationId("motion-c"),
            RunId("motion-run"), "assistant", listOf(tool("live-t1")), RunStatus.RUNNING))
        val owner = (ChatTurnMapper.map(listOf(source)).single() as ChatTurnUi.Assistant).listKey
        val advances = java.util.concurrent.atomic.AtomicInteger()
        var contrast = 0f
        fun frame() { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
        fun text(id: String): String {
            val tag = "reported-reasoning-content:$owner:reasoning:$id"
            return ui.onAllNodes((hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .joinToString("") { it.text }
        }
        fun assertShellBottomInset(p: PixelMap, sample: PhysicalSample) {
            val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
            val shell = ui.onNodeWithTag("work-process-surface").fetchSemanticsNode().physicalBounds()
            val x = ((shell.left + shell.right) / 2f - raster.left).roundToInt()
            val bottom = floor(shell.bottom - raster.top).toInt() - 1
            val top = ceil(shell.bottom - raster.top - with(density) { 2.dp.toPx() }).toInt()
            assertTrue("shell border must be inside the captured image", top >= 0 && bottom < p.height && x in 0 until p.width)
            val border = (top..bottom).lastOrNull { distance(p[x, it], background) > contrast * .35f }
            assertNotNull("actual bottom border pixels must be visible", border)
            val paintedBottom = raster.top + border!! + 1f
            assertEquals("measured shell bottom must match its painted border", shell.bottom, paintedBottom, 2f)
            if (!sample.reached) {
                assertTrue("connector must not touch the actual growing shell border",
                    paintedBottom - sample.frontier >= with(density) { 12.dp.toPx() })
            }
        }
        fun observe(tags: List<String>, beforeBottom: Float? = null) {
            val target = tags.last()
            val physical = mutableListOf<PhysicalSample>()
            val tailPadding = beforeBottom?.let {
                (it - ui.onNodeWithTag(tags[tags.lastIndex - 1]).fetchSemanticsNode().physicalBounds().bottom).coerceAtLeast(0f)
            } ?: 0f
            val feedback = advances.get()
            var partial = false
            var arrived = false
            repeat(64) { index ->
                frame()
                val present = ui.onAllNodesWithTag(target).fetchSemanticsNodes().isNotEmpty()
                val time = ui.mainClock.currentTime
                val image = ui.onNodeWithTag("motion-raster").captureToImage()
                assertEquals("shell sampling must not advance the animation clock", time, ui.mainClock.currentTime)
                val p = image.toPixelMap()
                if (present && beforeBottom != null) {
                    val sample = physicalSample(p, tags[tags.lastIndex - 1], target)
                    physical += sample
                    assertShellBottomInset(p, sample)
                }
                val visibleTags = if (present) tags else tags.dropLast(1)
                for ((from, to) in visibleTags.zipWithNext()) {
                    val rail = line(p, from, to)
                    assertTrue("$legacy: connector must have a measurable span", rail.isNotEmpty())
                    val mask = rail.map { it > contrast * .35f }
                    val last = mask.indexOfLast { it }
                    val continuous = mask.take((last - 2).coerceAtLeast(0)).all { it }
                    if (!continuous) {
                        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
                        val name = "gap-${if (legacy) "legacy" else "mixed"}-${tags.size}-frame$index"
                        java.io.File(directory, "$name.png").outputStream().use {
                            image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        java.io.File(directory, "$name.txt").writeText(buildString {
                            appendLine("raster=${ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()}")
                            appendLine("timeline=${ui.onNodeWithTag("workflow-timeline-extent").fetchSemanticsNode().physicalBounds()}")
                            appendLine("source=${ui.onNodeWithTag(from).fetchSemanticsNode().physicalBounds()} target=${ui.onNodeWithTag(to).fetchSemanticsNode().physicalBounds()}")
                            appendLine("contrast=$contrast rail=${rail.joinToString()}")
                        })
                    }
                    assertTrue("$legacy: gap behind frontier at frame $index, $from -> $to", continuous)
                    if (to != target) assertTrue("arrived upstream must remain connected", mask.all { it })
                }
                if (present) {
                    val incoming = line(p, tags[tags.lastIndex - 1], target)
                    val reached = incoming.isNotEmpty() && incoming.all { it >= contrast * .9f }
                    partial = partial || (!reached && incoming.any { it > contrast * .35f })
                    arrived = arrived || reached
                    if (!reached) {
                        val nodeAmount = nodeInk(p, target)
                        val bodyAmount = bodyInk(p, target)
                        if (nodeAmount > .1f || bodyAmount > .03f || advances.get() != feedback) {
                            val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
                            val name = "chain-${if (legacy) "legacy" else "mixed"}-${tags.size}-frame$index"
                            java.io.File(directory, "$name.png").outputStream().use {
                                image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                            }
                            val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
                            val sourceBounds = ui.onNodeWithTag(tags[tags.lastIndex - 1]).fetchSemanticsNode().physicalBounds()
                            val targetBounds = ui.onNodeWithTag(target).fetchSemanticsNode().physicalBounds()
                            val lineStart = ceil(sourceBounds.top - raster.top + with(density) { 28.dp.toPx() }).toInt()
                            val glyphLeft = ceil(targetBounds.left - raster.left).toInt()
                            val glyphTop = ceil(targetBounds.top - raster.top + with(density) { 17.dp.toPx() }).toInt()
                            val glyphRight = floor(targetBounds.left - raster.left + with(density) { 10.dp.toPx() }).toInt()
                            val glyphBottom = floor(targetBounds.top - raster.top + with(density) { 27.dp.toPx() }).toInt()
                            java.io.File(directory, "$name.txt").writeText(buildString {
                                appendLine("density=${density.density} raster=$raster source=$sourceBounds target=$targetBounds")
                                appendLine("timeline=${ui.onNodeWithTag("workflow-timeline-extent").fetchSemanticsNode().physicalBounds()}")
                                appendLine("contrast=$contrast threshold=${contrast * .9f} reached=$reached everReached=$arrived node=$nodeAmount body=$bodyAmount advances=${advances.get() - feedback}")
                                appendLine("lineX=${sourceBounds.left - raster.left + with(density) { 5.dp.toPx() }} glyphCenterX=${targetBounds.left - raster.left + with(density) { 5.dp.toPx() }} glyph=[$glyphLeft,$glyphTop,$glyphRight,$glyphBottom]")
                                incoming.forEachIndexed { offset, value ->
                                    if (value < contrast * .9f) appendLine("line y=${lineStart + offset - targetBounds.top + raster.top} value=$value")
                                }
                                for (y in glyphTop until glyphBottom) for (x in glyphLeft until glyphRight) {
                                    val color = pixel(p, x, y); val value = distance(color, background)
                                    if (value > 0f) appendLine("glyph x=${x - targetBounds.left + raster.left} y=${y - targetBounds.top + raster.top} rgba=${color.red},${color.green},${color.blue},${color.alpha} value=$value")
                                }
                            })
                        }
                        assertEquals("$legacy: node overtook incoming, frame $index", 0f, nodeAmount, .1f)
                        assertEquals("$legacy: header/body overtook incoming, frame $index", 0f, bodyInk(p, target), .03f)
                        assertEquals("typewriter ran before arrival", feedback, advances.get())
                    }
                }
            }
            assertTrue("must observe partial incoming rather than only its final frame", partial)
            assertTrue("incoming must arrive", arrived)
            val p = pixels()
            assertTrue("target node must eventually appear", nodeInk(p, target) > 1f)
            val finalBody = bodyInk(p, target)
            assertTrue("target header must eventually appear", finalBody > 1f)
            beforeBottom?.let {
                val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-arrival").apply { mkdirs() }
                java.io.File(directory, "clearance-${if (legacy) "legacy" else "mixed"}-${tags.size}.txt")
                    .writeText("beforeBottom=$it tailPadding=$tailPadding\n" + physical.joinToString("\n"))
                assertPhysicalArrival(it, physical, finalBody, tailPadding)
            }
        }
        fun type(id: String, seed: String, full: String, update: () -> Unit) {
            ui.waitUntil(5_000) { frame(); text(id) == seed }
            val feedback = advances.get()
            instrumentation.runOnMainSync { update() }
            var length = seed.length
            var partial = false
            ui.waitUntil(10_000) {
                frame()
                val shown = text(id)
                assertTrue("typed text must stay a monotonic source prefix", full.startsWith(shown) && shown.length >= length)
                partial = partial || (shown.length > seed.length && shown.length < full.length)
                length = shown.length
                shown == full
            }
            assertTrue("reasoning must type rather than appear as a whole block", partial)
            assertTrue("visible typewriter feedback must remain connected", advances.get() > feedback)
        }
        val t1 = "tool-step:live-t1"
        val a = "work-reasoning:live-r1"
        val t2 = "tool-step:live-t2"
        val b = "work-reasoning:live-r2"
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                density = LocalDensity.current
                val colors = conversationColors()
                background = colors.surface.copy(alpha = 1f)
                contrast = distance(colors.line.compositeOver(background), background)
                lineContrast = contrast
                val turn = ChatTurnMapper.map(listOf(source)).single() as ChatTurnUi.Assistant
                Column(Modifier.safeDrawingPadding()) {
                    Box(Modifier.width(300.dp).background(background).testTag("motion-raster")) {
                        AssistantTurn(if (legacy) turn.copy(content = emptyList(), isStreaming = true)
                            else turn.copy(isStreaming = true), ChatScreenActions(),
                            onVisibleAdvance = { advances.incrementAndGet() })
                    }
                    Box(Modifier.width(1.dp).height(1.dp).testTag("motion-following"))
                }
            } } }
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithTag(t1).assertIsDisplayed()
            assertTrue("line must contrast with background", contrast > .01f)
            val beforeFirstReasoning = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom
            instrumentation.runOnMainSync { source = source.copy(reportedReasoning = listOf(r1)) }
            observe(listOf(t1, a), beforeFirstReasoning)
            val full1 = r1.copy(text = r1.text + "乙".repeat(24))
            type(r1.itemId, r1.text, full1.text) { source = source.copy(reportedReasoning = listOf(full1)) }
            instrumentation.runOnMainSync { source = source.copy(reportedReasoning = listOf(full1.copy(activeSinceNanos = null))) }
            val reasoningContent = "reported-reasoning-content:$owner:reasoning:${r1.itemId}"
            ui.waitUntil(5_000) { frame(); ui.onAllNodesWithTag(reasoningContent).fetchSemanticsNodes().isEmpty() }
            val completedBounds = listOf("motion-raster", a, "motion-following").map { tag ->
                ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
            }
            repeat(2) {
                frame()
                assertEquals("completed reasoning geometry must settle before appending a tool", completedBounds,
                    listOf("motion-raster", a, "motion-following").map { tag ->
                        ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
                    })
            }
            val beforeSecondTool = completedBounds.first().bottom
            instrumentation.runOnMainSync { source = source.copy(blocks = source.blocks + tool("live-t2")) }
            observe(listOf(t1, a, t2), beforeSecondTool)
            val beforeSecondReasoning = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds().bottom
            instrumentation.runOnMainSync { source = source.copy(reportedReasoning = source.reportedReasoning + r2) }
            observe(listOf(t1, a, t2, b), beforeSecondReasoning)
            val full2 = r2.copy(text = r2.text + "丁".repeat(24))
            type(r2.itemId, r2.text, full2.text) { source = source.copy(
                reportedReasoning = listOf(full1.copy(activeSinceNanos = null), full2)) }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testNewEdgesWaitForUpstreamIncoming() {
        val initial: List<MessageContentUi> = listOf(MessageContentUi.Tool(first))
        var items by mutableStateOf(initial)
        val motions = WorkflowNodeMotions(initial)
        var parts: Map<Int, WorkflowLineMotion> = emptyMap()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                CompositionLocalProvider(LocalWorkflowNodeMotions provides motions) {
                    parts = rememberWorkflowLineMotions(items, items.indices.toList(), continuous = true)
                }
            } }
            instrumentation.runOnMainSync { items = initial + listOf(
                MessageContentUi.Reasoning(ReportedReasoning("serial-r1", "", 0L, 1L)),
                MessageContentUi.Tool(second),
                MessageContentUi.Reasoning(ReportedReasoning("serial-r2", "", 0L, 1L))) }
            var sawWaiting = false
            repeat(80) {
                ui.mainClock.advanceTimeByFrame()
                instrumentation.runOnMainSync {
                    for (source in 1..2) {
                        val upstream = parts[source]?.incoming?.fraction() ?: 0f
                        val downstream = parts[source]?.outgoing?.fraction() ?: 0f
                        if (upstream < 1f) {
                            sawWaiting = true
                            assertEquals("downstream line cannot skip unfinished upstream", 0f, downstream, 0f)
                        }
                    }
                }
            }
            assertTrue("must sample a queued edge", sawWaiting)
            assertEquals(1f, parts[3]?.incoming?.fraction() ?: 0f, 0f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    private data class ConnectorClockSample(val time: Long, val values: List<Float>)

    fun testQueuedConnectorClocksKeepMovingThroughHandoffs() {
        val initial: List<MessageContentUi> = listOf(MessageContentUi.Tool(first))
        var items by mutableStateOf(initial)
        val motions = WorkflowNodeMotions(initial)
        var parts: Map<Int, WorkflowLineMotion> = emptyMap()
        val samples = mutableListOf<ConnectorClockSample>()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                CompositionLocalProvider(LocalWorkflowNodeMotions provides motions) {
                    parts = rememberWorkflowLineMotions(items, items.indices.toList(), continuous = true)
                }
            } }
            ui.waitForIdle()
            instrumentation.runOnMainSync { items = initial + MessageContentUi.Tool(second) }
            var appended = 0
            repeat(80) { frame ->
                val upstream = parts[appended]?.outgoing?.progress?.value ?: 0f
                if (appended < 2 && frame >= 6 && upstream > 0f && upstream < 1f) instrumentation.runOnMainSync {
                    items = items + MessageContentUi.Tool(second.copy(id = "cadence-$frame", renderKey = "cadence-$frame"))
                    appended++
                }
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                instrumentation.runOnMainSync {
                    samples += ConnectorClockSample(ui.mainClock.currentTime,
                        List(3) { parts[it]?.outgoing?.progress?.value ?: 0f })
                    for (source in 1..2) {
                        if ((parts[source]?.incoming?.fraction() ?: 0f) < 1f) {
                            assertEquals("cadence must not bypass real upstream arrival", 0f,
                                parts[source]?.outgoing?.fraction() ?: 0f, 0f)
                        }
                    }
                }
            }
            assertEquals("both later edges must be appended while their own upstream is moving", 2, appended)
            val frameMillis = samples[1].time - samples[0].time
            for (edge in 0..2) {
                val moving = samples.filter { it.values[edge] > 0f && it.values[edge] < 1f }
                assertTrue("every queued edge needs a complete intermediate trajectory: $samples", moving.size >= 16)
                moving.zipWithNext().forEach { (before, after) ->
                    val expected = (after.time - before.time) / 300f
                    assertEquals("connector must not brake and restart around a tool: edge=$edge samples=$samples",
                        expected, after.values[edge] - before.values[edge], .0001f)
                }
                assertTrue("connector must start without a catch-up jump",
                    moving.first().values[edge] <= frameMillis / 300f + .0001f)
                val arrived = samples.first { it.values[edge] >= 1f }
                val remainingMillis = (1f - moving.first().values[edge]) * 300f
                val elapsed = arrived.time - moving.first().time
                assertTrue("each connector must retain its 300ms window: edge=$edge elapsed=$elapsed samples=$samples",
                    elapsed >= remainingMillis - .001f && elapsed <= remainingMillis + frameMillis)
                if (edge > 0) {
                    val upstream = samples.first { it.values[edge - 1] >= 1f }
                    assertTrue("queued connector must take over within two frames of its own upstream arrival: $samples",
                        moving.first().time - upstream.time <= 2 * frameMillis)
                }
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    private data class ConnectorTailSample(val time: Long, val remaining: Float, val reached: Boolean)

    fun testConnectorTailReachesToolWithoutEasedHold() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            instrumentation.runOnMainSync { rows = rows + second }
            val samples = mutableListOf<ConnectorTailSample>()
            repeat(48) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val rail = line(pixels())
                val tip = rail.indexOfLast { it > lineContrast * .35f }
                samples += ConnectorTailSample(ui.mainClock.currentTime, (rail.lastIndex - tip).toFloat(),
                    rail.isNotEmpty() && rail.all { it >= lineContrast * .9f })
            }
            val tailDistance = with(density) { 4.dp.toPx() }
            val tail = samples.firstOrNull { !it.reached && it.remaining <= tailDistance }
            assertNotNull("must sample the painted connector's final four dp: $samples", tail)
            val arrived = samples.firstOrNull { it.reached }
            assertNotNull("painted connector must actually reach the tool: $samples", arrived)
            val frameMillis = samples[1].time - samples[0].time
            // Incoming is one of two equal clock parts and still uses the original 17dp anchor.
            val budget = 300f * 4f / (2f * 17f) + 2 * frameMillis
            assertTrue("painted connector must not linger before the tool springs in: $samples",
                arrived!!.time - tail!!.time <= budget)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testCollapsedReturnConsumesOnceButNewSnapshotsAndBackgroundStillAdvance() {
        var reads = 0
        val original = listOf(MessageContentUi.Tool(first), MessageContentUi.Text("note", "history"),
            MessageContentUi.Reasoning(ReportedReasoning("r", "done")), MessageContentUi.Tool(second))
        val steps = object : AbstractList<MessageContentUi>() {
            override val size = original.size
            override fun get(index: Int) = original[index].also { reads++ }
            override fun equals(other: Any?): Boolean = error("No structural comparison")
            override fun hashCode(): Int = error("No payload hashing")
        }
        val motions = WorkflowNodeMotions(steps)
        val entrances = WorkflowEntrances()
        entrances.suppressSteps(steps)
        assertEquals(2 * steps.size, reads)
        repeat(100) { motions.suppress(steps); entrances.suppressSteps(steps) }
        assertEquals(2 * steps.size, reads)
        assertFalse(entrances.enter("text:note", true))
        assertFalse(motions.connect(WorkflowEdge("tool:motion-a", "reasoning:r")))
        assertFalse(motions.connect(WorkflowEdge("reasoning:r", "tool:motion-b")))
        assertFalse(motions.terminalSeen("tool:motion-a"))
        assertTrue(motions.terminalSeen("tool:motion-b"))
        assertTrue(motions.terminalSeen("reasoning:r"))
        assertFalse(motions.reachedInBackground("tool:motion-a"))
        motions.suppressBackground(steps)
        assertTrue(motions.reachedInBackground("tool:motion-a"))
        val changed = listOf(MessageContentUi.Tool(first.copy(state = WorkStepState.FAILED)),
            MessageContentUi.Text("added", "new"))
        motions.suppress(changed); entrances.suppressSteps(changed)
        assertFalse(entrances.enter("text:added", true))
        assertFalse(motions.fail("tool:motion-a"))
        assertTrue(motions.complete("tool:motion-a"))
        val edge = WorkflowEdge("tool:motion-b", "tool:new")
        assertTrue(motions.connect(edge)); assertFalse(motions.connect(edge))
        assertTrue(motions.appear("tool:new")); assertFalse(motions.appear("tool:new"))
    }

    fun testStableToolEntrySkipsUnrelatedTailPublicationsAndKeepsItsRail() {
        rows = listOf(WorkStepUi("motion-a", "读取文件", "", WorkStepState.OK),
            WorkStepUi("motion-b", "整理结果", "", WorkStepState.OK))
        val motions = WorkflowNodeMotions(content())
        val scope = WorkflowVisualScope(true)
        val firstEntries = java.util.concurrent.atomic.AtomicInteger()
        val publications = java.util.concurrent.atomic.AtomicInteger()
        val entrances = WorkflowEntrances()
        val countEntry: (String) -> Unit = { if (it == "tool:motion-a") firstEntries.incrementAndGet() }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                density = LocalDensity.current
                background = conversationColors().surface.copy(alpha = 1f)
                success = conversationColors().success
                lineContrast = distance(conversationColors().line.compositeOver(background), background)
                Column(Modifier.safeDrawingPadding()) {
                    Box(Modifier.width(300.dp).background(background).testTag("motion-raster")) {
                        CompositionLocalProvider(LocalWorkflowNodeMotions provides motions, LocalWorkflowVisualScope provides scope) {
                            val snapshot = content()
                            androidx.compose.runtime.SideEffect { publications.incrementAndGet() }
                            MessageContent(snapshot, null, markdown = false, flowRunning = true, workflowTimeline = true,
                                entryBody = rememberWorkflowDetailEntry(entrances, stopped = false, onEntryCommitted = countEntry))
                        }
                    }
                }
            } } }
            ui.waitForIdle()
            val raster = ui.onNodeWithTag("motion-raster")
            val initial = raster.captureToImage()
            val before = firstEntries.get()
            val started = publications.get()
            assertTrue(before > 0)
            repeat(12) { revision ->
                change(listOf(rows.first().copy(), rows.last().copy(detail = "revision-$revision")))
            }
            assertTrue(publications.get() >= started + 12)
            android.util.Log.i("DaiyuWorkflowEntry", "tail_publications=${publications.get() - started} first_extra=${firstEntries.get() - before}")
            assertEquals("unrelated receipts must not re-enter the unchanged tool wrapper", before, firstEntries.get())
            val after = raster.captureToImage()
            assertEquals(initial.width, after.width)
            assertEquals(initial.height, after.height)
            assertEquals(line(initial.toPixelMap()), line(after.toPixelMap()))
            assertTrue(green(after.toPixelMap()) > 0f)
            change(rows + WorkStepUi("motion-c", "写入摘要", "", WorkStepState.OK))
            ui.mainClock.advanceTimeBy(1_000)
            ui.waitForIdle()
            val appended = raster.captureToImage()
            assertTrue(appended.height > after.height)
            assertTrue(coverage(appended.toPixelMap(), success, "tool-step:motion-c") > 0f)
            // A later revision of the first row itself must not be hidden by wrapper reuse.
            change(listOf(rows.first().copy(name = "读取新文件")) + rows.drop(1))
            ui.onNodeWithText("读取新文件", useUnmergedTree = true).assertIsDisplayed()
            val dir = java.io.File(requireNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/workflow-prefix")
            check(dir.mkdirs() || dir.isDirectory)
            for ((name, image) in listOf("initial" to initial, "updated" to after, "appended" to appended)) {
                java.io.File(dir, "$name.png").outputStream().use { out ->
                    check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                }
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testInitialHistoryIsAlreadyComplete() {
        rows = listOf(first.copy(state = WorkStepState.OK), second)
        ui.mainClock.autoAdvance = false
        try {
            show()
            val before = line(pixels())
            val completed = green(pixels())
            val initialBody = bodyInk(pixels())
            assertTrue("historical tool body is immediately visible", initialBody > 1f)
            assertTrue(before.isNotEmpty() && before.all { it > .005f })
            assertTrue(completed > 0)
            assertTrue("historical target glyph is not delayed", coverage(pixels(), success, "tool-step:motion-b") > 0f)
            ui.mainClock.advanceTimeBy(64)
            assertEquals(completed, green(pixels()), .01f)
            assertEquals(before, line(pixels()))
            assertEquals(initialBody, bodyInk(pixels()), .03f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testZeroScaleSettlesNewCompletionAndConnection() {
        scale.factor = 0f
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(listOf(first.copy(state = WorkStepState.OK), second))
            repeat(4) { ui.mainClock.advanceTimeByFrame() }
            val completed = green(pixels())
            val connected = line(pixels())
            assertTrue(completed > 0)
            assertTrue("zero scale must settle the gated target too", coverage(pixels(), success, "tool-step:motion-b") > 0f)
            assertTrue("zero scale must settle tool body too", bodyInk(pixels()) > 1f)
            val zeroBody = operationPixels(pixels())
            assertTrue(connected.isNotEmpty() && connected.all { it > .005f })
            ui.mainClock.advanceTimeBy(1_000)
            assertEquals(completed, green(pixels()), .01f)
            assertEquals(connected, line(pixels()))
            assertFalse("zero scale body stays settled", changed(zeroBody, operationPixels(pixels())))
        } finally { scale.factor = 1f; ui.mainClock.autoAdvance = true }
    }

    private fun glyph(p: PixelMap, tag: String = "tool-step:motion-a"): List<Color> {
        val raster = ui.onNodeWithTag("motion-raster").fetchSemanticsNode().physicalBounds()
        val row = ui.onNodeWithTag(tag).fetchSemanticsNode().physicalBounds()
        val x = row.left - raster.left
        val y = row.top - raster.top + with(density) { 17.dp.toPx() }
        val size = with(density) { 10.dp.toPx() }
        val timeline = ui.onAllNodesWithTag("workflow-timeline-extent").fetchSemanticsNodes()
            .singleOrNull()?.physicalBounds()
        val clip = timeline?.intersect(raster) ?: raster
        return (ceil(y).toInt() until floor(y + size).toInt()).flatMap { j ->
            (ceil(x).toInt() until floor(x + size).toInt()).map { i ->
                if (raster.left + i < clip.left || raster.left + i >= clip.right ||
                    raster.top + j < clip.top || raster.top + j >= clip.bottom) background
                else pixel(p, i, j)
            }
        }
    }

    private fun changed(before: List<Color>, after: List<Color>) =
        before.zip(after).sumOf { (a, b) -> distance(a, b).toDouble() } > .1

    fun testWaitingToolRotatesAndPausingStopsWhenPaused() {
        ui.mainClock.autoAdvance = false
        try {
            show()
            ui.onNodeWithTag("workflow-waiting:tool:motion-a").assertExists()
            val before = glyph(pixels())
            ui.mainClock.advanceTimeBy(160)
            assertTrue("pending tool must rotate rather than show a solid ring", changed(before, glyph(pixels())))
            change(listOf(first.copy(activity = ToolActivityUi.WAITING)))
            val waiting = glyph(pixels())
            ui.mainClock.advanceTimeBy(160)
            assertTrue("waiting tool must rotate", changed(waiting, glyph(pixels())))
            change(listOf(first.copy(activity = ToolActivityUi.PAUSED)))
            ui.onNodeWithTag("workflow-waiting:tool:motion-a").assertDoesNotExist()
            val paused = glyph(pixels())
            ui.mainClock.advanceTimeBy(160)
            assertFalse("paused tool must not keep spinning", changed(paused, glyph(pixels())))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testActiveReasoningRotatesAndCompletionRemovesSpinner() {
        ui.mainClock.autoAdvance = false
        try {
            show(thought = true)
            ui.onNodeWithTag("workflow-waiting:reasoning:motion-r").assertExists()
            val before = glyph(pixels(), "work-reasoning:motion-r")
            ui.mainClock.advanceTimeBy(160)
            assertTrue("active thought must rotate", changed(before, glyph(pixels(), "work-reasoning:motion-r")))
            instrumentation.runOnMainSync { reasoning = reasoning.copy(activeSinceNanos = null) }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithTag("workflow-waiting:reasoning:motion-r").assertDoesNotExist()
            val complete = glyph(pixels(), "work-reasoning:motion-r")
            ui.mainClock.advanceTimeBy(160)
            assertFalse(changed(complete, glyph(pixels(), "work-reasoning:motion-r")))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testFailedToolPopsInAsRedCrossAndThenStaysStill() {
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(listOf(first.copy(state = WorkStepState.FAILED, activity = ToolActivityUi.FAILED)))
            ui.onNodeWithTag("workflow-waiting:tool:motion-a").assertDoesNotExist()
            ui.onNodeWithContentDescription("执行失败").assertExists()
            ui.mainClock.advanceTimeBy(48)
            val middle = coverage(pixels(), error)
            ui.mainClock.advanceTimeBy(1_000)
            val complete = coverage(pixels(), error)
            assertTrue("red failure glyph must have an animated intermediate frame, middle=$middle final=$complete",
                middle > 0f && middle < complete)
            val end = glyph(pixels())
            ui.mainClock.advanceTimeBy(160)
            assertFalse(changed(end, glyph(pixels())))
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTerminalFlowAndZeroScaleDoNotKeepSpinnerMoving() {
        scale.factor = 0f
        ui.mainClock.autoAdvance = false
        try {
            show()
            repeat(4) { ui.mainClock.advanceTimeByFrame() }
            val disabled = glyph(pixels())
            ui.mainClock.advanceTimeBy(160)
            assertFalse("zero motion scale must draw a static loading arc", changed(disabled, glyph(pixels())))
            instrumentation.runOnMainSync { flowRunning = false }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.onNodeWithTag("workflow-waiting:tool:motion-a").assertDoesNotExist()
        } finally { scale.factor = 1f; ui.mainClock.autoAdvance = true }
    }

    fun testDisablingAnIncomingConnectorConsumesItWithoutReplay() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        narrationText = "Narration between tool nodes."
        ui.mainClock.autoAdvance = false
        try {
            show()
            change(rows + second)
            ui.mainClock.advanceTimeBy(48)
            val growing = line(pixels())
            assertTrue("must disable an actually growing connector", growing.any { it > lineContrast * .35f } &&
                growing.any { it < lineContrast * .9f })
            instrumentation.runOnMainSync { motionEnabled = false }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            val consumed = line(pixels())
            assertTrue("disabled connector must be complete in its first displayed frame", consumed.isNotEmpty() &&
                consumed.all { it >= lineContrast * .9f })
            instrumentation.runOnMainSync { motionEnabled = true }
            repeat(24) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                assertEquals("consumed connector must not retreat or replay", consumed, line(pixels()))
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testFailureArrivingDuringDisclosureExitIsConsumedWithoutReplay() {
        rows = listOf(first.copy(state = WorkStepState.OK))
        ui.mainClock.autoAdvance = false
        try {
            show()
            instrumentation.runOnMainSync { motionEnabled = false }
            change(rows + second.copy(state = WorkStepState.FAILED, activity = ToolActivityUi.FAILED))
            val immediateLine = line(pixels())
            assertTrue("disabled entrance must expose a complete connector", immediateLine.isNotEmpty() &&
                immediateLine.all { it >= lineContrast * .9f })
            val immediate = coverage(pixels(), error, "tool-step:motion-b")
            assertTrue(immediate > 0f)
            val immediateBody = bodyInk(pixels())
            assertTrue(immediateBody > 1f)
            instrumentation.runOnMainSync { motionEnabled = true }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            assertEquals("re-enabling must not replay the consumed connector", immediateLine, line(pixels()))
            assertEquals(immediate, coverage(pixels(), error, "tool-step:motion-b"), .01f)
            ui.mainClock.advanceTimeBy(160)
            assertEquals("re-enabling must not replay the consumed connector", immediateLine, line(pixels()))
            assertEquals(immediate, coverage(pixels(), error, "tool-step:motion-b"), .01f)
            assertEquals(immediateBody, bodyInk(pixels()), .03f)
        } finally { ui.mainClock.autoAdvance = true }
    }

}
