package app.daiyu.android.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/** Fixed product routes only: never serialize provider IDs, conversation IDs or titles. */
internal object PerformanceRoute {
    private val names = setOf("chat", "chat-sidebar", "settings", "manage", "backup", "subagents",
        "appearance", "haptics", "voice-settings", "browser-settings", "mcp-settings", "gui-settings",
        "compression-settings", "reconnect-settings", "pet-settings", "pet-model-settings", "vision-settings",
        "session-gateway", "balance-settings", "title-model-settings", "platform-settings", "linux-settings",
        "chat-workspace", "terminal", "generation-settings", "skills", "offline-speech", "assistant-edit",
        "conversation-search", "message-search", "history-search", "browser", "child-tasks", "providers",
        "provider-settings", "models", "local-models", "create-provider", "provider-authentication",
        "APP_INFO", "TASK_SURFACE", "ENHANCEMENTS", "SHIZUKU_ACCESS", "OVERLAY", "about", "licenses",
        "privacy", "notifications", "all", "general", "model", "tools", "permissions", "data",
        "oauth-login", "attachment-receive", "usage", "model-settings", "permission-check", "shizuku-settings", "legacy-library", "context-management",
        "extensions", "assistants", "OPENAI", "ANTHROPIC", "GEMINI", "BASIC", "FILES", "WORKSPACE", "ROOTFS", "SHARED")
    fun part(value: Any?): String = when (value) {
        is Enum<*> -> value.name.takeIf { it in names } ?: "detail"
        is String -> when {
            value in names -> value
            value in setOf("LIST", "SYNC", "ACCOUNT", "IMPORT", "CREATE:0", "CREATE:1", "CREATE:2") -> "voice-$value"
            value in setOf("child:ASR", "child:MIMO", "child:DOUBAO_ACCOUNT", "child:DOUBAO_VOICES") -> "voice-$value"
            value in setOf("account:DOUBAO", "account:MIMO", "account:OPENAI", "account:AZURE", "account:ELEVENLABS") -> "voice-$value"
            value.startsWith("provider:") -> "provider-detail"
            value.startsWith("detail:") -> "detail"
            else -> "detail"
        }
        else -> "detail"
    }
}

internal data class PerformanceRouteMark(val timeNs: Long, val page: String)
internal class PerformanceRouteTimeline {
    private val marks = ArrayDeque<PerformanceRouteMark>()
    fun change(timeNs: Long, page: String) {
        if (marks.lastOrNull()?.page == page) return
        marks.addLast(PerformanceRouteMark(timeNs, page))
        while (marks.size > 64) marks.removeFirst()
    }
    fun markAt(timeNs: Long): PerformanceRouteMark? = marks.lastOrNull { it.timeNs <= timeNs }
    fun pageAt(timeNs: Long): String = markAt(timeNs)?.page ?: "transition"
}

internal fun String.isNavigationMotionRoute(): Boolean =
    (contains("/navigation=") && substringAfter("/navigation=").substringBefore('/') in navigationMotionPhases) ||
        (contains("/drawer=") && isSidebarMotion("drawer", substringAfter("/drawer=").substringBefore('/'))) ||
        (contains("/sidebar-list=") && isSidebarMotion("sidebar-list", substringAfter("/sidebar-list=").substringBefore('/')))

private val navigationMotionPhases = setOf("drag", "predictive", "settle", "forward", "return")

/** Worker only. Keep a bounded index of existing looper samples, not dispatch labels or UI data.
 * A late frame can overlap a previous dispatch; the same sequence may appear in two frames. */
internal class ScrollStackSamples {
    private data class Hit(val epoch: Long, val seq: Long, val start: Long, val at: Long, val stage: String,
        val path: String, val textPath: String?, var end: Long = -1L)
    private val recent = ArrayDeque<Hit>()

    // A framework operation alone cannot tell us which subtree was active. Use the
    // closest known caller, never persist arbitrary stack strings in the scroll log.
    private fun caller(symbols: JSONArray, from: Int): String? {
        for (i in from until symbols.length()) {
            val s = symbols.optString(i)
            when {
                ".MessageMarkdownKt#ClearanceText" in s -> return "clearance"
                ".MessageMarkdownKt#" in s || ".MarkdownInkKt#" in s -> return "markdown"
                ".ReportedReasoningCardKt#" in s -> return "reasoning"
                ".WorkProcessCardKt#WorkStepRow" in s || ".WorkProcessCardKt#ToolDetailSection" in s -> return "workflow_step"
                ".WorkflowTimelineLayoutKt#" in s || ".WorkTimelineEntryKt#" in s -> return "workflow_layout"
                ".WorkflowNodeMotionKt#" in s -> return "workflow_motion"
                ".WorkflowNarrationKt#" in s -> return "workflow_narration"
                ".MessageContentKt#" in s -> return "message_content"
                ".ChatMessageListKt#AssistantWorkflow" in s -> return "workflow_host"
                ".WorkProcessCardKt#" in s -> return "workflow"
                ".QuestionCardKt#" in s -> return "question"
                ".DeliveryCardKt#" in s -> return "delivery"
                ".ChatComposerKt#" in s -> return "composer"
                ".ChatMediaPreviewHostKt#" in s -> return "media_host"
                ".ChatPageHostKt#" in s -> return "chat_host"
                ".ChatScreenKt#" in s -> return "chat_screen"
                ".ChatComposerSurfaceKt#" in s -> return "chat_layers"
                ".ChatMenuLayerKt#" in s -> return "chat_menu"
                ".SettingsHomeScreenKt#" in s -> return "settings_home"
                ".ProviderManagementRouteKt#" in s || ".ProviderDirectoryPageKt#" in s -> return "providers"
                ".PageRetainedContentKt#" in s -> return "retained_root"
                ".PageBackGesturesKt#" in s -> return "navigation_host"
                ".ConversationSidePaneScaffoldKt#ConversationTextRow" in s -> return "sidebar_row"
                ".ConversationSidePaneScaffoldKt#" in s -> return "sidebar_panel"
                ".NavigationDrawerKt#" in s -> return "drawer"
                ".ToolRichDetailsUi#equals" in s || ".ToolCategoryDetailsUi#equals" in s ||
                    ".WorkStepUi#equals" in s -> return "tool_compare"
                ".UsageStatsScreenKt#" in s -> return "usage"
                ".MarkdownTypingState#" in s || ".MarkdownTextBoundaries#" in s -> return "markdown_cursor"
                ".IndexedHistoryRowKt#" in s -> return "indexed"
                ".ChatMessageListKt#AssistantTurn" in s -> return "assistant"
                ".ChatMessageListKt#UserTurn" in s -> return "user_row"
                ".ChatMessageListKt#StreamingTailContainer" in s -> return "viewport"
                ".ChatMessageListKt#" in s -> return "chat_list"
                ".LazyList" in s || ".LazyLayout" in s -> return "lazy_list"
            }
        }
        return null
    }

    // Metrics worker only. Classify existing watchdog samples, never keep raw symbols.
    // Preserve the operation AND its enclosing UI owners even under framework frames.
    private fun navigationPath(symbols: JSONArray): String = buildString {
        var previous: String? = null
        var count = 0
        for (i in 0 until symbols.length()) {
            val s = symbols.optString(i)
            val label = when {
                ".HardwareRenderer#nCreateHardwareBitmap" in s -> "bitmap"
                ".HardwareRenderer#nSyncAndDrawFrame" in s -> "render_sync"
                ".BaseRecordingCanvas#nDrawText" in s -> "text_draw"
                ".LayoutNode#detach" in s -> "detach"
                ".LayoutNodeSubcompositionsState#" in s -> "subcompose"
                ".GapComposer#changed" in s -> "changed"
                ".SnapshotStateObserver#" in s -> "observe"
                ".PageBackPreviewLayers" in s -> "preview"
                ".PageBackGestureState#" in s -> "gesture"
                ".PageBackGesturesKt" in s -> "navigation"
                ".PageRetainedContentKt" in s -> "retained"
                ".ToolRichDetailsUi#equals" in s || ".ToolCategoryDetailsUi#equals" in s -> "tool_eq"
                ".WorkProcessUi#equals" in s || ".WorkStepUi#equals" in s -> "work_eq"
                ".ChatTurnUi\$Assistant#equals" in s -> "reply_eq"
                ".ReplyRevisionPolicy#" in s -> "receipt"
                ".ReconnectPartsKt#" in s || ".ReconnectProjection#" in s -> "split"
                ".ReconnectedAssistantTurnKt" in s -> "reconnect"
                ".WorkflowNodeMotions#suppress" in s -> "suppress"
                ".WorkflowNodeMotionKt" in s -> "edges"
                ".AssistantWorkflowContentKt#workflowKey" in s -> "work_key"
                ".AssistantWorkflowContentKt" in s -> "order"
                ".WorkProcessCardKt" in s -> "work_card"
                ".MarkdownRevealKt" in s || ".MarkdownTypingState#" in s -> "cursor"
                ".MessageMarkdownKt" in s -> "markdown"
                ".ChatMessageListKt#AssistantTurnSection" in s -> "section"
                ".ChatMessageListKt#AssistantTurn" in s -> "reply"
                ".ChatMessageListKt#StreamingTailContainer" in s -> "viewport"
                ".ChatMessageListKt" in s -> "row_list"
                ".ChatScreenKt" in s || ".ChatPageHostKt" in s -> "chat"
                ".ChatComposerKt" in s -> "composer"
                ".DeliveryCardKt" in s -> "delivery"
                ".MainActivity#publishChat" in s -> "publish"
                ".MainActivity#onCreate" in s -> "activity"
                ".ProviderDirectoryPageKt" in s || ".ProviderManagementRouteKt" in s -> "providers"
                ".SettingsHomeScreenKt" in s -> "settings"
                ".ConversationSidePaneScaffoldKt" in s -> "sidebar"
                else -> continue
            }
            if (label == previous) continue
            if (count > 0) append('>')
            append(label)
            previous = label
            if (++count == 6) break
        }
    }

    // Preserve a few known operations around a Markdown leaf. A synthetic lambda number
    // is build-dependent: use its named callers, never guess an operation from its ordinal.
    private fun textPath(symbols: JSONArray): String? {
        if ((0 until symbols.length()).none { i ->
                val s = symbols.optString(i)
                ".MessageMarkdownKt#" in s || ".MarkdownInk" in s || ".MarkdownPaintPublication#" in s ||
                    ".StreamingTextClearance#" in s
            }) return null
        return buildString {
            var last: String? = null
            var count = 0
            for (i in 0 until symbols.length()) {
                val s = symbols.optString(i)
                val label = when {
                    ".StreamingTextClearance#availableHeight" in s -> "height"
                    ".StreamingTextClearance#whollyAboveViewport" in s -> "above"
                    ".StreamingTextClearance#prepareLine" in s -> "reserve"
                    ".MarkdownPaintPublication#setPending" in s -> "pending"
                    ".MarkdownInk#acknowledgeDraw" in s || ".MarkdownInk#reportDraw" in s -> "receipt"
                    ".MarkdownInkKt#drawMarkdownInk" in s -> "ink_draw"
                    ".MarkdownInk" in s -> "ink"
                    ".MessageMarkdownKt#canPaintPrefixOf" in s -> "prefix"
                    ".MessageMarkdownKt#ClearanceText\$placed" in s -> "placed"
                    ".MessageMarkdownKt#ClearanceText\$published" in s -> "published"
                    ".MessageMarkdownKt#ClearanceText\$" in s -> "leaf_cb"
                    s.endsWith(".MessageMarkdownKt#ClearanceText") -> "leaf"
                    ".MessageMarkdownKt#MarkdownTable" in s -> "table"
                    ".MessageMarkdownKt#MarkdownListItem" in s -> "item"
                    ".MessageMarkdownKt#MarkdownInline" in s -> "inline"
                    ".MessageMarkdownKt#MarkdownBlock" in s -> "block"
                    ".SnapshotStateObserver#" in s -> "observe"
                    ".DerivedSnapshotState#" in s -> "derived"
                    ".SnapshotFlowKt" in s -> "flow"
                    ".GapComposer#" in s -> "compose"
                    ".MultiParagraph" in s || ".AndroidParagraph" in s -> "paragraph"
                    ".BaseRecordingCanvas#nDrawText" in s -> "glyph"
                    "#onGloballyPositioned" in s -> "global"
                    "#onPlaced" in s -> "place"
                    "#draw" in s && s.startsWith("androidx.compose.") -> "draw"
                    else -> continue
                }
                if (label == last) continue
                if (count > 0) append('>')
                append(label)
                last = label
                if (++count == 5) break
            }
        }.takeIf { it.isNotEmpty() }
    }

    // FrameMetrics intervals are half-open. Earlier/later work can overlap a missed
    // deadline; incomplete or inconsistent stages must never look like a draw hit.
    private fun phase(offset: Long, total: Long, stages: LongArray): String {
        if (stages.size < 5) return "unknown"
        var end = 0L
        var phase = "after"
        for (i in 0..4) {
            val duration = stages[i]
            if (duration < 0 || duration > total - end) return "unknown"
            if (offset >= end && offset - end < duration) phase = when (i) {
                0 -> "before"
                1 -> "input"
                2 -> "anim"
                3 -> "layout"
                else -> "draw"
            }
            end += duration
        }
        return phase
    }

    @Synchronized fun observe(epoch: Long, row: JSONObject) {
        // The periodic scroll probe runs even when no dispatch is long enough for the watchdog.
        // Reserve seq=-1 for it: start/at then bound the sample, not a Looper dispatch.
        val probe = when (row.optString("kind")) {
            "main_slow_message" -> {
                val seq = row.optLong("seq", -1)
                val start = row.optLong("start_ns", -1)
                val end = row.optLong("end_ns", -1)
                if (seq >= 0 && start >= 0 && end >= start) for (hit in recent) {
                    if (hit.epoch == epoch && hit.seq == seq && hit.start == start && hit.at <= end) hit.end = end
                }
                return
            }
            "main_slow_stack" -> false
            "chat_scroll_stack" -> true
            else -> return
        }
        val symbols = row.optJSONArray("symbols") ?: return
        val at = row.optLong(if (probe) "end_ns" else "at_ns", -1)
        val start = row.optLong("start_ns", -1)
        if (start < 0 || at < start) return
        var stage = "other"
        for (i in 0 until symbols.length()) {
            val symbol = symbols.optString(i)
            stage = when {
                ".HardwareRenderer#nCreateHardwareBitmap" in symbol -> "hardware_bitmap"
                ".RetainedPageLifecycle#" in symbol -> "retained_lifecycle"
                ".SQLiteRuntimeStore#releaseRunBindings" in symbol -> "binding_release"
                ".ChatController#cleanupRun" in symbol -> "run_cleanup"
                ".SQLiteRuntimeStore#" in symbol || ".SQLiteConnection#" in symbol -> "runtime_store"
                ".BinderProxy#transact" in symbol -> "binder"
                ".ChatGeometryTrace#" in symbol -> "geometry"
                ".StreamingWordWrap#" in symbol -> "wrap"
                ".MessageMarkdownKt#ClearanceText" in symbol -> "clearance"
                ".MessageMarkdownKt#" in symbol -> "markdown"
                ".MultiParagraph" in symbol || ".AndroidParagraph" in symbol -> "native_text"
                ".LazyList" in symbol || ".LazyLayout" in symbol -> "lazy_layout"
                ".LayoutNodeSubcompositionsState#" in symbol -> "subcompose"
                ".SnapshotStateObserver#" in symbol -> "snapshot"
                ".MeasurePassDelegate#" in symbol -> "layout"
                ".Recomposer#" in symbol || ".GapComposer#" in symbol -> "compose"
                ".ChatMessageListKt#" in symbol -> caller(symbols, i) ?: "chat_list"
                ".SelectionRegistrarImpl#" in symbol || ".SelectionController#" in symbol -> "selection"
                ".SlotWriter#remove" in symbol -> "slot_remove"
                ".CancellableContinuationImpl#cancel" in symbol -> "effect_cancel"
                ".Choreographer#" in symbol -> "frame"
                else -> continue
            }
            if (stage == "compose" || stage == "snapshot" || stage == "subcompose" || stage == "layout") {
                caller(symbols, i + 1)?.let { stage = "${stage}:$it" }
            }
            break
        }
        if (stage == "other") caller(symbols, 0)?.let { stage = it }
        if (recent.size == 128) recent.removeFirst()
        recent.addLast(Hit(epoch, if (probe) -1L else row.optLong("seq"), start, at, stage,
            if (probe) "" else navigationPath(symbols), textPath(symbols)))
    }

    // One record per observed sample, even if two adjacent slow frames overlap it.
    // Relative to batch start, not frame start. Unknown completion stays -1.
    @Synchronized fun navigationPaths(epoch: Long, base: Long, windows: List<PerformanceFrame>): JSONArray? {
        var rows: JSONArray? = null
        for (hit in recent) {
            if (hit.epoch != epoch || hit.seq < 0 || windows.none {
                    hit.at >= it.vsyncNs && hit.at - it.vsyncNs < it.totalNs
                }) continue
            val result = rows ?: JSONArray().also { rows = it }
            result.put(JSONArray().put(hit.seq).put(hit.start - base).put(hit.at - base)
                .put(if (hit.end < 0) -1L else hit.end - hit.start).put(hit.stage).put(hit.path))
            if (result.length() == 32) break
        }
        return rows
    }

    @Synchronized fun overlaps(epoch: Long, from: Long, until: Long,
        stages: LongArray? = null, textHits: JSONArray? = null): JSONArray? {
        var rows: JSONArray? = null
        for (hit in recent) if (hit.epoch == epoch && hit.at >= from && hit.at < until) {
            val result = rows ?: JSONArray().also { rows = it }
            if (hit.textPath != null && stages != null && textHits != null) {
                textHits.put(JSONArray().put(result.length()).put(phase(hit.at - from, until - from, stages)).put(hit.textPath))
            }
            result.put(JSONArray().put(hit.seq).put(hit.start - from).put(hit.at - from).put(hit.stage))
            if (result.length() == 12) break
        }
        return rows
    }
}

internal data class PerformanceFrame(
    val vsyncNs: Long, val totalNs: Long, val budgetNs: Long, val refreshHz: Double,
    val stagesNs: LongArray, val callbackDrops: Int, val firstDraw: Boolean,
) {
    var scrollText: ScrollTextTiming.FrameSample? = null
    var scrollStacks: JSONArray? = null
    var scrollTextHits: JSONArray? = null
    var memoryEvidence: JSONObject? = null

    fun captureScrollWork(epoch: Long, page: String, timing: ScrollTextTiming, stacks: ScrollStackSamples) {
        if ("chat-scroll=" !in page) return
        val stalled = totalNs >= CHAT_SCROLL_STALL_US * 1_000
        if (!stalled && (budgetNs <= 0 || totalNs <= budgetNs)) return
        // A high-refresh drag can repeatedly miss its deadline without ever reaching 30 ms.
        val detailed = stalled || (!firstDraw && ("/chat-reply=presentation-pending/" in page ||
            "/chat-reply=receiving/" in page || "/chat-reply=running/" in page))
        scrollText = timing.sample(vsyncNs, vsyncNs + totalNs, countMeasureInputs = detailed,
            uiStagesNs = if (detailed) stagesNs else null)
        if (detailed) {
            val hits = JSONArray()
            scrollStacks = stacks.overlaps(epoch, vsyncNs, vsyncNs + totalNs, stagesNs, hits)
            scrollTextHits = hits.takeIf { it.length() > 0 }
        }
    }

    var navigationMarkNs = -1L
    var navigationVsyncNs = -1L
    var navigationStartDelayUs = -1L
    var navigationVsyncGapUs = -1L
}

/** Worker-confined one-second windows, split on page, refresh-rate and capture epoch changes. */
internal class PerformanceFrameBatch(
    private val emit: (Long, JSONObject) -> Unit,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val navigationSamples: ScrollStackSamples? = null,
    private val navigationWork: NavigationWork? = null,
) {
    // The route mark can be published after the costly handoff frame's intended vsync.
    // Keep only nearby misses, separate from the motion's counts and pacing series.
    private val lead = ArrayDeque<PerformanceFrame>(6)
    private val frames = ArrayList<PerformanceFrame>(144)
    private var page = "startup"
    private var epoch = -1L
    private var startedNs = 0L
    private var startedWallMs = 0L
    // Survive periodic flushes, but never bridge a different route, capture epoch or refresh rate.
    private var previousNavigationMarkNs = -1L
    private var previousNavigationVsyncNs = -1L
    private var previousNavigationRefreshHz = 0.0
    fun add(captureEpoch: Long, route: String, frame: PerformanceFrame) {
        val previousRoute = page
        val previousEpoch = epoch
        if (frames.isNotEmpty() && (captureEpoch != epoch || page != route ||
                frame.refreshHz != frames.first().refreshHz || frame.vsyncNs - startedNs >= 1_000_000_000L ||
                frames.size >= 240)) flush("boundary")
        if (captureEpoch != previousEpoch) lead.clear()
        if (frames.isEmpty()) {
            epoch = captureEpoch; page = route; startedNs = frame.vsyncNs; startedWallMs = wallClock()
        }
        if (frame.navigationVsyncNs > 0 && previousNavigationVsyncNs > 0 &&
            frame.navigationMarkNs == previousNavigationMarkNs && route == previousRoute &&
            captureEpoch == previousEpoch && frame.refreshHz == previousNavigationRefreshHz &&
            frame.callbackDrops == 0 && frame.navigationVsyncNs > previousNavigationVsyncNs)
            frame.navigationVsyncGapUs = (frame.navigationVsyncNs - previousNavigationVsyncNs) / 1_000
        previousNavigationMarkNs = frame.navigationMarkNs
        previousNavigationVsyncNs = frame.navigationVsyncNs
        previousNavigationRefreshHz = frame.refreshHz
        frames.add(frame)
    }
    fun flush(reason: String) {
        if (frames.isEmpty()) return
        val durations = frames.map { it.totalNs }.sorted()
        fun percentile(p: Double) = durations[(ceil(p * durations.size).toInt() - 1).coerceAtLeast(0)] / 1_000.0
        fun rawFrame(f: PerformanceFrame) = JSONArray().put((f.vsyncNs - startedNs) / 1_000L).put(f.totalNs / 1_000L)
            .put(if (f.budgetNs > 0) f.budgetNs / 1_000L else -1L).also { row ->
                f.stagesNs.forEach { row.put(if (it >= 0) it / 1_000L else -1L) }
            }.put(f.callbackDrops).put(if (f.firstDraw) 1 else 0)
        val raw = JSONArray()
        frames.forEach { raw.put(rawFrame(it)) }
        val paced = frames.filterNot { it.firstDraw }
        val judged = paced.filter { it.budgetNs > 0 }
        val overBudget = judged.count { it.totalNs > it.budgetNs }
        val spanNs = frames.last().vsyncNs - startedNs
        val summary = JSONObject().put("page", page).put("time_ms", startedWallMs)
            .put("start_vsync_ns", startedNs).put("span_ms", spanNs / 1_000_000.0)
            .put("refresh_hz", frames.first().refreshHz).put("frame_count", frames.size)
            .put("callback_fps", if (spanNs > 0 && frames.size > 1) (frames.size - 1) * 1e9 / spanNs else JSONObject.NULL)
            .put("avg_total_us", durations.average() / 1_000.0).put("p50_us", percentile(.5))
            .put("p90_us", percentile(.9)).put("p95_us", percentile(.95)).put("p99_us", percentile(.99))
            .put("max_us", durations.last() / 1_000.0).put("judged_frames", judged.size)
            .put("over_budget_frames", overBudget).put("over_budget_ratio", if (judged.isNotEmpty()) overBudget.toDouble() / judged.size else JSONObject.NULL)
            .put("over_50ms", frames.count { it.totalNs > 50_000_000L })
            .put("over_100ms", frames.count { it.totalNs > 100_000_000L })
            .put("over_700ms", frames.count { it.totalNs > 700_000_000L })
            .put("callback_drops", frames.sumOf { it.callbackDrops.toLong() })
            .put("first_draw_frames", frames.count { it.firstDraw }).put("end_reason", reason)
            .put("frames", raw)
        if (page.isNavigationMotionRoute()) {
            navigationWork?.append(summary, epoch, startedNs, frames.maxOf { it.vsyncNs + it.totalNs })
            val pacing = JSONArray()
            frames.forEachIndexed { index, f ->
                pacing.put(JSONArray().put(index).put(f.navigationStartDelayUs).put(f.navigationVsyncGapUs))
            }
            summary.put("navigation_vsync_us_frame_start_delay_gap", pacing)
            if (navigationSamples != null) {
                val prior = JSONArray()
                val hits = JSONArray()
                val windows = ArrayList<PerformanceFrame>(12)
                fun sample(f: PerformanceFrame) {
                    if (hits.length() >= 12) return
                    val stack = navigationSamples.overlaps(epoch, f.vsyncNs, f.vsyncNs + f.totalNs) ?: return
                    hits.put(JSONArray().put((f.vsyncNs - startedNs) / 1_000L).put(stack))
                }
                for (f in lead) if (startedNs - f.vsyncNs in 1L..120_000_000L) {
                    windows.add(f)
                    prior.put(rawFrame(f))
                    sample(f)
                }
                lead.clear()
                for (f in judged) {
                    if (f.totalNs > f.budgetNs) sample(f)
                    // A delayed deadline can hide a long draw without a recorded miss.
                    if (windows.size < 12 && (f.totalNs > f.budgetNs || f.totalNs >= 30_000_000L)) windows.add(f)
                }
                if (windows.isNotEmpty()) navigationSamples.navigationPaths(epoch, startedNs, windows)?.let {
                    summary.put("navigation_paths", it)
                }
                if (prior.length() > 0) summary.put("navigation_lead_frames", prior)
                if (hits.length() > 0) summary.put("navigation_slow_samples", hits)
            }
        } else if (navigationSamples != null) {
            for (f in judged) if (f.totalNs > f.budgetNs) {
                if (lead.size == 6) lead.removeFirst()
                lead.addLast(f)
            }
        }
        if (frames.any { it.scrollText != null }) {
            val costs = JSONArray()
            val longest = JSONArray()
            val inputs = JSONArray()
            val counts = JSONArray()
            val measureNs = JSONArray()
            val uiMeasures = JSONArray()
            val indexedUiFirst = JSONArray()
            val drawStats = JSONArray()
            val cardDrawStats = JSONArray()
            val rowPhases = JSONArray()
            val uiRowPhases = JSONArray()
            val uiComposition = JSONArray()
            val firstGroups = JSONArray()
            val stacks = JSONArray()
            val textHits = JSONArray()
            frames.forEachIndexed { index, f -> f.scrollText?.let { sample ->
                f.scrollStacks?.let { stacks.put(JSONArray().put(index).put(it)) }
                f.scrollTextHits?.let { textHits.put(JSONArray().put(index).put(it)) }
                sample.drawStats?.let { values -> drawStats.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } }) }
                sample.cardDrawStats?.let { values ->
                    cardDrawStats.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.uiComposition?.let { values ->
                    uiComposition.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.uiRowPhaseStats?.let { values ->
                    uiRowPhases.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.rowPhaseStats?.let { values ->
                    rowPhases.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.firstGroup?.let { group ->
                    firstGroups.put(JSONArray().put(index).put(group.kind.label)
                        .put(group.rowOffsetNs ?: JSONObject.NULL).put(group.bodyOffsetNs ?: JSONObject.NULL)
                        .put(group.inkFirst).put(group.clearanceFirst).put(group.changed).put(group.same))
                }
                sample.indexedUiFirst?.let { values ->
                    indexedUiFirst.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.uiMeasures?.let { values -> uiMeasures.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } }) }
                sample.measureNsByInput?.let { values ->
                    if (values.any { it != 0L }) measureNs.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } })
                }
                sample.measureCounts?.let { values -> counts.put(JSONArray().put(index).also { row -> values.forEach { row.put(it) } }) }
                costs.put(JSONArray().put(index).also { row -> sample.totals.forEach { row.put(it) } })
                sample.longestMeasure?.let { m ->
                    longest.put(JSONArray().put(index).put(m.path.label).put(m.startOffsetNs).put(m.wallNs).put(m.cpuNs))
                    m.inputChange?.let { change ->
                        inputs.put(JSONArray().put(index).put(change.label).put(m.textLength).put(m.maxWidthPx))
                    }
                }
            } }
            if (stacks.length() > 0) summary.put("scroll_stack_frame_seq_dispatch_offset_ns_sample_offset_ns_stage", stacks)
            if (textHits.length() > 0) summary.put("scroll_text_samples", textHits)
            if (drawStats.length() > 0) summary.put(
                "scroll_draw_frame_calls_ns_complete_partial_workflow_geometry_lost", drawStats)
            // Inclusive draw callbacks, not GPU time. Do not add nested ink/geometry timings.
            if (cardDrawStats.length() > 0) summary.put(
                "scroll_card_draw_frame_inside_calls_ns_outside_calls_ns_lost", cardDrawStats)
            // Inclusive callback intervals. Workflow composition can nest inside either row.
            if (uiComposition.length() > 0) summary.put(
                "scroll_ui_compose_frame_indexed_turns_calls_ns_card_header_calls_ns_lost", uiComposition)
            if (uiRowPhases.length() > 0) summary.put("scroll_ui_rows", uiRowPhases)
            if (rowPhases.length() > 0) summary.put(
                "scroll_row_frame_calls_ns_plain_compose_reconnect_compose_measure_place_workflow_compose_lost", rowPhases)
            if (firstGroups.length() > 0) summary.put(
                "scroll_largest_first_group_frame_role_row_body_offset_ns_ink_first_clearance_first_changed_same", firstGroups)
            if (indexedUiFirst.length() > 0) summary.put(
                "scroll_indexed_ui_first_frame_mounts_calls_peak_bundle_hit_miss_no_lookup_partial", indexedUiFirst)
            if (uiMeasures.length() > 0) summary.put(
                "scroll_measure_starts_frame_before_input_ui_first_changed_same_after_draw", uiMeasures)
            if (measureNs.length() > 0) summary.put("scroll_measure_ns_frame_first_changed_same", measureNs)
            if (counts.length() > 0) summary.put("scroll_measure_frame_first_changed_same", counts)
            if (inputs.length() > 0) summary.put("scroll_text_longest_measure_frame_input_change_chars_max_width_px", inputs)
            if (longest.length() > 0) summary.put("scroll_text_longest_measure_frame_path_start_offset_ns_wall_ns_cpu_ns", longest)
            summary.put("scroll_text_ns_frame_prepare_candidate_nextline_measure_wordwrap_partial", costs)
        }
        if (frames.any { it.memoryEvidence != null }) {
            val samples = JSONArray()
            frames.forEachIndexed { index, frame -> frame.memoryEvidence?.let { samples.put(JSONArray().put(index).put(it)) } }
            summary.put("memory_samples_by_frame", samples)
        }
        emit(epoch, summary)
        frames.clear()
    }
}

private val HTML_EDGE_PHASES = setOf("edge_draw", "sheet_edge")

/** Independent bounded JSONL; no per-frame disk IO and no writes on the UI/callback thread. */
internal class FramePerformanceLog(private val directory: File, private val maxFileBytes: Long = 2L * 1024 * 1024,
    private val openBatch: (File) -> java.io.FileOutputStream = { java.io.FileOutputStream(it, true) },
    private val appendBytes: (File, ByteArray) -> Unit = { target, bytes -> target.appendBytes(bytes) },
) {
    private val lock = Any()
    private val fileLock = Any()
    private val motionFileBytes = minOf(maxFileBytes, 512L * 1024)
    private val accessibilityFileBytes = minOf(maxFileBytes, 128L * 1024)
    private val selectionFileBytes = minOf(maxFileBytes, 32L * 1024)
    private val draftDeleteFileBytes = minOf(maxFileBytes, 64L * 1024)
    private val sidebarInputFileBytes = minOf(maxFileBytes, 32L * 1024)
    private val sidebarSwitchFileBytes = minOf(maxFileBytes, 128L * 1024)
    private val tailShiftFileBytes = minOf(maxFileBytes, 64L * 1024)
    private var previousTailDraw: JSONObject? = null
    private var previousTailEpoch = -1L
    private val compressionBoundaryBytes = minOf(maxFileBytes, 96L * 1024)
    private val chatTailFollowFileBytes = minOf(maxFileBytes, 64L * 1024)
    private val topEdgeFileBytes = minOf(maxFileBytes, 128L * 1024)
    private val sendScrollFileBytes = minOf(maxFileBytes, 128L * 1024)
    private val replyProgressFileBytes = minOf(maxFileBytes, 128L * 1024)
    private val replyReturnFileBytes = minOf(maxFileBytes, 128L * 1024)
    private var returnEpoch = -1L
    private val returnInk = HashMap<Long, Int>()
    private var returnInkBudget = 0
    private val deliveryHtmlFileBytes = minOf(maxFileBytes, 32L * 1024)
    @Volatile private var enabled = false
    @Volatile private var epoch = 0L
    private var executor: ThreadPoolExecutor? = null
    private val queueDrops = AtomicLong()
    private val writeFailures = AtomicLong()
    private val captureFailures = AtomicLong()
    fun reportCaptureFailure() { if (enabled) captureFailures.incrementAndGet() }
    @Volatile var flushCapture: (() -> Unit)? = null
    private val captureHooks = LinkedHashMap<Any, () -> Unit>()
    fun registerCapture(owner: Any, flush: () -> Unit) = synchronized(lock) { captureHooks[owner] = flush }
    fun unregisterCapture(owner: Any) = synchronized(lock) { captureHooks.remove(owner); Unit }
    private fun captures(): List<() -> Unit> = synchronized(lock) { listOfNotNull(flushCapture) + captureHooks.values.toList() }
    fun setEnabled(value: Boolean) {
        if (!value && enabled) {
            captures().forEach { flush -> try { flush() } catch (_: Exception) { writeFailures.incrementAndGet() } }
        }
        synchronized(lock) {
            if (!enabled && value) epoch++
            enabled = value
        }
    }
    fun captureEpoch(): Long? = epoch.takeIf { enabled }
    fun append(expectedEpoch: Long, row: JSONObject) = appendRows(expectedEpoch, listOf(row))

    /** Snapshot the list before handoff. Published JSON rows remain caller-frozen. */
    fun appendRows(expectedEpoch: Long, rows: List<JSONObject>) {
        if (rows.isEmpty()) return
        synchronized(lock) {
            if (!enabled || expectedEpoch != epoch) return
            val worker = executor ?: ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(8),
                { work -> Thread(work, "daiyu-frame-log").apply { isDaemon = true } }).also {
                it.allowCoreThreadTimeOut(true); executor = it
            }
            val owned = rows.toTypedArray()
            try {
                worker.execute {
                    synchronized(fileLock) write@{
                        if (expectedEpoch != epoch) return@write
                        val batch = if (owned.size > 1) PrimaryBatch() else null
                        try {
                            owned.forEach { row ->
                                try {
                                    val bytes = (row.toString() + "\n").toByteArray(Charsets.UTF_8)
                                    if (row.optString("kind") == "html_open_work") {
                                        writeRow(bytes, "delivery-html-work", deliveryHtmlFileBytes)
                                        return@forEach
                                    }
                                    try {
                                        if (batch == null) writeRow(bytes, "frames", maxFileBytes)
                                        else batch.append(bytes)
                                    } catch (_: Exception) { writeFailures.incrementAndGet() }
                                    // Keep terminal ownership changes with the sparse motion evidence. Streaming
                                    // acquire/release pairs can occur on every chunk and would evict the incident.
                                    if (row.optString("kind") == "chat_geometry" && (row.optString("event") in workflowMotionEvents ||
                                        row.optString("event") == "background_reply_handoff" && !row.optBoolean("running")))
                                        writeRow(bytes, "workflow-motion", motionFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "chat_text_selection_press")
                                        writeRow(bytes, "chat-text-selection", selectionFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == SIDEBAR_INPUT_EVENT)
                                        writeRow(bytes, "sidebar-input", sidebarInputFileBytes)
                                    if (row.optString("kind") == "chat_geometry" &&
                                        (row.optString("event") == "sidebar_history_splice" ||
                                            row.optString("event") == "sidebar_switch_read" || row.optString("event") == "sidebar_switch_first_draw" ||
                                            row.optString("event") == "sidebar_switch_draw" || row.optString("event") == "sidebar_switch_history"))
                                        writeRow(bytes, "sidebar-switch", sidebarSwitchFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "sidebar_history_work")
                                        writeRow(bytes, "sidebar-history-work", sidebarSwitchFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "chat_draft_delete")
                                        writeRow(bytes, "draft-delete", draftDeleteFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "chat_list_draw")
                                        retainTailShift(expectedEpoch, row)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "compression_boundary")
                                        writeRow(bytes, "compression-boundary", compressionBoundaryBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") in chatTailFollowEvents)
                                        writeRow(bytes, "chat-tail-follow", chatTailFollowFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "chat_send_scroll")
                                        writeRow(bytes, "chat-send-scroll", sendScrollFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "chat_top_edge")
                                        writeRow(bytes, "chat-top-edge", topEdgeFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") in replyProgressEvents)
                                        writeRow(bytes, "reply-progress", replyProgressFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && retainReturn(expectedEpoch, row))
                                        writeRow(bytes, "reply-return", replyReturnFileBytes)
                                    if (row.optString("kind") == "chat_geometry" && row.optString("event") == "delivery_html_preview") {
                                        // Rapid gestures must never rotate out first-open timing.
                                        val edge = row.optString("phase") in HTML_EDGE_PHASES
                                        if (edge) writeRow(bytes, "delivery-html-edge", deliveryHtmlFileBytes)
                                        else writeRow(bytes, "delivery-html-preview", deliveryHtmlFileBytes)
                                    }
                                    if (row.optString("window") == "main" && row.optString("page").contains("/chat-scroll=") &&
                                        (row.optLong("max_us") >= CHAT_SCROLL_STALL_US || row.optInt("over_budget_frames") > 0) &&
                                        row.has("frames"))
                                        writeRow(bytes, "chat-scroll-stalls", motionFileBytes)
                                    if (row.has("navigation_vsync_us_frame_start_delay_gap") && row.optString("window") == "main")
                                        writeRow(bytes, "navigation-frames", motionFileBytes)
                                    if (row.has("accessibility_evidence")) AccessibilityJankEvidence.retainedRow(row)?.let { evidence ->
                                        writeRow((evidence.toString() + "\n").toByteArray(Charsets.UTF_8),
                                            "accessibility-activity", accessibilityFileBytes)
                                    }
                                } catch (_: Exception) { writeFailures.incrementAndGet() }
                            }
                        } finally {
                            try { batch?.close() } catch (_: Exception) { writeFailures.incrementAndGet() }
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { queueDrops.incrementAndGet() }
        }
    }
    // Worker only. Timer probes, historical mounts and per-frame geometry must not
    // rotate away the return boundary. Retain only first samples and regressions
    // per numeric draw source; a regression alone is not proof of a replay.
    private fun retainReturn(capture: Long, row: JSONObject): Boolean {
        val event = row.optString("event")
        val entered = event == "workflow_reopen_snapshot" ||
            event == "reply_presentation_state" && row.optBoolean("active") && row.optString("status") == "RUNNING"
        if (returnEpoch != capture || entered) {
            returnEpoch = capture
            returnInk.clear()
            returnInkBudget = if (entered) 32 else 0
        }
        return when (event) {
            "reply_activity_return", "reply_presentation_state", "workflow_reopen_snapshot",
            "workflow_reopen_section", "resume_follow_end", "workflow_node_animation_start" -> true
            "workflow_progress_frontier" -> row.optBoolean("active") && row.optBoolean("running")
            "disclosure_finish" -> row.optString("phase") == "tail_edge"
            "reply_text_draw" -> {
                if (returnInkBudget <= 0 || row.isNull("draw_source") || row.isNull("visible_chars")) return false
                val visible = row.getInt("visible_chars")
                val previous = returnInk.put(row.getLong("draw_source"), visible)
                if (previous != null && visible >= previous) return false
                returnInkBudget--
                true
            }
            else -> false
        }
    }

    // Worker only, under fileLock. Never join separate pages, gestures, or capture sessions.
    // Keep the pair together even when ordinary draw/scroll logs rotate before a report arrives.
    private fun retainTailShift(capture: Long, row: JSONObject) {
        val before = previousTailDraw
        previousTailDraw = row.takeIf { it.has("settled_owner") && it.has("tail_offset_px") }
        val sameCapture = previousTailEpoch == capture
        previousTailEpoch = capture
        if (previousTailDraw == null) return
        val prior = before?.takeIf { sameCapture && it.optLong("settled_owner") == row.optLong("settled_owner") &&
            it.optInt("touch_epoch") == row.optInt("touch_epoch") }
        fun changed(field: String) = prior != null && prior.has(field) && row.has(field) &&
            kotlin.math.abs(row.optDouble(field) - prior.optDouble(field)) > 1.0
        if (!changed("tail_offset_px") && !changed("paint_origin_px") && !changed("tail_overflow_px") &&
            !(prior == null && row.optInt("tail_overflow_px") > 1)) return
        fun numericDraw(draw: JSONObject) = JSONObject().apply {
            draw.keys().forEach { key ->
                val value = draw.opt(key)
                if (value is Number || value is Boolean) put(key, value)
            }
        }
        val pair = JSONObject().put("after", numericDraw(row))
        if (prior != null) pair.put("before", numericDraw(prior))
        writeRow((pair.toString() + "\n").toByteArray(Charsets.UTF_8), "chat-tail-shift", tailShiftFileBytes)
    }

    // One handle per existing worker batch, never shared with another epoch, export or clear.
    // Each JSONL record is still written immediately with its own rollback boundary.
    private inner class PrimaryBatch {
        private val current = File(directory, "frames-0.jsonl")
        private var stream: java.io.FileOutputStream? = null
        private var length = 0L
        private var incomplete = false

        fun close() {
            val open = stream
            stream = null
            open?.close()
        }

        fun append(bytes: ByteArray) {
            require(bytes.size <= maxFileBytes)
            if (stream == null) {
                check(directory.isDirectory || directory.mkdirs())
                length = current.length()
                incomplete = incompleteTail(current, length)
            }
            if (length + bytes.size + (if (incomplete) 1 else 0) > maxFileBytes) {
                close()
                rotate("frames")
                length = 0L
                incomplete = false
            }
            val output = stream ?: openBatch(current).also { stream = it }
            try {
                if (incomplete) output.write(10)
                output.write(bytes)
                length += bytes.size + (if (incomplete) 1 else 0)
                incomplete = false
            } catch (failure: Exception) {
                try { close() } catch (_: Exception) { }
                rollback(current, length)
                throw failure
            }
        }
    }

    private fun incompleteTail(current: File, size: Long) = size > 0 && java.io.RandomAccessFile(current, "r").use {
        it.seek(size - 1); it.read() != 10
    }
    private fun rotate(prefix: String) {
        val oldest = File(directory, "$prefix-2.jsonl")
        check(!oldest.exists() || oldest.delete())
        for (index in 1 downTo 0) {
            val source = File(directory, "$prefix-$index.jsonl")
            check(!source.exists() || source.renameTo(File(directory, "$prefix-${index + 1}.jsonl")))
        }
    }
    private fun rollback(current: File, originalLength: Long) {
        try { java.io.RandomAccessFile(current, "rw").use { it.setLength(originalLength) } }
        catch (_: Exception) { /* Export also tolerates a process-interrupted final row. */ }
    }
    private fun writeRow(bytes: ByteArray, prefix: String, fileBytes: Long) {
        require(bytes.size <= fileBytes)
        check(directory.isDirectory || directory.mkdirs())
        val current = File(directory, "$prefix-0.jsonl")
        var originalLength = current.length()
        val incomplete = incompleteTail(current, originalLength)
        if (originalLength + bytes.size + (if (incomplete) 1 else 0) > fileBytes) {
            rotate(prefix)
            originalLength = 0L
        }
        try { appendBytes(current, if (incomplete && originalLength > 0) byteArrayOf(10) + bytes else bytes) }
        catch (failure: Exception) {
            rollback(current, originalLength)
            throw failure
        }
    }
    fun clear() = synchronized(fileLock) {
        synchronized(lock) { epoch++ } // Queued writes and in-progress callback windows belong to the old capture epoch.
        previousTailDraw = null
        returnInk.clear()
        returnInkBudget = 0
        for (prefix in listOf("chat-tail-shift", "frames", "workflow-motion", "chat-scroll-stalls", "navigation-frames", "chat-text-selection", "accessibility-activity", "sidebar-input", "sidebar-switch", "sidebar-history-work", "draft-delete", "chat-tail-follow", "chat-send-scroll", "chat-top-edge", "reply-progress", "reply-return", "compression-boundary", "delivery-html-preview", "delivery-html-edge", "delivery-html-work")) for (index in 0..2)
            File(directory, "$prefix-$index.jsonl").let { check(!it.exists() || it.delete()) }
        queueDrops.set(0); writeFailures.set(0); captureFailures.set(0)
    }
    fun export(): JSONObject {
        captures().forEach { it() }
        val worker = synchronized(lock) { executor }
        if (worker != null) {
            // Do not hold the file lock while waiting for the queued writes to drain.
            val barrier = java.util.concurrent.FutureTask { Unit }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                try { worker.execute(barrier); break }
                catch (_: java.util.concurrent.RejectedExecutionException) {
                    check(System.nanoTime() < deadline) { "frame_log_busy" }; Thread.sleep(5)
                }
            }
            barrier.get(5, TimeUnit.SECONDS)
        }
        return synchronized(fileLock) {
            var corruptRows = 0L
            fun exportRows(prefix: String, fileBytes: Long): JSONArray {
                val result = JSONArray()
                for (index in 2 downTo 0) {
                    val source = File(directory, "$prefix-$index.jsonl")
                    if (source.exists()) {
                        require(source.length() <= fileBytes)
                        source.useLines { lines -> lines.forEach { line ->
                            if (line.isNotBlank()) try { result.put(JSONObject(line)) }
                            catch (_: Exception) { corruptRows++ }
                        } }
                    }
                }
                return result
            }
            val windows = exportRows("frames", maxFileBytes)
            val workflowMotion = exportRows("workflow-motion", motionFileBytes)
            val scrollStalls = exportRows("chat-scroll-stalls", motionFileBytes)
            val navigation = exportRows("navigation-frames", motionFileBytes)
            val accessibility = exportRows("accessibility-activity", accessibilityFileBytes)
            val textSelection = exportRows("chat-text-selection", selectionFileBytes)
            val sidebarInput = exportRows("sidebar-input", sidebarInputFileBytes)
            JSONObject().put("format", "daiyu-page-frames").put("version", 1)
                .put("units", "microseconds unless named otherwise").put("max_retained_bytes", maxFileBytes * 3)
                .put("queue_dropped_windows", queueDrops.get()).put("write_failures", writeFailures.get())
                .put("corrupt_rows_skipped", corruptRows).put("capture_failures", captureFailures.get())
                .put("columns", JSONArray(listOf("vsync_offset_us", "total_us", "budget_us", "unknown_delay_us",
                    "input_us", "animation_us", "layout_measure_us", "draw_us", "sync_us", "command_issue_us",
                    "swap_buffers_us", "gpu_us", "callback_drops", "first_draw")))
                .put("notes", "Window render callbacks, not display-present FPS. Idle windows do not render continuously. " +
                    "Budget uses API31 deadline, otherwise observed display refresh period; first-draw excluded from budget ratios. " +
                    "Unavailable metrics are -1. Callback drops and writer losses are not display dropped-frame counts. " +
                    "Oldest windows rotate out; recording itself adds overhead.")
                .put("windows", windows).put("workflow_motion", workflowMotion)
                .put("workflow_motion_max_retained_bytes", motionFileBytes * 3)
                .put("scroll_ui_compose_note", "Input through draw only: indexed turn loop and workflow header subcomposition. Includes nested work; not text measurement, CPU time or presented frames. Never add to row phases.")
                .put("scroll_ui_rows_note", "Same row phase columns as scroll_row_frame, clipped to input through draw only. A zero row means all measured work fell outside this interval. Inclusive nested durations, not additive or CPU time.")
                .put("scroll_text_samples_note", "[frame_index, [[zero_based_index_in_frame_scroll_stack, phase, fixed_path]]]. Phase at sample time: before input, input, anim, layout, draw, after draw or unknown. Overlap only, not CPU cost. Deduplicate by seq and absolute sample time.")
                .put("chat_scroll_stalls", scrollStalls).put("chat_scroll_stalls_max_retained_bytes", motionFileBytes * 3)
                .put("chat_text_selection", textSelection)
                .put("sidebar_input", sidebarInput)
                .put("sidebar_switch_draws", exportRows("sidebar-switch", sidebarSwitchFileBytes))
                .put("sidebar_history_work", exportRows("sidebar-history-work", sidebarSwitchFileBytes))
                .put("sidebar_read_note", "Accepted recent read, not preparation or UI wait. Worker wall microseconds; scan_us and sizes_us are inside metadata_us, metadata_cpu_us is its worker CPU time (-1 if unavailable). Hits/rebuilds include validation. Attempts count synchronous journal calls during selection. First draw is not presentation.")
                .put("table_measure_note", "markdown_table_first_measure is the first non-lookahead measure of a table including subcomposition, not placement or draw. Join history_table_mount by layout, not shape; repeated effects need not be new layouts.")
                .put("sidebar_switch_note", "Changed list draws while drawer open, up to 96 in 1200ms per selection. rows: kind (u user, a other live, x archive/unmatched), index:offset:size in px. Draws are not display presentation.")
                .put("memory_samples_note", "[frame index, evidence]; process_delta spans since_ns..sample_ns, not main-thread wait. Observed frame overlaps [count, sized count, sum of reported sizes, open count] may nest. SQL_TEXT_LARGE_READ suffix = numeric field category (1 blocks, 2 protocol, 3 history, 5 checkpoint, 10 runtime history frame, 11 prepared display).")
                .put("sidebar_motion_note", "drawer/sidebar-list: start_ns..at_ns on main; process_delta sampled on worker at sample_start_ns..sample_end_ns. Process-wide GC, allocation and traced completions, not UI wait or attribution. scroll includes non-drag scrolling. See navigation_frames.")
                .put("draft_delete", exportRows("draft-delete", draftDeleteFileBytes))
                .put("chat_tail_shift", exportRows("chat-tail-shift", tailShiftFileBytes))
                .put("compression_boundary", exportRows("compression-boundary", compressionBoundaryBytes))
                .put("chat_tail_follow", exportRows("chat-tail-follow", chatTailFollowFileBytes))
                .put("chat_top_edge", exportRows("chat-top-edge", topEdgeFileBytes))
                .put("chat_send_scroll", exportRows("chat-send-scroll", sendScrollFileBytes))
                .put("reply_progress", exportRows("reply-progress", replyProgressFileBytes))
                .put("reply_progress_max_retained_bytes", replyProgressFileBytes * 3)
                .put("reply_return", exportRows("reply-return", replyReturnFileBytes))
                .put("reply_return_max_retained_bytes", replyReturnFileBytes * 3)
                .put("delivery_html_work", exportRows("delivery-html-work", deliveryHtmlFileBytes))
                .put("delivery_html_edge", exportRows("delivery-html-edge", deliveryHtmlFileBytes))
                .put("delivery_html_preview", exportRows("delivery-html-preview", deliveryHtmlFileBytes))
                .put("navigation_frames", navigation).put("navigation_frames_max_retained_bytes", motionFileBytes * 3)
                .put("accessibility_activity", accessibility).put("accessibility_activity_max_retained_bytes", accessibilityFileBytes * 3)
                .put("accessibility_activity_note", "Sampled app-side evidence on the frame monotonic clock. Dispatch intervals are not accessibility CPU time. Absence is not proof of no activity.")
                .put("navigation_vsync_columns", JSONArray(listOf("frame_index", "actual_minus_intended_us", "since_previous_callback_vsync_us")))
                .put("navigation_lead_note", "Up to six non-motion misses within 120ms before the first motion vsync, same columns as frames. Context only, not attributed to navigation or counted again.")
                .put("navigation_work_note", "Main window, up to 48 completed spans incl. 120ms context: [id,stage,start_ns_from_batch,inclusive_ns,flags]. Dedup across batches by id and absolute start in this window; nested, never sum. ROOT/BIND/LIST bit1 inactive; LIST 2 baseline, 4 turns, 8 raw actions, 16 extras, 32 stabilized actions reference changed since previous execution. Composition attempts, not presentation.")
                .put("navigation_detail_note", "Separate ids, same columns as navigation_work, up to 96 spans begun in 160ms after ROUTE; check navigation_detail_truncated. REPLY/RECEIPTS/SECTION/WORKFLOW and SETTINGS_ROWS are nested composition calls. FORGET_BEFORE/AFTER are disposal markers at siblings in source order, APPLIED a route side-effect marker, not total teardown. SURFACE is the page draw call (1 held image, 0 content), not presentation.")
                .put("navigation_paths_note", "Up to 32 watchdog samples over 12 lead/missed/30ms motion frames: [seq, dispatch_start_ns, sample_ns, dispatch_duration_ns_or_minus_one, stage, fixed_path]. Offsets from batch start. Overlap only; deduplicate by seq and sample instant. Never sum dispatch durations.")
                .put("navigation_samples_note", "[frame_offset_us, [[seq, dispatch_start_offset_ns, sample_offset_ns, stage]]]; offsets inside samples relative to that frame. Overlap, not CPU attribution.")
                .put("navigation_vsync_note", "App Choreographer vsync timestamps, not display presentation. -1 means unavailable or incomparable.")
        }
    }

    private companion object {
        // Keep existing numeric geometry apart from noisy frame and text rows.
        // Do not admit per-frame draws or per-chunk handoffs here: these evicted a stall before export.
        private val replyProgressEvents = setOf("reply_switch_entry", "reply_switch_body",
            "reply_presentation_state", "reply_activity_return", "workflow_reopen_snapshot",
            "reply_running_viewport", "reply_running_body", "reply_ink_wait",
            "reply_reveal_draw_wait", "reply_body_blocked", "reply_terminal_viewport", "reply_terminal_body",
            "chat_composer_primary", "chat_primary_icon_draw")
        private val chatTailFollowEvents = setOf("chat_tail_follow_source", "chat_tail_follow_draw",
            "chat_tail_follow_press", "reply_body_blocked", "chat_tail_scroll_transfer",
            "chat_tail_edge_handoff", "chat_tail_inner_edge")
        val workflowMotionEvents = setOf("workflow_extent_animation_start", "disclosure_draw", "tail", "restore",
            "follow", "list_anchor_correction", "workflow_terminal_tail", "reply_ink_wait", "reply_body_blocked",
            "background_reply_lifecycle", "reply_terminal_viewport", "reply_terminal_body", "reply_detached_state")
    }
}
