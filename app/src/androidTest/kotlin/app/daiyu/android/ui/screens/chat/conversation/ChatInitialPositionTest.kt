package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ExecutionState
import app.daiyu.android.ui.RetainedToolOutcomes
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ChatInitialPositionTest : WiredActivityTestCase() {
    private data class Draw(val owner: String, val tail: Boolean, val bottom: Float, val frameOwner: String, val probeEpoch: Int)
    private var retainFrames = false
    private var probeEpoch by mutableStateOf(0)
    private val capturedProbes = CopyOnWriteArrayList<Pair<String, Int>>()
    private val transparentProbes = CopyOnWriteArrayList<Pair<String, Int>>()
    private var owner by mutableStateOf("first")
    private var request by mutableStateOf<ChatScrollRequest?>(ChatScrollRequest(1))
    private var rowsAvailable by mutableStateOf(true)
    private var body by mutableStateOf("")
    private var tailHeight by mutableStateOf(700.dp)
    private var viewportTop = 0f
    private var viewportBottom = 0f
    private val pendingCaptures = AtomicInteger()
    private val captureFailure = AtomicReference<Throwable?>()
    private val probeColors = mapOf(
        "first" to (Color(0xFFDE17CF) to Color(0xFF1FDC29)),
        "second" to (Color(0xFF16CFE2) to Color(0xFFDF6123)),
        "cold" to (Color(0xFFE42B38) to Color(0xFF395CE1)),
        "blocked" to (Color(0xFFE2CE19) to Color(0xFF903BDD)),
        "latest" to (Color(0xFF275BDD) to Color(0xFFC83772)),
        "stream" to (Color(0xFF21CE67) to Color(0xFFCF7B21)),
        "waiting" to (Color(0xFF28BBD1) to Color(0xFFAB7432)),
    )
    private val draws = CopyOnWriteArrayList<Draw>()
    private val reads = CopyOnWriteArrayList<Set<String>>()
    private val advances = CopyOnWriteArrayList<String>()

    fun testSidebarHandoffCommitsPositionedPageWhileOneProjectionIsBlocked() {
        val source = "# Pending sidebar answer ${java.util.UUID.randomUUID()}"
        val parsed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val presented = CopyOnWriteArrayList<String>()
        var visit by mutableStateOf("old")
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) {
                parsed.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
            MarkdownParser.parse(text)
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalMarkdownParser provides parser) {
                            val page = visit
                            ChatPageHost(page, onPresentedDraw = { presented += page }) { _, ready ->
                                val switching = page == "new"
                                val turns = listOf(ChatTurnUi.User("$page-user", "$page question")) +
                                    if (switching) listOf(ChatTurnUi.Assistant("$page-reply", finalText = source,
                                        status = RunStatus.COMPLETED)) else emptyList()
                                ChatMessageList(turns, ChatScreenActions(),
                                    scrollRequest = ChatScrollRequest(if (switching) 2L else 1L,
                                        allowPendingProjection = switching),
                                    onPresentationReady = ready)
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { "old" in presented }
            mainThread { visit = "new" }
            ui.waitUntil(5_000) { parsed.count == 0L }
            ui.waitUntil(5_000) { "new" in presented }
            ui.onNodeWithText("new question", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("old question", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(1L, release.count)
            release.countDown()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithText(source.removePrefix("# "), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } finally { release.countDown() }
    }

    fun testSidebarFinishedReplyWaitsForItsProjectionOnFirstDraw() = checkSidebarPreview(archiveGap = false)

    fun testSidebarShortWindowWaitsForMeasuredArchiveOnFirstDraw() = checkSidebarPreview(archiveGap = true)

    fun testSidebarRunningTailWaitsForLateHistoryBeyondProjectionBudget() =
        checkSidebarPreview(archiveGap = true, lateRunningTail = true)

    fun testSidebarNearbyRowsStillWaitWhenTheyLeaveSpaceAtTheTop() =
        checkSidebarPreview(archiveGap = true, shortPreview = true)

    private fun checkSidebarPreview(archiveGap: Boolean, lateRunningTail: Boolean = false, shortPreview: Boolean = false) {
        val source = "# Sidebar preview ${java.util.UUID.randomUUID()}" +
            List(24) { "\n\nRestored paragraph $it." }.joinToString("")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == source) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
            MarkdownParser.parse(text)
        }
        val prefix = if (lateRunningTail || shortPreview) 64 else 6
        var near: IndexedChatHistory? = null
        val archive = archiveFor(app.daiyu.android.domain.ConversationId("preview"), prefix,
            if (shortPreview) { rows -> near = rows } else null)
        var showNear by mutableStateOf(false)
        val measuredGap = java.util.concurrent.atomic.AtomicBoolean()
        val presented = CopyOnWriteArrayList<String>()
        val placed = java.util.concurrent.atomic.AtomicBoolean()
        var switching by mutableStateOf(false)
        var attached by mutableStateOf(false)
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalMarkdownParser provides parser) {
                            Box(Modifier.size(320.dp, if (shortPreview) 840.dp else 420.dp)) {
                                val incoming = switching
                                val page = if (incoming) "new" else "old"
                                ChatPageHost(page, completeSidebarWindow = incoming && !archiveGap,
                                    onPresentationProgress = { phase, state ->
                                        if (phase == app.daiyu.android.diagnostics.ChatPresentationPhase.LIST && incoming &&
                                            state.rows == 6 && state.historyGap) measuredGap.set(true)
                                    },
                                    onSidebarSwitchListDraw = { if (incoming) presented += it() }) { _, ready ->
                                    val running = incoming && lateRunningTail
                                    val rows = listOf(ChatTurnUi.User("$page-q", "$page question"),
                                        ChatTurnUi.Assistant("$page-a", isStreaming = running,
                                            status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED,
                                            finalText = if (incoming && !archiveGap) source else ""))
                                    ChatMessageList(rows, ChatScreenActions(),
                                        scrollRequest = ChatScrollRequest(if (incoming) 2L else 1L,
                                            allowPendingProjection = incoming, bottomAlignRecentWindow = incoming && archiveGap),
                                        indexedHistory = if (incoming && attached) archive else near.takeIf { incoming && showNear },
                                        indexedPrefixSize = if (incoming && attached) prefix else if (incoming && showNear) 4 else 0,
                                        turnExtras = { Box(Modifier.fillMaxWidth().height(48.dp)) },
                                        onViewportReady = { if (incoming && it) placed.set(true) },
                                        onPresentationReady = ready)
                                }
                            }
                        }
                    }
                }
            }
            ui.onNodeWithText("old question").assertIsDisplayed()
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread { switching = true }
            repeat(12) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue("Incoming list never aligned", placed.get())
            if (!archiveGap) assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (shortPreview) {
                ui.runOnUiThread { showNear = true }
                repeat(12) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
                assertTrue("Expected a measured gap after four nearby rows", measuredGap.get())
            }
            if (lateRunningTail) {
                // Two live rows fit with space above. Let the 420 ms projection deadline
                // and the host's handoff frames pass before publishing the 64-row prefix.
                ui.mainClock.advanceTimeBy(416L)
                repeat(3) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            }
            assertTrue("Presented an incomplete page: $presented", presented.isEmpty())
            if (archiveGap) ui.runOnUiThread { attached = true } else release.countDown()
            if (lateRunningTail) {
                repeat(12) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
                assertTrue("Ready archive waited for the fallback timeout", presented.isNotEmpty())
            }
            ui.mainClock.autoAdvance = true
            ui.waitUntil(5_000) { presented.isNotEmpty() }
            val first = presented.first()
            assertTrue(first, "tailOverflow=0 " in first && "pendingSettled=0 " in first)
            if (archiveGap) assertTrue(first, "total=${prefix + 2} " in first && "x${prefix - 1}:" in first)
            else assertTrue(first, "rows=a1:-" in first)
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
    }

    fun testSidebarTailGrowthBeforeHandoffDoesNotAnimateIntoView() {
        val measured = java.util.concurrent.atomic.AtomicBoolean(false)
        val frames = CopyOnWriteArrayList<String>()
        var visit by mutableStateOf("old")
        var tall by mutableStateOf(false)
        val previousProbe = ChatPageHostProbe.observer
        try {
            mainThread {
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer(allowReady = { owner ->
                    if (owner == "new") {
                        measured.set(true)
                        false
                    } else true
                })
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        Box(Modifier.size(320.dp, 260.dp)) {
                            val page = visit
                            val switching = page == "new"
                            ChatPageHost(page, completeSidebarWindow = switching,
                                onSidebarSwitchListDraw = { if (switching) frames += it() }) { _, ready ->
                                val turns = listOf(ChatTurnUi.User("$page-user", "$page question"),
                                    ChatTurnUi.Assistant("$page-tail", status = RunStatus.COMPLETED))
                                ChatMessageList(turns, ChatScreenActions(),
                                    scrollRequest = ChatScrollRequest(if (switching) 2L else 1L, allowPendingProjection = switching),
                                    turnExtras = { Box(Modifier.fillMaxWidth().height(if (switching && tall) 3400.dp else 50.dp)) },
                                    onPresentationReady = ready)
                            }
                        }
                    }
                }
            }
            ui.onNodeWithText("old question").assertIsDisplayed()
            mainThread { visit = "new" }
            ui.waitUntil(5_000) { measured.get() }
            mainThread {
                tall = true
                // Re-evaluate the test-only handoff gate even if page readiness stayed true.
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer()
            }
            ui.waitUntil(5_000) { frames.isNotEmpty() }
            val first = frames.first()
            val overflow = first.substringAfter("tailOverflow=").substringBefore(' ').toInt()
            assertTrue("Sidebar presented a reply before its tail was aligned: $first", overflow <= 1)
            assertTrue("First frame still exposed the preceding bubble: $first", "rows=a1:" in first)
        } finally {
            mainThread { ChatPageHostProbe.observer = previousProbe }
        }
    }

    private fun archiveFor(id: app.daiyu.android.domain.ConversationId, archived: Int,
        preview: ((IndexedChatHistory) -> Unit)? = null): IndexedChatHistory {
        val rows = List(archived) { i ->
            app.daiyu.android.storage.ChatHistoryIndex.Row(i.toLong(), "archive-$i", "run-$i", "user",
                0L, emptyList(), "archive-item-$i")
        }
        val index = app.daiyu.android.storage.ChatHistoryIndex(id, rows)
        return IndexedChatHistory.prepare(index, archived, {}, onPreview = preview, load = { row ->
            IndexedChatHistory.Content(listOf(ChatTurnUi.User(row.id, row.id)), emptyList(), emptyMap(), emptyList(), 0L)
        }, detail = { _, _ -> null })
    }

    private fun preparedFling(count: Int, reads: AtomicInteger): IndexedChatHistory {
        val id = app.daiyu.android.domain.ConversationId("fling")
        val rows = List(count) { i -> app.daiyu.android.storage.ChatHistoryIndex.Row(i.toLong(), "answer-$i",
            "run-$i", "assistant", 0L, emptyList(), "archive-item-$i") }
        return IndexedChatHistory.prepare(app.daiyu.android.storage.ChatHistoryIndex(id, rows), count, {},
            load = { row ->
                reads.incrementAndGet()
                val turn = ChatTurnUi.Assistant(row.id, finalText = "Row **${row.seq}**\n\n" +
                    "Read the full paragraph. ".repeat(1 + (row.seq % 5).toInt()) + "End ${row.seq}")
                IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 2048L)
            }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> null })
    }

    // Independent visual regression, not a timing measurement. Hold the Compose
    // test clock only while sampling. Reverse before the first fling settles;
    // every fully visible row must have native paint for this very mount.
    fun testArchiveMidFlightVisiblePaint() {
        val count = 160
        val reads = AtomicInteger()
        val archive = preparedFling(count, reads)
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/archive-mid-flight").apply {
            check(isDirectory || mkdirs())
        }
        val records = ArrayList<String>()
        val owners = HashMap<Int, Long>()
        val painted = HashSet<Long>()
        val paged = HashMap<Long, Boolean>()
        val hits = HashSet<Long>()
        val visits = HashMap<Int, MutableSet<Long>>()
        val dropped = trace.droppedRows()
        val lease = trace.observe { row ->
            when (row.optString("event")) {
                "archive_prose_bind" -> {
                    val token = row.getLong("owner")
                    check(row.getBoolean("receipt_only") && row.getInt("leaves") == 2)
                    check(paged.put(token, row.getBoolean("from_page")) == null)
                    owners[row.getInt("row")] = token
                }
                "archive_prose_detach" -> {
                    val index = row.getInt("row")
                    if (owners[index] == row.getLong("owner")) owners.remove(index)
                }
                "archive_prose_painted" -> {
                    val token = row.getLong("owner")
                    check(token in paged && !row.getBoolean("feedback_bound") && row.getInt("leaves") == 2)
                    check(painted.add(token))
                }
            }
        }
        val automatic = ui.mainClock.autoAdvance
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 520.dp)) {
                        ChatMessageList(listOf(ChatTurnUi.User("recent", "Recent")), ChatScreenActions(),
                            scrollRequest = ChatScrollRequest(1L), indexedHistory = archive, indexedPrefixSize = count)
                    }
                }
            } }
            ui.waitForIdle()
            val list = ui.onNodeWithTag("chat-messages", useUnmergedTree = true)
            ui.mainClock.autoAdvance = false
            fun sample(label: String): Int {
                ui.waitForIdle()
                val config = list.fetchSemanticsNode().config
                val bitmap = list.captureToImage().asAndroidBitmap()
                java.io.File(dir, "$label.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
                return ui.runOnIdle {
                    val visible = config[ArchiveFullyVisible]()
                    val first = config[ChatListMeasurePosition]().index
                    check(visible.isNotEmpty()) { "No full row in $label" }
                    for (index in visible) {
                        val token = owners[index]
                        val full = token != null && token in painted
                        records.add("$label,$first,$index,$token,${token?.let { paged[it] }},$full")
                        check(token != null && full) { "Visible row without mounted ink: $label $index $token" }
                        hits.add(token)
                        visits.getOrPut(index) { HashSet() }.add(token)
                    }
                    first
                }
            }
            fun move(older: Boolean, prefix: String): List<Int> {
                list.performTouchInput {
                    val a = androidx.compose.ui.geometry.Offset(center.x, height * .08f)
                    val b = androidx.compose.ui.geometry.Offset(center.x, height * .92f)
                    swipeWithVelocity(if (older) a else b, if (older) b else a,
                        endVelocity = height * 12f, durationMillis = 72L)
                }
                return List(12) { i -> ui.mainClock.advanceTimeByFrame(); sample("$prefix-$i") }
            }
            val start = sample("start")
            val older = move(true, "older")
            val newer = move(false, "newer")
            check(older.min() < start && newer.max() > older.min())
            check(older.distinct().size >= 2 && newer.distinct().size >= 2)
            check(hits.any { paged[it] == false } && hits.any { paged[it] == true })
            check(visits.values.any { it.size >= 2 }) { "No independently repainted reverse row" }
            check(trace.droppedRows() == dropped)
            assertEquals(count, reads.get())
        } finally {
            ui.mainClock.autoAdvance = automatic
            lease.close()
            java.io.File(dir, "samples.csv").writeText("sample,first,row,owner,from_page,full_paint\n" + records.joinToString("\n"))
        }
    }

    fun testArchiveFlingReversesWithoutReloadingPublishedBodies() {
        val count = 160
        val reads = AtomicInteger()
        val archive = preparedFling(count, reads)
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/archive-fling").apply {
            check(isDirectory || mkdirs())
        }
        val samples = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe {
            val event = it.optString("event")
            if (event.startsWith("archive_") ||
                (event == "reply_text_draw" || event == "reply_reveal_source") && it.optString("lane") == "body")
                samples.add(it.toString())
        }
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 420.dp)) {
                        ChatMessageList(listOf(ChatTurnUi.User("recent", "Recent")), ChatScreenActions(),
                            scrollRequest = ChatScrollRequest(1L), indexedHistory = archive, indexedPrefixSize = count)
                    }
                }
            } }
            val list = ui.onNodeWithTag("chat-messages", useUnmergedTree = true)
            fun capture(label: String): Int {
                ui.waitForIdle()
                val read = list.fetchSemanticsNode().config[ChatListMeasurePosition]
                val position = ui.runOnIdle { read() }
                val bitmap = list.captureToImage().asAndroidBitmap()
                java.io.File(dir, "$label.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
                return position.index
            }
            val start = capture("start")
            fun fling(towardOlder: Boolean) {
                list.performTouchInput {
                    val from = androidx.compose.ui.geometry.Offset(center.x, height * .08f)
                    val to = androidx.compose.ui.geometry.Offset(center.x, height * .92f)
                    swipeWithVelocity(if (towardOlder) from else to, if (towardOlder) to else from,
                        endVelocity = height * 12f, durationMillis = 72L)
                }
                ui.waitForIdle()
            }
            repeat(2) { fling(true) }
            val older = capture("older")
            fling(false)
            val newer = capture("newer")
            assertTrue("$start -> $older -> $newer", older < start && newer > older)
            assertEquals(count, reads.get())
            assertTrue(samples.any { it.contains("archive_scroll_delta") })
            assertTrue(samples.any { it.contains("archive_render_page") })
            val events = samples.map { org.json.JSONObject(it) }
            val bindings = events.filter { it.optString("event") == "archive_prose_bind" }
            val fixed = bindings.associateBy { it.getLong("owner") }
            assertTrue("No fixed archive prose binding", fixed.isNotEmpty())
            assertEquals("Each remount needs its own draw owner", bindings.size, fixed.size)
            assertTrue("Unexpected live publication", bindings.all { it.getBoolean("receipt_only") })
            assertTrue("First layout did not use published prose", bindings.any { !it.getBoolean("from_page") })
            assertTrue("Lookahead did not bind prose", bindings.any { it.getBoolean("from_page") })
            assertTrue("Direction reversal did not remount any same physical row",
                bindings.groupBy { it.getInt("row") }.any { it.value.size > 1 })
            assertFalse("Plain published rows still created a live reveal", events.any {
                it.optString("event") == "reply_reveal_source"
            })
            val mounts = events.filter { it.optString("event") == "archive_render_mount" }
            assertTrue(mounts.isNotEmpty() && mounts.all {
                val startNs = it.getLong("lookup_ns")
                val atNs = it.getLong("at_ns")
                startNs in 1L..atNs && it.getLong("lookup_elapsed_ns") in 0L..(atNs - startNs)
            })
            assertTrue("Missing positive placement", events.any { it.optString("event") == "archive_prose_placed" &&
                it.getLong("owner") in fixed && it.getInt("width") > 0 && it.getInt("height") > 0 })
            assertTrue(bindings.all { it.getInt("leaves") == 2 && it.getInt("row") in 0 until count })
            // A prefetched composition need not paint. Require real paint from the mounted set,
            // and check every observed fixed draw, not just the first row or a matching string.
            val observed = events.filter { it.optLong("owner", -1L) in fixed }
            assertFalse("A fixed owner entered the typing lane", observed.any {
                it.optString("event") == "reply_reveal_source"
            })
            val draws = observed.filter { it.optString("event") == "reply_text_draw" }
            assertTrue("No native glyph receipt for fixed prose", draws.any { it.optBoolean("has_painted_glyph") })
            val painted = draws.filter { it.optBoolean("has_painted_glyph") }.map { fixed.getValue(it.getLong("owner")) }
            assertTrue("Cold and paged mounts must both draw", painted.any { !it.getBoolean("from_page") } &&
                painted.any { it.getBoolean("from_page") })
            assertTrue("A reverse remount must draw under an independent owner", painted.groupBy { it.getInt("row") }
                .values.any { rows -> rows.map { it.getLong("owner") }.distinct().size >= 2 })
            val complete = draws.filter { it.getBoolean("source_drawn") }
            assertTrue("A complete receipt requires a glyph", complete.all { it.getBoolean("has_painted_glyph") })
            for (paged in listOf(false, true)) {
                assertTrue("Missing full draw receipt, from_page=$paged", complete.any {
                    fixed.getValue(it.getLong("owner")).getBoolean("from_page") == paged
                })
            }
            for (draw in draws) {
                val length = fixed.getValue(draw.getLong("owner")).getInt("display_chars")
                assertFalse(draw.getBoolean("feedback_bound"))
                assertEquals(length, draw.getInt("visible_chars"))
                assertEquals(length, draw.getInt("ink_baseline_chars"))
                assertEquals(length, draw.getInt("ink_cursor_chars"))
            }
            assertTrue("No direct archive body binding", samples.any {
                it.contains("archive_body_bind") && org.json.JSONObject(it).optBoolean("direct")
            })
        } finally {
            lease.close()
            java.io.File(dir, "geometry.jsonl").writeText(samples.joinToString("\n"))
        }
    }

    fun testSidebarCompleteShortConversationStillStartsAtTop() {
        val frames = CopyOnWriteArrayList<String>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 340.dp)) {
                        ChatPageHost("short", onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            ChatMessageList(listOf(ChatTurnUi.User("question", "Recent")), ChatScreenActions(),
                                scrollRequest = ChatScrollRequest(1L, allowPendingProjection = true),
                                onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.isNotEmpty() }
        ui.waitForIdle()
        frames.forEach { assertTrue(it, "rows=u0:0:" in it) }
    }

    fun testShortConversationPullMovesFirstRowThenSpringsBack() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        ChatMessageList(listOf(ChatTurnUi.User("short-pull", "Hi")), ChatScreenActions())
                    }
                }
            }
        }
        ui.waitForIdle()
        val list = ui.onNodeWithTag("chat-messages")
        val row = ui.onNodeWithTag("chat-turn:short-pull", useUnmergedTree = true)
        fun top() = row.fetchSemanticsNode().boundsInRoot.top
        val origin = top()
        val bounds = list.fetchSemanticsNode().boundsInRoot
        assertTrue(row.fetchSemanticsNode().boundsInRoot.bottom < bounds.center.y)
        // Keep the finger down while observing: a released swipe alone may already have settled.
        repeat(2) {
            list.performTouchInput {
                down(center)
                repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, height * 0.055f), delayMillis = 16L) }
            }
            try {
                ui.waitUntil(3_000) { top() > origin + bounds.height * 0.025f }
                assertEquals(bounds.top, list.fetchSemanticsNode().boundsInRoot.top, 1f)
            } finally {
                list.performTouchInput { up() }
            }
            ui.waitUntil(5_000) { abs(top() - origin) <= 1f }
            ui.waitForIdle()
            assertEquals(origin, top(), 1f)
        }
    }

    fun testSidebarUnderfilledWindowKeepsBothRowsStillWhenArchiveArrives() {
        val id = app.daiyu.android.domain.ConversationId("short-window")
        val archive = archiveFor(id, 4)
        val turns = listOf(ChatTurnUi.User("question", "Recent"),
            ChatTurnUi.Assistant("answer", status = RunStatus.COMPLETED))
        val frames = CopyOnWriteArrayList<String>()
        var attached by mutableStateOf(false)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 340.dp)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            ChatMessageList(turns, ChatScreenActions(),
                                scrollRequest = ChatScrollRequest(1L, allowPendingProjection = true,
                                    bottomAlignRecentWindow = true),
                                indexedHistory = archive.takeIf { attached }, indexedPrefixSize = if (attached) 4 else 0,
                                turnExtras = { Box(Modifier.fillMaxWidth().height(48.dp)) }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { "total=2 " in it } }
        ui.waitForIdle()
        val first = frames.first { "total=2 " in it }
        val rows = first.substringAfter("rows=").substringBefore(' ')
        assertTrue(first, rows.startsWith("u0:") && ",a1:" in rows && !rows.startsWith("u0:0:"))
        val shifted = rows.replace("u0:", "u4:").replace("a1:", "a5:")
        mainThread { attached = true }
        ui.waitUntil(5_000) { frames.any { "total=6 " in it } }
        ui.waitForIdle()
        frames.forEach { frame ->
            assertTrue(frame, "tailOverflow=0 " in frame)
            val expected = if ("total=2 " in frame) rows else shifted
            assertTrue("Recent rows moved: $frame", frame.substringAfter("rows=").substringBefore(' ').endsWith(expected))
        }
    }

    fun testSidebarArchiveExpansionKeepsRunningTailStillOnEveryDraw() {
        val id = app.daiyu.android.domain.ConversationId("sidebar-expansion")
        val recent = listOf(ChatTurnUi.User("question", "Recent"),
            ChatTurnUi.Assistant("answer", status = RunStatus.RUNNING, isStreaming = true))
        // The last indexed key survives as the first of several ordinary items. Its
        // content height changes, so preserving that item's offset would move the tail.
        val older = List(14) { ChatTurnUi.User("old-$it", "Earlier $it") }
        val rows = List(10) { i ->
            app.daiyu.android.storage.ChatHistoryIndex.Row(i.toLong(), older[i].id, "run-$i", "user",
                0L, emptyList(), older[i].listKey)
        }
        val archive = IndexedChatHistory.prepare(app.daiyu.android.storage.ChatHistoryIndex(id, rows), rows.size, {},
            load = { row ->
                val i = row.seq.toInt()
                val group = if (i == rows.lastIndex) older.drop(i) else listOf(older[i])
                IndexedChatHistory.Content(group, emptyList(), emptyMap(), emptyList(), 0L)
            }, detail = { _, _ -> null })
        val full = older + recent
        var stage by mutableStateOf(0)
        val frames = CopyOnWriteArrayList<String>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 380.dp)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            ChatMessageList(if (stage == 2) full else recent, ChatScreenActions(),
                                scrollRequest = ChatScrollRequest(1L, allowPendingProjection = true,
                                    bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                                indexedHistory = archive.takeIf { stage > 0 }, indexedPrefixSize = if (stage == 1) 10 else 0,
                                turnExtras = { Box(Modifier.fillMaxWidth().height(64.dp)) }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { "total=2 " in it } }
        ui.waitForIdle()
        val baseline = frames.last().substringAfter("rows=").substringBefore(' ')
        assertTrue(baseline, baseline.startsWith("u0:") && ",a1:" in baseline)
        mainThread { stage = 1 }
        ui.waitUntil(5_000) { frames.any { "total=12 " in it && "x9:" in it } }
        ui.waitForIdle()
        mainThread { stage = 2 }
        ui.waitUntil(5_000) { frames.any { "total=16 " in it } }
        ui.waitForIdle()
        val expected = baseline.replace("u0:", "u14:").replace("a1:", "a15:")
        frames.filter { "total=16 " in it }.forEach { frame ->
            assertTrue("Expansion moved the running reply: $frame", "tailOverflow=0 " in frame &&
                frame.substringAfter("rows=").substringBefore(' ').endsWith(expected))
        }
    }

    fun testSidebarExpandedHistoryRetainsWindowAndDoesNotPushLiveRowsOnLateGrowth() {
        val id = app.daiyu.android.domain.ConversationId("expanded-window")
        val answer = "# Earlier ${java.util.UUID.randomUUID()}" + "\n\nEarlier paragraph".repeat(22)
        val window = app.daiyu.android.MarkdownSourceWindow(answer, 0, answer.length)
        val previous = ChatTurnUi.Assistant("segment", ownerMessageId = "bundle", listKey = "split-a",
            finalText = answer, finalContent = listOf(MessageContentUi.Text("final", answer, window)))
        val group = listOf(ChatTurnUi.User("split-q", "Earlier question", ownerMessageId = "bundle"), previous)
        val row = app.daiyu.android.storage.ChatHistoryIndex.Row(1L, "bundle", "earlier", "assistant",
            0L, listOf("split-q", "segment"), "split-q")
        val archive = IndexedChatHistory.prepare(app.daiyu.android.storage.ChatHistoryIndex(id, listOf(row)), 1, {},
            load = { IndexedChatHistory.Content(group, emptyList(), emptyMap(), emptyList(), 1L) },
            prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> null })
        assertNotNull(archive.expandedMarkdown(0, previous)?.projection(listOf(answer), listOf(window)))
        assertNull(archive.expandedMarkdown(1, previous))
        assertNull(archive.expandedMarkdown(0, previous.copy(listKey = "other")))
        assertNull(archive.expandedMarkdown(0, previous.copy(status = RunStatus.RUNNING)))
        val recent = listOf(ChatTurnUi.User("question", "Recent"),
            ChatTurnUi.Assistant("answer", status = RunStatus.RUNNING, isStreaming = true))
        val full = group + recent
        val frames = CopyOnWriteArrayList<String>()
        val reused = java.util.concurrent.atomic.AtomicBoolean()
        var expanded by mutableStateOf(false)
        var extra by mutableStateOf(0.dp)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 440.dp)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            ChatMessageList(if (expanded) full else recent, ChatScreenActions(),
                                scrollRequest = ChatScrollRequest(1L, allowPendingProjection = true,
                                    bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                                indexedHistory = archive, indexedPrefixSize = if (expanded) 0 else 1,
                                turnExtras = { key ->
                                    if (key.listKey == previous.listKey) {
                                        val prepared = LocalPreparedHistoryMarkdown.current
                                        androidx.compose.runtime.SideEffect { reused.set(prepared === archive.markdown(0)) }
                                        Box(Modifier.fillMaxWidth().height(extra))
                                    } else Box(Modifier.fillMaxWidth().height(56.dp))
                                }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { "total=3 " in it && "x0:" in it } }
        ui.waitForIdle()
        val baseline = frames.last().substringAfter(",u1:").substringBefore(' ').replace(",a2:", ",a3:")
        assertTrue(baseline, ",a3:" in baseline)
        mainThread { expanded = true }
        ui.waitUntil(5_000) { frames.any { "total=4 " in it && "a1:" in it } }
        ui.waitForIdle()
        assertTrue("Expanded reply lost the prepared document", reused.get())
        for (height in listOf(310.dp, 385.dp)) {
            val before = frames.last().substringAfter("a1:").substringBefore(',').substringAfter(':').toInt()
            mainThread { extra = height }
            ui.waitUntil(5_000) { frames.last().substringAfter("a1:", "").substringBefore(',')
                .substringAfter(':').toIntOrNull()?.let { it > before } == true }
            ui.waitForIdle()
        }
        frames.filter { "total=4 " in it }.forEach { frame ->
            assertTrue("Displaced recent messages: $frame", "tailOverflow=0 " in frame &&
                frame.substringAfter("rows=").substringBefore(' ').endsWith(",u2:$baseline"))
        }
    }

    // Same recent window, same pointer, same prepared neighbours. The rest of the index is held
    // until the last move, to distinguish the real start of a conversation from a temporary edge.
    fun testSidebarFirstDragCanReachPreparedHistory() {
        val id = app.daiyu.android.domain.ConversationId("edge-drag")
        lateinit var near: IndexedChatHistory
        val full = archiveFor(id, 48) { near = it }
        val recent = listOf(ChatTurnUi.User("edge-q", "Recent"),
            ChatTurnUi.Assistant("edge-a", status = RunStatus.COMPLETED),
            ChatTurnUi.Assistant("edge-live", status = RunStatus.RUNNING, isStreaming = true))
        var visit by mutableStateOf(0)
        val visits = List(3) { SidebarHistoryLanding("edge-$it") }
        var archive by mutableStateOf<IndexedChatHistory?>(null)
        val frames = CopyOnWriteArrayList<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 320.dp)) {
                    val page = visit
                    val landing = visits[page]
                    ChatPageHost(page, onPresentationProgress = { phase, state ->
                        if (phase == app.daiyu.android.diagnostics.ChatPresentationPhase.LIST)
                            landing.measure(state.historyGap)
                    }, onPresentedDraw = { landing.onDraw { it() } },
                        onSidebarSwitchListDraw = { frames += "$page ${it()}" }) { _, ready ->
                        val history = if (page == 0) null else archive
                        ChatMessageList(if (page == 0) listOf(ChatTurnUi.User("old", "Old page")) else recent,
                            ChatScreenActions(), scrollRequest = ChatScrollRequest(page.toLong() + 1L,
                                allowPendingProjection = page != 0, bottomAlignRecentWindow = page != 0),
                            indexedHistory = history, indexedPrefixSize = history?.index?.rows?.size ?: 0,
                            turnExtras = { Box(Modifier.fillMaxWidth().height(106.dp)) }, onPresentationReady = ready)
                    }
                }
            }
        } }
        ui.onNodeWithText("Old page").assertIsDisplayed()
        val list = ui.onNodeWithTag("chat-messages")
        fun read(): ChatListReadingPosition {
            val position = list.fetchSemanticsNode().config[ChatListMeasurePosition]
            return ui.runOnIdle { position() }
        }
        for (page in 1..2) {
            val control = page == 1
            val landing = visits[page]
            mainThread { archive = null; visit = page }
            ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") } }
            val start = read()
            val height = list.fetchSemanticsNode().boundsInRoot.height
            assertTrue("Expected short scrollable tail: $start ${frames.last()}", start.index == 0 && start.offset > 0 && start.offset < height * .4f)
            mainThread {
                if (control) archive = near else landing.offer { archive = near }
            }
            ui.waitForIdle()
            list.performTouchInput {
                down(androidx.compose.ui.geometry.Offset(center.x, height * .12f))
                repeat(4) { moveBy(androidx.compose.ui.geometry.Offset(0f, height * .045f), delayMillis = 16L) }
            }
            try {
                val held = read()
                list.performTouchInput { repeat(9) { moveBy(androidx.compose.ui.geometry.Offset(0f, height * .05f), delayMillis = 16L) } }
                val end = read()
                val frame = frames.last()
                val reached = ui.runOnIdle { archive === near } && end.index < 4 && "follow=false" in frame
                val summary = "control=$control height=$height start=$start held=$held end=$end reached=$reached $frame"
                android.util.Log.i("DaiyuFirstDrag", summary)
                assertTrue(summary, reached)
                mainThread { landing.finish(); archive = full }
                ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") && "total=51 " in it } }
                val extended = read()
                assertTrue("$summary -> $extended", extended.index == end.index + 44 &&
                    abs(extended.offset - end.offset) <= 1)
            } finally {
                list.performTouchInput { advanceEventTime(180L); up() }
                ui.waitForIdle()
            }
        }
    }

    // Delay the publication, not the gesture. The reference crosses the very same
    // seam with all data ready. A fixed clock isolates splice latency, NOT disk or FPS.
    fun testSidebarFlingDeadlineSweep() = deadlineSweep(false)
    fun testFastDeviceFlingDeadlineSweep() = deadlineSweep(true)

    private fun deadlineSweep(fast: Boolean) {
        val count = 52
        val archive = archiveFor(ConversationId("deadline"), count)
        val pending = IndexedChatHistory.prepare(app.daiyu.android.storage.ChatHistoryIndex(
            archive.index.conversation, emptyList()), 0, {}, load = { error("empty") },
            previewOnly = true, detail = { _, _ -> null })
        var extra by mutableStateOf(340)
        val recent = listOf(ChatTurnUi.User("edge-question", "Recent question"),
            ChatTurnUi.Assistant("edge-answer", finalText = "Recent answer", status = RunStatus.COMPLETED))
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/edge-budget").apply {
            check(isDirectory || mkdirs())
        }
        val csv = java.io.File(dir, "positions.csv")
        csv.writeText("extra_dp,${if (fast) "requested_kpx_s" else "requested_screens_s"},height_px,offer_after_frames,frame,clock_ms,total,index,offset_px\n")
        val motion = java.io.File(dir, "motion.csv")
        motion.writeText("extra_dp,requested,height_px,delay,frame,phase,used,rest,count,first,offset,seam_px\n")
        var visit by mutableStateOf(0)
        var published by mutableStateOf(false)
        val draws = CopyOnWriteArrayList<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val platform = androidx.compose.ui.platform.LocalViewConfiguration.current
                val config = androidx.compose.runtime.remember(platform, fast) {
                    if (!fast) platform else object : androidx.compose.ui.platform.ViewConfiguration by platform {
                        override val maximumFlingVelocity = 26250f
                    }
                }
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalViewConfiguration provides config) {
                    Box(Modifier.size(320.dp, 380.dp)) {
                        val page = visit
                        key(page) {
                            ChatPageHost(page, onSidebarSwitchListDraw = { draws += "$page ${it()}" }) { _, ready ->
                                ChatMessageList(recent, ChatScreenActions(), scrollRequest = ChatScrollRequest(page + 1L,
                                    allowPendingProjection = true, bottomAlignRecentWindow = true),
                                    indexedHistory = if (published) archive else pending, indexedPrefixSize = if (published) count else 0,
                                    turnExtras = { Box(Modifier.fillMaxWidth().height(extra.dp)) }, onPresentationReady = ready)
                            }
                        }
                    }
                }
            }
        } }
        val list = ui.onNodeWithTag("chat-messages")
        var sequence = 0
        fun trial(speed: Int, delay: Int): List<Pair<Int, Int>> {
            val page = ++sequence
            mainThread { published = delay < 0; visit = page }
            ui.waitUntil(8_000) { draws.any { it.startsWith("$page ") } }
            ui.waitForIdle()
            val node = list.fetchSemanticsNode()
            val position = node.config[ChatListMeasurePosition]
            val height = node.boundsInRoot.height
            val samples = ArrayList<Pair<Int, Int>>()
            val lines = StringBuilder()
            val events = StringBuilder()
            var sample = -1
            check(ChatPageHostProbe.sampleMotion == null)
            ui.mainClock.autoAdvance = false
            try {
                ui.runOnUiThread {
                    ChatPageHostProbe.sampleMotion = { phase, used, rest, state ->
                        val layout = state.layoutInfo
                        val first = state.firstVisibleItemIndex
                        val offset = state.firstVisibleItemScrollOffset
                        val seam = layout.visibleItemsInfo.firstOrNull { it.index == layout.totalItemsCount - 2 }
                        val distance = seam?.let { -it.offset }
                        events.append("$extra,$speed,$height,$delay,$sample,$phase,$used,$rest,${layout.totalItemsCount},$first,$offset,$distance\n")
                    }
                }
                list.performTouchInput {
                    down(androidx.compose.ui.geometry.Offset(center.x, height * .08f))
                    val dt = if (fast) 4L else if (speed >= 16) 6L else 10L
                    val pxPerSecond = if (fast) speed * 1000f else height * speed
                    repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, pxPerSecond * dt / 1000f), delayMillis = dt) }
                    up()
                }
                val start = ui.mainClock.currentTime
                repeat(24) { frame ->
                    sample = frame
                    if (frame == delay) ui.runOnUiThread { published = true }
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    val pos = ui.runOnUiThread { position() }
                    val total = if ("total=${count + 2} " in draws.last()) count + 2 else 2
                    samples.add((pos.index - total + 2) to pos.offset)
                    lines.append("$extra,$speed,$height,$delay,$frame,${ui.mainClock.currentTime - start},$total,${pos.index},${pos.offset}\n")
                }
                if (delay == 0 && speed == 24 && extra == 340) {
                    val image = list.captureToImage()
                    java.io.File(dir, "crossing.png").outputStream().use {
                        check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
            } finally {
                ui.runOnUiThread { ChatPageHostProbe.sampleMotion = null }
                motion.appendText(events.toString())
                ui.mainClock.autoAdvance = true
                csv.appendText(lines.toString())
                ui.waitForIdle()
            }
            return samples
        }
        var crossed = 0
        val speeds = if (fast) listOf(15, 20, 24, 26) else listOf(6, 10, 12, 16, 20, 24)
        for (buffer in listOf(340, 240, 440, 600, 850, 1150)) for (speed in speeds) {
            mainThread { extra = buffer }
            val reference = trial(speed, -1)
            val first = reference.indexOfFirst { it.first < 0 }
            val deadlines = (listOf(0, 2, 4, 8, 16) + listOf(first - 2, first - 1, first)).filter { it in 0..20 }.distinct().sorted()
            for (delay in deadlines) {
                val path = trial(speed, delay)
                val mismatch = path.indices.firstOrNull { i -> path[i].first != reference[i].first ||
                    abs(path[i].second - reference[i].second) > 2 }
                android.util.Log.i("DaiyuDeadline", "extra=$extra speed=$speed first=$first delay=$delay mismatch=$mismatch")
                if (first >= 0 && delay == 0 && path.any { it.first < 0 }) crossed++
            }
        }
        assertTrue("No in-flight publication crossed the seam", crossed > 0)
    }

    // Keep a single pointer across the splice. Two independent swipes cannot detect a cancelled drag.
    fun testSidebarFirstDragAcrossArchivePublication() {
        val id = app.daiyu.android.domain.ConversationId("first-drag")
        val small = archiveFor(id, 48)
        val large = archiveFor(id, 150)
        val recent = listOf(ChatTurnUi.User("drag-q", "Recent"),
            ChatTurnUi.Assistant("drag-a", status = RunStatus.COMPLETED))
        var visit by mutableStateOf(0)
        var published by mutableStateOf(0)
        val frames = CopyOnWriteArrayList<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 320.dp)) {
                    val page = visit
                    ChatPageHost(page, onSidebarSwitchListDraw = { frames += "$page ${it()}" }) { _, ready ->
                        val count = if (page == 0) 0 else published
                        ChatMessageList(if (page == 0) listOf(ChatTurnUi.User("old", "Old page")) else recent,
                            ChatScreenActions(), scrollRequest = ChatScrollRequest(page.toLong() + 1L,
                                allowPendingProjection = page != 0, bottomAlignRecentWindow = page != 0),
                            indexedHistory = when (count) { 48 -> small; 150 -> large; else -> null },
                            indexedPrefixSize = count, turnExtras = { Box(Modifier.fillMaxWidth().height(820.dp)) },
                            onPresentationReady = ready)
                    }
                }
            }
        } }
        ui.onNodeWithText("Old page").assertIsDisplayed()
        val list = ui.onNodeWithTag("chat-messages")
        fun read(): ChatListReadingPosition {
            val position = list.fetchSemanticsNode().config[ChatListMeasurePosition]
            return ui.runOnIdle { position() }
        }
        fun trial(page: Int, count: Int, early: Boolean) {
            mainThread { published = if (early) count else 0; visit = page }
            ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") } }
            val start = read()
            val height = list.fetchSemanticsNode().boundsInRoot.height
            val dy = androidx.compose.ui.geometry.Offset(0f, height * .05f)
            list.performTouchInput {
                down(androidx.compose.ui.geometry.Offset(center.x, height * .2f))
                repeat(5) { moveBy(dy, delayMillis = 16L) }
            }
            try {
                val held = read()
                val before = frames.last()
                assertTrue("No initial travel: $start -> $held $before", held.index == start.index &&
                    start.offset - held.offset > height * .08f && "scrolling=true" in before)
                if (!early) mainThread { published = count }
                ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") && "total=${count + 2} " in it } }
                val splice = read()
                val during = frames.last()
                list.performTouchInput { repeat(6) { moveBy(dy, delayMillis = 16L) } }
                val end = read()
                val moved = splice.offset - end.offset
                val summary = "early=$early count=$count height=$height start=$start held=$held splice=$splice " +
                    "end=$end travel=$moved scrolling=${"scrolling=true" in during}"
                android.util.Log.i("DaiyuFirstDrag", summary)
                assertTrue(summary, splice.index == count + 1 && abs(held.offset - splice.offset) <= 1)
                assertTrue(summary, end.index == splice.index && moved > height * .24f)
            } finally {
                list.performTouchInput { advanceEventTime(180L); up() }
                ui.waitForIdle()
            }
        }
        trial(1, 48, early = true)
        trial(2, 48, early = false)
        trial(3, 150, early = false)

        // Move the splice to the other side of UP and drive both flings the same number of frames.
        fun release(page: Int, early: Boolean, count: Int = 48) {
            mainThread { published = if (early) count else 0; visit = page }
            ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") } }
            val position = list.fetchSemanticsNode().config[ChatListMeasurePosition]
            val height = list.fetchSemanticsNode().boundsInRoot.height
            ui.mainClock.autoAdvance = false
            try {
                list.performTouchInput {
                    down(androidx.compose.ui.geometry.Offset(center.x, height * .2f))
                    repeat(5) { moveBy(androidx.compose.ui.geometry.Offset(0f, height * .065f), delayMillis = 16L) }
                    up()
                }
                fun step(n: Int) = repeat(n) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
                step(3)
                val from = ui.runOnUiThread { position() }
                val moving = frames.last()
                if (!early) ui.runOnUiThread { published = count }
                step(2)
                val splice = ui.runOnUiThread { position() }
                val spliceFrame = frames.last()
                step(6)
                val end = ui.runOnUiThread { position() }
                val endFrame = frames.last()
                val summary = "fling early=$early count=$count height=$height from=$from splice=$splice end=$end " +
                    "travel=${splice.offset - end.offset} before=${"scrolling=true" in moving}"
                android.util.Log.i("DaiyuFirstDrag", summary)
                // A fling admits a large prefix in several batches. Both samples must
                // still be on drag-a, the second live row after that frame's prefix.
                fun checkReply(frame: String, sample: ChatListReadingPosition): Int {
                    val prefix = frame.substringAfter("prefix=").substringBefore(' ').toInt()
                    assertTrue("$summary $frame", frame.startsWith("$page ") && prefix in 1..count &&
                        "total=${prefix + 2} " in frame && sample.tailVisible && sample.index == prefix + 1 &&
                        "a${sample.index}:" in frame)
                    return prefix
                }
                val beforePrefix = checkReply(spliceFrame, splice)
                val afterPrefix = checkReply(endFrame, end)
                assertTrue(summary, "scrolling=true" in moving && afterPrefix >= beforePrefix &&
                    end.index - splice.index == afterPrefix - beforePrefix)
                assertTrue(summary, from.offset > splice.offset)
                assertTrue(summary, splice.offset - end.offset > height * .08f)
            } finally {
                ui.mainClock.autoAdvance = true
                ui.waitForIdle()
            }
            ui.waitUntil(5_000) { frames.any { it.startsWith("$page ") && "total=${count + 2} " in it } }
            val rest = read()
            assertTrue("Unexpected return to bottom $rest", rest.index <= count ||
                rest.index == count + 1 && rest.offset < height)
        }
        release(4, early = true)
        release(5, early = false)
        release(6, early = false, count = 150)
    }

    fun testSidebarPreviewPromotionKeepsAlignedTailWhenIndexedRowShrinksAndRecovers() {
        val id = app.daiyu.android.domain.ConversationId("sidebar-promotion")
        val rows = List(150) { i ->
            app.daiyu.android.storage.ChatHistoryIndex.Row(i.toLong(), "old-$i", "run-$i", "assistant",
                0L, emptyList(), "old-$i")
        }
        val step = WorkStepUi("file", "deliver_files", "", WorkStepState.OK, deliveryReceipt = "{}")
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "已完成")
        lateinit var near: IndexedChatHistory
        val full = IndexedChatHistory.prepare(app.daiyu.android.storage.ChatHistoryIndex(id, rows), rows.size, {},
            onPreview = { near = it }, load = { row ->
                val turn = ChatTurnUi.Assistant(row.id, workProcess = work)
                IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 0L)
            }, detail = { _, _ -> null })
        val recent = listOf(ChatTurnUi.User("question", "Recent"),
            ChatTurnUi.Assistant("answer", status = RunStatus.RUNNING))
        val frames = CopyOnWriteArrayList<String>()
        var stage by mutableStateOf(0)
        val measured = CopyOnWriteArrayList<Pair<Int, Int>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 380.dp)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            val current = stage
                            ChatMessageList(recent, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L,
                                allowPendingProjection = true, bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                                indexedHistory = if (current == 0) near else full, indexedPrefixSize = if (current == 0) 4 else 150,
                                turnExtras = { key ->
                                    if (key.listKey == "old-149") {
                                        // Force a real shorter measure on promotion, then restore the same child.
                                        Box(Modifier.fillMaxWidth().height(if (current == 1) 262.dp else 300.dp)
                                            .onGloballyPositioned { measured += current to it.size.height })
                                    } else Box(Modifier.fillMaxWidth().height(64.dp))
                                }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { "total=6 " in it && "x3:" in it } && measured.isNotEmpty() }
        ui.waitForIdle()
        val baseline = frames.last().substringAfter("rows=").substringBefore(' ')
        assertTrue(baseline, baseline.startsWith("x3:") && ",u4:" in baseline && ",a5:" in baseline)
        val expected = baseline.replace("x3:", "x149:").replace(",u4:", ",u150:").replace(",a5:", ",a151:")
        for (phase in 1..2) {
            val before = frames.size
            mainThread { stage = phase }
            ui.waitUntil(5_000) { measured.any { it.first == phase } && frames.size > before }
            ui.waitForIdle()
            frames.drop(before).forEach { frame ->
                assertTrue("Phase $phase displaced the running reply: $frame", "total=152 " in frame &&
                    "rows=$expected " in frame && "tailOverflow=0 " in frame)
            }
        }
        val heights = measured.toMap()
        assertTrue(heights.toString(), heights.getValue(1) < heights.getValue(0))
        assertEquals(heights.getValue(0), heights.getValue(2))
    }

    fun testFullIndexDuringSidebarPlacementKeepsOneBottomSeekAndShowsLiveTail() {
        val id = app.daiyu.android.domain.ConversationId("measured-running-tail")
        val archive = archiveFor(id, 110)
        val recent = listOf(ChatTurnUi.User("question", "检查当前进度"),
            ChatTurnUi.Assistant("live", status = RunStatus.RUNNING))
        val work = app.daiyu.android.diagnostics.SidebarLandingWork(null, java.util.concurrent.atomic.AtomicBoolean())
        val draws = CopyOnWriteArrayList<String>()
        var attached by mutableStateOf(false)
        val observed = AtomicReference<String>()
        val progress = app.daiyu.android.diagnostics.SidebarLandingWork.Progress(work) { phase, snapshot ->
            if (phase == app.daiyu.android.diagnostics.ChatPresentationPhase.LIST && snapshot.rows == recent.size &&
                snapshot.height > 0 && snapshot.flags and 4L != 0L && observed.compareAndSet(null, work.placement())) {
                // Publish in the first pending, measured window, never from a draw callback.
                attached = true
            }
        }
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 380.dp).background(Color.White)) {
                        ChatPageHost(id, onPresentationProgress = progress,
                            onSidebarSwitchListDraw = { draws += it() }) { _, ready ->
                            ChatMessageList(recent, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L,
                                allowPendingProjection = true, bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                                indexedHistory = archive.takeIf { attached }, indexedPrefixSize = if (attached) 110 else 0,
                                turnExtras = { row ->
                                    if (row.listKey == "live") repeat(12) { line ->
                                        Box(Modifier.fillMaxWidth().height(39.dp)) {
                                            androidx.compose.foundation.text.BasicText("正在核对第 ${line + 1} 项进度")
                                        }
                                    }
                                }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(8_000) { draws.any { "total=112 " in it && "tail=111:" in it } }
        ui.waitForIdle()
        val result = work.placement()
        assertNotNull(observed.get())
        assertTrue("first=${observed.get()} final=$result", "position=ALIGNED " in result &&
            "posStarts=1 " in result && "posAborts=0" in result)
        draws.forEach { draw ->
            assertTrue(draw, ("total=2 " in draw && "tail=1:" in draw ||
                "total=112 " in draw && "tail=111:" in draw) && "tailOverflow=0 " in draw)
        }
        ui.onNodeWithText("正在核对第 12 项进度", useUnmergedTree = true).assertIsDisplayed()
        val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/sidebar-landing")
        check(dir.isDirectory || dir.mkdirs())
        java.io.File(dir, "placed.png").outputStream().use { output ->
            check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    fun testSidebar360KeepsAdmittedBatchVisibleThroughPreparationAndExecution() {
        val id = ConversationId("sidebar-batch")
        val archive = archiveFor(id, 360)
        val history = List(12) { ChatTurnUi.User("question-$it", "第 ${it + 1} 项检查") }
        fun call(name: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(name), name, "{}"))
        val file = call("read_text_file")
        val waiting = call("search_apps")
        val terminal = call("terminal_exec")
        val message = Message(MessageId("batch"), id, RunId("live"), Message.ASSISTANT_ROLE,
            listOf(file, waiting, terminal), RunStatus.RUNNING)
        fun rows(preparing: Boolean): List<ChatTurnUi> {
            val live = ExecutionState(ExecutionPhase.TOOL_EXECUTING,
                activeToolCalls = setOf(file.invocation.id, terminal.invocation.id), preparingBatch = preparing)
            return history + ChatTurnMapper.map(listOf(message), toolReceipt = { row, block ->
                RetainedToolOutcomes.pendingProjection(row, block, live)
            })
        }
        var recent by mutableStateOf(rows(true))
        var attached by mutableStateOf(false)
        val work = app.daiyu.android.diagnostics.SidebarLandingWork(null, java.util.concurrent.atomic.AtomicBoolean())
        val draws = CopyOnWriteArrayList<String>()
        val progress = app.daiyu.android.diagnostics.SidebarLandingWork.Progress(work) { phase, snapshot ->
            if (phase == app.daiyu.android.diagnostics.ChatPresentationPhase.LIST && snapshot.rows == 13 &&
                snapshot.height > 0 && snapshot.flags and 4L != 0L) attached = true
        }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 380.dp).background(Color.White)) {
                    ChatPageHost(id, onPresentationProgress = progress, onSidebarSwitchListDraw = { draws += it() }) { _, ready ->
                        ChatMessageList(recent, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L,
                            allowPendingProjection = true, bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                            indexedHistory = archive.takeIf { attached }, indexedPrefixSize = if (attached) 360 else 0,
                            onPresentationReady = ready)
                    }
                }
            }
        } }
        ui.waitUntil(8_000) { draws.any { "total=373 " in it && "tail=372:" in it } }
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/sidebar-batch")
        check(dir.isDirectory || dir.mkdirs())
        fun checkStep(label: String, frame: String) {
            ui.waitForIdle()
            val header = hasTestTag("tool-step-header:read_text_file")
            ui.onNode(header, useUnmergedTree = true).assertIsDisplayed()
            ui.onNode(hasText(label) and hasAnyAncestor(header), useUnmergedTree = true).assertIsDisplayed()
            for (name in listOf("search_apps", "terminal_exec"))
                ui.onNodeWithTag("tool-step-header:$name", useUnmergedTree = true).assertDoesNotExist()
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            java.io.File(dir, "$frame.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        checkStep("准备中", "preparing")
        mainThread { recent = rows(false) }
        checkStep("执行中", "running")
        val result = work.placement()
        assertTrue(result, "position=ALIGNED " in result && "posStarts=1 " in result && "posAborts=0" in result)
        for (draw in draws) assertTrue(draw, ("total=13 " in draw && "tail=12:" in draw ||
            "total=373 " in draw && "tail=372:" in draw) && "tailOverflow=0 " in draw)
    }

    fun testSidebarDirectPrependKeepsRunningTailAndItsVisibleEndStill() {
        val id = app.daiyu.android.domain.ConversationId("direct-running-tail")
        val archive = archiveFor(id, 174)
        val recent = listOf(ChatTurnUi.User("question", "检查当前进度"),
            ChatTurnUi.Assistant("earlier", status = RunStatus.RUNNING),
            ChatTurnUi.Assistant("live", status = RunStatus.RUNNING))
        val frames = CopyOnWriteArrayList<String>()
        val heights = CopyOnWriteArrayList<Pair<Int, Int>>()
        var stage by mutableStateOf(0)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 380.dp).background(Color.White)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            val phase = stage
                            ChatMessageList(recent, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L,
                                allowPendingProjection = true, bottomAlignRecentWindow = true), composerBottomInset = 48.dp,
                                indexedHistory = archive.takeIf { phase > 0 }, indexedPrefixSize = if (phase > 0) 174 else 0,
                                turnExtras = { row ->
                                    if (row.listKey == "live") {
                                        // Recreate a temporarily missing leading section, not new output.
                                        Box(Modifier.fillMaxWidth().height(when (phase) {
                                            1 -> 8.dp
                                            3 -> 320.dp
                                            else -> 210.dp
                                        }).onGloballyPositioned { heights += phase to it.size.height })
                                        repeat(8) { line ->
                                            Box(Modifier.fillMaxWidth().height(39.dp)) {
                                                androidx.compose.foundation.text.BasicText("正在处理第 ${line + 1} 项任务")
                                            }
                                        }
                                    } else Box(Modifier.fillMaxWidth().height(180.dp))
                                }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { "total=3 " in it && "pendingRunning=0 " in it && "rows=a2:-" in it } }
        ui.waitForIdle()
        val baseline = frames.last()
        val row = baseline.substringAfter("rows=a2:").substringBefore(' ')
        val inner = baseline.substringAfter("tail=2:").substringBefore(' ')
        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/sidebar-prepend")
        check(directory.isDirectory || directory.mkdirs())
        fun capture(phase: Int): Float {
            val top = ui.onNodeWithText("正在处理第 8 项任务", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            java.io.File(directory, "phase-$phase.png").outputStream().use { output ->
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output))
            }
            return top
        }
        val end = capture(0)
        assertTrue(baseline, end > 0f)
        for (phase in 1..2) {
            val before = frames.size
            mainThread { stage = phase }
            ui.waitUntil(5_000) { heights.any { it.first == phase } && frames.size > before }
            ui.waitForIdle()
            assertEquals("Last visible line moved at phase $phase", end, capture(phase), 1f)
            frames.drop(before).filter { "total=177 " in it }.also { samples ->
                assertTrue(samples.isNotEmpty())
                samples.forEach { frame ->
                    assertTrue("Live reply jumped: $frame; before=$baseline", "rows=a176:$row " in frame &&
                        "tail=176:$inner " in frame && "tailOverflow=0 " in frame)
                }
            }
        }
        val sizes = heights.toMap()
        assertTrue(sizes.toString(), sizes.getValue(1) < sizes.getValue(0))
        assertEquals(sizes.getValue(0), sizes.getValue(2))
        // Subsequent growth still uses normal live follow, not the old extent.
        mainThread { stage = 3 }
        ui.waitUntil(8_000) { frames.any { "tail=176:" in it && "tail=176:$inner " !in it && "tailOverflow=0 " in it } }
        ui.waitForIdle()
        assertEquals(end, capture(3), 1f)
    }

    fun testLargeAsyncArchiveKeepsRecentRowsStillOnEveryPresentedDraw() {
        val archived = 150
        val id = app.daiyu.android.domain.ConversationId("async-archive")
        val archive = archiveFor(id, archived)
        val turns = List(12) { ChatTurnUi.User("recent-$it", "Recent question $it") } +
            ChatTurnUi.Assistant("recent-answer", status = RunStatus.COMPLETED)
        val frames = CopyOnWriteArrayList<String>()
        var attached by mutableStateOf(false)
        val splice = "total=${turns.size} "
        val extended = "total=${turns.size + archived} "
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 260.dp)) {
                        ChatPageHost(id, onSidebarSwitchListDraw = { frames += it() }) { _, ready ->
                            ChatMessageList(turns, ChatScreenActions(), scrollRequest = ChatScrollRequest(1L),
                                indexedHistory = archive.takeIf { attached }, indexedPrefixSize = if (attached) archived else 0,
                                turnExtras = { Box(Modifier.fillMaxWidth().height(90.dp)) }, onPresentationReady = ready)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { frames.any { splice in it } }
        ui.waitForIdle()
        val baseline = frames.last { splice in it }
        val offset = baseline.substringAfter("first=").substringBefore(' ')
        val first = offset.substringBefore(':').toInt()
        val pixelOffset = offset.substringAfter(':')
        val oldRows = baseline.substringAfter("rows=").substringBefore(' ').split(',')
        val movedRows = oldRows.joinToString(",") { row ->
            val originalIndex = row.substringAfter(row[0]).substringBefore(':').toInt()
            "${row[0]}${originalIndex + archived}:${row.substringAfter(':')}"
        }
        mainThread { attached = true }
        ui.waitUntil(5_000) { frames.any { extended in it } }
        ui.waitForIdle()
        frames.filter { extended in it }.forEach { frame ->
            assertTrue("Archive changed the reading anchor: $frame", "first=${first + archived}:$pixelOffset " in frame)
            assertTrue("Archive changed the visible rows: $frame", "rows=$movedRows " in frame)
        }
    }

    private fun mount(parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalMarkdownParser provides parser) {
                        val holder = rememberSaveableStateHolder()
                        val graphics = LocalGraphicsContext.current
                        val scope = rememberCoroutineScope()
                        val visit = owner
                        val live = visit == "stream" || visit == "waiting"
                        val turns = List(8) { ChatTurnUi.Assistant("$visit-history-$it") } +
                            ChatTurnUi.Assistant("$visit-tail", finalText = body,
                                status = if (live) RunStatus.RUNNING else RunStatus.COMPLETED,
                                isStreaming = live && visit != "waiting",
                                workProcess = if (visit == "waiting") WorkProcessUi(listOf(WorkSegmentUi(
                                    reasoning = app.daiyu.android.domain.ReportedReasoning("active-wait", "still thinking", 0L,
                                        activeSinceNanos = System.nanoTime()))), "等待用户", running = true) else null)
                        Box(Modifier.size(320.dp, 240.dp).onGloballyPositioned {
                            viewportTop = it.boundsInRoot().top
                            viewportBottom = viewportTop + it.size.height
                        }.drawWithContent {
                            val probe = visit to probeEpoch
                            // Capture the composed viewport, not a child's display-list recording.
                            val frame = graphics.createGraphicsLayer()
                            val top = viewportTop
                            frame.record(size = IntSize(size.width.roundToInt(), size.height.roundToInt())) {
                                this@drawWithContent.drawContent()
                            }
                            drawLayer(frame)
                            pendingCaptures.incrementAndGet()
                            // Do not read a layer while its owning draw is still recording.
                            scope.launch(Dispatchers.Main) {
                                try {
                                    val pixels = frame.toImageBitmap().toPixelMap()
                                    val x = pixels.width / 2
                                    var recognized = false
                                    probeColors.forEach { (paintOwner, colors) ->
                                        listOf(true to colors.first, false to colors.second).forEach { (tail, color) ->
                                            var bottom = -1
                                            for (y in 0 until pixels.height) {
                                                val pixel = pixels[x, y]
                                                if (abs(pixel.red - color.red) <= 1f / 255f &&
                                                    abs(pixel.green - color.green) <= 1f / 255f &&
                                                    abs(pixel.blue - color.blue) <= 1f / 255f && pixel.alpha == 1f) bottom = y
                                            }
                                            if (bottom >= 0) {
                                                recognized = true
                                                draws += Draw(paintOwner, tail, top + bottom + 1f, visit, probe.second)
                                            }
                                        }
                                    }
                                    if (!recognized) {
                                        if (pixels.buffer.any { it ushr 24 != 0 }) {
                                            draws += Draw("unmarked visible content", false, top + pixels.height, visit, probe.second)
                                        } else {
                                            transparentProbes += probe
                                        }
                                    }
                                    capturedProbes += probe
                                } catch (failure: Throwable) {
                                    captureFailure.compareAndSet(null, failure)
                                } finally {
                                    try {
                                        graphics.releaseGraphicsLayer(frame)
                                    } catch (failure: Throwable) {
                                        captureFailure.compareAndSet(null, failure)
                                    } finally {
                                        pendingCaptures.decrementAndGet()
                                    }
                                }
                            }
                        }) {
                            val messages: @androidx.compose.runtime.Composable ((Boolean) -> Unit) -> Unit = { ready ->
                              holder.SaveableStateProvider(visit) {
                                key(visit) {
                                    ChatMessageList(if (rowsAvailable) turns else emptyList(), ChatScreenActions(
                                        onVisibleCompleted = { reads += it },
                                        onVisibleTextAdvance = { advances += it },
                                    ), scrollRequest = request, turnExtras = { turn ->
                                        val tail = turn.id == "$visit-tail"
                                        val colors = probeColors.getValue(visit)
                                        Box(Modifier.fillMaxWidth().height(if (tail) tailHeight else 40.dp)
                                            .background(if (tail) colors.first else colors.second))
                                    }, onViewportReady = ready, retainUnconfirmedRows = retainFrames)
                                }
                              }
                            }
                            if (retainFrames) ChatViewportFrame(visit, false, Modifier.fillMaxSize(), messages)
                            else messages({})
                        }
                    }
                }
            }
        }
        awaitDraw("first")
        assertOnlyAlignedDraws("first")
    }

    private fun switchTo(id: String, text: String = "") {
        ui.runOnUiThread {
            owner = id
            body = text
            request = ChatScrollRequest((request?.serial ?: 0) + 1)
        }
    }

    private fun requestProbe(): Pair<String, Int> {
        var probe: Pair<String, Int>? = null
        ui.runOnUiThread {
            probeEpoch++
            probe = owner to probeEpoch
        }
        return checkNotNull(probe)
    }

    private fun awaitProbe(probe: Pair<String, Int>) {
        ui.waitUntil(5_000) {
            throwCaptureFailure()
            probe in capturedProbes
        }
        awaitCapturedFrames()
    }

    private fun frames(count: Int = 12) {
        repeat(count) {
            val probe = requestProbe()
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            awaitProbe(probe)
        }
    }

    private fun throwCaptureFailure() {
        captureFailure.get()?.let { throw AssertionError("Viewport frame capture failed", it) }
    }

    private fun awaitCapturedFrames() {
        ui.waitUntil(5_000) {
            throwCaptureFailure()
            pendingCaptures.get() == 0
        }
        throwCaptureFailure()
    }

    private fun awaitDraw(id: String) {
        ui.waitUntil(5_000) {
            throwCaptureFailure()
            if (draws.any { it.frameOwner == id }) true else {
                requestProbe()
                false
            }
        }
        ui.waitForIdle()
        awaitCapturedFrames()
    }

    private fun expectedTailBottom(liveBody: Boolean = false): Float {
        // Only the fixture's streaming-body target uses the active document reserve.
        val clearance = if (liveBody) 28.dp else 8.dp
        return viewportBottom - clearance.value * activity.resources.displayMetrics.density
    }

    private fun assertOnlyAlignedDraws(id: String) {
        awaitCapturedFrames()
        val samples = draws.filter { it.frameOwner == id }
        assertTrue("Expected a real drawn frame for $id", samples.isNotEmpty())
        val bottom = expectedTailBottom(liveBody = id == "stream")
        samples.forEach {
            assertEquals("$id exposed another conversation", id, it.owner)
            assertTrue("$id exposed an earlier history row", it.tail)
            assertEquals("$id exposed a partial initial placement", bottom, it.bottom, 2f)
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testLongTailIsBottomAlignedOnEveryDrawAfterSwitch() {
        mount()
        ui.mainClock.autoAdvance = false
        try {
            switchTo("second")
            frames()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        awaitDraw("second")
        assertOnlyAlignedDraws("second")
    }

    fun testEmptySnapshotKeepsFirstPlacementPendingUntilHistoryArrives() {
        mount()
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread {
                rowsAvailable = false
                owner = "second"
                request = ChatScrollRequest(2)
            }
            frames(4)
            assertTrue(draws.none { it.frameOwner == "second" })
            ui.runOnUiThread { rowsAvailable = true }
            frames()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        awaitDraw("second")
        assertOnlyAlignedDraws("second")
    }

    fun testFirstVisitWithoutScrollRequestDoesNotAnimateColdHistoryIntoPlace() {
        mount()
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread {
                owner = "second"
                request = null
            }
            frames()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        awaitDraw("second")
        assertOnlyAlignedDraws("second")
    }

    fun testColdMarkdownStaysUndrawnAndUnreadUntilItsRealHeightIsReady() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parser: (String) -> List<MarkdownBlock> = {
            if (it.contains("cold heading")) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) { "Markdown parse gate timed out" } }
            MarkdownParser.parse(it)
        }
        try {
            mount(parser)
            ui.mainClock.autoAdvance = false
            switchTo("cold", "# cold heading\n\n" + List(40) { "完整正文第${it}行。\n\n" }.joinToString(""))
            frames()
            ui.waitUntil(5_000) { entered.count == 0L }
            assertTrue(draws.none { it.frameOwner == "cold" })
            assertTrue(reads.flatten().none { it.startsWith("cold-") })
            assertTrue(advances.none { it.startsWith("cold-") })
            ui.onAllNodesWithTag("chat-turn:cold-tail").assertCountEquals(0)
            ui.onAllNodesWithTag("chat-turn:cold-tail", useUnmergedTree = true).assertCountEquals(1)
            release.countDown()
            ui.mainClock.autoAdvance = true
            awaitDraw("cold")
            assertOnlyAlignedDraws("cold")
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
    }

    fun testRevisitDoesNotDrawTheSavedHistoryPositionBeforeTheNewBottomRequest() {
        mount()
        draws.clear()
        ui.onNodeWithTag("chat-messages").performTouchInput { swipeDown() }
        ui.waitForIdle()
        val probe = requestProbe()
        awaitProbe(probe)
        val saved = draws.filter { it.frameOwner == "first" && it.probeEpoch == probe.second }
        assertTrue("Expected a newly captured visible viewport after the history swipe", saved.isNotEmpty())
        // Captured pixels are clipped to the viewport, even when the tail extends below it.
        assertTrue("The history swipe must clip the first conversation tail: $saved",
            saved.any { it.owner == "first" && it.tail && it.bottom >= viewportBottom - 2f })
        switchTo("second")
        awaitDraw("second")
        draws.removeAll { it.owner == "first" }
        ui.mainClock.autoAdvance = false
        try {
            switchTo("first")
            frames()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        awaitDraw("first")
        assertOnlyAlignedDraws("first")
    }

    fun testFastSwitchRejectsTheLateColdLayoutWithoutDrawingIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            mount { text ->
                if (text.contains("blocked switch")) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) { "Markdown parse gate timed out" } }
                MarkdownParser.parse(text)
            }
            ui.mainClock.autoAdvance = false
            switchTo("blocked", "# blocked switch\n\nold target")
            frames()
            ui.waitUntil(5_000) { entered.count == 0L }
            switchTo("latest")
            frames()
            release.countDown()
            frames()
            ui.mainClock.autoAdvance = true
            awaitDraw("latest")
            assertTrue(draws.none { it.frameOwner == "blocked" })
            assertOnlyAlignedDraws("latest")
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
    }

    fun testStreamingTargetCanAppearWithoutWaitingForGenerationToFinish() {
        mount()
        switchTo("stream", "ongoing output")
        awaitDraw("stream")
        assertOnlyAlignedDraws("stream")
        assertTrue(reads.flatten().none { it.startsWith("stream-") })
        mainThread { tailHeight += 80.dp }
        ui.waitForIdle()
        ui.onNodeWithTag("chat-turn:stream-tail").assertExists()
        assertEquals(0, fixture.opens.get())
    }
    fun testRunningNonStreamingReasoningDoesNotKeepTheConversationHidden() {
        mount()
        ui.mainClock.autoAdvance = false
        try {
            switchTo("waiting", "answer waits for reasoning handoff")
            frames(12)
            assertTrue("A running non-streaming workflow must draw without waiting for reasoning to finish",
                draws.any { it.frameOwner == "waiting" })
            assertOnlyAlignedDraws("waiting")
            assertTrue(reads.flatten().none { it.startsWith("waiting-") })
            ui.onNodeWithTag("chat-turn:waiting-tail").assertExists()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testContinuousStreamingUpdatesDoNotKeepTheEntireConversationHidden() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            mount { text ->
                if (text.contains("changing stream")) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "Markdown parse gate timed out" }
                }
                MarkdownParser.parse(text)
            }
            ui.mainClock.autoAdvance = false
            switchTo("stream", "# changing stream")
            frames(4)
            ui.waitUntil(5_000) { entered.count == 0L }
            repeat(6) {
                ui.runOnUiThread { body += "\n\nnew chunk $it" }
                frames(2)
            }
            assertTrue("Live content must appear while parsing and generation are still pending",
                draws.any { it.frameOwner == "stream" })
            assertOnlyAlignedDraws("stream")
            assertTrue(reads.flatten().none { it.startsWith("stream-") })
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
        ui.waitForIdle()
        assertEquals(0, fixture.opens.get())
    }

    fun testTemporaryEmptyRowsCannotEraseAnAlreadyCommittedViewport() {
        retainFrames = true
        mount()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { rowsAvailable = false }
            repeat(3) {
                val probe = requestProbe()
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                awaitProbe(probe)
                val samples = draws.filter { it.frameOwner == probe.first && it.probeEpoch == probe.second }
                assertFalse("An unconfirmed empty snapshot captured a transparent frame: $probe", probe in transparentProbes)
                assertTrue("Unconfirmed empty rows erased the committed frame: $probe; captured=$samples",
                    samples.isNotEmpty() && samples.all { it.owner == "first" && it.tail })
            }
            mainThread { rowsAvailable = true }
            frames(3)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertOnlyAlignedDraws("first")
    }

    fun testColdSwitchRetainsEveryCapturedViewportUntilFormattedTargetCommits() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        retainFrames = true
        try {
            mount { text ->
                if (text.contains("retained cold target")) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Markdown parse gate timed out" }
                }
                MarkdownParser.parse(text)
            }
            ui.mainClock.autoAdvance = false
            mainThread { rowsAvailable = false }
            switchTo("cold", "# retained cold target")
            frames(3)
            mainThread { rowsAvailable = true }
            frames(4)
            ui.waitUntil(5_000) { entered.count == 0L }
            val probes = capturedProbes.filter { it.first == "cold" }
            assertTrue(probes.isNotEmpty())
            probes.forEach { probe ->
                val samples = draws.filter { it.frameOwner == probe.first && it.probeEpoch == probe.second }
                assertFalse("A pending viewport capture was transparent: $probe; captured=$samples", probe in transparentProbes)
                assertTrue("Each pending viewport probe must retain the committed frame: $probe; captured=$samples",
                    samples.isNotEmpty())
                samples.forEach { sample ->
                    assertEquals("A pending frame exposed another owner: $probe", "first", sample.owner)
                    assertTrue("A pending frame exposed earlier history: $probe", sample.tail)
                    assertEquals(expectedTailBottom(), sample.bottom, 2f)
                }
            }
            assertTrue(reads.flatten().none { it.startsWith("cold-") })
            release.countDown()
            ui.mainClock.autoAdvance = true
            ui.waitUntil(5_000) {
                throwCaptureFailure()
                if (draws.any { it.frameOwner == "cold" && it.owner == "cold" && it.tail }) true else {
                    requestProbe()
                    false
                }
            }
            val finalProbe = requestProbe()
            ui.mainClock.advanceTimeByFrame()
            awaitProbe(finalProbe)
            awaitCapturedFrames()
            val committed = draws.filter { it.frameOwner == "cold" && it.probeEpoch == finalProbe.second }
            assertTrue("Target must replace the retained viewport", committed.isNotEmpty())
            val expectedBottom = expectedTailBottom()
            committed.forEach {
                assertEquals("cold", it.owner)
                assertTrue(it.tail)
                assertEquals(expectedBottom, it.bottom, 2f)
            }
            assertTrue(draws.none { it.frameOwner == "cold" && it.owner == "unmarked visible content" })
            assertEquals(0, fixture.opens.get())
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
    }

}
