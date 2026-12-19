package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.domain.MessageImageReference
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals

/** Real consumers, isolated component host: no model, browser, network or production controller. */
class MessageMarkdownTest : WiredActivityTestCase() {
    protected override val requiresWindowDraw: Boolean
        get() = name == "testLargeReceivedChunkPaintsAtMostOneWholeCharacterPerFrame" ||
            name == "testNativePaintReceiptDoesNotRepeatTextPlacement" || name == "testLinkedPrefixReceivesNativePaint" ||
            name == "testBodyPaintReflectsEachReceivedSnapshot" ||
            name == "testEmptyProjectionDoesNotCountAsPreviouslyDisplayedBody" ||
            name == "testNewMixedTextUsesTurnMountBaselineAndLiveRemountDoesNotReplay" ||
            name == "testCompletedReadWaitsForCurrentReceivedTextPublicationWithCachedProjection" ||
            name == "testRequestDisplayAdmissionWaitsForCurrentParsePauseAndNativeFinalDraw" ||
            name == "testCompletedReplyReleasesPauseWhenFinalSectionFinishesWithoutInput" ||
            name == "testRequestDisplayReceiptWaitsForOpenWorkflowNarrationWithoutCollapsing" ||
            name == "testQueuedUserReceiptWaitsUntilOldWorkCardHasActuallyClosedWithoutAnswer" ||
            name == "testStoppedPresentationAdmitsOnlyItsCurrentParsedPrefixAfterNativeDraw" ||
            name == "testListContinuationCodeUsesBodyWidthAndKeepsTextIndent" ||
            name == "testStreamingInkDrawsPastAsciiCodeAndItsHiddenFinalNewline"
    private val opened = CopyOnWriteArrayList<String>()
    private val uriHandler = object : UriHandler {
        override fun openUri(uri: String) { opened += uri }
    }
    private val source = "**bold** *italic* `**code** [x](https://code.test)` [site](https://example.test)"
    private val visible = "bold italic **code** [x](https://code.test) site"
    private val owner = MessageImageOwner("markdown-chat", "shared-message")
    private val reference = MessageImageReference(owner, "00000000-0000-0000-0000-000000000001",
        "image/png", 10, "b".repeat(64), 2, 2)
    private val image = MessageImageUi(owner, reference)

    fun testNativePaintReceiptDoesNotRepeatTextPlacement() = verifyNativePaintReceiptPlacement()

    fun testLinkedPrefixReceivesNativePaint() {
        val linked = annotateMessageMarkdown("正文 [链接](https://example.test)", Color.Blue) { error("render opened URI") }
        verifyNativePaintReceiptPlacement(linked)
    }

    @OptIn(androidx.compose.runtime.InternalComposeApi::class)
    private fun verifyNativePaintReceiptPlacement(text: AnnotatedString = AnnotatedString("Native draw")) {
        val key = "draw-only-receipt"
        val clearance = StreamingTextClearance()
        val probe = MarkdownPaintSlotsProbe()
        val placements = AtomicInteger()
        val draws = AtomicInteger()
        var drawEnabled by mutableStateOf(false)
        var placementOffset by mutableStateOf(0)
        show {
            SideEffect { clearance.update(null, null, 0, 0, 0, protect = false, clampToViewport = false) }
            CompositionLocalProvider(LocalStreamingTextClearance provides clearance) {
                probe.Capture(key)
                ClearanceText(text, paintOffset = 0,
                    modifier = Modifier.width(200.dp).layout { measurable, constraints ->
                        val child = measurable.measure(constraints)
                        layout(child.width, child.height) {
                            placements.incrementAndGet()
                            child.placeRelative(placementOffset, 0)
                        }
                    }.drawWithContent {
                        draws.incrementAndGet()
                        if (drawEnabled) drawContent()
                    },
                    style = TextStyle(color = Color.Black, fontSize = 16.sp))
            }
        }
        fun sample(): MarkdownPaintSlotsProbe.PaintSample {
            val samples = mutableListOf<MarkdownPaintSlotsProbe.PaintSample>()
            instrumentation.runOnMainSync { probe.sample(key) { samples += it } }
            return samples.single()
        }
        ui.waitUntil(5_000) { draws.get() > 0 }
        awaitVisualIdle()
        val beforePaint = sample()
        assertEquals(text, beforePaint.candidate?.layoutInput?.text)
        assertEquals(text, beforePaint.rendered?.layoutInput?.text)
        assertNull("Native layout is not a paint receipt", beforePaint.drawn)
        val before = placements.get()
        assertTrue("The placement probe must have run before drawing is released", before > 0)

        instrumentation.runOnMainSync {
            drawEnabled = true
            Snapshot.sendApplyNotifications()
        }
        ui.waitUntil(5_000) { sample().drawn?.layoutInput?.text == text }
        instrumentation.runOnMainSync { Snapshot.sendApplyNotifications() }
        awaitVisualIdle()
        val afterPaint = sample()
        assertSame("A new paint receipt must belong to the same mounted leaf", beforePaint.frame, afterPaint.frame)
        assertSame("Drawing must acknowledge the real native layout", afterPaint.rendered, afterPaint.drawn)
        assertEquals("A draw-only receipt must not request another text placement", before, placements.get())

        mainThread { placementOffset = 1 }
        assertTrue("The probe must still see a real placement change", placements.get() > before)
    }

    fun testActuallyIfKeepsItsPaintedLetterAcrossWrapAndAppend() {
        show {
            val measurer = rememberTextMeasurer()
            SideEffect {
                val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 16.sp)
                val start = "Actually "
                val width = measurer.measure(AnnotatedString(start + "i"), style).size.width
                fun measure(s: AnnotatedString) = measurer.measure(s, style, constraints = Constraints(maxWidth = width))
                val first = AnnotatedString(start + "i")
                val whole = AnnotatedString(start + "if she broke it")
                val i = start.length
                assertTrue(measure(first).getLineForOffset(i) < measure(whole).getLineForOffset(i))
                val known = StreamingWordWrap().plan(whole, 0, ::measure)
                val partial = known.subSequence(0, i + 1)
                assertEquals(first.text, partial.text)
                assertEquals(measure(known).getBoundingBox(i), measure(partial).getBoundingBox(i))
                val split = StreamingWordWrap()
                val before = split.plan(first, 0, ::measure)
                val after = split.plan(whole, first.length, ::measure)
                assertEquals(whole.text, after.text)
                assertEquals(measure(before).getBoundingBox(i), measure(after).getBoundingBox(i))
            }
        }
    }

    fun testStreamingWrapReusesOnlyMeasuredParagraphsAndMatchesFullNativeLayout() {
        show {
            val measurer = rememberTextMeasurer(cacheSize = 0)
            SideEffect {
                val style = TextStyle(fontSize = 16.sp, lineHeight = 26.sp)
                val width = measurer.measure(AnnotatedString("中文测试换行"), style).size.width
                fun native(input: AnnotatedString) = measurer.measure(input, style,
                    constraints = Constraints(maxWidth = width))
                val full = StreamingWordWrap(reuseMeasuredPrefix = false)
                val faster = StreamingWordWrap()
                var previous = ""
                val sizes = mutableListOf<Int>()
                fun compare(input: AnnotatedString, allowReuse: Boolean = true) {
                    sizes.clear()
                    val painted = previous.length
                    val expected = full.plan(input, painted, ::native)
                    val actual = faster.plan(input, painted) { measured ->
                        sizes += measured.length
                        native(measured)
                    }
                    assertEquals(expected, actual)
                    if (!allowReuse) assertTrue(sizes.all { it == input.length })
                    previous = input.text
                }
                val prefix = "她把信放在桌上，又推开窗户。窗外正下着小雨，远处有灯亮着。".repeat(4)
                compare(AnnotatedString(prefix), allowReuse = false)
                compare(AnnotatedString(prefix + "她听见身后"))
                compare(AnnotatedString(prefix + "她听见身后有人说：Actually i"))
                assertTrue("the third append must measure a suffix", sizes.any { it < previous.length / 2 })
                for (tail in listOf("f she broke it", "，中文😀e\u0301", "\n第二段结尾。", " עברית וגם العربية")) {
                    compare(AnnotatedString(previous + tail))
                }
                val styled = AnnotatedString.Builder(previous + "加粗").apply {
                    addStyle(SpanStyle(fontWeight = FontWeight.Bold), 2, 5)
                }.toAnnotatedString()
                compare(styled, allowReuse = false)
                compare(AnnotatedString("不同的内容改变了前缀。".repeat(6)), allowReuse = false)
            }
        }
    }

    fun testMixedScriptPrefixesKeepGraphemesOnTheirPlannedLines() {
        show {
            val measurer = rememberTextMeasurer()
            SideEffect {
                val style = TextStyle(fontSize = 16.sp)
                val width = measurer.measure(AnnotatedString("中文混排"), style).size.width
                fun measure(s: AnnotatedString) = measurer.measure(s, style, constraints = Constraints(maxWidth = width))
                for (raw in listOf("中文换行，标点跟随。", "价格 1234567 元", "中文😀e\u0301和文字", "текст слово тест")) {
                    val full = StreamingWordWrap().plan(AnnotatedString(raw), 0, ::measure)
                    val layout = measure(full)
                    val bounds = MarkdownTextBoundaries(raw)
                    var at = 0
                    while (at < raw.length) {
                        val end = bounds.next(at)
                        assertEquals("$raw at $at", layout.getLineForOffset(at), measure(full.subSequence(0, end)).getLineForOffset(at))
                        at = end
                    }
                }
            }
        }
    }

    fun testNextLineBudgetUsesOnlyTheNextNativeLayoutHeight() {
        show {
            val measurer = rememberTextMeasurer(cacheSize = 0)
            SideEffect {
                val style = TextStyle(fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 26.sp)
                val constraints = Constraints(maxWidth = 120)
                for (fontScale in listOf(1f, .8f)) {
                    for (source in listOf(List(6) { "Ag" }.joinToString("\n"), "W".repeat(160))) {
                        val label = "fontScale=$fontScale explicit=${source.contains('\n')}"
                        fun measure(text: String, maxLines: Int = Int.MAX_VALUE): TextLayoutResult = measurer.measure(
                            AnnotatedString(text), style, softWrap = true, maxLines = maxLines,
                            constraints = constraints, density = Density(1f, fontScale), layoutDirection = LayoutDirection.Ltr)
                        val full = measure(source)
                        assertTrue("$label must contain more than three native lines", full.lineCount > 3)
                        val native = (1..3).map { lines ->
                            measure(source.take(full.getLineEnd(lines - 1, visibleEnd = true))).also {
                                assertEquals("$label prefix native line count", lines, it.lineCount)
                            }
                        }
                        for (index in 0..1) {
                            val candidate = native[index]
                            val next = native[index + 1]
                            val future = measurer.measureMarkdownNextLine(candidate, AnnotatedString(source))
                            assertNotNull("$label must measure the next native prefix", future)
                            future!!
                            assertEquals(candidate.lineCount + 1, future.lineCount)
                            assertEquals("$label measured layout must match the next native prefix", next.size.height, future.size.height)
                            val growth = next.size.height - candidate.size.height
                            val advance = (future.size.height - candidate.size.height).coerceAtLeast(0)
                            assertTrue("$label another native line must grow the layout", growth > 0)
                            assertEquals(growth, advance)
                            assertTrue("$label must not reserve the rest of the received body", full.size.height > future.size.height)
                            val bottom = candidate.size.height.toFloat()
                            for (existing in listOf(0f, .25f, .75f)) {
                                val reserve = markdownLineSpace(advance, bottom + existing, bottom)
                                assertTrue("$label reserve must cover native growth", existing + reserve >= growth.toFloat())
                                assertTrue("$label reserve is the smallest sufficient integer", existing + reserve - 1f < growth.toFloat())
                            }
                        }
                        val one = native.first()
                        val unchanged = measure(one.layoutInput.text.text, maxLines = one.lineCount + 1)
                        assertEquals("$label a line cap alone must not add height", one.size.height, unchanged.size.height)
                        assertEquals(0, markdownLineSpace((unchanged.size.height - one.size.height).coerceAtLeast(0),
                            one.size.height.toFloat(), one.size.height.toFloat()))
                        assertNull("$label unchanged text has no next line",
                            measurer.measureMarkdownNextLine(one, one.layoutInput.text))
                    }
                    fun native(text: String) = measurer.measure(AnnotatedString(text), style,
                        softWrap = true, constraints = constraints, density = Density(1f, fontScale),
                        layoutDirection = LayoutDirection.Ltr)
                    val first = native("Ag")
                    for (lineBreak in listOf("\n", "\r\n")) {
                        val prefix = native("Ag$lineBreak")
                        val next = native("Ag${lineBreak}端")
                        assertTrue(prefix.size.height > prefix.markdownPrefixHeight())
                        assertEquals(kotlin.math.ceil(prefix.getLineBottom(0)).toInt(), prefix.markdownPrefixHeight())
                        val future = checkNotNull(measurer.measureMarkdownNextLine(prefix,
                            AnnotatedString("Ag${lineBreak}端${lineBreak}未到的下一行")))
                        assertEquals(next.layoutInput.text, future.layoutInput.text)
                        assertEquals(next.size.height, future.markdownPrefixHeight())
                    }
                    for ((received, expected) in listOf(
                        "Ag\n\nAg" to "Ag\n",
                        "Ag\r\nAg\r\nAg" to "Ag\r\nAg",
                        "Ag\nAg  \nAg" to "Ag\nAg  ",
                    )) {
                        val next = measurer.measureMarkdownNextLine(first, AnnotatedString(received))
                        assertNotNull("fontScale=$fontScale must retain native line boundaries", next)
                        next!!
                        assertEquals(expected, next.layoutInput.text.text)
                        assertEquals(native(expected).lineCount, next.lineCount)
                        assertEquals(native(expected).size.height, next.size.height)
                    }
                }
            }
        }
    }

    fun testNativeTextAndCandidateCompareDensityMetricsInsteadOfProviderObjects() {
        var native: TextLayoutResult? = null
        var equivalent: TextLayoutResult? = null
        var changedDensity: TextLayoutResult? = null
        var changedFontScale: TextLayoutResult? = null
        show {
            val text = AnnotatedString("真实布局与候选必须使用相同密度数值。\nSecond line stays visible.")
            val style = androidx.compose.ui.text.TextStyle(color = Color.Black, fontSize = 16.sp, lineHeight = 26.sp)
            val measurer = androidx.compose.ui.text.rememberTextMeasurer(cacheSize = 0)
            val density = LocalDensity.current
            val otherProvider = object : Density by density {}
            androidx.compose.foundation.text.BasicText(text, Modifier.width(220.dp).testTag("native-density"), style,
                onTextLayout = { actual ->
                    native = actual
                    fun candidate(provider: Density) = measurer.measure(text, style,
                        constraints = actual.layoutInput.constraints,
                        layoutDirection = actual.layoutInput.layoutDirection, density = provider)
                    equivalent = candidate(otherProvider)
                    changedDensity = candidate(Density(density.density * 1.2f, density.fontScale))
                    changedFontScale = candidate(Density(density.density, density.fontScale * 1.2f))
                })
        }
        val actual = checkNotNull(native)
        val candidate = checkNotNull(equivalent)
        assertNotSame("The probe must exercise distinct Density providers",
            actual.layoutInput.density, candidate.layoutInput.density)
        assertEquals(actual.layoutInput.density.density, candidate.layoutInput.density.density, 0f)
        assertEquals(actual.layoutInput.density.fontScale, candidate.layoutInput.density.fontScale, 0f)
        assertTrue("Matching metrics must admit the native painted prefix", actual.canPaintPrefixOf(candidate))
        assertFalse("Changed pixel density must still invalidate the layout", actual.canPaintPrefixOf(checkNotNull(changedDensity)))
        assertFalse("Changed font scale must still invalidate the layout", actual.canPaintPrefixOf(checkNotNull(changedFontScale)))
    }

    fun testPendingListPrefixesKeepThePublishedParagraphAtBodySize() {
        var source by mutableStateOf("Search and analyse")
        show { Column(Modifier.testTag("syntax-size")) {
            val projection = rememberMarkdownProjection(listOf(source), streaming = true)
            val displayed = projection?.sources?.singleOrNull() ?: source
            ProjectedMessageMarkdown(displayed, projection?.blocks?.get(displayed), generationComplete = false)
        } }
        val original = body("syntax-size", "Search and analyse").fetchSemanticsNode().boundsInRoot
        for (next in listOf("Search and analyse\n-", "Search and analyse\n- ", "Search and analyse\n- item")) {
            mainThread { source = next }
            val node = body("syntax-size", "Search and analyse")
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(16.sp, layouts.single().layoutInput.style.fontSize)
            assertEquals(original.top, node.fetchSemanticsNode().boundsInRoot.top, 0.5f)
            assertEquals(original.height, node.fetchSemanticsNode().boundsInRoot.height, 0.5f)
        }
    }

    fun testSameTextCompletionRestoresLiteralSyntaxWithoutRemountingTheBody() {
        val source = "**unfinished"
        var streaming by mutableStateOf(true)
        show { Column(Modifier.testTag("syntax-terminal")) {
            val projection = rememberMarkdownProjection(listOf(source), streaming = streaming)
            ProjectedMessageMarkdown(source, projection?.blocks?.get(source), generationComplete = !streaming && projection != null)
        } }
        body("syntax-terminal", "unfinished").assertIsDisplayed()
        mainThread { streaming = false }
        body("syntax-terminal", source).assertIsDisplayed()
    }

    fun testUnrevealedTableRowsCannotResizeAlreadyVisibleCells() {
        var table by mutableStateOf(MarkdownParser.parse("header | second\n--- | ---\nshort | short").single() as MarkdownBlock.Table)
        val budget = markdownBlocksLength(listOf(table))
        show { Column(Modifier.width(320.dp).testTag("stable-table")) {
            ParsedMessageMarkdown("table", listOf(table), visibleCharacters = budget, generationComplete = false)
        } }
        val before = body("stable-table", "header").fetchSemanticsNode().boundsInRoot
        mainThread { table = table.copy(rows = table.rows + listOf(listOf(
            listOf(app.daiyu.android.MarkdownInline.Text("very long future cell ".repeat(20))),
            listOf(app.daiyu.android.MarkdownInline.Text("future"))))) }
        ui.waitForIdle()
        val after = body("stable-table", "header").fetchSemanticsNode().boundsInRoot
        assertEquals(before.left, after.left, 0.5f)
        assertEquals(before.top, after.top, 0.5f)
        assertEquals(before.width, after.width, 0.5f)
        assertEquals(before.height, after.height, 0.5f)
        ui.onAllNodes(hasText("very long future cell", substring = true), useUnmergedTree = true).assertCountEquals(0)
    }

    fun testStreamingAppendsDisplayCompletedSnapshotsWhileNewerParsesRemainBlocked() {
        val first = "First **bold** snapshot."
        val second = "$first More text."
        val third = "$second Latest text."
        val secondEntered = CountDownLatch(1)
        val thirdEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)
        val ready = AtomicBoolean()
        val settled = AtomicBoolean()
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == second) { secondEntered.countDown(); releaseSecond.await() }
            if (text == third) { thirdEntered.countDown(); releaseThird.await() }
            MarkdownParser.parse(text)
        }
        var resetEpoch by mutableStateOf(0L)
        var turn by mutableStateOf(ChatTurnUi.Assistant("continuous-stream", finalText = first,
            status = RunStatus.RUNNING, isStreaming = true))
        try {
            show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
                Column(Modifier.testTag("continuous-stream")) {
                    AssistantTurn(turn, ChatScreenActions(), revealResetEpoch = resetEpoch, onContentReady = { ready.set(it) },
                        onRevealSettled = { settled.set(it) })
                }
            } }
            body("continuous-stream", "First bold snapshot.").assertIsDisplayed()
            mainThread { turn = turn.copy(finalText = second) }
            ui.waitUntil(5_000) { secondEntered.count == 0L }
            mainThread { turn = turn.copy(finalText = third) }
            ui.waitForIdle()
            assertFalse(ready.get()); assertFalse(settled.get())
            releaseSecond.countDown()
            ui.waitUntil(5_000) { thirdEntered.count == 0L }
            val intermediate = body("continuous-stream", "First bold snapshot. More text.")
            intermediate.assertIsDisplayed()
            assertTrue(annotation(intermediate).spanStyles.any { it.item.fontWeight == FontWeight.Bold })
            assertEquals(1L, releaseThird.count)
            assertFalse(ready.get()); assertFalse(settled.get())
            mainThread { resetEpoch++ }
            ui.waitForIdle()
            body("continuous-stream", "First bold snapshot. More text.").assertIsDisplayed()
            assertEquals(1L, releaseThird.count)
            assertFalse(ready.get()); assertFalse(settled.get())
            mainThread { turn = turn.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            ui.waitForIdle()
            assertFalse(ready.get()); assertFalse(settled.get())
            releaseThird.countDown()
            body("continuous-stream", "First bold snapshot. More text. Latest text.").assertIsDisplayed()
            ui.waitUntil(5_000) { ready.get() && settled.get() }
        } finally { releaseSecond.countDown(); releaseThird.countDown() }
    }

    fun testPreparedMixedHistoryHasExactProjectionInItsFirstComposition() {
        val first = "Prepared **mixed** ${java.util.UUID.randomUUID()}."
        val second = "Second `code` segment."
        val sources = listOf(first, second)
        val calls = AtomicInteger()
        val parser: (String) -> List<MarkdownBlock> = {
            assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
            calls.incrementAndGet(); MarkdownParser.parse(it)
        }
        val message = app.daiyu.android.domain.Message(
            app.daiyu.android.domain.MessageId("prepared"), app.daiyu.android.domain.ConversationId("prepared-chat"),
            app.daiyu.android.domain.RunId("prepared-run"), app.daiyu.android.domain.Message.ASSISTANT_ROLE,
            listOf(app.daiyu.android.domain.MessageBlock.Text("first", first),
                app.daiyu.android.domain.MessageBlock.Text("second", second)), RunStatus.COMPLETED)
        val turn = ChatTurnMapper.map(listOf(message)).single() as ChatTurnUi.Assistant
        assertEquals(sources, turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text })
        prepareRestoredMarkdown(listOf(message), parser = parser)
        val preparedCalls = calls.get()
        val compositions = CopyOnWriteArrayList<MarkdownProjection?>()
        show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
            val projection = rememberMarkdownProjection(sources)
            SideEffect { compositions += projection }
            AssistantTurn(turn, ChatScreenActions())
        } }
        assertTrue(compositions.isNotEmpty())
        assertTrue(compositions.all { it?.sources == sources && it.parser === parser })
        val firstBody = ui.onNode((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText(first.replace("**", "")), useUnmergedTree = true)
        firstBody.assertIsDisplayed()
        assertTrue(annotation(firstBody).spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        ui.onNode((hasTestTag("message-content-text:1") or hasAnyAncestor(hasTestTag("message-content-text:1"))) and hasText("Second code segment."), useUnmergedTree = true).assertIsDisplayed()
        ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
        assertEquals(preparedCalls, calls.get())
    }

    fun testColdCompletedTurnsHideLoadingStatusAndPrematureActions() {
        val sources = listOf("你好！我是代鱼，有什么可以帮你？", "我可以帮你：\n\n- **解答问题**\n- **查看设备情况**", "当前电量 **34%**，未在充电。")
        val turns = sources.mapIndexed { index, text ->
            ChatTurnUi.Assistant("cold-$index", finalText = text, status = RunStatus.COMPLETED)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val confirmed = CopyOnWriteArrayList<Set<String>>()
        val parser: (String) -> List<MarkdownBlock> = { text ->
            assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
            entered.countDown(); release.await(); MarkdownParser.parse(text)
        }
        val autoAdvance = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
                ChatMessageList(turns, ChatScreenActions(onVisibleCompleted = { confirmed += it }))
            } }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithText("正在加载消息…", useUnmergedTree = true).assertCountEquals(0)
            turns.forEach { ui.onNodeWithTag("chat-turn:${it.id}").assertDoesNotExist() }
            ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithContentDescription("重新生成", useUnmergedTree = true).assertCountEquals(0)
            assertTrue(confirmed.flatten().isEmpty())
            release.countDown()
            ui.mainClock.autoAdvance = true
            awaitNodes(hasText("你好！我是代鱼，有什么可以帮你？"))
            awaitNodes(hasText("解答问题"))
            awaitNodes(hasText("当前电量 34%，未在充电。"))
            ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true).assertCountEquals(3)
            assertTrue(opened.isEmpty())
        } finally { release.countDown(); ui.mainClock.autoAdvance = autoAdvance }
    }

    fun testColdMixedBodyHidesLoadingWithoutPublishingReadOrRawMarkdown() {
        val source = "Cold mixed **answer**."
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = AtomicBoolean()
        val settled = AtomicBoolean()
        val parser: (String) -> List<MarkdownBlock> = { text ->
            entered.countDown(); release.await(); MarkdownParser.parse(text)
        }
        try {
            show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
                Column(Modifier.testTag("cold-mixed")) {
                    AssistantTurn(ChatTurnUi.Assistant("cold-mixed", status = RunStatus.COMPLETED,
                        content = listOf(MessageContentUi.Text("mixed", source))), ChatScreenActions(),
                        onContentReady = { ready.set(it) }, onRevealSettled = { settled.set(it) })
                }
            } }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("正在加载消息…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText(source, useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            assertFalse(ready.get()); assertFalse(settled.get())
            release.countDown()
            body("cold-mixed", "Cold mixed answer.").assertIsDisplayed()
            ui.waitUntil(5_000) { ready.get() && settled.get() }
            ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertIsDisplayed()
        } finally { release.countDown() }
    }

    fun testEmptyProjectionDoesNotCountAsPreviouslyDisplayedBody() {
        val source = "First **body**."
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = AtomicBoolean()
        val settled = AtomicBoolean()
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        markdownProjectionCache.put(MarkdownProjection(listOf(""), mapOf("" to emptyList()), parser))
        var turn by mutableStateOf(ChatTurnUi.Assistant("empty-to-body", status = RunStatus.RUNNING))
        try {
            show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
                Column(Modifier.testTag("empty-to-body")) {
                    AssistantTurn(turn, ChatScreenActions(), onContentReady = { ready.set(it) }, onRevealSettled = { settled.set(it) })
                }
            } }
            ui.waitUntil(5_000) { ready.get() }
            mainThread { turn = turn.copy(finalText = source, status = RunStatus.COMPLETED) }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("正在加载消息…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            release.countDown()
            body("empty-to-body", "First body.").assertIsDisplayed()
            ui.waitUntil(5_000) { ready.get() && settled.get() }
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertIsDisplayed()
        } finally { release.countDown() }
    }

    fun testPendingReplacementRetainsOnlyMeasuredGeometryAndReleasesItForNewAst() {
        val original = "## Original heading\n\n" + "Original paragraph with enough words to wrap. ".repeat(5)
        val parser = defaultMarkdownParser
        var source by mutableStateOf(original)
        var blocks by mutableStateOf<List<MarkdownBlock>?>(parser(original))
        var owner by mutableStateOf("same")
        var configured by mutableStateOf(parser)
        var paddingOrder by mutableStateOf(0)
        val visibility = mutableStateOf(Int.MAX_VALUE)
        show {
            CompositionLocalProvider(LocalMarkdownParser provides configured) {
                androidx.compose.runtime.key(owner) {
                    Box(Modifier.width(240.dp).testTag("replacement-host")) {
                        val tagged = Modifier.testTag("replacement-geometry")
                        val bodyModifier = when (paddingOrder) {
                            1 -> tagged.padding(vertical = 9.dp)
                            2 -> Modifier.padding(vertical = 9.dp).then(tagged)
                            else -> tagged
                        }
                        ProjectedMessageMarkdown(source, blocks,
                            Modifier.width(240.dp).then(bodyModifier), visibility = visibility)
                    }
                }
            }
        }
        fun height() = ui.onNodeWithTag("replacement-host", useUnmergedTree = true).fetchSemanticsNode().size.height
        val measured = height()
        assertTrue(measured > 0)
        val auto = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            for (pending in listOf("**replacement**", "## Ori", "")) {
                mainThread { source = pending; blocks = null }
                repeat(3) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    assertEquals("Pending body retains only its last measured geometry", measured, height())
                    ui.onAllNodesWithText("Original heading", useUnmergedTree = true).assertCountEquals(0)
                    if (pending.isNotEmpty()) ui.onAllNodesWithText(pending, useUnmergedTree = true).assertCountEquals(0)
                }
            }
            mainThread { source = "Short"; blocks = parser(source) }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            val short = height()
            assertTrue("A new AST must use its natural smaller height", short in 1 until measured)
            mainThread { source = ""; blocks = emptyList() }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals(0, height())
            mainThread { source = "pending after clear"; blocks = null }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals("A cleared body cannot resurrect an older occupied height", 0, height())
            mainThread { source = original; blocks = parser(original) }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals(measured, height())
            mainThread { source = "Hidden paragraph"; blocks = parser(source); visibility.value = 0 }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals("An undisplayed single paragraph has no occupied height", 0, height())
            ui.onNodeWithTag("replacement-geometry", useUnmergedTree = true).assertExists()
            ui.onAllNodesWithText("Hidden paragraph", useUnmergedTree = true).assertCountEquals(0)
            mainThread { source = "pending after hidden"; blocks = null }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals("A hidden paragraph cannot lend its predecessor's height", 0, height())
            mainThread { source = original; blocks = parser(original); visibility.value = Int.MAX_VALUE }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals(measured, height())
            mainThread { source = "pending owner"; blocks = null; owner = "new" }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals("A new owner cannot borrow another body's geometry", 0, height())
            mainThread { source = original; blocks = parser(original) }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals(measured, height())
            mainThread { source = "pending parser"; blocks = null; configured = { parser(it) } }
            ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
            assertEquals("Parser identity changes discard old geometry", 0, height())
            for (order in listOf(1, 2)) {
                mainThread { paddingOrder = order; configured = parser; source = original; blocks = parser(original) }
                ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
                val paddedHeight = height()
                val taggedHeight = ui.onNodeWithTag("replacement-geometry", useUnmergedTree = true).fetchSemanticsNode().size.height
                assertTrue("Ready body must include vertical padding", paddedHeight > measured)
                mainThread { source = "padded pending replacement"; blocks = null }
                ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
                assertEquals("Padding order $order must preserve the total occupied height", paddedHeight, height())
                assertEquals("Padding order $order must preserve tagged-node height", taggedHeight,
                    ui.onNodeWithTag("replacement-geometry", useUnmergedTree = true).fetchSemanticsNode().size.height)
                ui.onAllNodesWithText("Original heading", useUnmergedTree = true).assertCountEquals(0)
                mainThread { source = "Short"; blocks = parser(source) }
                ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
                assertTrue("A smaller AST must release padded geometry", height() in 1 until paddedHeight)
            }
        } finally { ui.mainClock.autoAdvance = auto }
    }

    fun testColdPendingTurnReplacementCannotBorrowAnotherAnswersBodyOrActions() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == "**pending**") { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        markdownProjectionCache.put(MarkdownProjection(listOf("**old**"), mapOf("**old**" to MarkdownParser.parse("**old**")), parser))
        var turn by mutableStateOf(ChatTurnUi.Assistant("old-turn", finalText = "**old**", status = RunStatus.COMPLETED))
        try {
            show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
                Column(Modifier.testTag("cold-replacement")) { AssistantTurn(turn, ChatScreenActions()) }
            } }
            body("cold-replacement", "old").assertIsDisplayed()
            mainThread { turn = ChatTurnUi.Assistant("pending-turn", finalText = "**pending**", status = RunStatus.COMPLETED) }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("正在加载消息…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("old", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            release.countDown()
            body("cold-replacement", "pending").assertIsDisplayed()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertIsDisplayed()
        } finally { release.countDown() }
    }

    fun testRemountUsesCachedProjectionInFirstCompositionWhileParserWorkerIsBlocked() {
        val source = "First **answer**.\n\nSecond paragraph."
        val busy = "Unrelated blocked parse for return visit"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sourceParses = AtomicInteger()
        val returning = AtomicBoolean(false)
        val firstCompositions = CopyOnWriteArrayList<MarkdownProjection?>()
        var chat by mutableStateOf(true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
            if (text == source) sourceParses.incrementAndGet()
            if (text == busy) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    if (chat) {
                        val projection = rememberMarkdownProjection(listOf(source))
                        SideEffect { if (returning.get()) firstCompositions += projection }
                        Column(Modifier.width(320.dp).testTag("return-body")) {
                            ProjectedMessageMarkdown(source, projection?.blocks?.get(source))
                        }
                    } else MessageMarkdown(busy, Modifier.testTag("other-page"))
                }
            }
            val firstBounds = body("return-body", "First answer.").fetchSemanticsNode().boundsInRoot
            val secondBounds = body("return-body", "Second paragraph.").fetchSemanticsNode().boundsInRoot
            mainThread { chat = false }
            ui.waitUntil(5_000) { entered.count == 0L }
            mainThread { returning.set(true); chat = true }
            ui.waitForIdle()
            assertTrue(firstCompositions.isNotEmpty())
            assertTrue("Every return composition already has the exact AST", firstCompositions.all { it?.sources == listOf(source) })
            assertEquals(firstBounds, body("return-body", "First answer.").fetchSemanticsNode().boundsInRoot)
            assertEquals(secondBounds, body("return-body", "Second paragraph.").fetchSemanticsNode().boundsInRoot)
            assertTrue(annotation(body("return-body", "First answer.")).spanStyles.any { it.item.fontWeight == FontWeight.Bold })
            assertEquals(1, sourceParses.get())
            assertEquals(1L, release.count)
            ui.onNodeWithText(source, useUnmergedTree = true).assertDoesNotExist()
        } finally { release.countDown() }
    }

    fun testCachedChatReturnIsFormattedAndReadReadyWithoutWaitingForAnotherParse() {
        val source = "Cached **answer**."
        val busy = "Blocked parse while the real chat list is away"
        val turn = ChatTurnUi.Assistant("cached-return", finalText = source, status = RunStatus.COMPLETED)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val confirmed = CopyOnWriteArrayList<Set<String>>()
        val calls = AtomicInteger()
        var chat by mutableStateOf(true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) calls.incrementAndGet()
            if (text == busy) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    if (chat) ChatMessageList(listOf(turn), ChatScreenActions(onVisibleCompleted = { confirmed += it }))
                    else MessageMarkdown(busy)
                }
            }
            awaitNodes(hasText("Cached answer."))
            ui.waitUntil(5_000) { confirmed.any { turn.listKey in it } }
            mainThread { chat = false }
            ui.waitUntil(5_000) { entered.count == 0L }
            confirmed.clear()
            mainThread { chat = true }
            ui.mainClock.advanceTimeBy(100)
            awaitNodes(hasText("Cached answer."))
            ui.waitUntil(5_000) { confirmed.any { turn.listKey in it } }
            assertEquals(1, calls.get())
            assertEquals(1L, release.count)
            ui.onNodeWithText(source, useUnmergedTree = true).assertDoesNotExist()
            assertTrue(opened.isEmpty())
        } finally { release.countDown() }
    }

    fun testCachedAstUsesCurrentThemeAndFontAfterRemount() {
        val source = "Theme **answer**."
        val calls = AtomicInteger()
        var chat by mutableStateOf(true)
        var dark by mutableStateOf(false)
        var font by mutableStateOf(.9f)
        var expectedColor = Color.Unspecified
        val parser: (String) -> List<MarkdownBlock> = { calls.incrementAndGet(); MarkdownParser.parse(it) }
        show {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, font)) {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                    applyInterfaceScale = false) {
                    val currentColor = conversationColors().text
                    SideEffect { expectedColor = currentColor }
                    CompositionLocalProvider(LocalMarkdownParser provides parser) {
                        if (chat) Column(Modifier.testTag("return-theme")) { MessageMarkdown(source) }
                    }
                }
            }
        }
        body("return-theme", "Theme answer.").assertIsDisplayed()
        val oldColor = expectedColor
        mainThread { chat = false }
        ui.waitForIdle()
        mainThread { dark = true; font = 1.3f; chat = true }
        val node = body("return-theme", "Theme answer.")
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        assertEquals(expectedColor, layout.layoutInput.style.color)
        assertFalse(oldColor == expectedColor)
        assertEquals(1.3f, layout.layoutInput.density.fontScale, .001f)
        assertTrue(annotation(node).spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertEquals(1, calls.get())
        assertTrue(opened.isEmpty())
    }

    fun testBlockedOldParseCannotReplaceCurrentPendingOrFormattedBody() {
        for (mixed in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val parser: (String) -> List<MarkdownBlock> = { text ->
                assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                if (text == "**old**") { entered.countDown(); release.await() }
                MarkdownParser.parse(text)
            }
            var current by mutableStateOf("**old**")
            try {
                show {
                    CompositionLocalProvider(LocalMarkdownParser provides parser) {
                        SideEffect {
                            assertSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                        }
                        Column(Modifier.testTag("race")) {
                            AssistantTurn(ChatTurnUi.Assistant("race-$mixed", status = RunStatus.RUNNING,
                                finalText = if (mixed) "" else current,
                                content = if (mixed) listOf(MessageContentUi.Text("body", current)) else emptyList()),
                                ChatScreenActions())
                        }
                    }
                }
                ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
                mainThread { current = "**current**" }
                ui.waitForIdle()
                ui.onNodeWithText("**current**", useUnmergedTree = true).assertDoesNotExist()
                ui.onNodeWithText("current", useUnmergedTree = true).assertDoesNotExist()
                ui.onNodeWithText("**old**", useUnmergedTree = true).assertDoesNotExist()
                release.countDown()
                val formatted = annotation(body("race", "current"))
                assertTrue(formatted.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
                ui.onNodeWithText("old", useUnmergedTree = true).assertDoesNotExist()
            } finally { release.countDown() }
        }
    }

    fun testRequestDisplayAdmissionWaitsForCurrentParsePauseAndNativeFinalDraw() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receipts = CopyOnWriteArrayList<Pair<Long, Int>>()
        val draws = AtomicInteger()
        val source = "ADMISSION " + "body ".repeat(12) + "END"
        val display = markdownBlocksDisplayText(MarkdownParser.parse(source))
        var revision by mutableStateOf<Long?>(null)
        var turn by mutableStateOf(ChatTurnUi.Assistant("admission", status = RunStatus.RUNNING, isStreaming = true))
        val control = ReplyPresentationControl(turn.listKey, true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                ChatMessageList(listOf(turn), ChatScreenActions(
                    replyAdmissionRevision = revision,
                    replyAdmissionKeys = if (revision != null) setOf(turn.listKey) else emptySet(),
                    onReplyAdmissionReady = { value -> receipts += value to draws.get(); revision = null }),
                    modifier = Modifier.drawWithContent { drawContent(); draws.incrementAndGet() },
                    replyPlayback = ReplyPlayback(control, false))
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread {
                control.pause(true)
                turn = turn.copy(finalText = source, isStreaming = false)
                revision = 1L
            }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
            assertTrue(receipts.isEmpty())
            ui.runOnUiThread { revision = 2L }
            release.countDown()
            repeat(15) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue(receipts.isEmpty())
            val beforeFinalDraw = draws.get()
            ui.runOnUiThread { control.pause(false) }
            advanceUntilObserved("request source fully published and native final draw", maxFrames = display.length * 4 + 12) {
                receipts.isNotEmpty()
            }
            assertEquals(listOf(2L), receipts.map { it.first })
            assertTrue(receipts.single().second > beforeFinalDraw)
            ui.onNodeWithText(display, useUnmergedTree = true).assertTextEquals(display)
            assertTrue(opened.isEmpty())
        } finally { release.countDown(); ui.mainClock.autoAdvance = true }
    }

    fun testCompletedReplyReleasesPauseWhenFinalSectionFinishesWithoutInput() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = "FINAL ANSWER " + "body ".repeat(12) + "END"
        var turn by mutableStateOf(ChatTurnUi.Assistant("terminal-controls", status = RunStatus.RUNNING, isStreaming = true))
        val control = ReplyPresentationControl(turn.listKey, true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                ChatMessageList(listOf(turn), ChatScreenActions(), replyPlayback = ReplyPlayback(control, false))
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { turn = turn.copy(finalText = source, status = RunStatus.COMPLETED, isStreaming = false) }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
            assertTrue(control.needsComposerControls(turn))
            release.countDown()
            advanceUntilObserved("final section releases composer controls without scroll, focus or a new turn",
                maxFrames = source.length * 4 + 24) { !control.needsComposerControls(turn) }
            assertTrue(control.hasTerminalDrawReceipt(turn))
            ui.onNodeWithText(source, useUnmergedTree = true).assertTextEquals(source)
        } finally { release.countDown(); ui.mainClock.autoAdvance = true }
    }

    fun testStoppedPresentationAdmitsOnlyItsCurrentParsedPrefixAfterNativeDraw() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receipts = CopyOnWriteArrayList<Pair<Long, Int>>()
        val draws = AtomicInteger()
        val prefix = "甲".repeat(20)
        val source = prefix + "乙".repeat(160)
        var revision by mutableStateOf<Long?>(null)
        var turn by mutableStateOf(ChatTurnUi.Assistant("stopped-admission", finalText = prefix,
            status = RunStatus.RUNNING, isStreaming = true))
        val control = ReplyPresentationControl(turn.listKey, true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                ChatMessageList(listOf(turn), ChatScreenActions(
                    replyAdmissionRevision = revision,
                    replyAdmissionKeys = if (revision != null) setOf(turn.listKey) else emptySet(),
                    onReplyAdmissionReady = { value -> receipts += value to draws.get(); revision = null }),
                    modifier = Modifier.drawWithContent { drawContent(); draws.incrementAndGet() },
                    replyPlayback = ReplyPlayback(control, false))
            }
        }
        ui.onNodeWithText(prefix, useUnmergedTree = true).assertTextEquals(prefix)
        captureScreenNode(node("chat-messages"))
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread {
                turn = turn.copy(finalText = source, status = RunStatus.COMPLETED, isStreaming = false)
                revision = 1L
                control.stopAtVisible()
            }
            ui.mainClock.advanceTimeByFrame()
            ui.waitUntil(5_000) { entered.count == 0L }
            repeat(8) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue("Stopping must not acknowledge an unparsed replacement", receipts.isEmpty())
            val beforeFinalDraw = draws.get()
            ui.runOnUiThread { revision = 2L }
            release.countDown()
            advanceUntilObserved("stopped prefix final draw", maxFrames = source.length * 4 + 12) {
                receipts.isNotEmpty()
            }
            assertEquals(listOf(2L), receipts.map { it.first })
            assertTrue(receipts.single().second > beforeFinalDraw)
            ui.onNodeWithText(prefix, useUnmergedTree = true).assertTextEquals(prefix)
            ui.onAllNodesWithText("乙", substring = true, useUnmergedTree = true).assertCountEquals(0)
            assertTrue(control.stopped)
            assertTrue(opened.isEmpty())
        } finally { release.countDown(); ui.mainClock.autoAdvance = true }
    }

    fun testRequestDisplayReceiptWaitsForOpenWorkflowNarrationWithoutCollapsing() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receipts = CopyOnWriteArrayList<Pair<Long, Int>>()
        val draws = AtomicInteger()
        val source = "NARRATION " + "body ".repeat(12) + "END"
        val first = WorkStepUi("first", "first tool", "done", WorkStepState.OK)
        val last = WorkStepUi("last", "last tool", "done", WorkStepState.OK)
        var revision by mutableStateOf<Long?>(null)
        var turn by mutableStateOf(ChatTurnUi.Assistant("admission-flow", status = RunStatus.RUNNING, isStreaming = true,
            content = listOf(MessageContentUi.Tool(first))))
        val control = ReplyPresentationControl(turn.listKey, true)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                ChatMessageList(listOf(turn), ChatScreenActions(
                    replyAdmissionRevision = revision,
                    replyAdmissionKeys = if (revision != null) setOf(turn.listKey) else emptySet(),
                    onReplyAdmissionReady = { value -> receipts += value to draws.get(); revision = null }),
                    modifier = Modifier.drawWithContent { drawContent(); draws.incrementAndGet() },
                    replyPlayback = ReplyPlayback(control, false))
            }
        }
        val headers = ui.onAllNodesWithTag("work-process-header")
        val body = ui.onNodeWithText(source, useUnmergedTree = true)
        headers.assertCountEquals(1)
        headers[0].assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
        ui.onNodeWithTag("tool-step:first", useUnmergedTree = true).assertExists()
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread {
                control.pause(true)
                turn = turn.copy(content = listOf(MessageContentUi.Tool(first), MessageContentUi.Text("narration", source), MessageContentUi.Tool(last)))
                revision = 1L
            }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
            assertTrue(receipts.isEmpty())
            ui.runOnUiThread { revision = 2L }
            release.countDown()
            repeat(15) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue(receipts.isEmpty())
            headers.assertCountEquals(1)
            ui.onNodeWithTag("tool-step:last", useUnmergedTree = true).assertDoesNotExist()
            val beforeFinalDraw = draws.get()
            ui.runOnUiThread { control.pause(false) }
            // Nonblank inter-tool prose ends the first section. The running card that
            // must stay open across the receipt is the next one, not its predecessor.
            advanceUntilObserved("inter-card prose and running workflow final draw", maxFrames = source.length * 4 + 24) {
                val cards = headers.fetchSemanticsNodes()
                assertTrue("Expected the finished card and at most one live card", cards.size in 1..2)
                assertEquals("已折叠", cards.first().config[SemanticsProperties.StateDescription])
                if (cards.size == 2) {
                    body.assertIsDisplayed()
                    assertEquals("已展开", cards.last().config[SemanticsProperties.StateDescription])
                } else assertTrue("Receipt preceded the live card", receipts.isEmpty())
                receipts.isNotEmpty()
            }
            assertEquals(listOf(2L), receipts.map { it.first })
            assertTrue(receipts.single().second > beforeFinalDraw)
            body.assertTextEquals(source)
            ui.onNodeWithTag("tool-step:first", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("tool-step:last", useUnmergedTree = true).assertExists()
            headers.assertCountEquals(2)
            headers[1].assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
            assertTrue(opened.isEmpty())
        } finally { release.countDown(); ui.mainClock.autoAdvance = true }
    }

    fun testQueuedUserReceiptWaitsUntilOldWorkCardHasActuallyClosedWithoutAnswer() {
        val first = WorkStepUi("queued-old", "old workflow", "done", WorkStepState.OK)
        val turn = ChatTurnUi.Assistant("queued-boundary", status = RunStatus.RUNNING,
            content = listOf(MessageContentUi.Tool(first)))
        val user = ChatTurnUi.User("admitted-user", "queued message")
        val next = ChatTurnUi.Assistant("next-workflow", status = RunStatus.RUNNING,
            content = listOf(MessageContentUi.Tool(first.copy(id = "queued-next", renderKey = "queued-next"))))
        var turns by mutableStateOf<List<ChatTurnUi>>(listOf(turn))
        var revision by mutableStateOf<Long?>(null)
        val receipts = CopyOnWriteArrayList<Long>()
        show {
            ChatMessageList(turns, ChatScreenActions(replyAdmissionRevision = revision,
                replyAdmissionKeys = if (revision != null) setOf(turn.listKey) else emptySet(),
                workflowClosingKeys = if (revision != null) setOf(turn.listKey) else emptySet(),
                onReplyAdmissionReady = {
                    if (receipts.isEmpty()) receipts += it
                }))
        }
        val header = ui.onNodeWithTag("work-process-header")
        val expanded = androidx.compose.ui.semantics.SemanticsProperties.StateDescription
        header.assert(SemanticsMatcher.expectValue(expanded, "已展开"))
        ui.onNodeWithTag("tool-step:queued-old", useUnmergedTree = true).assertExists()
        val trace = java.util.ArrayDeque<String>()
        val observation = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            val event = row.optString("event")
            if (event.startsWith("reply_admission_") || event == "workflow_disclosure_state") synchronized(trace) {
                if (trace.size == 32) trace.removeFirst()
                trace.addLast(row.toString())
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { revision = 7L }
            assertTrue(receipts.isEmpty())
            advanceUntilObserved("native draw releases the exact revision") { receipts.isNotEmpty() }
            // Animation can still keep outgoing nodes mounted when the queue target stops matching.
            // Observe the direction on every frame, then verify that the old detail really unmounts.
            ui.runOnUiThread { revision = null }
            repeat(24) {
                ui.mainClock.advanceTimeByFrame()
                header.assert(SemanticsMatcher.expectValue(expanded, "已折叠"))
            }
            advanceUntilObserved("old detail unmounts without reopening") {
                header.assert(SemanticsMatcher.expectValue(expanded, "已折叠"))
                ui.onAllNodesWithTag("tool-step:queued-old", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
        } catch (failure: AssertionError) {
            throw AssertionError("Queued workflow admission frames:\n${synchronized(trace) { trace.joinToString("\n") }}", failure)
        } finally { observation.close(); ui.mainClock.autoAdvance = true }
        assertEquals(listOf(7L), receipts.toList())
        header.assert(SemanticsMatcher.expectValue(expanded, "已折叠"))
        ui.onNodeWithTag("tool-step:queued-old", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText(user.text).assertDoesNotExist()
        ui.onNodeWithTag("tool-step:queued-next", useUnmergedTree = true).assertDoesNotExist()
        ui.runOnUiThread {
            val sealedWork = checkNotNull(turn.workflowContent().work).copy(running = false, summary = "已完成")
            turns = listOf(turn.copy(workflowPrefixSealed = true, workProcess = sealedWork), user, next)
        }
        ui.onNodeWithText(user.text).assertExists()
        ui.onNodeWithTag("tool-step:queued-next", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("tool-step:queued-old", useUnmergedTree = true).assertDoesNotExist()
        ui.onNode(hasTestTag("work-process-header") and SemanticsMatcher.expectValue(expanded, "已折叠")).performClick()
        ui.onNodeWithTag("tool-step:queued-old", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("tool-step:queued-next", useUnmergedTree = true).assertExists()
        assertEquals(listOf(7L), receipts.toList())
    }

    fun testCompletedTurnCannotConfirmReadUntilCurrentMarkdownIsReady() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val confirmed = CopyOnWriteArrayList<Set<String>>()
        val turn = ChatTurnUi.Assistant("read-ready", finalText = "**answer**", status = RunStatus.COMPLETED)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            entered.countDown(); release.await(); MarkdownParser.parse(text)
        }
        val autoAdvance = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    ChatMessageList(listOf(turn),
                        ChatScreenActions(onVisibleCompleted = { confirmed += it }))
                }
            }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithText("**answer**", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("answer", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("正在加载消息…", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("chat-turn:${turn.id}").assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            assertTrue(confirmed.none { turn.listKey in it })
            release.countDown()
            ui.mainClock.autoAdvance = true
            awaitNodes(hasText("answer"))
            ui.waitUntil(timeoutMillis = 5_000) { confirmed.any { turn.listKey in it } }
        } finally { release.countDown(); ui.mainClock.autoAdvance = autoAdvance }
    }

    fun testAppendedBodyKeepsMarkdownGeometryThroughPendingParseAndCompletion() {
        val first = "First bold paragraph."
        val second = "Second paragraph."
        val source = "First **bold** paragraph.\n\n$second"
        val appended = "$source\n\nThird paragraph."
        for (mixed in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val ready = AtomicBoolean(false)
            val seen = CopyOnWriteArrayList<String>()
            val parser: (String) -> List<MarkdownBlock> = { text ->
                assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                seen += text
                if (text == appended) { entered.countDown(); release.await() }
                MarkdownParser.parse(text)
            }
            var current by mutableStateOf(source)
            var status by mutableStateOf(RunStatus.RUNNING)
            try {
                show {
                    CompositionLocalProvider(LocalMarkdownParser provides parser) {
                        Column(Modifier.width(320.dp).testTag("stable-body")) {
                            AssistantTurn(ChatTurnUi.Assistant("stable-$mixed", status = status, isStreaming = status == RunStatus.RUNNING,
                                finalText = if (mixed) "" else current,
                                content = if (mixed) listOf(MessageContentUi.Text("body", current)) else emptyList()),
                                ChatScreenActions(), onContentReady = { ready.set(it) })
                        }
                    }
                }
                val firstBounds = body("stable-body", first).fetchSemanticsNode().boundsInRoot
                val secondBounds = body("stable-body", second).fetchSemanticsNode().boundsInRoot
                assertTrue(annotation(body("stable-body", first)).spanStyles.any {
                    it.item.fontWeight == FontWeight.Bold
                })
                ui.waitUntil(5_000) { ready.get() }
                mainThread { current = appended }
                ui.waitUntil(5_000) { entered.count == 0L }
                ui.waitForIdle()
                assertFalse(ready.get())
                ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
                assertEquals(firstBounds, body("stable-body", first).fetchSemanticsNode().boundsInRoot)
                assertEquals(secondBounds, body("stable-body", second).fetchSemanticsNode().boundsInRoot)
                ui.onNodeWithText(appended, useUnmergedTree = true).assertDoesNotExist()
                ui.onNodeWithText("Third paragraph.", useUnmergedTree = true).assertDoesNotExist()
                mainThread { status = RunStatus.COMPLETED }
                ui.waitForIdle()
                assertFalse(ready.get())
                ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()
                assertEquals(firstBounds, body("stable-body", first).fetchSemanticsNode().boundsInRoot)
                assertEquals(secondBounds, body("stable-body", second).fetchSemanticsNode().boundsInRoot)
                release.countDown()
                body("stable-body", "Third paragraph.").assertIsDisplayed()
                ui.waitUntil(5_000) { ready.get() }
                assertEquals(firstBounds, body("stable-body", first).fetchSemanticsNode().boundsInRoot)
                assertEquals(secondBounds, body("stable-body", second).fetchSemanticsNode().boundsInRoot)
                assertEquals(listOf(source, appended), seen.toList())
                assertTrue(opened.isEmpty())
            } finally { release.countDown() }
        }
    }

    fun testPendingAppendCannotConfirmReadUsingPreviouslyPublishedBody() {
        val source = "First **paragraph**.\n\nSecond paragraph."
        val appended = "$source\n\nFinal paragraph."
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val confirmed = CopyOnWriteArrayList<Set<String>>()
        var turn by mutableStateOf(ChatTurnUi.Assistant("read-append", finalText = source,
            status = RunStatus.RUNNING))
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == appended) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        val autoAdvance = ui.mainClock.autoAdvance
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    ChatMessageList(listOf(turn),
                        ChatScreenActions(onVisibleCompleted = { confirmed += it }))
                }
            }
            awaitNodes(hasText("Second paragraph."))
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread { turn = turn.copy(finalText = appended, status = RunStatus.COMPLETED) }
            ui.mainClock.advanceTimeBy(100)
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithText("Second paragraph.", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(confirmed.none { turn.listKey in it })
            release.countDown()
            ui.mainClock.autoAdvance = true
            awaitNodes(hasText("Final paragraph."))
            ui.waitUntil(5_000) { confirmed.any { turn.listKey in it } }
        } finally { release.countDown(); ui.mainClock.autoAdvance = autoAdvance }
    }

    fun testReorderedMixedTextKeepsEachPublishedBodyWithItsItemIdentity() {
        val first = "First **segment**."
        val second = "Second **segment**."
        val appended = "$second Appended."
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var content by mutableStateOf(listOf(
            MessageContentUi.Text("first", first), MessageContentUi.Text("second", second)))
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == appended) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    AssistantTurn(ChatTurnUi.Assistant("mixed-order", status = RunStatus.RUNNING,
                        content = content), ChatScreenActions())
                }
            }
            awaitNodes(hasText("First segment."))
            awaitNodes(hasText("Second segment."))
            mainThread { content = listOf(MessageContentUi.Text("second", appended),
                MessageContentUi.Text("first", first)) }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            val firstNode = ui.onNodeWithText("First segment.", useUnmergedTree = true)
            val secondNode = ui.onNodeWithText("Second segment.", useUnmergedTree = true)
            firstNode.assertIsDisplayed()
            secondNode.assertIsDisplayed()
            assertTrue(secondNode.fetchSemanticsNode().boundsInRoot.top <
                firstNode.fetchSemanticsNode().boundsInRoot.top)
            ui.onNodeWithText(appended, useUnmergedTree = true).assertDoesNotExist()
            release.countDown()
            awaitNodes(hasText("Second segment. Appended."))
            firstNode.assertIsDisplayed()
        } finally { release.countDown() }
    }

    fun testDifferentTurnWithAppendedTextCannotReusePublishedBody() {
        val source = "First **paragraph**."
        val appended = "$source new owner"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var turn by mutableStateOf(ChatTurnUi.Assistant("first-owner", finalText = source,
            status = RunStatus.RUNNING))
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == appended) { entered.countDown(); release.await() }
            MarkdownParser.parse(text)
        }
        try {
            show {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    AssistantTurn(turn, ChatScreenActions())
                }
            }
            awaitNodes(hasText("First paragraph."))
            mainThread { turn = turn.copy(id = "next-owner", listKey = "next-owner", finalText = appended) }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            ui.onNodeWithText("First paragraph.", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText(appended, useUnmergedTree = true).assertDoesNotExist()
            release.countDown()
            awaitNodes(hasText("First paragraph. new owner"))
        } finally { release.countDown() }
    }

    fun testDepthFallbackHasNoComposeLinkAnnotations() {
        for (closed in listOf(true, false)) {
            val literal = "~~~\n[x](https://code.test)" + if (closed) "\n~~~" else ""
            val source = literal.lines().joinToString("\n") { "> ".repeat(24) + it }
            val result = annotateMessageMarkdown(source, androidx.compose.ui.graphics.Color.Blue) { opened += it }
            assertEquals(literal, result.text)
            assertTrue(result.getLinkAnnotations(0, result.length).isEmpty())
            assertTrue(opened.isEmpty())
        }
    }

    override fun setUp() {
        super.setUp()
        opened.clear()
    }

    private fun show(content: @Composable () -> Unit) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalUriHandler provides uriHandler) { content() }
                }
            }
        }
        ui.waitForIdle()
    }

    private fun advanceUntilObserved(description: String, maxFrames: Int = 60, observed: () -> Boolean) {
        check(!ui.mainClock.autoAdvance)
        ui.waitForIdle()
        if (observed()) return
        repeat(maxFrames) {
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            if (requiresWindowDraw) awaitNativeWindowDraw(activity.window.decorView)
            if (observed()) return
        }
        assertTrue("$description was not observed within $maxFrames frames", observed())
    }

    private fun awaitNodes(matcher: SemanticsMatcher, count: Int = 1) {
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == count
        }
    }

    private fun body(parent: String, text: String = visible): SemanticsNodeInteraction {
        val matcher = hasText(text) and hasAnyAncestor(hasTestTag(parent))
        awaitNodes(matcher)
        return ui.onNode(matcher, useUnmergedTree = true)
    }

    private fun annotation(node: SemanticsNodeInteraction): AnnotatedString =
        node.fetchSemanticsNode().config[SemanticsProperties.Text].single()

    private fun assertStyles(text: AnnotatedString) {
        assertEquals(visible, text.text)
        val bold = text.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals(0, bold.start); assertEquals(4, bold.end)
        val italic = text.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals(5, italic.start); assertEquals(11, italic.end)
        val code = text.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(visible.indexOf("**code**"), code.start)
        assertEquals(visible.indexOf(" site"), code.end)
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals(visible.lastIndexOf("site"), link.start); assertEquals(visible.length, link.end)
        assertEquals("https://example.test", (link.item as LinkAnnotation.Url).url)
        // No annotation may execute the URL which only appears inside the code literal.
        assertTrue(text.getLinkAnnotations(code.start, code.end).isEmpty())
    }

    private fun clickCharacter(node: SemanticsNodeInteraction, offset: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val point = layouts.single().getBoundingBox(offset).center
        node.performTouchInput { click(point) }
        ui.waitForIdle()
    }

    fun testOrdinaryAndMixedAssistantUseTheSameStyledClickableBody() {
        show {
            Column {
                Column(Modifier.testTag("ordinary")) {
                    // Calls AssistantTextContent through the production AssistantTurn branch.
                    AssistantTurn(ChatTurnUi.Assistant("plain", finalText = source, status = RunStatus.RUNNING), ChatScreenActions())
                }
                Column(Modifier.testTag("mixed")) {
                    AssistantTurn(ChatTurnUi.Assistant("mixed", status = RunStatus.RUNNING, content = listOf(
                        MessageContentUi.Text("body", source), MessageContentUi.Image(image),
                    )), ChatScreenActions())
                }
            }
        }
        assertStyles(annotation(body("ordinary")))
        assertStyles(annotation(body("mixed")))
        assertEquals("composition must not open links", emptyList<String>(), opened.toList())
        // Non-link/code clicks are inert. Both real consumers open only an explicit URL tap.
        clickCharacter(body("ordinary"), visible.indexOf("**code**"))
        assertTrue(opened.isEmpty())
        clickCharacter(body("ordinary"), visible.lastIndexOf("site"))
        clickCharacter(body("mixed"), visible.lastIndexOf("site"))
        assertEquals(listOf("https://example.test", "https://example.test"), opened.toList())
    }

    fun testCodeDelimitersDoNotHideExternalStylesOrClickableLink() {
        val source = "😀 `*` *italic* `[` [site](https://example.test)"
        val visible = "😀 * italic [ site"
        show {
            Column(Modifier.testTag("code-delimiters")) {
                MessageMarkdown(source)
            }
        }
        val node = body("code-delimiters", visible)
        val text = annotation(node)
        assertEquals(visible, text.text)
        val code = text.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }.sortedBy { it.start }
        assertEquals(2, code.size)
        assertEquals(3, code[0].start); assertEquals(4, code[0].end)
        assertEquals(12, code[1].start); assertEquals(13, code[1].end)
        val italic = text.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals(5, italic.start); assertEquals(11, italic.end)
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals(14, link.start); assertEquals(18, link.end)
        assertEquals("https://example.test", (link.item as LinkAnnotation.Url).url)
        code.forEach { assertTrue(text.getLinkAnnotations(it.start, it.end).isEmpty()) }
        assertTrue("composition must not open links", opened.isEmpty())
        clickCharacter(node, 3)
        assertTrue("code '*' must not open links", opened.isEmpty())
        clickCharacter(node, 12)
        assertTrue("code '[' must not open links", opened.isEmpty())
        clickCharacter(node, 5)
        assertTrue("non-link italic must not open links", opened.isEmpty())
        clickCharacter(node, 14)
        assertEquals(listOf("https://example.test"), opened.toList())
    }

    fun testBothAssistantBodiesStillOfferTextSelectionWithoutOpeningLinks() {
        val presses = CopyOnWriteArrayList<org.json.JSONObject>()
        app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_text_selection_press") presses += row
        }.use {
            for (mixed in listOf(false, true)) {
                presses.clear()
                show {
                    Box(Modifier.traceChatTextSelection(ChatSelectionSurface.CHAT)) {
                        Column(Modifier.traceChatTextSelection(ChatSelectionSurface.LIST).testTag("selectable")) {
                            AssistantTurn(ChatTurnUi.Assistant("selection", status = RunStatus.RUNNING,
                                finalText = if (mixed) "" else source,
                                content = if (mixed) listOf(MessageContentUi.Text("body", source)) else emptyList(),
                            ), ChatScreenActions())
                        }
                    }
                }
                val target = body("selectable")
                val layouts = mutableListOf<TextLayoutResult>()
                target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                val point = layouts.single().getBoundingBox(1).center
                target.performTouchInput { click(point) }
                ui.waitForIdle()
                assertTrue("ordinary taps should not be retained", presses.isEmpty())
                target.performTouchInput { longClick(point) }
                // The standard SelectionContainer exposes two handle semantics in its popups.
                val selectionHandle = SemanticsMatcher("selection handle") { node ->
                    node.config.any { it.key.name == "SelectionHandleInfo" }
                }
                ui.waitUntil(timeoutMillis = 5_000) {
                    ui.onAllNodes(selectionHandle, useUnmergedTree = true).fetchSemanticsNodes().size == 2
                }
                assertTrue("selection must not activate a link", opened.isEmpty())
                assertEquals(setOf("CHAT", "LIST", "MARKDOWN"), presses.map { it.getString("surface") }.toSet())
                assertEquals(1, presses.map { it.getLong("down_uptime_ms") }.distinct().size)
                val markdown = presses.single { it.getString("surface") == "MARKDOWN" }
                assertTrue(markdown.getBoolean("text_handle_feedback_requested"))
                assertFalse(markdown.getBoolean("consumed_move_before_timeout"))
            }
        }
    }

    fun testUserTextStaysOriginalInBothBranchesAndUnsafeAssistantLinksStayInert() {
        val unsafe = "[x](javascript:alert) [y](content://private/1) <b>raw HTML</b>"
        val unsafeReady = AtomicBoolean(false)
        show {
            Column {
                Column(Modifier.testTag("user-plain")) {
                    UserTurn(ChatTurnUi.User("user", source), ChatScreenActions())
                }
                Column(Modifier.testTag("user-mixed")) {
                    UserTurn(ChatTurnUi.User("user-images", "ignored", content = listOf(
                        MessageContentUi.Text("body", source),
                    )), ChatScreenActions())
                }
                Column(Modifier.testTag("unsafe")) {
                    AssistantTurn(ChatTurnUi.Assistant("unsafe", finalText = unsafe, status = RunStatus.RUNNING),
                        ChatScreenActions(), onContentReady = { unsafeReady.set(it) })
                }
            }
        }
        listOf("user-plain", "user-mixed").forEach { parent ->
            val node = body(parent, source)
            val text = annotation(node)
            assertEquals(source, text.text)
            assertTrue(text.spanStyles.isEmpty())
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
            clickCharacter(node, source.lastIndexOf("site"))
        }
        ui.waitUntil(timeoutMillis = 5_000) { unsafeReady.get() }
        val unsafeNode = body("unsafe", unsafe)
        assertTrue(annotation(unsafeNode).getLinkAnnotations(0, unsafe.length).isEmpty())
        clickCharacter(unsafeNode, 1)
        assertTrue(opened.isEmpty())
    }

    fun testStructuredBlocksAndTableUseSelectableStyledTextAndExplicitLinks() {
        val code = "| a | b |\n| --- | --- |\n| [fake](https://code.test) | **literal** |\n"
        show {
            Column(Modifier.width(300.dp).verticalScroll(rememberScrollState()).testTag("structured")) {
                MessageMarkdown("## Heading\n\n> quote **bold**\n\n- [x] done\n- pending\n\n" +
                    "| Name | Value |\n| :--- | ---: |\n| ~~old~~ | [**site**](https://example.test) |\n\n" +
                    "~~~md\n${code}~~~\n\n<div>raw</div> [x](javascript:alert)")
            }
        }
        awaitNodes(hasText("Heading"))
        val heading = ui.onNodeWithText("Heading", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals(22.sp, layouts.single().layoutInput.style.fontSize)
        assertEquals(30.sp, layouts.single().layoutInput.style.lineHeight)
        assertEquals(FontWeight.Bold, layouts.single().layoutInput.style.fontWeight)
        val quote = annotation(ui.onNodeWithText("quote bold", useUnmergedTree = true))
        assertEquals(6, quote.spanStyles.single { it.item.fontWeight == FontWeight.Bold }.start)
        ui.onNodeWithText("☑", useUnmergedTree = true).assertExists()
        ui.onNodeWithText("•", useUnmergedTree = true).assertExists()
        val strike = annotation(ui.onNodeWithText("old", useUnmergedTree = true))
        assertTrue(strike.spanStyles.any { it.item.textDecoration == androidx.compose.ui.text.style.TextDecoration.LineThrough })
        val site = ui.onNodeWithText("site", useUnmergedTree = true)
        val siteText = annotation(site)
        assertTrue(siteText.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertEquals(1, siteText.getLinkAnnotations(0, siteText.length).size)
        val displayCode = code.removeSuffix("\n")
        val codeNode = ui.onNodeWithText(displayCode, useUnmergedTree = true)
        assertTrue(annotation(codeNode).getLinkAnnotations(0, displayCode.length).isEmpty())
        val unsafe = "<div>raw</div> [x](javascript:alert)"
        val unsafeText = annotation(ui.onNodeWithText(unsafe, useUnmergedTree = true))
        assertTrue(unsafeText.getLinkAnnotations(0, unsafeText.length).isEmpty())
        assertTrue("rendering must not open links", opened.isEmpty())
        site.scrollToVisible()
        clickCharacter(site, 0)
        assertEquals(listOf("https://example.test"), opened.toList())
    }

    fun testCodeHeaderDefaultsMissingLanguageToTextAndPreservesExplicitLabels() {
        var markdown by mutableStateOf("")
        show { Column(Modifier.width(300.dp)) { MessageMarkdown(markdown) } }
        val cases = listOf("" to "text", " \t " to "text", "text" to "text", "sh" to "sh", "python" to "python")
        cases.forEachIndexed { index, (language, expected) ->
            val code = "payload-$index"
            mainThread { markdown = "```$language\n$code\n```" }
            awaitNodes(hasTestTag("markdown-code-text") and hasText(code))
            val label = hasAnyAncestor(hasTestTag("markdown-code-header")) and hasText(expected)
            awaitNodes(label)
            ui.onNode(label, useUnmergedTree = true).assertTextEquals(expected).assertIsDisplayed()
        }
        mainThread { markdown = "    indented code" }
        awaitNodes(hasTestTag("markdown-code-text") and hasText("indented code"))
        val label = hasAnyAncestor(hasTestTag("markdown-code-header")) and hasText("text")
        awaitNodes(label)
        ui.onNode(label, useUnmergedTree = true).assertTextEquals("text").assertIsDisplayed()
    }

    fun testCodeBlocksAreCenteredAndCopyTheirExactCodeFromTheTopRightAction() {
        val first = "  echo \"代鱼\"\nls -la\n"
        val second = "println(\"second\")\n"
        show {
            Column(Modifier.width(300.dp).verticalScroll(rememberScrollState()).testTag("code-host")) {
                MessageMarkdown("```sh\n${first}```\n\n```kotlin\n${second}```")
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"), count = 2)
        val host = ui.onNodeWithTag("code-host", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val cards = ui.onAllNodesWithTag("markdown-code-block", useUnmergedTree = true)
        val firstCard = cards[0].fetchSemanticsNode().boundsInRoot
        val firstCopy = ui.onAllNodesWithTag("markdown-code-copy", useUnmergedTree = true)[0]
        val copyBounds = firstCopy.fetchSemanticsNode().boundsInRoot
        val codeText = ui.onAllNodesWithTag("markdown-code-text", useUnmergedTree = true)[0]
        val codeBounds = codeText.fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        codeText.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals(TextAlign.Left, layouts.single().layoutInput.style.textAlign)
        assertEquals(host.center.x, firstCard.center.x, 1f)
        assertTrue(copyBounds.right <= firstCard.right)
        assertTrue(copyBounds.left > firstCard.center.x)
        assertTrue(copyBounds.top < codeBounds.top)
        firstCopy.assertHasClickAction().performClick()
        mainThread {
            val manager = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            assertEquals(first, manager.primaryClip!!.getItemAt(0).text.toString())
        }
        val secondCopy = ui.onAllNodesWithTag("markdown-code-copy", useUnmergedTree = true)[1]
        secondCopy.scrollToVisible().performClick()
        mainThread {
            val manager = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            assertEquals(second, manager.primaryClip!!.getItemAt(0).text.toString())
        }
        secondCopy.onChild().assertContentDescriptionEquals("已复制代码")
        assertTrue(opened.isEmpty())
    }

    @Composable
    @Suppress("DEPRECATION")
    private fun WithCodeClipboard(density: Float, onCopy: (String) -> Unit, content: @Composable () -> Unit) {
        val clipboard = LocalClipboardManager.current
        val isolated = androidx.compose.runtime.remember(clipboard, onCopy) {
            object : androidx.compose.ui.platform.ClipboardManager by clipboard {
                override fun setText(annotatedString: AnnotatedString) { onCopy(annotatedString.text) }
            }
        }
        CompositionLocalProvider(LocalClipboardManager provides isolated,
            LocalDensity provides Density(density, fontScale = 1f), content = content)
    }

    fun testListContinuationCodeUsesBodyWidthAndKeepsTextIndent() {
        val path = "/workspace/示例/start-demo.sh"
        val source = "本次按以下步骤操作：\n- 脚本位置：`$path`\n- 直接执行下面的命令：\n" +
            "  ```bash\n  bash $path\n  ```\n\n  执行前请确认路径。\n\n完成后查看输出。"
        val density = activity.resources.displayMetrics.density
        val blocks = MarkdownParser.parse(source)
        val list = blocks.filterIsInstance<MarkdownBlock.Items>().single()
        assertTrue(list.items.last().blocks[1] is MarkdownBlock.Code)
        lateinit var layer: GraphicsLayer
        var copied: String? = null
        show {
            WithCodeClipboard(density, { copied = it }) {
                layer = rememberGraphicsLayer()
                Column(Modifier.width(374.dp).drawWithContent {
                    layer.record { this@drawWithContent.drawContent() }; drawLayer(layer)
                }.background(top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background).padding(12.dp)) {
                    ParsedMessageMarkdown(source, blocks, Modifier.testTag("list-code-host"))
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        fun bounds(tag: String) = ui.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
        val host = bounds("list-code-host")
        val card = bounds("markdown-code-block")
        val before = ui.onNodeWithText("直接执行下面的命令：", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val after = ui.onNodeWithText("执行前请确认路径。", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(4f * density, card.left - host.left, 2f)
        assertEquals(4f * density, host.right - card.right, 2f)
        assertTrue(before.left > card.left && before.bottom < card.top && card.bottom < after.top)
        assertEquals(before.left, after.left, 1f)
        ui.onNodeWithTag("markdown-code-text", true).assertTextEquals("bash $path")
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("exportCodeFixture") == "true") {
            ui.waitForIdle()
            val bitmap = runBlocking {
                layer.toImageBitmap().asAndroidBitmap().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            }
            java.io.File(activity.cacheDir, "list-code-fixture.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        ui.onNodeWithTag("markdown-code-copy", true).performClick()
        mainThread { assertEquals("bash $path\n", copied) }
    }

    fun testListCodeRespectsNumberAndRevealBudget() {
        val code = MarkdownBlock.Code("echo 1\n", "sh")
        val lead = MarkdownBlock.Paragraph(listOf(app.daiyu.android.MarkdownInline.Text("执行")))
        var item by mutableStateOf(MarkdownBlock.Item(listOf(lead, code)))
        var visible by mutableStateOf(2)
        show {
            val numbered = MarkdownBlock.Items(true, 123, listOf(item))
            Column(Modifier.width(300.dp).testTag("number-code-host")) {
                ParsedMessageMarkdown("", listOf(numbered), visibleCharacters = visible)
            }
        }
        ui.onNodeWithTag("markdown-code-block", true).assertDoesNotExist()
        mainThread { visible = 6 }
        awaitNodes(hasTestTag("markdown-code-text") and hasText("echo"))
        val host = ui.onNodeWithTag("number-code-host", true).fetchSemanticsNode().boundsInRoot
        fun card() = ui.onNodeWithTag("markdown-code-block", true).fetchSemanticsNode().boundsInRoot
        assertEquals(host.center.x, card().center.x, 1f)
        mainThread { item = MarkdownBlock.Item(listOf(code)); visible = Int.MAX_VALUE }
        awaitNodes(hasTestTag("markdown-code-text") and hasText("echo 1"))
        val number = ui.onNodeWithText("123.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("a leading card must not cover its number", number.right <= card().left)
        mainThread { item = item.copy(showMarker = false) }
        ui.waitForIdle()
        assertEquals("continuation window has no marker", host.center.x, card().center.x, 1f)
    }

    fun testClosedCodeHasCompactVerticalSpacingAndKeepsExactPayload() {
        val original = "  echo 代鱼  \n"
        val density = activity.resources.displayMetrics.density
        var copied: String? = null
        show {
            WithCodeClipboard(density, { copied = it }) {
                Column(Modifier.width(300.dp)) {
                    MessageMarkdown("```sh\n${original}```")
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        val text = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true)
        text.assertTextEquals(original.removeSuffix("\n"))
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals("closing fence must not add an empty display line", 1, layouts.single().lineCount)
        val textBounds = text.fetchSemanticsNode().boundsInRoot
        val viewportBounds = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("compact top padding", 8f * density, textBounds.top - viewportBounds.top, 2f)
        assertEquals("compact bottom padding", 8f * density, viewportBounds.bottom - textBounds.bottom, 2f)
        ui.onNodeWithTag("markdown-code-copy", useUnmergedTree = true).performClick()
        mainThread { assertEquals(original, copied) }
    }

    fun testCodeKeepsReadableWidthAndAdaptsHeightAcrossUpdates() {
        var code by mutableStateOf("ls -la")
        val density = activity.resources.displayMetrics.density
        var maxBodyHeightPx = 0f
        show {
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1f)) {
                val maximum = (LocalConfiguration.current.screenHeightDp * .25f).coerceIn(128f, 220f)
                SideEffect { maxBodyHeightPx = maximum * density }
                Column(Modifier.width(300.dp).testTag("code-size-host")) {
                    MarkdownCodeBlock(MarkdownBlock.Code(code, "sh"), Int.MAX_VALUE, true)
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        val host = ui.onNodeWithTag("code-size-host", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
        fun cardBounds() = ui.onNodeWithTag("markdown-code-block", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun viewportHeight() = viewport.fetchSemanticsNode().boundsInRoot.height
        fun horizontalRange() = viewport.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        fun verticalRange() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun assertReadableWidth() {
            val card = cardBounds()
            assertEquals("code must not collapse to its toolbar width", host.width - 8f * density, card.width, 2f)
            assertEquals(host.center.x, card.center.x, 1f)
        }
        assertReadableWidth()
        val oneLineHeight = viewportHeight()
        val textHeight = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertEquals("one line needs only its text and padding", textHeight + 16f * density, oneLineHeight, 2f)
        assertTrue("the cap is not a minimum height", oneLineHeight < 128f * density)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        assertEquals(0f, horizontalRange().maxValue(), 1f)
        val language = ui.onNodeWithText("sh", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val buttons = listOf("download", "expand", "copy").map {
            ui.onNodeWithTag("markdown-code-$it", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        }
        val card = cardBounds()
        assertTrue("language remains visible", language.width > 0f && language.right <= buttons.first().left)
        buttons.forEach { assertTrue(it.left >= card.left && it.right <= card.right + 1f) }
        buttons.zipWithNext().forEach { (a, b) -> assertTrue(a.right <= b.left + 1f) }
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()

        mainThread { code = "ls\nls -l\nls -a" }
        ui.waitForIdle()
        assertReadableWidth()
        assertTrue("height grows with the visible lines", viewportHeight() > oneLineHeight + 1f)
        assertTrue("three lines do not fill the maximum viewport", viewportHeight() < maxBodyHeightPx - 1f)
        val threeLineTextHeight = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertEquals("three lines leave no unused body height", threeLineTextHeight + 16f * density, viewportHeight(), 2f)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()

        mainThread { code = "wide ".repeat(100) }
        ui.waitForIdle()
        assertReadableWidth()
        assertEquals("a long single line only scrolls horizontally", oneLineHeight, viewportHeight(), 2f)
        assertTrue(horizontalRange().maxValue() > 0f)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
        viewport.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue(horizontalRange().value() > 0f)

        mainThread { code = (1..80).joinToString("\n") { "echo $it" } }
        ui.waitUntil(5_000) { verticalRange().maxValue() > 0f }
        assertReadableWidth()
        assertEquals("only overflowing content reaches the cap", maxBodyHeightPx, viewportHeight(), 2f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertIsDisplayed().performClick()
        viewport.performTouchInput { swipeUp() }
        ui.waitForIdle()
        assertTrue(verticalRange().value() > 0f)

        mainThread { code = "ls -la" }
        ui.waitUntil(5_000) { verticalRange().maxValue() == 0f }
        assertReadableWidth()
        assertEquals("shrinking content releases the extra height", oneLineHeight, viewportHeight(), 2f)
        assertEquals(0f, verticalRange().value(), 1f)
        assertEquals(0f, horizontalRange().maxValue(), 1f)
        assertEquals(0f, horizontalRange().value(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testCodeHeaderOrderAndExpandedOutputHasNoCloseCross() {
        val code = "  echo 代鱼\n".repeat(45)
        show {
            CompositionLocalProvider(LocalToolOutputContext provides ToolOutputContext("不应继承", "工具状态")) {
                MessageMarkdown("```sh\n${code}```")
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        val buttons = listOf("download", "expand", "unlock", "copy").map {
            ui.onNodeWithTag("markdown-code-$it", useUnmergedTree = true)
        }
        buttons.zipWithNext().forEach { (a, b) ->
            assertTrue(a.fetchSemanticsNode().boundsInRoot.right <= b.fetchSemanticsNode().boundsInRoot.left + 1f)
        }
        val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
        viewport.assertHeightIsAtLeast(128.dp)
        assertTrue(viewport.fetchSemanticsNode().boundsInRoot.height <= 220f * activity.resources.displayMetrics.density + 1f)
        buttons[1].performClick()
        ui.onNodeWithTag("tool-output-dialog", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(code)
        ui.onNodeWithTag("tool-output-close", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("完整输出", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("tool-output-content", useUnmergedTree = true).performClick()
        ui.onNodeWithTag("tool-output-dialog", useUnmergedTree = true).assertExists()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        ui.onNodeWithTag("tool-output-dialog", useUnmergedTree = true).assertDoesNotExist()
        buttons[1].performClick()
        ui.onNodeWithTag("tool-output-dialog", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("preview-dialog-scrim", useUnmergedTree = true).performTouchInput { click(topLeft + androidx.compose.ui.geometry.Offset(2f, 2f)) }
        ui.waitForIdle()
        ui.onNodeWithTag("tool-output-dialog", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testCodeDownloadUsesSelectedTargetAndFreezesExactUtf8AtClick() {
        val original = "  echo 代鱼\n\n".repeat(20)
        var block by mutableStateOf(MarkdownBlock.Code(original, "sh"))
        show { MarkdownCodeBlock(block, Int.MAX_VALUE, true) }
        val provider = instrumentation.context.packageManager.getPackageInfo(instrumentation.context.packageName,
            android.content.pm.PackageManager.GET_PROVIDERS).providers.orEmpty().single {
            it.name == app.daiyu.android.DiagnosticExportTestProvider::class.java.name
        }
        val uri = android.net.Uri.Builder().scheme("content").authority(provider.authority)
            .appendPath(java.util.UUID.randomUUID().toString()).build()
        val launches = AtomicInteger()
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult? {
                if (intent.action != android.content.Intent.ACTION_CREATE_DOCUMENT) return null
                assertEquals("text/plain", intent.type)
                assertEquals("code.sh", intent.getStringExtra(android.content.Intent.EXTRA_TITLE))
                launches.incrementAndGet()
                block = block.copy(text = "changed while choosing save target")
                return android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_OK,
                    android.content.Intent().setData(uri))
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ui.onNodeWithTag("markdown-code-download", useUnmergedTree = true).performClick()
            ui.waitUntil(10_000) {
                runCatching {
                    activity.contentResolver.openInputStream(uri)!!.use { it.readBytes().contentEquals(original.toByteArray(Charsets.UTF_8)) }
                }.getOrDefault(false)
            }
            assertEquals(1, launches.get())
            assertArrayEquals(original.toByteArray(Charsets.UTF_8),
                activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            assertTrue(opened.isEmpty())
        } finally {
            instrumentation.removeMonitor(monitor)
            activity.contentResolver.delete(uri, null, null)
        }
    }

    fun testCancelledCodeDownloadCanBeRetriedWithoutChangingCode() {
        val code = "echo cancel-safe\n"
        show { MarkdownCodeBlock(MarkdownBlock.Code(code, "sh"), Int.MAX_VALUE, true) }
        val launches = AtomicInteger()
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult? {
                if (intent.action != android.content.Intent.ACTION_CREATE_DOCUMENT) return null
                launches.incrementAndGet()
                return android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            repeat(2) {
                ui.onNodeWithTag("markdown-code-download", useUnmergedTree = true).performClick()
                ui.waitUntil(10_000) { launches.get() == it + 1 }
                ui.waitForIdle()
                ui.onNodeWithTag("markdown-code-download", useUnmergedTree = true).assertIsEnabled()
            }
            ui.onNodeWithTag("markdown-code-copy", useUnmergedTree = true).performClick()
            mainThread {
                val manager = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                assertEquals(code, manager.primaryClip!!.getItemAt(0).text.toString())
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    fun testCodeHorizontalScrollIgnoresLockAndUnlockedVerticalStaysInItsParent() {
        lateinit var parent: androidx.compose.foundation.ScrollState
        val code = (1..80).joinToString("\n") { "echo line-$it " + "wide ".repeat(40) }
        show {
            parent = rememberScrollState()
            Column(Modifier.width(300.dp).height(440.dp).testTag("code-scroll-parent").verticalScroll(parent)) {
                androidx.compose.foundation.layout.Box(Modifier.height(40.dp))
                MessageMarkdown("```sh\n$code\n```")
                androidx.compose.foundation.layout.Box(Modifier.height(700.dp))
            }
        }
        awaitNodes(hasTestTag("markdown-code-viewport"))
        val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已锁定"))
        fun horizontalOffset() = viewport.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        fun verticalOffset() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        viewport.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue("horizontal scroll works before unlocking", horizontalOffset() > 0f)
        assertEquals(0f, verticalOffset(), 1f)
        assertEquals(0, parent.value)
        viewport.performTouchInput { swipeUp() }
        ui.waitForIdle()
        assertEquals("vertical code scroll stays locked", 0f, verticalOffset(), 1f)
        assertTrue("locked vertical gesture can scroll chat", parent.value > 0)
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { parent.scrollTo(0) }
        }
        ui.waitForIdle()
        assertEquals(0, parent.value)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).performClick()
        mainThread { parent.dispatchRawDelta(20f) }
        val parentBaseline = parent.value
        assertTrue(parentBaseline > 0 && parentBaseline < parent.maxValue)
        viewport.performTouchInput { swipeDown() }
        ui.waitForIdle()
        assertEquals(parentBaseline, parent.value)
        var gestures = 0
        fun verticalMax() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        while (verticalOffset() < verticalMax() - 1f && gestures++ < 40) {
            viewport.performTouchInput { swipeUp() }
            ui.waitForIdle()
            assertEquals(parentBaseline, parent.value)
        }
        assertTrue(verticalMax() > 0f)
        assertEquals(verticalMax(), verticalOffset(), 1f)
        viewport.performTouchInput { swipeUp() }
        ui.waitForIdle()
        assertEquals(parentBaseline, parent.value)
        val unlockedHorizontal = horizontalOffset()
        viewport.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue("horizontal gesture also works while unlocked", horizontalOffset() > unlockedHorizontal)
        assertEquals(parentBaseline, parent.value)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).performClick()
        val beforeHorizontal = horizontalOffset()
        val beforeVertical = verticalOffset()
        viewport.performTouchInput { swipeRight() }
        ui.waitForIdle()
        assertTrue("horizontal scroll still works after relocking", horizontalOffset() < beforeHorizontal)
        assertEquals(beforeVertical, verticalOffset(), 1f)
        assertEquals(parentBaseline, parent.value)
    }

    fun testCodeUnlockOnlyAppearsForVerticalOverflowNotWideLines() {
        lateinit var parent: androidx.compose.foundation.ScrollState
        val wideLine = "wide ".repeat(200)
        var block by mutableStateOf(MarkdownBlock.Code(wideLine, "sh"))
        show {
            parent = rememberScrollState()
            Column(Modifier.width(300.dp).height(440.dp).verticalScroll(parent)) {
                MarkdownCodeBlock(block, Int.MAX_VALUE, true)
                androidx.compose.foundation.layout.Box(Modifier.height(700.dp))
            }
        }
        val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0f, viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 1f)
        listOf("download", "expand", "copy").forEach {
            ui.onNodeWithTag("markdown-code-$it", useUnmergedTree = true).assertExists()
        }
        viewport.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue(viewport.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0f)
        assertEquals(0, parent.value)
        mainThread { block = block.copy(text = (1..80).joinToString("\n") { "echo $it" }) }
        ui.waitUntil(5_000) {
            viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f
        }
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertIsDisplayed().performClick()
        mainThread { block = block.copy(text = wideLine) }
        ui.waitUntil(5_000) {
            viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue() == 0f
        }
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
        viewport.performTouchInput { swipeUp() }
        ui.waitForIdle()
        assertTrue("short code must not trap vertical chat gestures after shrinking", parent.value > 0)
        assertEquals(0f, viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 1f)
    }

    fun testCodeFollowsWhileOpenAndAnimatesBackAfterClosureWithoutWaitingForProse() {
        var code by mutableStateOf(MarkdownBlock.Code("echo first\n", "sh", closed = false))
        var visible by mutableStateOf(Int.MAX_VALUE)
        var terminal by mutableStateOf(false)
        show { MarkdownCodeBlock(code, visible, terminal) }
        ui.mainClock.autoAdvance = false
        try {
            val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
            val initialHeight = viewport.fetchSemanticsNode().boundsInRoot.height
            mainThread { code = code.copy(text = "echo first\necho second\necho third") }
            ui.mainClock.advanceTimeBy(100)
            ui.waitForIdle()
            val growingHeight = viewport.fetchSemanticsNode().boundsInRoot.height
            assertTrue("stream grows naturally before the cap", growingHeight > initialHeight + 1f)
            val growingTextHeight = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
            assertEquals("stream has no extra height below the cap", growingTextHeight + 8f * activity.resources.displayMetrics.density, growingHeight, 2f)
            assertEquals(0f, viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 1f)
            ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
            mainThread { code = code.copy(text = (1..60).joinToString("\n") { "echo $it" }) }
            ui.mainClock.advanceTimeBy(100)
            ui.waitForIdle()
            assertTrue("stream reaches the capped viewport", viewport.fetchSemanticsNode().boundsInRoot.height > growingHeight + 1f)
            fun range() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            ui.mainClock.advanceTimeBy(100)
            assertTrue(range().value() > 0f)
            assertEquals(range().maxValue(), range().value(), 1f)
            mainThread { visible = code.text.length - 8; code = code.copy(closed = true) }
            ui.mainClock.advanceTimeBy(100)
            assertTrue("reveal has not finished", range().value() > 0f)
            mainThread { visible = Int.MAX_VALUE }
            ui.mainClock.advanceTimeBy(120)
            val during = range().value()
            assertTrue("300ms animation has an intermediate position", during > 0f && during < range().maxValue())
            ui.mainClock.advanceTimeBy(400)
            assertEquals(0f, range().value(), 1f)
            assertFalse(terminal)
            mainThread { terminal = true }
            ui.mainClock.advanceTimeBy(100)
            assertEquals(0f, range().value(), 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testFinalChunkGrowthAndClosureShowsMeasuredTailBeforeReturning() {
        var code by mutableStateOf(MarkdownBlock.Code("first\n", "sh", closed = false))
        show { MarkdownCodeBlock(code, Int.MAX_VALUE, false) }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { code = code.copy(text = (1..80).joinToString("\n") { "echo $it" }, closed = true) }
            val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
            fun range() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            var reachedTail = false
            repeat(8) {
                ui.mainClock.advanceTimeByFrame()
                val axis = range()
                if (axis.maxValue() > 0f && kotlin.math.abs(axis.maxValue() - axis.value()) <= 1f) reachedTail = true
            }
            assertTrue("final newly measured tail was displayed", reachedTail)
            ui.mainClock.advanceTimeBy(450)
            assertEquals(0f, range().value(), 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLongTableHasBoundedScrollableViewportAndDoesNotTruncateCellText() {
        val header = (0..5).joinToString(" | ") { "H$it" }
        val delimiter = (0..5).joinToString(" | ") { "---" }
        val long = "long-cell-".repeat(120)
        val row = (0..5).joinToString(" | ") { if (it == 0) long else "cell$it" }
        show {
            Column(Modifier.width(260.dp).testTag("table-host")) { MessageMarkdown("$header\n$delimiter\n$row") }
        }
        val horizontal = SemanticsMatcher("horizontal table viewport") {
            it.config.contains(SemanticsProperties.HorizontalScrollAxisRange)
        }
        awaitNodes(horizontal)
        val viewport = ui.onNode(horizontal, useUnmergedTree = true)
        val scroll = viewport.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("wide grid must have a scrollable remainder", scroll.maxValue() > 0f)
        val hostWidth = ui.onNodeWithTag("table-host").fetchSemanticsNode().boundsInRoot.width
        assertTrue(viewport.fetchSemanticsNode().boundsInRoot.width <= hostWidth + 1f)
        val longNode = ui.onNodeWithText(long, useUnmergedTree = true)
        assertEquals(long, annotation(longNode).text)
        val layouts = mutableListOf<TextLayoutResult>()
        longNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertTrue("long cell must wrap within its column", layouts.single().lineCount > 1)
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { it(10_000f, 0f) }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        ui.onNodeWithText("H5", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(opened.isEmpty())
    }

    fun testPathologicallyWideTableIsGroupedWithoutDroppingColumns() {
        val header = (0..39).joinToString(" | ") { "header-$it" }
        val delimiter = (0..39).joinToString(" | ") { "---" }
        val row = (0..39).joinToString(" | ") { "value-$it" }
        show { Column(Modifier.width(260.dp)) { MessageMarkdown("$header\n$delimiter\n$row") } }
        val horizontal = SemanticsMatcher("horizontal table viewport") {
            it.config.contains(SemanticsProperties.HorizontalScrollAxisRange)
        }
        awaitNodes(horizontal, 2)
        ui.onAllNodes(horizontal, useUnmergedTree = true).assertCountEquals(2)
        ui.onNodeWithText("header-39", useUnmergedTree = true).assertExists()
        ui.onNodeWithText("value-39", useUnmergedTree = true).assertExists()
        assertTrue(opened.isEmpty())
    }

    fun testMarkdownRecompositionPreservesMixedOrderImageOwnerAndSegmentKeys() {
        val requests = CopyOnWriteArrayList<Triple<MessageImageOwner, MessageImageReference, Int>>()
        val bitmap = ImageBitmap(2, 2)
        val loader = MessageImageLoader { expected, ref, maxEdge ->
            requests += Triple(expected, ref, maxEdge)
            bitmap
        }
        fun blocks(before: String, currentImage: MessageImageUi = image) = listOf(
            MessageContentUi.Text("before", before), MessageContentUi.Image(currentImage),
            MessageContentUi.Tool(WorkStepUi("tool", "tool marker", "detail", WorkStepState.OK)),
            MessageContentUi.Text("after", "*after*"),
        )
        // Same action/owner id, distinct history segment keys: changing listKey to id would fail.
        val first = ChatTurnUi.Assistant("shared-message", finalText = "**first**", status = RunStatus.COMPLETED,
            listKey = "shared-message:first")
        var second by mutableStateOf(ChatTurnUi.Assistant("shared-message", content = blocks("**before**"),
            status = RunStatus.COMPLETED, listKey = "shared-message:second"))
        show { ChatMessageList(listOf(first, second), ChatScreenActions(), imageLoader = loader) }
        awaitNodes(hasText("after"))
        ui.onNodeWithTag("work-process-header").performClick()
        ui.waitUntil(timeoutMillis = 5_000) { ui.onAllNodesWithContentDescription("消息图片 1").fetchSemanticsNodes().size == 1 }
        assertEquals(listOf(Triple(owner, reference, CHAT_INLINE_IMAGE_EDGE)), requests.toList())
        awaitNodes(hasText("first"))
        awaitNodes((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("before"))
        awaitNodes((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("after"))
        val positions = listOf(
            ui.onNodeWithText("first", useUnmergedTree = true),
            ui.onNode((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("before"), useUnmergedTree = true),
            ui.onNodeWithTag("message-image:1", useUnmergedTree = true),
            ui.onNodeWithText("tool marker", useUnmergedTree = true),
            ui.onNode((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("after"), useUnmergedTree = true),
        ).map { it.fetchSemanticsNode().boundsInRoot.top }
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b })
        mainThread { second = second.copy(content = blocks("**changed**")) }
        awaitNodes((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("changed"))
        ui.onNode((hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText("changed"), useUnmergedTree = true).assertTextEquals("changed")
        assertEquals("text updates must not restart the keyed image load", 1, requests.size)
        mainThread { second = second.copy(content = blocks("**changed**", image.copy(
            expectedOwner = MessageImageOwner("other-chat", "shared-message"),
        ))) }
        ui.onNodeWithTag("message-image-unavailable:1", useUnmergedTree = true).assertExists()
        assertEquals("owner mismatch must not reach the loader", 1, requests.size)
        ui.onNodeWithText(reference.id, substring = true).assertDoesNotExist()
        ui.onNodeWithText(owner.conversationId, substring = true).assertDoesNotExist()
        assertTrue(opened.isEmpty())
    }

    fun testSinglePlainInlineKeepsUnicodeBudgetsAndRichTransitions() {
        val plain = "A😀e\u0301 **literal** [x](https://literal.test)"
        val plainBlocks = listOf(MarkdownBlock.Paragraph(listOf(app.daiyu.android.MarkdownInline.Text(plain))))
        var blocks by mutableStateOf<List<MarkdownBlock>>(plainBlocks)
        var budget by mutableStateOf(Int.MAX_VALUE)
        show { Column(Modifier.width(300.dp).testTag("single-plain-inline")) {
            ParsedMessageMarkdown(plain, blocks, visibleCharacters = budget)
        } }
        fun assertPlain(expected: String) {
            val target = body("single-plain-inline", expected)
            assertEquals(AnnotatedString(expected), annotation(target))
            val layouts = mutableListOf<TextLayoutResult>()
            target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertEquals(expected, layouts.single().layoutInput.text.text)
            assertEquals(16.sp, layouts.single().layoutInput.style.fontSize)
            assertEquals(26.sp, layouts.single().layoutInput.style.lineHeight)
        }
        assertPlain(plain)
        clickCharacter(body("single-plain-inline", plain), plain.indexOf("[x]") + 1)
        assertTrue(opened.isEmpty())
        for ((limit, expected) in listOf(1 to "A", 2 to "A😀", 3 to "A😀", 4 to "A😀e\u0301",
                5 to "A😀e\u0301", plain.length to plain, Int.MAX_VALUE to plain)) {
            mainThread { budget = limit }
            assertPlain(expected)
        }
        for (limit in listOf(0, -1)) {
            mainThread { budget = limit }
            ui.onAllNodes(hasAnyAncestor(hasTestTag("single-plain-inline")) and hasText("A", substring = true),
                useUnmergedTree = true).assertCountEquals(0)
        }
        mainThread { budget = Int.MAX_VALUE; blocks = MarkdownParser.parse(source) }
        assertStyles(annotation(body("single-plain-inline")))
        clickCharacter(body("single-plain-inline"), visible.lastIndexOf("site"))
        assertEquals(listOf("https://example.test"), opened.toList())
        mainThread { blocks = plainBlocks; budget = 4 }
        assertPlain("A😀e\u0301")
    }

    fun testCodeTextFullAndPrefixBudgetsPreserveWindowEndAndUnicode() {
        for (windowEnd in listOf(true, false)) {
            for (payload in listOf("A\nB\n", "A😀e\u0301\nB\n", "A😀e\u0301")) {
                val block = MarkdownBlock.Code(payload, "sh", windowEnd = windowEnd)
                var budget by mutableStateOf(Int.MAX_VALUE)
                show { MarkdownCodeText(block, budget, Modifier.testTag("code-budget-text"),
                    androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp)) }
                val full = if (windowEnd && payload.endsWith('\n')) payload.dropLast(1) else payload
                val firstCluster = if (payload.contains("😀")) "A😀" else "A\n"
                val middle = if (payload.startsWith("A😀")) "A😀e\u0301" else "A\nB"
                for ((limit, expected) in listOf(Int.MAX_VALUE to full, 1 to "A", 2 to firstCluster,
                        (if (payload.startsWith("A😀")) 4 else 3) to middle,
                        payload.length to full, 1 to "A", Int.MAX_VALUE to full)) {
                    mainThread { budget = limit }
                    val target = ui.onNodeWithTag("code-budget-text", useUnmergedTree = true)
                    target.assertTextEquals(expected)
                    assertEquals(AnnotatedString(expected), annotation(target))
                    val layouts = mutableListOf<TextLayoutResult>()
                    target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                    assertEquals(expected, layouts.single().layoutInput.text.text)
                    assertFalse(layouts.single().layoutInput.softWrap)
                }
            }
        }
        assertTrue(opened.isEmpty())
    }

    fun testStreamingInkDrawsPastAsciiCodeAndItsHiddenFinalNewline() {
        val code = MarkdownBlock.Code("val count = 1\n", "kotlin", closed = true, windowEnd = true)
        val tail = "After code"
        val blocks = listOf(code, MarkdownBlock.Paragraph(listOf(app.daiyu.android.MarkdownInline.Text(tail))))
        val text = markdownBlocksDisplayText(blocks)
        val bounds = MarkdownTextBoundaries(text)
        val clearance = StreamingTextClearance()
        val ink = MarkdownInk(0)
        show {
            SideEffect { clearance.update(null, null, 0, 0, 0, protect = false, clampToViewport = false) }
            CompositionLocalProvider(LocalMarkdownInk provides ink, LocalStreamingTextClearance provides clearance) {
                ParsedMessageMarkdown(text, blocks, visibleCharacters = text.length, generationComplete = false)
            }
        }
        // Only mainThread's explicit frame advances the clock. The native draw
        // must acknowledge that cursor before the next ink step is allowed.
        val autoAdvance = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            repeat(40) {
                ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
                var done = false
                mainThread {
                    done = ink.position >= text.length
                    if (!done) {
                        assertTrue("Draw receipt missing at cursor ${ink.position}", ink.canStep(text, text.length))
                        ink.advance(text, bounds, text.length, .05)
                    }
                }
                if (done) {
                    ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).assertTextEquals(code.text.removeSuffix("\n"))
                    ui.onNodeWithText(tail).assertIsDisplayed()
                    return
                }
            }
            fail("The reply did not reach the prose after the code block")
        } finally { ui.mainClock.autoAdvance = autoAdvance }
    }

    fun testCodeRevealSemanticsAndLayoutContainOnlyItsGraphemeSafePrefix() {
        for (full in listOf("echo first\nsecond secret line\n", "echo 😀e\u0301 first\nsecond secret line\n")) {
            val code = MarkdownBlock.Code(full, "sh", closed = true)
            var count by mutableStateOf(7)
            show {
                Column(Modifier.width(300.dp)) {
                    MarkdownCodeBlock(code, count, generationComplete = false)
                }
            }
            fun checkPrefix() {
                val expected = full.substring(0, MarkdownTextBoundaries(full).end(count))
                val node = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true)
                node.assertTextEquals(expected)
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                assertEquals(expected, layouts.single().layoutInput.text.text)
                assertEquals("same visible line count and height", layouts.single().size.height.toFloat(),
                    node.fetchSemanticsNode().boundsInRoot.height, 2f)
                assertFalse(expected.contains("secret"))
            }
            checkPrefix()
            mainThread { count = full.indexOf('\n') + 1 }
            checkPrefix()
            mainThread { count = full.length }
            ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).assertTextEquals(full.removeSuffix("\n"))
            ui.onNodeWithTag("markdown-code-copy", useUnmergedTree = true).performClick()
            mainThread {
                val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                assertEquals(full, clipboard.primaryClip!!.getItemAt(0).text.toString())
            }
        }
    }

    fun testCompletedParagraphsAndTableCellsKeepTheirLayoutWhileTheTailReveals() {
        val first = "Stable **paragraph**."
        val source = "$first\n\nH1 | H2\n--- | ---\ncell-one | cell-two\n\n" + "Tail ".repeat(200)
        val parsed = MarkdownParser.parse(source)
        val visits = AtomicInteger()
        val blocks = object : List<MarkdownBlock> by parsed {
            override fun iterator(): Iterator<MarkdownBlock> { visits.incrementAndGet(); return parsed.iterator() }
        }
        val prefix = markdownBlocksLength(parsed.dropLast(1))
        val tail = markdownBlocksDisplayText(parsed.takeLast(1))
        val progress = mutableStateOf(prefix + 10)
        show { Column(Modifier.width(320.dp).height(420.dp).verticalScroll(rememberScrollState()).testTag("budget-body")) {
            ProjectedMessageMarkdown(source, blocks, generationComplete = false, visibility = progress)
        } }
        val paragraph = body("budget-body", "Stable paragraph.")
        val cell = body("budget-body", "cell-one")
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            return results.single()
        }
        val paragraphLayout = layout(paragraph)
        val cellLayout = layout(cell)
        val before = visits.get()
        repeat(20) { index ->
            mainThread { progress.value = prefix + 11 + index }
            assertSame("Completed paragraph must retain its shaped text", paragraphLayout.multiParagraph, layout(paragraph).multiParagraph)
            assertSame("Completed cell must retain its shaped text", cellLayout.multiParagraph, layout(cell).multiParagraph)
        }
        assertEquals("Reveal frames must not walk the whole document", before, visits.get())
        mainThread { progress.value = Int.MAX_VALUE }
        body("budget-body", tail).assertExists()
        assertTrue(opened.isEmpty())
    }

    fun testAcceptedNetworkTargetsKeepCompletedParagraphAndCellLayouts() {
        val prefix = "Stable **network paragraph**.\n\nH1 | H2\n--- | ---\ncell-one | cell-two\n\n"
        val parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser
        var source by mutableStateOf(prefix + "Tail")
        var projected by mutableStateOf<MarkdownProjection?>(null)
        var currentBudget: androidx.compose.runtime.State<Int>? = null
        val cache = markdownProjectionCache
        fun prepare(text: String, previous: MarkdownProjection?): MarkdownProjection = kotlinx.coroutines.runBlocking {
            projectMarkdown(listOf(text), parser, cache, previous)
        }
        projected = prepare(source, null)
        show { Column(Modifier.width(320.dp).height(420.dp).verticalScroll(rememberScrollState()).testTag("network-budget")) {
            val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("body", source)), projected,
                streaming = true, terminal = false, enabled = false)
            SideEffect { currentBudget = reveal.visibility("body") }
            RevealedMessageMarkdown(source, projected?.blocks?.get(source), reveal, "body", generationComplete = false,
                deferBlockReveal = true)
        } }
        val paragraph = body("network-budget", "Stable network paragraph.")
        val cell = body("network-budget", "cell-one")
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            return results.single()
        }
        // EmojiCompat's cold-start download legitimately invalidates every paragraph once.
        // Capture the layout baseline only after that independent font transition has finished.
        if (androidx.emoji2.text.EmojiCompat.isConfigured()) {
            ui.waitUntil(30_000) {
                androidx.emoji2.text.EmojiCompat.get().loadState.let {
                    it == androidx.emoji2.text.EmojiCompat.LOAD_STATE_SUCCEEDED ||
                        it == androidx.emoji2.text.EmojiCompat.LOAD_STATE_FAILED
                }
            }
            awaitVisualIdle()
        }
        val paragraphId = paragraph.fetchSemanticsNode().id
        val cellId = cell.fetchSemanticsNode().id
        val budget = currentBudget
        val shapedParagraph = layout(paragraph).multiParagraph
        val shapedCell = layout(cell).multiParagraph
        repeat(8) { index ->
            val next = prefix + "Tail" + " incoming".repeat(index + 1)
            val nextProjection = prepare(next, projected)
            mainThread { source = next; projected = nextProjection }
            assertSame("Accepted targets must keep the existing leaf budget", budget, currentBudget)
            assertEquals("Accepted appends cannot clear the visible mount baseline", prefix.let {
                markdownBlocksDisplayText(MarkdownParser.parse(it + "Tail")).length
            }, currentBudget?.value)
            assertEquals("Network append $index must not remount the paragraph", paragraphId, paragraph.fetchSemanticsNode().id)
            assertEquals("Network append $index must not remount the cell", cellId, cell.fetchSemanticsNode().id)
            val paragraphLayout = layout(paragraph)
            assertFalse("Font baseline is settled before comparison", paragraphLayout.multiParagraph.intrinsics.hasStaleResolvedFonts)
            assertSame("Completed paragraph shaping survives network append $index: ${paragraphLayout.layoutInput}",
                shapedParagraph, paragraphLayout.multiParagraph)
            assertSame("Completed cell shaping survives network appends", shapedCell, layout(cell).multiParagraph)
        }
        assertTrue(opened.isEmpty())
    }

    fun testAnimationFramesDoNotRecomposeTheRevealOwnerOrReplayItsCards() {
        val plain = ("LEAF " + "word ".repeat(150)).trimEnd()
        val source = "**$plain**"
        val parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }
        markdownProjectionCache.put(MarkdownProjection(listOf(""), mapOf("" to emptyList()), parser))
        markdownProjectionCache.put(MarkdownProjection(listOf(source), mapOf(source to parser(source)), parser))
        var turn by mutableStateOf(ChatTurnUi.Assistant("leaf-only", status = RunStatus.RUNNING, isStreaming = true))
        val ownerCompositions = AtomicInteger()
        val completed = AtomicBoolean()
        show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
            val projection = rememberMarkdownProjection(listOf(turn.finalText))
            val reveal = rememberMarkdownReveal(turn, projection)
            val settled = reveal.settled
            SideEffect { ownerCompositions.incrementAndGet(); completed.set(settled) }
            Column(Modifier.width(320.dp).testTag("leaf-only")) {
                RevealedMessageMarkdown(turn.finalText, projection?.blocks?.get(turn.finalText), reveal, "final")
            }
        } }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { turn = turn.copy(finalText = source) }
            val matcher = hasAnyAncestor(hasTestTag("leaf-only")) and hasText(plain)
            advanceUntilObserved("complete received leaf", maxFrames = plain.length * 4 + 12) {
                ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 && completed.get()
            }
            val count = ownerCompositions.get()
            repeat(6) {
                ui.mainClock.advanceTimeByFrame(); ui.waitForIdle()
                assertEquals(plain, annotation(ui.onNode(matcher, useUnmergedTree = true)).text)
            }
            assertEquals("idle frames must not recompose the reveal owner", count, ownerCompositions.get())
            ui.runOnUiThread { turn = turn.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            advanceUntilObserved("terminal leaf publication") { completed.get() }
            body("leaf-only", plain).assertTextEquals(plain)
            assertTrue(completed.get())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testStreamingRevealUsesCachedAstAndFollowsReceivedUnicodeText() {
        val plain = "TYPE😀𠮷e\u0301 " + "word ".repeat(80) + "END"
        val source = "**$plain**"
        val calls = AtomicInteger()
        val ready = AtomicBoolean()
        val settled = AtomicBoolean()
        val parser: (String) -> List<MarkdownBlock> = { calls.incrementAndGet(); MarkdownParser.parse(it) }
        markdownProjectionCache.put(MarkdownProjection(listOf(""), mapOf("" to emptyList()), parser))
        markdownProjectionCache.put(MarkdownProjection(listOf(source), mapOf(source to parser(source)), parser))
        var turn by mutableStateOf(ChatTurnUi.Assistant("typing-live", status = RunStatus.RUNNING, isStreaming = true))
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                Column(Modifier.width(320.dp).testTag("typing-live")) {
                    AssistantTurn(turn, ChatScreenActions(), onRevealSettled = { settled.set(it) }, onContentReady = { ready.set(it) })
                }
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { turn = turn.copy(finalText = source) }
            val matcher = hasAnyAncestor(hasTestTag("typing-live")) and hasText(plain)
            advanceUntilObserved("complete received Unicode chunk", maxFrames = plain.length * 4 + 12) {
                ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 && ready.get()
            }
            val received = annotation(ui.onNode(matcher, useUnmergedTree = true))
            assertEquals(plain, received.text)
            assertTrue(received.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
            assertTrue(ready.get())
            repeat(6) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val text = annotation(ui.onNode(matcher, useUnmergedTree = true)).text
                assertEquals("Time cannot fabricate a new received chunk", plain, text)
                text.forEachIndexed { index, c ->
                    if (c.isHighSurrogate()) assertTrue(index + 1 < text.length && text[index + 1].isLowSurrogate())
                    if (c.isLowSurrogate()) assertTrue(index > 0 && text[index - 1].isHighSurrogate())
                }
            }
            assertEquals(1, calls.get())
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            ui.runOnUiThread { turn = turn.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            advanceUntilObserved("terminal Unicode text and actions") {
                settled.get() && ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodes(hasContentDescription("复制回答"), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            body("typing-live", plain).assertTextEquals(plain)
            assertTrue(settled.get())
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("重新生成", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(1, calls.get())
            assertTrue(opened.isEmpty())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testNewMixedTextUsesTurnMountBaselineAndLiveRemountDoesNotReplay() {
        val plain = "MIXED " + "word ".repeat(50) + "END"
        val source = "**$plain**"
        val parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }
        markdownProjectionCache.put(MarkdownProjection(listOf(""), mapOf("" to emptyList()), parser))
        markdownProjectionCache.put(MarkdownProjection(listOf(source), mapOf(source to parser(source)), parser))
        var mounted by mutableStateOf(true)
        var turn by mutableStateOf(ChatTurnUi.Assistant("typing-mixed", status = RunStatus.RUNNING,
            isStreaming = true, content = listOf(MessageContentUi.Text("new-part", ""))))
        show {
            CompositionLocalProvider(LocalMarkdownParser provides parser) {
                if (mounted) Column(Modifier.width(320.dp).testTag("typing-mixed")) { AssistantTurn(turn, ChatScreenActions()) }
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { turn = turn.copy(content = listOf(MessageContentUi.Text("new-part", source))) }
            val matcher = (hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and hasText(plain)
            advanceUntilObserved("complete received mixed chunk", maxFrames = plain.length * 4 + 12) {
                ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            assertEquals(plain, annotation(ui.onNode(matcher, useUnmergedTree = true)).text)
            ui.runOnUiThread { mounted = false }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            ui.runOnUiThread { mounted = true }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            body("typing-mixed", plain).assertTextEquals(plain)
            assertTrue(opened.isEmpty())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testCompletedReadWaitsForCurrentReceivedTextPublicationWithCachedProjection() {
        val source = "READ-DRAIN " + "next ".repeat(24)
        val displayText = markdownBlocksDisplayText(MarkdownParser.parse(source))
        val parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }
        markdownProjectionCache.put(MarkdownProjection(listOf(""), mapOf("" to emptyList()), parser))
        markdownProjectionCache.put(MarkdownProjection(listOf(source), mapOf(source to parser(source)), parser))
        val confirmed = CopyOnWriteArrayList<Set<String>>()
        var turn by mutableStateOf(ChatTurnUi.Assistant("typing-read", status = RunStatus.RUNNING, isStreaming = true))
        show { CompositionLocalProvider(LocalMarkdownParser provides parser) {
            ChatMessageList(listOf(turn), ChatScreenActions(onVisibleCompleted = { confirmed += it }))
        } }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { turn = turn.copy(finalText = source) }
            advanceUntilObserved("received body before completion", maxFrames = displayText.length * 4 + 12) {
                ui.onAllNodes(hasText(displayText), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            assertTrue(confirmed.none { turn.listKey in it })
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("重新生成", useUnmergedTree = true).assertDoesNotExist()
            ui.runOnUiThread { turn = turn.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            advanceUntilObserved("drawn terminal body and completed read") {
                confirmed.any { turn.listKey in it } &&
                    ui.onAllNodes(hasText(displayText), useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodes(hasContentDescription("复制回答"), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            ui.onNodeWithText(displayText, useUnmergedTree = true).assertTextEquals(displayText)
            assertTrue(confirmed.any { turn.listKey in it })
            ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("重新生成", useUnmergedTree = true).assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTableWidthHintsFollowFontScaleWithoutTruncatingLongCellContent() {
        val header = "汉".repeat(8)
        val tail = "long cell ".repeat(40) + "TAIL-END"
        val source = "$header | other\n--- | ---\nshort | $tail"
        val blocks = MarkdownParser.parse(source)
        var fontScale by mutableStateOf(1f)
        show {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                Column(Modifier.width(320.dp).testTag("scaled-table")) { ParsedMessageMarkdown(source, blocks) }
            }
        }
        fun width(): Float {
            val results = mutableListOf<TextLayoutResult>()
            body("scaled-table", header).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single().size.width.toFloat()
        }
        val initial = width()
        ui.runOnUiThread { fontScale = 1.6f }
        ui.waitForIdle()
        assertTrue(width() > initial)
        body("scaled-table", tail).assertTextEquals(tail)
        assertTrue(opened.isEmpty())
    }

    fun testAppendingAHiddenWideTableRowCannotEraseTheLastVisibleGroup() {
        val header = (0..32).joinToString("|") { if (it == 32) "Z" else "h" }
        val delimiter = (0..32).joinToString("|") { "---" }
        val row = (0..32).joinToString("|") { if (it == 32) "Y" else "r" }
        var source by mutableStateOf("$header\n$delimiter\n$row")
        show { Column(Modifier.width(260.dp)) {
            ParsedMessageMarkdown(source, MarkdownParser.parse(source), visibleCharacters = 66)
        } }
        ui.onNodeWithText("Z", useUnmergedTree = true).assertExists()
        ui.onNodeWithText("Y", useUnmergedTree = true).assertExists()
        ui.runOnUiThread { source += "\n$row" }
        ui.waitForIdle()
        ui.onNodeWithText("Z", useUnmergedTree = true).assertExists()
        ui.onNodeWithText("Y", useUnmergedTree = true).assertExists()
    }

    fun testHiddenLongTableRowCannotResizeAlreadyVisibleCells() {
        val cell = "existing wrapped content ".repeat(8)
        val initial = "H | J\n--- | ---\n$cell | short"
        val budget = markdownBlocksLength(MarkdownParser.parse(initial))
        var source by mutableStateOf(initial)
        show { Column(Modifier.width(320.dp).testTag("stable-table")) {
            ParsedMessageMarkdown(source, MarkdownParser.parse(source), visibleCharacters = budget)
        } }
        val before = body("stable-table", cell.trim()).fetchSemanticsNode().boundsInRoot
        ui.runOnUiThread { source += "\n" + "汉".repeat(200) + " | future" }
        ui.waitForIdle()
        assertEquals(before, body("stable-table", cell.trim()).fetchSemanticsNode().boundsInRoot)
        ui.onNodeWithText("future", useUnmergedTree = true).assertDoesNotExist()
    }

    @OptIn(androidx.compose.runtime.InternalComposeApi::class)
    fun testLargeReceivedChunkPaintsAtMostOneWholeCharacterPerFrame() = verifyChunkPaint(false)

    fun testBodyPaintReflectsEachReceivedSnapshot() = verifyChunkPaint(true)

    @OptIn(androidx.compose.runtime.InternalComposeApi::class)
    private fun verifyChunkPaint(snapshot: Boolean) {
        val initial = "字".repeat(80)
        val full = initial + "后".repeat(80)
        val parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }
        for (text in listOf("", initial, full)) {
            markdownProjectionCache.put(MarkdownProjection(listOf(text), mapOf(text to parser(text)), parser))
        }
        var text by mutableStateOf("")
        var presentationActive by mutableStateOf(true)
        val control = ReplyPresentationControl("bounded-paint", initiallyLive = true)
        val probe = MarkdownPaintSlotsProbe()
        val clearance = StreamingTextClearance()
        show {
            val bottomClearance = with(LocalDensity.current) { ChatTailClearance.roundToPx() }
            Box(Modifier.fillMaxSize().safeDrawingPadding().onGloballyPositioned { coordinates ->
                clearance.update(coordinates, coordinates, 0, bottomClearance, 0,
                    protect = true, clampToViewport = true)
            }) {
                CompositionLocalProvider(LocalMarkdownParser provides parser,
                    LocalChatPresentationActive provides presentationActive,
                    LocalStreamingTextClearance provides clearance,
                    LocalReplyPlayback provides ReplyPlayback(control, runtimePaused = false)) {
                    probe.Capture("bounded-paint")
                    val projection = rememberMarkdownProjection(listOf(text))
                    val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", text)), projection,
                        streaming = true, terminal = false, initialBaseline = emptyList(),
                        presentationLane = "bounded-paint", awaitPaintAdmission = true, streamSnapshot = snapshot)
                    Column(Modifier.width(320.dp).testTag("bounded-paint")) {
                        RevealedMessageMarkdown(text, projection?.blocks?.get(text), reveal, "final")
                    }
                }
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            var previous = 0
            var paintDump = ""
            var grouped = false
            var sawPaintFrame = false
            fun painted(): Int {
                var length = 0
                val clock = ui.mainClock.currentTime
                instrumentation.runOnMainSync {
                    paintDump = if (snapshot) probe.sampleInk("bounded-paint") { sample ->
                        if (sample.sourceId == "final") {
                            sawPaintFrame = sawPaintFrame || sample.ink.hasPaintedGlyph
                            length = maxOf(length, sample.painted)
                        }
                    } else probe.sample("bounded-paint") { sample ->
                        sawPaintFrame = true
                        length = maxOf(length, sample.drawn?.layoutInput?.text?.length ?: 0)
                    }
                }
                assertEquals("Read-only sampling cannot add a frame", clock, ui.mainClock.currentTime)
                return length
            }
            fun sampleFrame(): Int {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
                val shown = painted()
                assertTrue("Actual drawn frontier must be monotonic: $previous -> $shown", shown >= previous)
                if (snapshot) {
                    if (shown - previous > 1) grouped = true
                } else assertTrue("One paint frame must not release a received backlog: $previous -> $shown", shown - previous <= 1)
                previous = shown
                return shown
            }
            ui.runOnUiThread { text = initial }
            if (snapshot) {
                for (frame in 0..24) { if (sampleFrame() > 0) break }
            } else repeat(24) { sampleFrame() }
            val frozen = previous
            assertTrue("The fixture must mount the real clearance paint path: $paintDump", sawPaintFrame)
            if (snapshot) assertTrue("A received body must begin real ink without releasing its entire backlog: $frozen",
                frozen in 1 until initial.length)
            else assertTrue("The received chunk must have real intermediate painted frames: frozen=$frozen\n$paintDump",
                frozen in 1 until initial.length)
            ui.runOnUiThread { control.pause(true); text = full }
            repeat(8) { assertEquals("Pause must freeze actual paint", frozen, sampleFrame()) }
            ui.runOnUiThread { control.pause(false); presentationActive = false }
            repeat(8) { assertEquals("An inactive presentation must retain its actual drawn frontier", frozen, sampleFrame()) }
            ui.mainClock.advanceTimeBy(60_000)
            ui.waitForIdle()
            assertEquals("Inactive time cannot pay the pending typing debt", frozen, painted())
            ui.runOnUiThread { presentationActive = true }
            repeat(full.length * 4 + 12) { sampleFrame() }
            assertEquals(full.length, previous)
            if (snapshot) assertTrue("Admitted body snapshots must advance the real ink frontier", grouped)
        } finally { ui.mainClock.autoAdvance = true }
    }

}
