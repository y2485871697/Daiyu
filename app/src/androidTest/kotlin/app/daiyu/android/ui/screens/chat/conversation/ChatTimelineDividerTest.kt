package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.timeline.*
import app.daiyu.android.ui.app.AgentAppTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs

class ChatTimelineDividerTest : WiredActivityTestCase() {
    private val anchor = TimelineAnchor("conversation", "run", "message", 0)
    override val requiresWindowDraw: Boolean = true

    fun testCompressionBeforeFirstOutputStaysBetweenRequestAndGrowingReply() {
        val context = app.daiyu.android.testContext(activity, "before-output-${java.util.UUID.randomUUID()}-")
        val db = app.daiyu.android.storage.ConversationDatabase(context)
        try {
            val id = db.create("default").id
            val question = "继续检查内存占用"
            val user = Message(MessageId("request"), id, RunId("current"), "user",
                listOf(MessageBlock.Text("question", question)), RunStatus.COMPLETED)
            val blank = Message(MessageId("reply"), id, user.runId, "assistant", emptyList(), RunStatus.RUNNING)
            val old = blank.copy(id = MessageId("old-answer"), runId = RunId("old"), blocks = user.blocks)
            db.send(user.copy(id = MessageId("old-question"), runId = old.runId), old)
            db.save(old.copy(status = RunStatus.COMPLETED))
            db.send(user, blank)
            val service = app.daiyu.android.context.ContextService(context, db)
            val summary = user.copy(id = MessageId("summary-before-output"), runId = RunId("summary-before-output"),
                blocks = listOf(MessageBlock.Text("summary", app.daiyu.android.context.SummaryCheckpoint.frame("历史摘要"))))
            val checkpoint = app.daiyu.android.domain.runtime.RunCheckpoint(blank,
                listOf(summary, user, blank.copy(status = RunStatus.COMPLETED)),
                app.daiyu.android.domain.runtime.ExecutionPhase.BOUNDARY,
                context = app.daiyu.android.domain.runtime.RunContextCheckpoint(compactions = 1))
            val attempt = CompressionActivity("before-output", id.value, 2, null, runId = user.runId.value,
                anchor = TimelineAnchor.at(listOf(blank), 0))
            service.publishRunCompression(db.writableDatabase, checkpoint, null, attempt)
            val entries = service.timeline(id)
            assertEquals(TimelineAnchor.at(listOf(user), 0), entries.single().anchor)
            fun mapped(reply: Message) = ChatTurnMapper.map(listOf(user, reply), boundariesAfter = workflowBoundaries(entries))
            var turns by mutableStateOf(mapped(blank))
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().background(MiuixTheme.colorScheme.background)) {
                    ChatMessageList(turns, ChatScreenActions(), timeline = entries)
                }
            } } }
            val divider = ui.onNodeWithTag("timeline:before-output")
            awaitUniqueTag("timeline:before-output")
            val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/before-output").apply { mkdirs() }
            val body = "先核对后台任务。"
            val first = blank.copy(blocks = listOf(MessageBlock.Text("first", body)))
            val next = first.copy(blocks = first.blocks + MessageBlock.Tool(
                ToolInvocation(ToolCallId("check"), "lookup", "{}"), "done"))
            for ((index, reply) in listOf(first, next).withIndex()) {
                val rows = mapped(reply)
                assertFalse((rows.last() as ChatTurnUi.Assistant).workflowPrefixSealed)
                mainThread { turns = rows }
                val text = ui.onNodeWithText(body, useUnmergedTree = true)
                ui.waitUntil(5000) { text.isDisplayed() && (index == 0 || ui.onNodeWithTag("work-process-header").isDisplayed()) }
                awaitVisualIdle()
                val bounds = divider.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(ui.onNodeWithText(question, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom <= bounds.top)
                assertTrue(bounds.bottom <= text.fetchSemanticsNode().boundsInRoot.top)
                val image = ui.onNodeWithTag("chat-messages").captureToImage().asAndroidBitmap()
                java.io.File(dir, "growth-$index.png").outputStream().use { out ->
                    check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                }
            }
            db.save(next.copy(status = RunStatus.COMPLETED))
            assertEquals(entries, service.timeline(id))
        } finally {
            db.close()
            context.deleteDatabase("conversations.db")
        }
    }

    fun testScrollBackAcrossCompressionMountsSealedRunningBodyAtFullHeight() = scrollBack(false)

    fun testScrollBackAcrossCompressionWhenSharedCacheRejectsWrites() = scrollBack(true)

    private fun scrollBack(pressure: Boolean) {
        val isolated = MarkdownProjectionCache(constrained = { true })
        val holder = if (pressure) SealedBodies(constrained = { true }, cache = isolated) else SealedBodies()
        val text = "压缩前的定位记录。".repeat(34) + "保留原来的阅读位置。"
        val step = WorkStepUi("scan", "检查记录", "", WorkStepState.OK)
        val prefix = ChatTurnUi.Assistant("sealed", listKey = anchor.listKey, status = RunStatus.RUNNING,
            workflowPrefixSealed = true, content = listOf(MessageContentUi.Tool(step), MessageContentUi.Text("body", text)),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "已完成", running = false))
        val tail = ChatTurnUi.Assistant("live", status = RunStatus.RUNNING,
            finalText = "继续检查后续消息，正在整理结果。")
        val entry = ChatTimelineEntry.Compression("scroll-cut", anchor, 1L, "summary", null, 4, null, null)
        val evidence = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        markdownProjectionCache.clear()
        app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optInt("source_chars") == text.length && row.optString("event") in
                setOf("reply_reveal_source", "reply_text_draw")) evidence.add(row)
        }.use {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().height(360.dp).background(MiuixTheme.colorScheme.background)) {
                    CompositionLocalProvider(LocalSealedBodyFactory provides { holder }) {
                        ChatMessageList(listOf(prefix, tail), ChatScreenActions(), timeline = listOf(entry),
                            scrollRequest = ChatScrollRequest(1), turnExtras = { row ->
                                if (row.id == tail.id) Spacer(Modifier.height(448.dp))
                            })
                    }
                }
            } } }
            ui.waitUntil(5000) { holder.ready.any { it.sources == listOf(text) } }
            if (pressure) assertEquals(0L, isolated.sourceCharge())
            else assertNotNull(markdownProjectionCache.getBlocks(text, defaultMarkdownParser))
            val list = ui.onNodeWithTag("chat-messages")
            val divider = ui.onNodeWithTag("timeline:scroll-cut")
            divider.assertIsNotDisplayed()
            val folder = if (pressure) "compression-scroll-pressure" else "compression-scroll"
            val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/$folder")
            check(dir.isDirectory || dir.mkdirs())
            // LazyColumn can measure its top padding with an offscreen prefix during
            // initial positioning. Keep those events, but verify the new mount caused
            // by the gesture, not the discarded layout that preceded it.
            val landing = evidence.toList()
            java.io.File(dir, "landing.jsonl").writeText(landing.joinToString("\n"))
            markdownProjectionCache.clear()
            assertNull(markdownProjectionCache.getBlocks(text, defaultMarkdownParser))
            val start = evidence.size
            for (index in 1..5) {
                list.performTouchInput {
                    down(center.copy(y = height * .20f))
                    for (n in 1..12) moveTo(center.copy(y = height * (.20f + n * .038f)), 32L)
                    advanceEventTime(160L)
                    up()
                }
                awaitVisualIdle()
                if (divider.isDisplayed()) {
                    val image = list.captureToImage().asAndroidBitmap()
                    java.io.File(dir, "drag-$index.png").outputStream().use { out ->
                        check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                    }
                    if (divider.fetchSemanticsNode().boundsInRoot.center.y >
                        list.fetchSemanticsNode().boundsInRoot.center.y) break
                }
            }
            divider.assertIsDisplayed()
            val gesture = evidence.drop(start)
            java.io.File(dir, "first-paint.jsonl").writeText(gesture.joinToString("\n"))
            val first = gesture.first { it.optString("event") == "reply_reveal_source" }
            assertTrue("The first layout needs exact body blocks: $first", first.optBoolean("projection_exact"))
            assertTrue("Must actually remount on scroll", landing.none { it.getLong("owner") == first.getLong("owner") })
            val paint = gesture.first { it.optString("event") == "reply_text_draw" }
            assertEquals(first.getLong("owner"), paint.getLong("owner"))
            assertEquals(text.length, paint.getInt("ink_baseline_chars"))
            assertEquals("No zero-height prose before the divider: $paint", text.length, paint.getInt("visible_chars"))
        }
    }

    fun testSealedReconnectKeepsFirstPaintAndColdReadingEdge() {
        val text = "回看上一段已经完成的分析，检查工作流程与正文的位置。".repeat(10)
        val prefixStep = WorkStepUi("before", "检查记录", "", WorkStepState.OK)
        val suffixStep = WorkStepUi("after", "整理记录", "", WorkStepState.OK)
        val content = listOf(MessageContentUi.Tool(prefixStep), MessageContentUi.Text("body", text),
            MessageContentUi.Tool(suffixStep))
        val previous = ChatTurnUi.Assistant("sealed", listKey = anchor.listKey, status = RunStatus.RUNNING,
            workflowPrefixSealed = true, content = content,
            reconnectSource = ReconnectSourceUi(anchor, 0L, content),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(prefixStep, suffixStep))), "已完成", running = false))
        val tail = ChatTurnUi.Assistant("live", status = RunStatus.RUNNING, finalText = "正在核对后续结果。")
        val cut = ChatTimelineEntry.Reconnect("retry", anchor, 1L, "failed", 0L, "NETWORK", 1,
            "main-model", ReconnectPosition(text.length + 1L))
        val divider = ChatTimelineEntry.Compression("reading", anchor, 2L, "summary", null, 1, null, null)
        val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/sealed-reading").apply { mkdirs() }
        val isolated = MarkdownProjectionCache(constrained = { true })
        val holder = SealedBodies(constrained = { true }, cache = isolated)
        val release = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val delayed: (String) -> List<app.daiyu.android.MarkdownBlock> = { source ->
            if (source == text) {
                started.countDown()
                check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
            app.daiyu.android.MarkdownParser.parse(source)
        }
        val list = ui.onNodeWithTag("chat-messages")
        val line = ui.onNodeWithTag("timeline:reading")
        fun capture(name: String): Float {
            val image = list.captureToImage().asAndroidBitmap()
            java.io.File(folder, "$name.png").outputStream().use { out ->
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
            }
            return line.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.y
        }
        val events = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        app.daiyu.android.diagnostics.ChatGeometryTrace.observe { event ->
            if (event.optString("event") in setOf("sealed_edge_growth", "compression_boundary", "reply_text_draw")) events.add(event)
        }.use {
            try {
                for (cold in listOf(false, true)) {
                    markdownProjectionCache.clear()
                    mainThread { activity.setContent { androidx.compose.runtime.key(cold) {
                        AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                            Box(Modifier.fillMaxWidth().statusBarsPadding().height(360.dp).background(MiuixTheme.colorScheme.background)) {
                                CompositionLocalProvider(LocalSealedBodyFactory provides { holder },
                                    LocalMarkdownParser provides (if (cold) delayed else defaultMarkdownParser)) {
                                    ChatMessageList(listOf(previous, tail), ChatScreenActions(), timeline = listOf(cut, divider),
                                        scrollRequest = ChatScrollRequest(1), turnExtras = { row ->
                                            if (row.id == tail.id) Spacer(Modifier.height(448.dp))
                                        })
                                }
                            }
                        }
                    } } }
                    if (!cold) ui.waitUntil(6000) { holder.ready.any { projection ->
                        projection.sources == listOf(text) && projection.windows.singleOrNull()?.source == text
                    } }
                    ui.waitForIdle()
                    assertEquals(0L, isolated.sourceCharge())
                    markdownProjectionCache.clear()
                    line.assertIsNotDisplayed()
                    val start = events.size
                    for (i in 1..6) {
                        list.performTouchInput {
                            down(center.copy(y = height * .20f))
                            for (n in 1..12) moveTo(center.copy(y = height * (.20f + n * .031f)), 32L)
                            advanceEventTime(160L)
                            up()
                        }
                        awaitVisualIdle()
                        if (line.isDisplayed() && line.fetchSemanticsNode().boundsInRoot.center.y >
                            list.fetchSemanticsNode().boundsInRoot.top + list.fetchSemanticsNode().boundsInRoot.height * .18f) break
                    }
                    fun paints() = events.drop(start).filter { it.optString("event") == "reply_text_draw" &&
                        it.optInt("source_chars") == text.length }
                    if (!cold) {
                        capture("prepared")
                        assertEquals("first paint of the actual reconnect window", text.length, paints().first().getInt("visible_chars"))
                    } else {
                        assertEquals(0L, started.count)
                        val before = capture("before")
                        val mark = events.size
                        release.countDown()
                        ui.waitUntil(6000) { paints().any { it.optInt("visible_chars") == text.length } }
                        awaitVisualIdle()
                        val after = capture("after")
                        assertEquals("late prose moved the visible divider", before, after, 2f)
                        assertTrue(events.drop(mark).any { it.optString("event") == "sealed_edge_growth" &&
                            it.optInt("growth_px") > 0 && abs(it.getDouble("consumed_px") - it.getInt("growth_px")) <= 1 })
                    }
                }
            } finally {
                release.countDown()
                java.io.File(folder, "draws.jsonl").writeText(events.joinToString("\n"))
            }
        }
    }

    fun testCompressionLineCentersInGapWithExternalSpacing() {
        val entry = ChatTimelineEntry.Compression("center-compression", anchor, 1L, "summary", null, 4, null, null)
        for (gap in listOf(ChatTurnSpacing, ChatTailClearance + ChatComposerVisualTopInset)) {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    Box(Modifier.fillMaxWidth().height(24.dp).testTag("before-compression"))
                    TurnTimelineNotices(listOf(entry), trailingGap = gap)
                    Spacer(Modifier.height(gap))
                    Box(Modifier.fillMaxWidth().height(24.dp).testTag("after-compression"))
                }
            } } }
            fun bounds(tag: String) = ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val before = bounds("before-compression").bottom
            val after = bounds("after-compression").top
            val line = bounds("timeline-line-left:${entry.id}")
            assertEquals((before + after) / 2f, line.center.y, 2f)
        }
    }

    private fun noticeBounds(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    private fun lineCenter(id: String): Float {
        val left = noticeBounds("timeline-line-left:$id")
        val right = noticeBounds("timeline-line-right:$id")
        val label = ui.onNode(noticeLabel(id), useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("left/right $id", left.center.y, right.center.y, 1f)
        assertEquals("line/label $id", left.center.y, label.center.y, 1.5f)
        return left.center.y
    }

    private fun noticeLabel(id: String) = hasAnyAncestor(hasTestTag("timeline:$id")) and
        SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Text)

    private fun saveNotices(name: String) {
        val image = ui.onNodeWithTag("notice-fixture").captureToImage().asAndroidBitmap()
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/notices").apply { mkdirs() }
        java.io.File(dir, "$name.png").outputStream().use { out ->
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
        }
    }

    fun testMixedNoticesStayCenteredAsVisibleRowsChange() {
        val compression = ChatTimelineEntry.Compression("first", anchor, 1, "摘要", null, 4, null, null)
        val reconnect = ChatTimelineEntry.Reconnect("retry", anchor, 2, "failed", 1000, "NETWORK", 0, "model")
        val hidden = listOf(compression.copy(id = "zero", messages = 0), reconnect.copy(id = "hidden", noticeVisible = false))
        val entries = listOf(compression, reconnect, ChatTimelineEntry.ContextLimit("limit", anchor, 3, 50, 40, 30),
            ChatTimelineEntry.Stopped("stop", anchor, 4))
        for (gap in listOf(ChatTurnSpacing, ArchiveTurnSpacing)) {
            var count by mutableStateOf(0)
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.fillMaxWidth().statusBarsPadding().background(MiuixTheme.colorScheme.background)
                    .padding(horizontal = 14.dp).testTag("notice-fixture")) {
                    Box(Modifier.fillMaxWidth().height(12.dp).testTag("above"))
                    TurnTimelineNotices(entries.take(count) + hidden, gap)
                    Spacer(Modifier.height(gap))
                    Box(Modifier.fillMaxWidth().height(12.dp).testTag("below"))
                }
            } } }
            val before = noticeBounds("above").bottom
            assertEquals("invisible notices took space", with(ui.density) { gap.roundToPx().toFloat() },
                noticeBounds("below").top - before, 1f)
            var previous = emptyList<Float>()
            for (size in listOf(1, 2, 4, 1)) {
                mainThread { count = size }
                val centers = entries.take(size).map { lineCenter(it.id) }
                val after = noticeBounds("below").top
                assertEquals("outside gaps $size/$gap", centers.first() - before, after - centers.last(), 2f)
                previous.zip(centers).forEach { (old, new) -> assertEquals("existing line shifted", old, new, 1f) }
                centers.zipWithNext().forEach { (a, b) -> assertEquals(centers[1] - centers[0], b - a, 1f) }
                ui.onNodeWithTag("timeline:zero").assertDoesNotExist()
                ui.onNodeWithTag("timeline:hidden").assertDoesNotExist()
                if (size == 4 && gap == ChatTurnSpacing) saveNotices("mixed")
                previous = centers
            }
        }
    }

    fun testStackedFailuresAndProgressCenterAboveComposerAcrossLazyBoundary() {
        val failed = ChatTimelineEntry.Compression("failed-1", anchor, 1, "", null, 0, null, null, failure = "第一次失败")
        val entries = listOf(failed, failed.copy(id = "failed-2", created = 2, failure = "第二次失败"))
        val turns = List(7) { ChatTurnUi.User("older-$it", "先前的问题") } +
            ChatTurnUi.Assistant("reply", listKey = anchor.listKey, status = RunStatus.FAILED,
                finalText = "正在核对处理结果。", error = "请求未完成", cleanupUnconfirmed = true)
        var offsets = emptyList<Float>()
        for (mode in listOf("anchored", "standalone", "send-failure")) {
            val notice = CompressionActivity("active", anchor.conversationId, 4, null,
                anchor = if (mode == "anchored") anchor else null)
            val local = if (mode == "send-failure") LocalSendFailure("local", "未发送") else null
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.fillMaxWidth().statusBarsPadding()) {
                    ChatConversationLayers(Modifier.width(360.dp).height(400.dp).testTag("notice-fixture"), messages = { inset ->
                        ChatMessageList(turns, ChatScreenActions(), scrollRequest = ChatScrollRequest(1),
                            composerBottomInset = inset, timeline = entries, compressionActivity = notice,
                            localSendFailure = local, turnExtras = {
                                Box(Modifier.fillMaxWidth().height(1.dp).testTag("reply-end"))
                            })
                    }, composer = {
                        Box(Modifier.fillMaxWidth().padding(top = ChatComposerVisualTopInset)) {
                            Box(Modifier.fillMaxWidth().height(48.dp).background(MiuixTheme.colorScheme.onSurfaceVariantSummary
                                .copy(alpha = .08f)).testTag("composer-top"))
                        }
                    })
                }
            } } }
            awaitUniqueTag("chat-context-compressing")
            ui.mainClock.advanceTimeBy(400)
            awaitVisualIdle()
            saveNotices(mode)
            val before = noticeBounds("reply-end").bottom
            val after = noticeBounds("composer-top").top
            val centers = entries.map { lineCenter(it.id) } + ui.onNodeWithText("主代理 • 正在压缩上下文")
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.y +
                if (local == null) emptyList() else listOf(lineCenter("request-error:local"))
            assertTrue("last notice hidden by composer: $mode", centers.last() < after)
            assertEquals("outside gaps $mode $centers", centers.first() - before, after - centers.last(), 2f)
            // Following the bottom moves the viewport, not the earlier lines relative to the reply.
            val relative = centers.map { it - before }
            offsets.zip(relative).forEach { (old, new) -> assertEquals("notice moved: $mode", old, new, 1f) }
            offsets = relative
            centers.zipWithNext().forEach { (a, b) ->
                assertEquals("uneven spacing $mode $centers", centers[1] - centers[0], b - a, 2f)
            }
            if (mode == "anchored") {
                val error = lineCenter("request-error:${anchor.listKey}")
                val cleanup = lineCenter("cleanup-warning:${anchor.listKey}")
                assertEquals("reply notices", centers[1] - centers[0], cleanup - error, 2f)
            }
        }
        // A deliberate tap can detach bottom-follow. Check details only after the live updates.
        ui.onNode(hasAnyAncestor(hasTestTag("timeline:failed-2")) and hasClickAction()).performClick()
        ui.onNodeWithText("第二次失败").assertIsDisplayed()
        ui.onNodeWithTag("timeline-close").performClick()
    }

    fun testStatusDividerEndpointsMatchTheToolCardAtNarrowAndWideWidths() {
        val entries = listOf(
            ChatTimelineEntry.Stopped("width-stop", anchor, 1L),
            ChatTimelineEntry.Compression("width-compression", anchor, 1L, "summary", null, 4, null, null),
            ChatTimelineEntry.Compression("width-compression-failed", anchor, 1L, "", null, 0, null, null, failure = "failure"),
            ChatTimelineEntry.ContextLimit("width-context", anchor, 1L, 280_000L, 272_000L, 270_000L),
        ) + listOf("running", "succeeded", "stopped", "failed").map { status ->
            ChatTimelineEntry.Reconnect("width-reconnect-$status", anchor, 1L, status, 0L, "NETWORK", 0, "model")
        }
        for (width in listOf(280.dp, 360.dp)) {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                BoxWithConstraints(Modifier.fillMaxWidth().statusBarsPadding()) {
                    Column(Modifier.width(minOf(maxWidth, width)).padding(horizontal = 14.dp)) {
                        WorkProcessCard(
                            work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(
                                WorkStepUi("width-tool", "读取设备", "", WorkStepState.OK)
                            ))), summary = "已完成"),
                            ownerKey = "divider-width",
                        )
                        entries.forEach { ChatTimelineDivider(it) }
                    }
                }
            } } }
            awaitUniqueTag("timeline:width-stop")
            awaitVisualIdle()
            val card = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            for (entry in entries) {
                val left = ui.onNodeWithTag("timeline-line-left:${entry.id}")
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val right = ui.onNodeWithTag("timeline-line-right:${entry.id}")
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("left line must remain visible: ${entry.id} at $width", left.width > 0f)
                assertTrue("right line must remain visible: ${entry.id} at $width", right.width > 0f)
                assertEquals("divider left must match tool card: ${entry.id} at $width", card.left, left.left, 1f)
                assertEquals("divider right must match tool card: ${entry.id} at $width", card.right, right.right, 1f)
                assertEquals("label gap must remain centered: ${entry.id} at $width",
                    card.center.x, (left.right + right.left) / 2f, 1f)
            }
        }
    }

    fun testHistoricalDividersAreOpaqueOnTheirFirstFrameWithoutAdvancingEntranceTime() {
        var expected = Color.Unspecified
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val colors = MiuixTheme.colorScheme
                expected = colors.onSurfaceVariantSummary.copy(alpha = .5f).compositeOver(colors.background)
                androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().background(colors.background).statusBarsPadding()) {
                    ChatTimelineDivider(ChatTimelineEntry.Compression("baseline-compression", anchor, 1L, "summary", null, 4, null, null))
                    ChatTimelineDivider(ChatTimelineEntry.Stopped("baseline-stop", anchor, 1L))
                }
            } } }
            ui.mainClock.advanceTimeByFrame()
            for (id in listOf("baseline-compression", "baseline-stop")) {
                val pixels = ui.onNodeWithTag("timeline-line-left:$id").assertIsDisplayed().captureToImage().toPixelMap()
                val pixel = pixels[pixels.width / 2, pixels.height / 2]
                assertTrue("History line must already be opaque on its first frame: $id $pixel expected $expected",
                    maxOf(abs(pixel.red - expected.red), abs(pixel.green - expected.green), abs(pixel.blue - expected.blue)) < .035f)
            }
            ui.onNodeWithText("主代理 · 已压缩 4 条消息").assertIsDisplayed()
            ui.onNodeWithText("已停止").assertIsDisplayed()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testStoppedRunIsAPlainNonClickableDividerWithoutErrorDetails() {
        val entry = ChatTimelineEntry.Stopped("manual-stop", anchor, 1L)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        awaitUniqueTag("timeline:manual-stop")
        awaitVisualIdle()
        ui.onNodeWithText("已停止").assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithContentDescription("已停止").assertHasNoClickAction()
        ui.onNodeWithText("已停止").performTouchInput { click() }
        ui.onNodeWithText("错误详情").assertDoesNotExist()
        ui.onNodeWithTag("timeline-details").assertDoesNotExist()
    }

    fun testBothTimelineLinesUseReadableThemeColorWithoutChangingTheirGeometry() {
        val entry = ChatTimelineEntry.Compression("contrast", anchor, 1L, "summary", null, 49, null, null)
        for (dark in listOf(false, true)) for (custom in listOf(false, true)) {
            var background = Color.Unspecified
            var expected = Color.Unspecified
            var previous = Color.Unspecified
            lateinit var density: Density
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(
                    themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,

                    pureBlackEnabled = dark && custom,
                ), applyInterfaceScale = false) {
                    density = LocalDensity.current
                    val colors = MiuixTheme.colorScheme
                    val fixtureBackground = colors.background
                    background = fixtureBackground
                    expected = colors.onSurfaceVariantSummary.copy(alpha = .5f).compositeOver(fixtureBackground)
                    previous = colors.outline.copy(alpha = .55f).compositeOver(fixtureBackground)
                    BoxWithConstraints(Modifier.fillMaxWidth().statusBarsPadding()) {
                        Box(Modifier.width(minOf(maxWidth, 360.dp)).background(fixtureBackground)
                            .testTag("timeline-raster-fixture")) { ChatTimelineDivider(entry) }
                    }
                }
            } }
            awaitUniqueTag("timeline:contrast")
            awaitVisualIdle()
            val timeline = ui.onNodeWithTag("timeline:contrast").assertIsDisplayed()
            ui.onNodeWithText("主代理 · 已压缩 49 条消息").assertIsDisplayed()
            val raster = ui.onNodeWithTag("timeline-raster-fixture").assertIsDisplayed()
            val rowBounds = raster.fetchSemanticsNode().boundsInRoot
            val lineBoundsBySide = listOf("left", "right").associateWith { side ->
                ui.onNodeWithTag("timeline-line-$side:contrast")
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val image = raster.captureToImage()
            assertEquals("timeline geometry changed during capture", rowBounds,
                raster.fetchSemanticsNode().boundsInRoot)
            for ((side, before) in lineBoundsBySide) {
                assertEquals("$side line geometry changed during capture", before,
                    ui.onNodeWithTag("timeline-line-$side:contrast").fetchSemanticsNode().boundsInRoot)
            }
            val pixels = image.toPixelMap()
            fun distance(a: Color, b: Color): Float = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))
            for (side in listOf("left", "right")) {
                val lineBounds = lineBoundsBySide.getValue(side)
                assertTrue("$side line must have positive width", lineBounds.width > 0f)
                assertEquals("$side geometry must keep half-dp height",
                    with(density) { .5.dp.roundToPx() }.coerceAtLeast(1).toFloat(), lineBounds.height, .01f)
                val x = (lineBounds.center.x - rowBounds.left).toInt()
                val center = (lineBounds.center.y - rowBounds.top).toInt()
                assertTrue("$side sample outside capture: bounds=$lineBounds row=$rowBounds size=${pixels.width}x${pixels.height}",
                    x in 0 until pixels.width && center in 0 until pixels.height)
                val above = center - 3
                val below = center + 3
                assertTrue("$side background samples outside capture", above >= 0 && below < pixels.height)
                assertTrue("$side screenshot background mismatch; dark=$dark custom=$custom " +
                    "row=$rowBounds line=$lineBounds capture=${pixels.width}x${pixels.height} " +
                    "expectedBackground=$background above=${pixels[x, above]} below=${pixels[x, below]}",
                    distance(pixels[x, above], background) <= .02f &&
                        distance(pixels[x, below], background) <= .02f)
                val stripe = (center - 3..center + 3).filter { it in 0 until pixels.height }
                    .map { pixels[x, it] }.filter { distance(it, background) > .02f }
                assertEquals("$side line thickness; dark=$dark custom=$custom bounds=$lineBounds sample=$x,$center",
                    with(density) { .5.dp.roundToPx() }.coerceAtLeast(1), stripe.size)
                assertTrue("line color follows theme; dark=$dark custom=$custom",
                    stripe.any { distance(it, expected) < .035f })
                assertTrue("line must be clearer than the old outline; dark=$dark custom=$custom",
                    stripe.maxOf { distance(it, background) } > distance(previous, background) + .04f)
            }
            ui.onNodeWithText("主代理 · 已压缩 49 条消息").performClick()
            ui.onNodeWithText("压缩摘要").assertIsDisplayed()
            ui.onNodeWithTag("timeline-close").performClick()
            ui.onNodeWithTag("timeline-details").assertDoesNotExist()
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testContextLimitDividerIsNonInteractiveAndNeverOpensDetails() {
        val entry = ChatTimelineEntry.ContextLimit("context-limit:one", anchor, 1L, 280_000L, 272_000L, 270_000L)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        ui.onNodeWithText("上下文超限").assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithContentDescription("上下文超限").assertHasNoClickAction()
        ui.onNodeWithText("上下文超限").performTouchInput { click() }
        ui.onNodeWithText("错误详情").assertDoesNotExist()
        ui.onNodeWithTag("timeline-details").assertDoesNotExist()
    }
    fun testCompressionDetailShowsCompleteSummaryActualModelAndCopyCloseActions() {
        val summary = "完整摘要首行\n用户约束：未授权编译\n尚未完成：任务乙"
        val entry = ChatTimelineEntry.Compression("archive", anchor, 1L, summary,
            SummaryModelIdentity("summary-provider", "actual-summary-model", "RESPONSES"), 6, 800L, 40L, agentLabel = "审查助手")
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        ui.onNodeWithText("审查助手 · 已压缩 6 条消息").assertIsDisplayed().performClick()
        ui.onNodeWithTag("timeline-details").assertIsDisplayed()
        ui.onNodeWithText(summary).assertIsDisplayed()
        ui.onNodeWithText("summary-provider · actual-summary-model").assertExists()
        ui.onNodeWithTag("timeline-copy").performClick()
        ui.onNodeWithContentDescription("已复制").assertExists()
        ui.onNodeWithTag("timeline-close").performClick()
        ui.onNodeWithTag("timeline-details").assertDoesNotExist()
    }
    fun testCompressionFailureUsesFailureDetailsNotTheUnrelatedSummary() {
        val error = "服务不支持该参数取值（HTTP 400），涉及字段：reasoning"
        val entry = ChatTimelineEntry.Compression("failed", anchor, 1L, "not the error", null,
            0, null, null, failure = error)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        ui.onNodeWithText("主代理 · 压缩失败").assertIsDisplayed().performClick()
        ui.onNodeWithText("错误详情").assertIsDisplayed()
        ui.onNodeWithText(error).assertIsDisplayed()
        ui.onNodeWithText("not the error").assertDoesNotExist()
        ui.onNodeWithTag("timeline-copy").performClick()
        ui.onNodeWithContentDescription("已复制").assertExists()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testDetailsSurfaceTouchesNeverReachTheOutsideScrim() {
        var dismissals = 0
        var show by mutableStateOf(true)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            if (show) TimelineDetailsSheet("summary body", { dismissals++; show = false },
                title = "Summary title", compressorLabel = "Model label")
        } } }
        ui.onNodeWithTag("timeline-details").assertIsDisplayed()
        for (surface in listOf(ui.onNodeWithTag("timeline-header"), ui.onNodeWithText("Summary title"),
            ui.onNodeWithText("Model label"))) {
            surface.performTouchInput { click() }
            ui.onNodeWithTag("timeline-details").assertIsDisplayed()
            assertEquals(0, dismissals)
        }
        ui.onNodeWithTag("timeline-copy").performTouchInput { click() }
        ui.onNodeWithContentDescription("已复制").assertExists()
        val details = ui.onNodeWithTag("timeline-details")
        val viewport = ui.onNodeWithTag("preview-dialog-viewport")
        awaitDialogEnter(details)
        val viewportNode = viewport.fetchSemanticsNode()
        val cardNode = details.fetchSemanticsNode()
        assertSame(viewportNode.root, cardNode.root)
        val view = (viewportNode.root as androidx.compose.ui.platform.ViewRootForTest).view
        val (windowBounds, cardBounds, safeBounds) = awaitStableWindowFrame(view) {
            val bars = androidx.core.view.ViewCompat.getRootWindowInsets(view)?.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            ) ?: return@awaitStableWindowFrame null
            if (!viewportNode.layoutInfo.isPlaced || !cardNode.layoutInfo.isPlaced ||
                !viewportNode.layoutInfo.coordinates.isAttached || !cardNode.layoutInfo.coordinates.isAttached) {
                return@awaitStableWindowFrame null
            }
            val window = viewportNode.boundsInRoot
            Triple(window, cardNode.boundsInRoot, androidx.compose.ui.geometry.Rect(
                window.left + bars.left, window.top + bars.top,
                window.right - bars.right, window.bottom - bars.bottom
            ))
        }
        val blankBottom = minOf(cardBounds.top, safeBounds.bottom)
        assertTrue("No app-owned blank area above card", blankBottom > safeBounds.top)
        assertTrue("Empty safe viewport", safeBounds.width > 0f)
        val outside = androidx.compose.ui.geometry.Offset(
            safeBounds.left + safeBounds.width * 0.1f, (safeBounds.top + blankBottom) / 2f
        )
        assertTrue("Outside point must avoid system bars", safeBounds.contains(outside))
        assertFalse("Outside point must not hit details", cardBounds.contains(outside))
        viewport.performTouchInput { click(outside - windowBounds.topLeft) }
        awaitVisualIdle()
        ui.runOnIdle { assertEquals(1, dismissals) }
        ui.onNodeWithTag("timeline-details").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testZeroCountIsHiddenAndLegacyUnknownModelIsNotInvented() {
        var entry by mutableStateOf(ChatTimelineEntry.Compression("legacy", anchor, 1L,
            "legacy summary", null, 0, null, null))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        ui.onNodeWithTag("timeline:legacy").assertDoesNotExist()
        mainThread { entry = entry.copy(messages = 8, countIsPerCompression = false) }
        ui.onNodeWithText("主代理 · 压缩完成").assertIsDisplayed()
        ui.onNodeWithText("主代理 · 已压缩 8 条消息").assertDoesNotExist()
        mainThread { entry = entry.copy(messages = 2, countIsPerCompression = true) }
        ui.onNodeWithText("主代理 · 已压缩 2 条消息").performClick()
        ui.onNodeWithText("压缩模型：未记录").assertIsDisplayed()
    }
    fun testFirstReconnectFrameKeepsInterleavedProseAndBothWorkflowCards() {
        val text = "重连前已显示的正文"
        fun step(id: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "lookup", "{}"), "done")
        val source = Message(MessageId(anchor.messageId), ConversationId(anchor.conversationId), RunId(anchor.runId),
            "assistant", listOf(step("one"), MessageBlock.Text("middle", text), step("two")), RunStatus.RUNNING)
        val entry = ChatTimelineEntry.Reconnect("first-cut", anchor, 1L, "running", 0L, "RATE_LIMIT", 1,
            "main-model", ReconnectPosition(text.length + 2L))
        fun mapped(events: List<ChatTimelineEntry.Reconnect>) =
            ChatTurnMapper.map(listOf(source), reconnects = events).single() as ChatTurnUi.Assistant
        val playback = ReplyPlayback(ReplyPresentationControl(mapped(emptyList()).listKey, initiallyLive = true),
            runtimePaused = false)
        var reconnecting by mutableStateOf(false)
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val events = if (reconnecting) listOf(entry) else emptyList()
            val turn = mapped(events)
            CompositionLocalProvider(LocalReplyPlayback provides playback,
                LocalWorkflowVisualScope provides playback.control.workflowScope) {
                Box(Modifier.fillMaxWidth().statusBarsPadding()) {
                    ReconnectedAssistantTurn(turn, reconnectParts(turn, events), ChatScreenActions())
                }
            }
        } } }
        val headers = ui.onAllNodesWithTag("work-process-header")
        val body = ui.onNodeWithText(text, useUnmergedTree = true)
        ui.waitUntil(5_000) { headers.fetchSemanticsNodes().size == 2 && body.isDisplayed() }
        ui.mainClock.autoAdvance = false
        try {
            val before = body.fetchSemanticsNode().boundsInRoot.height
            mainThread { reconnecting = true }
            repeat(8) { frame ->
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithTag("timeline:first-cut").assertIsDisplayed()
                headers.assertCountEquals(2)
                val bounds = body.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("Body lost height on reconnect frame $frame", before, bounds.height, 1f)
                assertTrue(headers[1].fetchSemanticsNode().boundsInRoot.top >= bounds.bottom)
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testReconnectTimerLeavesNoLayoutGapForEmptyRunningTail() {
        val source = Message(MessageId(anchor.messageId), ConversationId(anchor.conversationId), RunId(anchor.runId),
            "assistant", listOf(MessageBlock.Tool(ToolInvocation(ToolCallId("lookup"), "lookup", "{}"), "done")),
            RunStatus.RUNNING)
        var runStatus by mutableStateOf(RunStatus.RUNNING)
        var entry by mutableStateOf(ChatTimelineEntry.Reconnect("empty-tail", anchor, 1L,
            "running", 11_000L, "NETWORK", 5, "main-model", ReconnectPosition(1)))
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val reconnects = listOf(entry)
                val turn = ChatTurnMapper.map(listOf(source.copy(status = runStatus)),
                    reconnects = reconnects).single() as ChatTurnUi.Assistant
                Box(Modifier.fillMaxWidth().statusBarsPadding().testTag("empty-reconnect-reply")) {
                    ReconnectedAssistantTurn(turn, reconnectParts(turn, reconnects), ChatScreenActions())
                }
            } } }
            val reply = ui.onNodeWithTag("empty-reconnect-reply")
            val divider = ui.onNodeWithTag("timeline:empty-tail")
            var baseline = 0f
            for (second in 11..13) {
                mainThread { entry = entry.copy(elapsedMs = second * 1_000L) }
                repeat(8) { frame ->
                    ui.mainClock.advanceTimeByFrame()
                    val dividerBottom = divider.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom
                    val replyBottom = reply.fetchSemanticsNode().boundsInRoot.bottom
                    assertEquals("An empty running tail must not add space at second $second, frame $frame",
                        dividerBottom, replyBottom, 1f)
                    if (second == 11 && frame == 0) baseline = dividerBottom
                    assertEquals("The timer must not move the divider", baseline, dividerBottom, 1f)
                }
                ui.onNodeWithText("正在重连：0:$second").assertIsDisplayed()
                ui.onAllNodesWithContentDescription("重新生成", useUnmergedTree = true).assertCountEquals(0)
            }
            mainThread { entry = entry.copy(status = "succeeded"); runStatus = RunStatus.COMPLETED }
            ui.mainClock.advanceTimeBy(256)
            val footer = ui.onAllNodesWithContentDescription("重新生成", useUnmergedTree = true)
            footer.assertCountEquals(1)
            assertTrue(footer[0].fetchSemanticsNode().boundsInRoot.top >= divider.fetchSemanticsNode().boundsInRoot.bottom)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testReconnectClockUpdatesAndTerminalStopsTheClock() {
        ui.mainClock.autoAdvance = false
        var now = 0L
        var entry by mutableStateOf(ChatTimelineEntry.Reconnect("reconnect", anchor, 1L,
            "running", 0L, "NETWORK", 0, "main-model"))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry) { now }
        } } }
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithText("正在重连：0:00").assertExists()
        mainThread { now = 623_000L }; ui.mainClock.advanceTimeBy(1100)
        ui.onNodeWithText("正在重连：10:23").assertExists()
        mainThread { now = 624_000L }; ui.mainClock.advanceTimeBy(1100)
        ui.onNodeWithText("正在重连：10:24").assertExists()
        mainThread { entry = entry.copy(status = "succeeded", elapsedMs = 624_000L) }
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithText("已重连").performClick(); ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithTag("timeline-details").assertExists()
        mainThread { now = 900_000L }; ui.mainClock.advanceTimeBy(2000)
        ui.onNodeWithText("正在重连：15:00").assertDoesNotExist()
        ui.onNodeWithText("NETWORK", substring = true).assertExists()
    }
    fun testEveryReconnectTerminalUsesTheFinalRecordedTimeAndStopsTicking() {
        for ((status, label) in listOf("succeeded" to "已重连", "stopped" to "已停止重连", "failed" to "重连失败")) {
            ui.mainClock.autoAdvance = false
            var now = 0L
            var entry by mutableStateOf(ChatTimelineEntry.Reconnect("terminal-$status", anchor, 1L,
                "running", 0L, "NETWORK", 0, "main-model"))
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ChatTimelineDivider(entry) { now }
            } } }
            ui.mainClock.advanceTimeBy(300)
            mainThread { now = 5000L }; ui.mainClock.advanceTimeBy(1100)
            ui.onNodeWithText("正在重连：0:05").assertExists()
            mainThread { entry = entry.copy(status = status, elapsedMs = 4200L) }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText(label).assertIsDisplayed().performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("NETWORK", substring = true).assertExists()
            mainThread { now = 90_000L }; ui.mainClock.advanceTimeBy(2000)
            ui.onNodeWithText("NETWORK", substring = true).assertExists()
            ui.onNodeWithText("正在重连：1:30").assertDoesNotExist()
            ui.onNodeWithTag("timeline-close").performClick()
            if (status == "stopped") {
                mainThread { entry = entry.copy(status = "running") }
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithText("正在重连：0:04").assertExists()
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testReconnectDetailsShowAndCopyCompleteProviderErrorWithoutTechnicalDiagnostics() {
        val stored = app.daiyu.android.domain.modelFailureDetails(
            app.daiyu.android.domain.ModelFailure.SERVER,
            app.daiyu.android.domain.ModelRequestDiagnostic(503,
                providerDetail = app.daiyu.android.domain.ModelProviderDetail.sanitized(
                    code = "vendor_overloaded", message = "Server overloaded", requestId = "req-timeline"),
                transport = app.daiyu.android.domain.ModelTransportDiagnostic(
                    app.daiyu.android.domain.ModelTransportPhase.READING_STREAM,
                    app.daiyu.android.domain.ModelTransportCause.SOCKET,
                    app.daiyu.android.domain.ModelRequestKind.RESUME, 9850L, 9000L, 3L, 321L, true, false)))
        val displayed = stored.substringBefore("\n\n传输诊断：")
        assertTrue(displayed.contains("req-timeline")); assertTrue(displayed.contains("vendor_overloaded"))
        val entry = ChatTimelineEntry.Reconnect("stored-diagnostics", anchor, 1L,
            "succeeded", 12_000L, stored, 0, "main-model")
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry)
        } } }
        ui.onNodeWithText("已重连").performClick()
        ui.onNodeWithText("错误详情").assertIsDisplayed()
        ui.onNodeWithText(displayed).assertExists()
        ui.onNodeWithText("READING_STREAM", substring = true).assertDoesNotExist()
        ui.onNodeWithText("传输诊断：", substring = true).assertDoesNotExist()
        ui.onNodeWithText("请求耗时：", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("timeline-copy").performClick()
        mainThread {
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(displayed, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        ui.onNodeWithTag("timeline-close").performClick()
        ui.onNodeWithText("已重连").performClick()
        ui.onNodeWithText(displayed).assertExists()
        assertEquals(stored, entry.reason)
        assertEquals(0, fixture.opens.get())
    }

    fun testPauseResumeReusesTheDividerAndLiveErrorDetailsWithoutCountingPausedTime() {
        ui.mainClock.autoAdvance = false
        var now = 0L
        val network = app.daiyu.android.model.reconnect.reconnectErrorDetails(app.daiyu.android.domain.ModelFailure.NETWORK)
        fun storedError(reason: app.daiyu.android.domain.ModelFailure, status: Int, id: String, message: String) =
            app.daiyu.android.domain.modelFailureDetails(reason, app.daiyu.android.domain.ModelRequestDiagnostic(status,
                providerDetail = app.daiyu.android.domain.ModelProviderDetail.sanitized(code = "vendor_$status",
                    type = "service_error", message = message, requestId = id),
                transport = app.daiyu.android.domain.ModelTransportDiagnostic(
                    app.daiyu.android.domain.ModelTransportPhase.READING_STREAM,
                    app.daiyu.android.domain.ModelTransportCause.SOCKET,
                    app.daiyu.android.domain.ModelRequestKind.RESUME, 100L, 80L, 3L, 40L, true, false)))
        val serverStored = storedError(app.daiyu.android.domain.ModelFailure.SERVER, 503, "req-server", "Server overloaded")
        val limitedStored = storedError(app.daiyu.android.domain.ModelFailure.RATE_LIMIT, 429, "req-limited", "Too many requests")
        val server = serverStored.substringBefore("\n\n传输诊断：")
        val limited = limitedStored.substringBefore("\n\n传输诊断：")
        var entry by mutableStateOf(ChatTimelineEntry.Reconnect("same-reconnect", anchor, 1L,
            "running", 623_000L, network, 0, "main-model"))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatTimelineDivider(entry) { now }
        } } }
        ui.mainClock.advanceTimeBy(300)
        ui.onNodeWithText("正在重连：10:23").performClick()
        ui.mainClock.advanceTimeBy(300)
        ui.onNodeWithText("错误详情").assertExists()
        ui.onNodeWithText(network).assertExists()
        mainThread { entry = entry.copy(status = "stopped") }
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithText(network).assertExists()
        ui.onNodeWithText("从停止继续", substring = true).assertDoesNotExist()
        mainThread { now = 120_000L }
        ui.mainClock.advanceTimeBy(2000)
        ui.onNodeWithText(network).assertExists()
        mainThread { entry = entry.copy(reason = serverStored) }
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithText(server).assertExists()
        ui.onNodeWithText(network).assertDoesNotExist()
        mainThread { entry = entry.copy(status = "running") }
        ui.mainClock.advanceTimeBy(300)
        ui.onAllNodesWithTag("timeline:same-reconnect").assertCountEquals(1)
        ui.onAllNodesWithTag("timeline-details").assertCountEquals(1)
        ui.onNodeWithText(server).assertExists()
        mainThread { now = 121_000L; entry = entry.copy(reason = limitedStored, elapsedMs = 624_000L) }
        ui.mainClock.advanceTimeBy(1100)
        ui.onNodeWithText(limited).assertExists()
        ui.onNodeWithText("传输诊断：", substring = true).assertDoesNotExist()
        ui.onNodeWithText(server).assertDoesNotExist()
        ui.onNodeWithTag("timeline-copy").performClick()
        mainThread {
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(limited, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        ui.onNodeWithTag("timeline-close").performClick()
        ui.mainClock.advanceTimeBy(300)
        ui.onNodeWithText("正在重连：10:24").assertExists()
        ui.onNodeWithText("已停止重连").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testCompressionProgressRendersWithoutAnyMessageRows() {
        ui.mainClock.autoAdvance = false
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(emptyList(), ChatScreenActions(), compressionActivity = CompressionActivity(
                "compression", "conversation", 4, SummaryModelIdentity("provider", "summary-model", "RESPONSES")))
        } } }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithTag("chat-context-compressing").assertIsDisplayed()
        ui.onNodeWithText("主代理 • 正在压缩上下文").assertIsDisplayed()
    }
    fun testCompressionProgressStaysVisibleWhileItsBoundaryIsOutsideTheWindow() {
        ui.mainClock.autoAdvance = false
        val missing = TimelineAnchor("conversation", "run", "outside-window", 1)
        var progress by androidx.compose.runtime.mutableStateOf(CompressionActivity(
            "compression", "conversation", 0, null, waiting = true, anchor = missing))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(emptyList(), ChatScreenActions(), compressionActivity = progress)
        } } }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithText("主代理 • 等待压缩").assertIsDisplayed()
        mainThread { progress = progress.copy(waiting = false, messages = 8) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithText("主代理 • 正在压缩上下文").assertIsDisplayed()
        ui.onNodeWithText("主代理 • 等待压缩").assertDoesNotExist()
        mainThread { progress = progress.copy(running = false, succeeded = true) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithTag("chat-context-compressing").assertDoesNotExist()
    }

    fun testUnretriedFailureUsesSameCompactDetailsSheetAndCopyWithoutModelCalls() {
        val detail = "PROTOCOL\n\n模型服务未返回兼容的事件流，请检查接口协议。"
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatFailureDivider("failed-message", detail)
        } } }
        ui.onNodeWithText("请求失败").assertIsDisplayed().performClick()
        ui.onNodeWithText("错误详情").assertIsDisplayed()
        ui.onNodeWithText(detail).assertIsDisplayed()
        ui.onNodeWithTag("timeline-copy").performClick()
        ui.onNodeWithContentDescription("已复制").assertExists()
        ui.onNodeWithTag("timeline-close").performClick()
        ui.onNodeWithTag("timeline-details").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

}
