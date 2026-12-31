package app.daiyu.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.test.InstrumentationTestCase
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionOnScreen
import kotlin.math.roundToInt
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.conversation.ShortTableTrial
import app.daiyu.android.ui.screens.chat.conversation.ClearanceText
import app.daiyu.android.ui.screens.chat.conversation.LocalMarkdownInk
import app.daiyu.android.ui.screens.chat.conversation.LocalMarkdownPaintPublication
import app.daiyu.android.ui.screens.chat.conversation.LocalMarkdownTableViewport
import app.daiyu.android.ui.screens.chat.conversation.LocalReplyCursorDetached
import app.daiyu.android.ui.screens.chat.conversation.LocalReplyPlayback
import app.daiyu.android.ui.screens.chat.conversation.LocalSealedTableBody
import app.daiyu.android.ui.screens.chat.conversation.MarkdownTypingSource
import app.daiyu.android.ui.screens.chat.conversation.SealedTableBody
import app.daiyu.android.ui.screens.chat.conversation.LocalStreamingTextClearance
import app.daiyu.android.ui.screens.chat.conversation.MarkdownInk
import app.daiyu.android.ui.screens.chat.conversation.MarkdownPaintPublication
import app.daiyu.android.ui.screens.chat.conversation.MarkdownTableViewport
import app.daiyu.android.ui.screens.chat.conversation.ParsedMessageMarkdown
import app.daiyu.android.ui.screens.chat.conversation.ReplyPlayback
import app.daiyu.android.ui.screens.chat.conversation.ReplyPresentationControl
import app.daiyu.android.ui.screens.chat.conversation.StreamingTextClearance
import app.daiyu.android.ui.screens.chat.conversation.markdownBlocksDisplayText
import app.daiyu.android.ui.screens.chat.conversation.markdownTableCellOffsets
import java.io.File
import java.util.UUID

/** Run in isolation on a disposable API 34 emulator, never during heap or frame collection. */
@Suppress("DEPRECATION")
class MarkdownAdmissionVisualTest : InstrumentationTestCase() {
    private fun <T> main(block: () -> T) = syntheticMain(instrumentation, block)

    private fun await(label: String, test: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!main(test)) {
            check(System.nanoTime() < end) { label }
            Thread.sleep(25)
        }
    }

    fun testReleaseWithoutResizingPaintsFullText() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" &&
            instrumentation.context.packageName == "${target.packageName}.test")
        check(Build.VERSION.SDK_INT == 34 && target.applicationInfo.isProfileableByShell)
        val app = target.applicationContext as ChatApplication
        val original = main { app.controller }
        await("original_controller_not_ready") { original.ready }
        PerformanceFixture(target, UUID.randomUUID().toString()).use { fixture ->
            // Use the same isolated returning-visitor setup as the replay. A first-run
            // Dialog is a separate window and can still cover an already drawn Compose leaf.
            val prefs = fixture.context.getSharedPreferences(ChatOnboarding.PREFERENCES, Context.MODE_PRIVATE)
            val visitor = ChatOnboarding(prefs) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(!ChatOnboarding(fixture.context).needsGuide)
            check(fixture.context.getSharedPreferences("release-reminders", Context.MODE_PRIVATE).edit()
                .putBoolean("auto_check_releases", false).commit())
            await("visual_controller_not_ready") { fixture.controller.ready && fixture.controller.problem == null }
            main { app.controller = fixture.controller }
            try {
                val activity = instrumentation.startActivitySync(Intent(target, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                try {
                    verifyAndCapture(target, activity)
                    val rows = wideReturn(activity, bands = false)
                    try {
                        val groups = wideReturn(activity, bands = true)
                        try {
                            for (i in rows.indices) if (!rows[i].sameAs(groups[i])) {
                                rejectWide("wide_policy_pixels_$i", listOf(rows[i], groups[i]))
                            }
                            val ordinary = wideReturn(activity, bands = null)
                            try {
                                val root = checkNotNull(target.getExternalFilesDir("db-replay"))
                                for (i in groups.indices) {
                                    if (!ordinary[i].sameAs(groups[i])) {
                                        rejectWide("wide_default_pixels_$i", listOf(ordinary[i], groups[i]))
                                    }
                                    File(root, "wide-$i.png").outputStream().use {
                                        check(ordinary[i].compress(Bitmap.CompressFormat.PNG, 100, it))
                                    }
                                }
                            } finally { ordinary.forEach { it.recycle() } }
                        } finally { groups.forEach { it.recycle() } }
                    } finally { rows.forEach { it.recycle() } }
                }
                finally {
                    main { activity.finish() }
                    await("visual_activity_not_destroyed") { activity.isDestroyed }
                }
            } finally { main { app.controller = original } }
        }
    }

    // Only the original synthetic crops, after a mismatch. No recapture,
    // pixel tolerance, or promotion of failure evidence to accepted output.
    private fun rejectWide(reason: String, frames: List<Bitmap>): Nothing {
        val failure = IllegalStateException(reason)
        try {
            val root = checkNotNull(instrumentation.targetContext.getExternalFilesDir("db-replay"))
            frames.forEachIndexed { i, frame ->
                File(root, "rejected-wide-$i.png").outputStream().use {
                    check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } catch (e: Exception) { failure.addSuppressed(e) }
        throw failure
    }

    // Additional emulator-only check. The original two-column capture cannot exercise
    // the guarded wide-row path. Retire a complete screenful, then come back to it.
    private fun wideReturn(activity: MainActivity, bands: Boolean?): List<Bitmap> {
        val policy = when (bands) { false -> "row"; true -> "band"; null -> "default" }
        val trial = bands?.let { ShortTableTrial(it, visual = true) }
        val text = buildString {
            append("|项目|进度|开始|结束|人员|备注|\n|---|---|---|---|---|---|\n")
            repeat(48) { append("|项目$it|已完成|周一|周五|甲组|归档|\n") }
            append("\nDone.")
        }
        val blocks = MarkdownParser.parse(text)
        val ink = MarkdownInk(0).apply { restorePrefix(markdownBlocksDisplayText(blocks).length); detached = true }
        val control = ReplyPlayback(ReplyPresentationControl("wide", true), false)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        val mounted = mutableStateOf(false)
        val step = mutableIntStateOf(0)
        var placed = -1
        var drawn = -1
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        val shots = ArrayList<Bitmap>()
        main { check(ShortTableTrial.current == null); trial?.enter() }
        try {
            main {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                        if (mounted.value) Box(Modifier.fillMaxSize().background(Color.White).padding(36.dp)) {
                            Layout(content = {
                                CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                                    LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                                    LocalReplyPlayback provides control, LocalReplyCursorDetached provides true,
                                    LocalMarkdownPaintPublication provides publication) {
                                    Box { ParsedMessageMarkdown(text, blocks) }
                                }
                            }, modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth().height(320.dp)
                                .clipToBounds().drawWithContent {
                                    drawContent()
                                    drawn = placed
                                }.onPlaced {
                                    list = it
                                    guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
                                }) { items, constraints ->
                                val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                                layout(constraints.maxWidth, constraints.maxHeight) {
                                    val n = step.intValue
                                    child.placeRelative(0, if (n == 1) constraints.maxHeight - child.height else 0)
                                    placed = n
                                }
                            }
                        }
                    }
                }
            }
            repeat(3) { n ->
                // A submitted buffer is not necessarily the one SurfaceFlinger has
                // latched. Join the *same* traversal, without requesting a second
                // draw or sampling the screen until both receipts have arrived.
                val committed = java.util.concurrent.CountDownLatch(2)
                var queued = false
                main {
                    val decor = activity.window.decorView
                    val tree = decor.viewTreeObserver
                    tree.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (placed == n) {
                                tree.removeOnPreDrawListener(this)
                                val transaction = android.view.SurfaceControl.Transaction()
                                transaction.addTransactionCommittedListener(activity.mainExecutor) {
                                    transaction.close()
                                    committed.countDown()
                                }
                                queued = decor.rootSurfaceControl?.applyTransactionOnDraw(transaction) == true
                                if (!queued) transaction.close()
                                tree.registerFrameCommitCallback { decor.postOnAnimation { committed.countDown() } }
                            }
                            return true
                        }
                    })
                    mounted.value = true
                    step.intValue = n
                }
                check(committed.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    if (main { queued }) "wide_not_submitted_${policy}_$n" else "wide_no_transaction_${policy}_$n"
                }
                instrumentation.waitForIdleSync()
                val bounds = main {
                    check(queued && drawn == n && placed == n) { "wide_not_drawn_${policy}_$n" }
                    val node = checkNotNull(list)
                    check(node.isAttached && activity.hasWindowFocus() && viewport.returns.held == 0 && !publication.ready)
                    check(ShortTableTrial.current === trial)
                    trial?.verify()
                    val position = node.positionOnScreen()
                    android.graphics.Rect(position.x.roundToInt(), position.y.roundToInt(),
                        position.x.roundToInt() + node.size.width, position.y.roundToInt() + node.size.height)
                }
                val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    shots.add(Bitmap.createBitmap(image, bounds.left, bounds.top, bounds.width(), bounds.height()))
                } finally { image.recycle() }
            }
            if (shots[0].sameAs(shots[1])) rejectWide("wide_not_moved_$policy", shots)
            if (!shots[0].sameAs(shots[2])) rejectWide("wide_return_pixels_$policy", shots)
            // Equal but empty openings/returns cannot certify a table either.
            for ((i, shot) in shots.withIndex()) {
                val pixels = IntArray(shot.width * shot.height)
                val readable = if (shot.config == Bitmap.Config.HARDWARE)
                    checkNotNull(shot.copy(Bitmap.Config.ARGB_8888, false)) else shot
                try { readable.getPixels(pixels, 0, shot.width, 0, 0, shot.width, shot.height) }
                finally { if (readable !== shot) readable.recycle() }
                if (pixels.all { it == pixels[0] }) rejectWide("wide_solid_${policy}_$i", shots)
            }
            return shots
        } finally {
            try {
                main { mounted.value = false }
                await("wide_unmounted_$policy") { publication.ready && viewport.returns.held == 0 }
            } finally { main { trial?.leave() } }
        }
    }

    private fun verifyAndCapture(target: Context, activity: MainActivity) {
        val clearance = StreamingTextClearance()
        val publication = MarkdownPaintPublication()
        val source = "|阶段|状态|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|\n\n以上为本次进度。"
        val blocks = MarkdownParser.parse(source)
        // Take the paragraph from the parsed fixture, not a duplicate label. The
        // detached table below must still have no second draw owner.
        val paragraph = markdownBlocksDisplayText(blocks.drop(1))
        check(paragraph == "以上为本次进度。")
        val sample = AnnotatedString("Markdown text\nLine stays visible\nFinal line is painted\n" + paragraph)
        var bodyBounds: android.graphics.Rect? = null
        var viewport: LayoutCoordinates? = null
        var guarded = true
        fun publish(coordinates: LayoutCoordinates) {
            clearance.update(coordinates, coordinates, offset = 0,
                clearance = if (guarded) coordinates.size.height else 0, height = 0,
                protect = guarded, clampToViewport = true)
        }
        val table = blocks.first() as MarkdownBlock.Table
        val cellStarts = markdownTableCellOffsets(table)
        val last = cellStarts.last().last()
        val full = markdownBlocksDisplayText(blocks).length
        val frontier = mutableIntStateOf(full)
        val ink = MarkdownInk(full)
        val tableView = MarkdownTableViewport { null }
        // A second mount uses the same table, with its actual body offset
        // strictly behind both cursors. No other leaf can hold this debt.
        val detachedCase = mutableStateOf(false)
        val parked = mutableStateOf(true)
        val bodySource = MarkdownTypingSource("table-body", source)
        val sealedPermit = mutableStateOf<SealedTableBody?>(null)
        val owner = MarkdownInk(full, bodySource).apply { detached = true }
        // The preceding route already painted all eight cells. A fresh owner cannot
        // satisfy the sealed return check with those old paintedEnds.
        val sealedOwner = MarkdownInk(full, bodySource)
        val detachedPublication = MarkdownPaintPublication().apply { active = true; inks[bodySource.id] = owner }
        val detachedGuard = StreamingTextClearance()
        val playback = ReplyPlayback(ReplyPresentationControl("table", initiallyLive = true), runtimePaused = false)
        var gridBounds: android.graphics.Rect? = null
        var list: LayoutCoordinates? = null
        val detachedView = MarkdownTableViewport { list }
        val tableSource = source.substringBefore("\n\n")
        val tableBlocks = listOf(table)
        val clock = ScrollTextTiming.RowClock()
        val timing = ScrollTextTiming().also { it.rowClock = clock }
        var painted = -1
        var measured = 0
        main {
            activity.setContent {
                CompositionLocalProvider(LocalStreamingTextClearance provides clearance,
                    LocalMarkdownPaintPublication provides publication) {
                    Box(Modifier.fillMaxSize().background(Color.White).padding(36.dp)) {
                        Box(Modifier.widthIn(max = 288.dp).fillMaxWidth().height(156.dp)
                            .background(Color(0xffF0F4FA)).onGloballyPositioned {
                                viewport = it
                                publish(it)
                            }) {
                            ClearanceText(sample, 0, Modifier.fillMaxWidth().padding(12.dp).onGloballyPositioned { node ->
                                val position = node.positionOnScreen()
                                val x = position.x.roundToInt()
                                val y = position.y.roundToInt()
                                bodyBounds = android.graphics.Rect(x, y, x + node.size.width, y + node.size.height)
                            },
                                TextStyle(color = Color(0xff25324A), fontSize = 18.sp, lineHeight = 28.sp))
                        }
                    }
                }
                // Keep the guarded paragraph separate from the table. Mount the
                // native table before the immutable ink endpoint, then revoke and
                // restore its last row without replacing its selection owner.
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                    Box(Modifier.fillMaxSize().padding(start = 36.dp, end = 36.dp, top = 208.dp)) {
                        if (detachedCase.value) {
                            CompositionLocalProvider(LocalMarkdownTableViewport provides detachedView,
                                LocalReplyCursorDetached provides true, LocalReplyPlayback provides playback,
                                LocalStreamingTextClearance provides detachedGuard,
                                LocalSealedTableBody provides sealedPermit.value,
                                LocalMarkdownPaintPublication provides detachedPublication,
                                LocalMarkdownInk provides (if (sealedPermit.value == null) owner else sealedOwner)) {
                                Layout(content = {
                                    Box(Modifier.onGloballyPositioned { node ->
                                        val topLeft = node.positionOnScreen()
                                        val x = topLeft.x.roundToInt()
                                        val y = topLeft.y.roundToInt()
                                        gridBounds = android.graphics.Rect(x, y, x + node.size.width, y + node.size.height)
                                    }) { ParsedMessageMarkdown(tableSource, tableBlocks) }
                                },
                                    modifier = Modifier.widthIn(max = 288.dp).fillMaxWidth().height(232.dp)
                                        .clipToBounds().onPlaced {
                                            list = it
                                            detachedGuard.update(it, it, 0, 0, it.size.height,
                                                protect = false, clampToViewport = true)
                                        }) { items, constraints ->
                                    val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                                    layout(child.width, constraints.maxHeight) {
                                        child.placeRelative(0, if (parked.value) constraints.maxHeight + 180.dp.roundToPx() else 0)
                                    }
                                }
                            }
                        } else CompositionLocalProvider(LocalMarkdownTableViewport provides tableView, LocalMarkdownInk provides ink) {
                            Layout(content = { Box { ParsedMessageMarkdown(source, blocks, visibility = frontier) } },
                                modifier = Modifier.widthIn(max = 288.dp).fillMaxWidth().drawWithContent {
                                    drawContent()
                                    painted = frontier.intValue
                                }) { items, constraints ->
                                val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                                layout(child.width, minOf(constraints.maxHeight, child.height)) {
                                    child.placeRelative(0, 0)
                                    measured = child.height
                                }
                            }
                        }
                    }
                }
            }
        }
        await("guarded_leaf_has_paint_debt") {
            viewport?.isAttached == true && activity.hasWindowFocus() && !publication.ready
        }
        val initial = main { checkNotNull(viewport) }
        val size = main {
            val before = initial.size
            guarded = false
            publish(initial) // update only the guard, not the text, style, or constraints
            before
        }
        await("released_leaf_owes_actual_draw") {
            viewport === initial && initial.size == size && activity.hasWindowFocus() && publication.ready
        }
        await("table_full") { painted == full && measured > 0 }
        val originalHeight = main { measured }
        main { frontier.intValue = markdownTableCellOffsets(table).last().first() }
        await("table_short") { painted == frontier.intValue && measured in 1 until originalHeight }
        val shortHeight = main { measured }
        main { frontier.intValue = last + 1 }
        await("table_partial") { painted == last + 1 && measured > shortHeight }
        main { frontier.intValue = full }
        await("table_return") { painted == full && measured == originalHeight && publication.ready && activity.hasWindowFocus() }
        val submitted = java.util.concurrent.CountDownLatch(1)
        ScrollTextTiming.beginReplay(timing)
        try {
            main { detachedCase.value = true }
            await("detached_prefix_deferred") { clock.belowWindow()[2] >= 4 && !detachedPublication.ready }
            main {
                check(clock.snapshot()[0] == 0L && !owner.hasPaintedGlyph) { "detached_early_mount" }
                check(owner.diagnosticDrawCursor < 0.0) { "detached_early_receipt" }
                parked.value = false
            }
            await("detached_prefix_drawn") {
                // All eight cells in this fixture contain two glyphs. A header-only
                // draw or a placement without text cannot satisfy this assertion.
                clock.snapshot()[0] == 4L && detachedPublication.ready && owner.hasPaintedGlyph &&
                    cellStarts.all { row -> row.all { owner.paintedLength(it) == 2 } }
            }
            val cuts = main { clock.belowWindow()[1].also { parked.value = true } }
            await("detached_prefix_parked_again") { clock.belowWindow()[1] > cuts && !detachedPublication.ready }
            // No resizing or scroll. Handing the same cursor back to the
            // foreground must unpark even while the editor fence is absent.
            main { owner.detached = false }
            await("foreground_restores_offscreen_rows") {
                clock.snapshot()[ScrollTextTiming.Admission.RETURNED.ordinal * 4] >= 4L
            }
            main { parked.value = false }
            await("foreground_native_draw") {
                detachedPublication.ready && publication.ready && activity.hasWindowFocus()
            }
            // Pause must use eager native measurement even if the same cursor
            // is returned to the detached lane below the clip.
            val pausedBefore = main {
                val before = timing.tableWorkSnapshot()[5 + 7]
                playback.control.pause(true)
                owner.detached = true
                parked.value = true
                before
            }
            await("detached_pause_native") { timing.tableWorkSnapshot()[5 + 7] > pausedBefore }
            val pausedCuts = main { clock.belowWindow()[1].also { playback.control.pause(false) } }
            await("detached_resume_deferred") { clock.belowWindow()[1] > pausedCuts && !detachedPublication.ready }
            main { parked.value = false }
            await("detached_resume_drawn") { detachedPublication.ready && activity.hasWindowFocus() }
            // Completed earlier sections release their own cursor but the route is
            // still detached. Keep the blocker until the native rows come back.
            val liveCuts = main {
                owner.detached = false
                detachedPublication.inks[bodySource.id] = sealedOwner
                sealedPermit.value = SealedTableBody(bodySource, full)
                parked.value = true
                clock.belowWindow()[1]
            }
            await("sealed_prefix_blocked") { !detachedPublication.ready && clock.belowWindow()[1] == liveCuts }
            val returned = main {
                check(!sealedOwner.hasPaintedGlyph && sealedOwner.diagnosticDrawCursor < 0.0) { "sealed_early_draw" }
                val count = clock.snapshot()[ScrollTextTiming.Admission.RETURNED.ordinal * 4]
                // A draw receipt alone does not mean that the display has
                // presented the returned rows. Observe submission, never force
                // a redraw or accept a second screenshot on an empty frame.
                val decor = activity.window.decorView
                check(decor.isHardwareAccelerated)
                val tree = decor.viewTreeObserver
                tree.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (!parked.value && clock.snapshot()[ScrollTextTiming.Admission.RETURNED.ordinal * 4] >= count + 4L) {
                            tree.removeOnPreDrawListener(this)
                            tree.registerFrameCommitCallback {
                                decor.postOnAnimation { submitted.countDown() }
                            }
                        }
                        return true
                    }
                })
                parked.value = false
                count
            }
            await("sealed_prefix_returned") {
                clock.snapshot()[ScrollTextTiming.Admission.RETURNED.ordinal * 4] >= returned + 4L &&
                    detachedPublication.ready && sealedOwner.hasPaintedGlyph &&
                    cellStarts.all { row -> row.all { sealedOwner.paintedLength(it) == 2 } }
            }
        } finally { ScrollTextTiming.endReplay(timing) }
        check(submitted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "returned_frame_not_submitted" }
        instrumentation.waitForIdleSync()
        val (bounds, body) = main { checkNotNull(gridBounds) to checkNotNull(bodyBounds) }
        val original = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val width = minOf(original.width, 480)
            val scaled = Bitmap.createScaledBitmap(original, width,
                (original.height.toLong() * width / original.width).toInt(), true)
            try {
                val output = File(checkNotNull(target.getExternalFilesDir("db-replay")), "markdown-admission.png")
                output.outputStream().use { check(scaled.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { if (scaled !== original) scaled.recycle() }
            verifyReturnedGrid(original, bounds, body)
        } finally { original.recycle() }
    }

    // Only this light-theme, two-column fixture: four equal-height single-line
    // rows. Inspect the actual screen, not the layer or the text layout result.
    private fun verifyReturnedGrid(screen: Bitmap, bounds: android.graphics.Rect, body: android.graphics.Rect) {
        check(!bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= screen.width && bounds.bottom <= screen.height) { "returned_grid_bounds" }
        val image = checkNotNull(screen.copy(Bitmap.Config.ARGB_8888, false))
        try {
            check(!body.isEmpty && body.left >= 0 && body.top >= 0 && body.right <= image.width &&
                body.bottom <= bounds.top) { "released_body_bounds" }
            // The emulator uses 4 single lines at a fixed 28sp line height. Check
            // inside each line (not a border or ink spilled from an adjacent line).
            for (line in 0..3) {
                val top = body.top + line * body.height() / 4
                val bottom = body.top + (line + 1) * body.height() / 4
                val inset = (bottom - top) / 5
                var dark = 0
                for (y in top + inset until bottom - inset) for (x in body.left until body.right) {
                    if (android.graphics.Color.green(image.getPixel(x, y)) < 150) dark++
                }
                check(dark >= 20) { "released_body_line_$line" }
            }
            val width = bounds.width()
            val height = bounds.height()
            val pixels = IntArray(width * height)
            image.getPixels(pixels, 0, width, bounds.left, bounds.top, width, height)
            fun green(x: Int, y: Int) = android.graphics.Color.green(pixels[y * width + x])
            for (row in 0..3) for (column in 0..1) {
                val left = column * width / 2
                val top = row * height / 4
                val bottom = (row + 1) * height / 4
                var ink = 0
                for (y in top + 2 until bottom - 2) for (x in left + 2 until left + width / 2 - 2) {
                    if (green(x, y) < 150) ink++
                }
                check(ink >= 8) { "returned_grid_cell_${row}_$column" }
            }
            check((maxOf(0, height - 3) until height).any { y ->
                (0 until width).count { x -> green(x, y) < 249 } > width * 3 / 4
            }) { "returned_grid_bottom" }
        } finally { image.recycle() }
    }
}
