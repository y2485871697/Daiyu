package app.daiyu.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import app.daiyu.android.domain.*
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuAction
import app.daiyu.android.ui.screens.chat.conversation.ChatScreenState
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ConversationDatabase
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = name == "testStreamingFollowStopsOnTouchAndEarlierHistory"

    override fun runBare() {
        if (!requiresWindowDraw) { super.runBare(); return }
        val testThread = Thread.currentThread()
        val mainThread = android.os.Looper.getMainLooper().thread
        val done = CountDownLatch(1)
        val watchdog = Thread({
            try {
                // Sample without posting to the potentially blocked main or instrumentation loop.
                repeat(3) {
                    if (done.await(30, TimeUnit.SECONDS)) return@Thread
                    for (thread in listOf(testThread, mainThread)) {
                        val stack = thread.stackTrace.take(24).joinToString("\n")
                        scrollPhase("sample=${it + 1} thread=${thread.name} state=${thread.state}\n$stack")
                    }
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }, "formal-scroll-diagnostic").apply { isDaemon = true; start() }
        try { super.runBare() } finally { done.countDown(); watchdog.interrupt() }
    }

    private fun scrollPhase(phase: String) {
        android.util.Log.i("DaiyuFormalPhase", "stream-history-anchor:$phase")
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testStreamingFollowStopsOnTouchAndEarlierHistory() {
        scrollPhase("seed")
        val db = fixture.database
        val conversation = db.create("default")
        repeat(69) { i ->
            val run = RunId("scroll-$i")
            val user = Message(MessageId("su-$i"), conversation.id, run, "user", listOf(MessageBlock.Text("u", "历史用户 $i")), RunStatus.COMPLETED)
            val assistant = Message(MessageId("sa-$i"), conversation.id, run, "assistant", listOf(MessageBlock.Text("a", "历史正文 $i\n".repeat(12))), RunStatus.RUNNING)
            db.send(user, assistant)
            db.save(assistant.copy(status = RunStatus.COMPLETED))
        }
        scrollPhase("select")
        mainThread { activity.select(conversation) }
        val session = fixture.session("结束", holdSeconds = 120)
        val frames = java.util.ArrayDeque<String>()
        data class TailScrollFrame(val following: Boolean, val touchEpoch: Long, val bounded: Boolean,
            val viewportOffset: Double, val innerScroll: Double, val maxOffset: Double)
        val tailFrame = java.util.concurrent.atomic.AtomicReference<TailScrollFrame>()
        val observation = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_list_draw") {
                tailFrame.set(TailScrollFrame(row.getBoolean("follow_bottom"), row.getLong("touch_epoch"),
                    row.getBoolean("tail_bounded"), row.getDouble("tail_viewport_offset_px"),
                    row.getDouble("tail_inner_scroll_px"), row.getDouble("tail_max_offset_px")))
            }
            if (row.optString("event") in setOf("chat_list_draw", "tail", "follow", "restore", "list_anchor_correction")) {
                if (frames.size == 64) frames.removeFirst()
                frames.addLast(row.toString())
            }
        }
        try {
            val prompt = "流式滚动验证"
            scrollPhase("send")
            setDraft(prompt)
            mainThread { retainedControls(activity).onSend(prompt) }
            awaitTextSendResult(activity)
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            val owner = checkNotNull(fixture.controller.active)
            assertEquals(conversation.id, owner.conversationId)
            val sink = checkNotNull(session.sink.get())
            val tailTag = "chat-turn:${owner.id.value}"
            val shownField = MainActivity::class.java.getDeclaredField("shown").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            fun shown() = shownField.get(activity) as List<Pair<Long, Message>>
            var body = ""
            fun append(label: String, delta: String) {
                body += delta
                sink(ModelEvent.TextDelta("body", delta))
                awaitControl(label) {
                    shown().lastOrNull()?.second?.let {
                        it.id == owner.id && it.runId == owner.runId && it.conversationId == conversation.id &&
                            it.status == RunStatus.RUNNING && it.blocks.filterIsInstance<MessageBlock.Text>()
                                .joinToString("") { block -> block.text } == body
                    } == true
                }
            }
            fun awaitTailGrowth(previousHeight: Int) = ui.waitUntil(5_000) {
                if (!ui.mainClock.autoAdvance) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    awaitNativeWindowDraw(activity.window.decorView)
                }
                val row = ui.onAllNodesWithTag(tailTag, useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).singleOrNull()
                row != null && row.size.height > previousHeight
            }
            val messages = ui.onNodeWithTag("chat-messages")
            fun messageRange() = messages.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            fun atScrollEnd(): Boolean = messageRange().let { kotlin.math.abs(it.maxValue() - it.value()) <= 0.01f }
            fun awaitFollowingEnd(marker: String) {
                ui.waitUntil(10_000) {
                    ui.onAllNodesWithText(marker, substring = true, useUnmergedTree = true)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() && atScrollEnd()
                }
            }

            scrollPhase("first-hide-ime")
            dismissIme()
            awaitImeFrame(messages, visible = false)
            append("initial streaming revision published", "开始\n")
            val initialHeight = node(tailTag).assertIsDisplayed().fetchSemanticsNode().size.height
            val firstMarker = "首段正文完毕"
            append("first streaming growth published", "流式正文\n".repeat(80) + "$firstMarker\n")
            scrollPhase("follow-growth")
            awaitTailGrowth(initialHeight)
            awaitFollowingEnd(firstMarker)
            val viewport = messages.fetchSemanticsNode().boundsInRoot
            val bottom = node(tailTag).fetchSemanticsNode().let { it.positionInRoot.y + it.size.height }
            assertTrue("stream growth follows the measured bottom", bottom <= viewport.bottom + 2f)
            val followingRange = messageRange()
            assertEquals("stream reaches actual scroll end", followingRange.maxValue(), followingRange.value(), 0.01f)
            awaitNodeTouchReady(messages)
            val listBounds = messages.fetchSemanticsNode().boundsInRoot
            val composerTop = node("chat-composer-surface").fetchSemanticsNode().boundsInRoot.top
            val touchHeight = minOf(listBounds.bottom, composerTop) - listBounds.top
            assertTrue("history gesture must stay above the composer", touchHeight > 0f)
            val beforeDrag = checkNotNull(tailFrame.get())
            scrollPhase("history-drag")
            messages.performTouchInput { swipeDown(startY = touchHeight * 0.4f, endY = touchHeight * 0.8f) }
            ui.waitUntil(5_000) {
                val after = tailFrame.get()
                after != null && after.touchEpoch > beforeDrag.touchEpoch && !after.following &&
                    if (beforeDrag.bounded) after.bounded && after.innerScroll < beforeDrag.innerScroll - 1.0
                    else !atScrollEnd()
            }
            val afterDrag = checkNotNull(tailFrame.get())
            assertTrue("the history gesture must detach from the live tail", afterDrag.touchEpoch > beforeDrag.touchEpoch && !afterDrag.following)
            if (beforeDrag.bounded) assertTrue("the bounded body must actually scroll toward history",
                afterDrag.innerScroll < beforeDrag.innerScroll - 1.0)
            else assertFalse("the unbounded list must leave its scroll end", atScrollEnd())
            val stateField = MainActivity::class.java.getDeclaredField("chatState\$delegate").apply { isAccessible = true }
            lateinit var anchorTurn: ChatTurnUi.User
            controlMain {
                val state = (stateField.get(activity) as androidx.compose.runtime.MutableState<*>).value as ChatScreenState
                assertEquals(conversation.id.value, state.conversationKey)
                val historyUsers = state.turns.filterIsInstance<ChatTurnUi.User>().filter { it.id.startsWith("su-") }
                assertTrue("loaded history must contain a middle user anchor", historyUsers.size > 4)
                anchorTurn = historyUsers[4]
            }
            scrollPhase("history-anchor")
            messages.performScrollToKey(anchorTurn.listKey)
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            awaitNodeTouchReady(messages)
            val tag = "chat-turn:${anchorTurn.id}"
            awaitNodeTouchReady(node(tag))
            val anchor = node(tag).fetchSemanticsNode()
            val anchorViewport = messages.fetchSemanticsNode().boundsInRoot
            assertTrue("the chosen historical user must be fully visible", !anchor.boundsInRoot.isEmpty &&
                anchor.positionInRoot.y >= anchorViewport.top &&
                anchor.positionInRoot.y + anchor.size.height <= anchorViewport.bottom)
            val top = anchor.positionInRoot.y
            val preTapMarker = "触摸前正文完毕"
            append("post-swipe streaming revision published", "新正文\n".repeat(100) + "$preTapMarker\n")
            assertEquals("touch stops streaming follow", top, node(tag).fetchSemanticsNode().positionInRoot.y, 1f)
            var beforePrepend: List<Pair<Long, Message>> = emptyList()
            controlMain { beforePrepend = shown().toList() }
            scrollPhase("prepend")
            mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.LOAD_EARLIER) }
            awaitControl("earlier history is prepended around the live owner") {
                val history = shown()
                history.size > beforePrepend.size && history.first().first < beforePrepend.first().first &&
                    history.last().second.id == owner.id && history.last().second.status == RunStatus.RUNNING
            }
            assertEquals("prepend preserves visible key offset", top, node(tag).fetchSemanticsNode().positionInRoot.y, 1f)
            var optionIndex = -1
            controlMain {
                optionIndex = shown().map { it.second }.filter { it.role == Message.USER_ROLE }
                    .indexOfFirst { it.id == MessageId("su-21") }
                assertTrue("the requested historical user is loaded", optionIndex >= 0)
                retainedControls(activity).onMenuAction(ChatMenuAction.LOCATE_USER)
            }
            val choiceList = ui.onNodeWithTag("prompt-choice-list", useUnmergedTree = true)
            scrollPhase("locate-dialog")
            awaitUniqueTag("prompt-choice-list")
            awaitDialogTouchReady(choiceList)
            val option = hasText("历史用户 21", substring = false)
            // Scroll once to the exact frozen choice; scanning the dialog can repeatedly wait for
            // full-window idleness while the underlying streaming conversation is still active.
            choiceList.performScrollToIndex(optionIndex)
            val target = ui.onNode(hasTestTag("prompt-choice:$optionIndex") and option and hasClickAction())
            awaitNodeTouchReady(target)
            target.performClick()
            val located = ui.onNodeWithTag("chat-turn:su-21")
            ui.waitUntil(5_000) { located.isDisplayed() }
            assertTrue(located.fetchSemanticsNode().positionInRoot.y >= viewport.top - 2f)
            dismissIme()
            awaitImeFrame(messages, visible = false)
            scrollPhase("back-to-tail")
            mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.BOTTOM) }
            awaitFollowingEnd(preTapMarker)
            val tailRow = node(tailTag).assertIsDisplayed()
            val originalHeight = tailRow.fetchSemanticsNode().size.height
            val preTapRange = messageRange()
            assertEquals("tap begins at the scroll end", preTapRange.maxValue(), preTapRange.value(), 0.01f)
            scrollPhase("tap")
            val tapAutoAdvance = ui.mainClock.autoAdvance
            ui.mainClock.autoAdvance = false
            try {
                ui.waitForIdle()
                awaitNodeTouchReady(messages)
                val list = messages.fetchSemanticsNode()
                val listView = (list.root as androidx.compose.ui.platform.ViewRootForTest).view
                awaitNativeWindowDraw(listView)
                val composer = node("chat-composer-surface").fetchSemanticsNode()
                val bounds = list.boundsInRoot
                val readableBottom = minOf(bounds.bottom, composer.boundsInRoot.top)
                assertTrue("tap must hit the reading viewport above the composer", readableBottom > bounds.top)
                // Use the readable part of a real row, not padding or an occluded part of the list.
                val readable = androidx.compose.ui.geometry.Rect(bounds.left, bounds.top, bounds.right, readableBottom)
                val point = list.children.map { it.boundsInRoot.intersect(readable) }
                    .filter { !it.isEmpty }.maxByOrNull { it.height }?.center
                    ?.let { it - bounds.topLeft } ?: error("no readable message row for the follow-detach tap")
                val beforeTap = checkNotNull(tailFrame.get())
                check(beforeTap.following) { "the reading-viewport tap must begin while following" }
                messages.performTouchInput { down(point) }
                try {
                    ui.waitUntil(5_000) {
                        ui.mainClock.advanceTimeByFrame()
                        ui.waitForIdle()
                        awaitNativeWindowDraw(listView)
                        tailFrame.get()?.let { it.touchEpoch > beforeTap.touchEpoch && !it.following } == true
                    }
                } finally { messages.performTouchInput { up() } }
                val tapped = checkNotNull(tailFrame.get())
                append("post-tap streaming revision published", "点击后正文\n".repeat(60))
                awaitTailGrowth(originalHeight)
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    awaitNativeWindowDraw(listView)
                    tailFrame.get()?.let { !it.following && it.touchEpoch == tapped.touchEpoch &&
                        if (tapped.bounded) it.bounded && it.maxOffset > tapped.maxOffset + 1.0 &&
                            kotlin.math.abs(it.viewportOffset - tapped.viewportOffset) <= 1.0 &&
                            kotlin.math.abs(it.innerScroll - tapped.innerScroll) <= 1.0
                        else !atScrollEnd() } == true
                }
                val afterTap = checkNotNull(tailFrame.get())
                assertTrue("a down without a drag also stops follow", !afterTap.following && afterTap.touchEpoch == tapped.touchEpoch)
                if (tapped.bounded) assertEquals("new text preserves the bounded body reading position",
                    tapped.innerScroll, afterTap.innerScroll, 1.0)
                else assertFalse("new text must not pull the unbounded list to the end", atScrollEnd())
            } finally { ui.mainClock.autoAdvance = tapAutoAdvance }
            scrollPhase("drain")
            session.release.countDown()
            awaitControl("stream finished") { fixture.controller.active == null }
            mainThread { activity.select(null) }
            node(tailTag).assertDoesNotExist()
            assertEquals(1, fixture.opens.get())
        } catch (failure: Throwable) {
            scrollPhase("failure=${failure.javaClass.simpleName}:${failure.message}")
            val report = java.io.File(activity.getExternalFilesDir(null),
                "visual-diagnostics/stream-history-anchor/frames.jsonl")
            mainThread {
                check(report.parentFile!!.isDirectory || report.parentFile!!.mkdirs())
                report.writeText(frames.joinToString("\n", postfix = "\n"))
            }
            throw failure
        } finally {
            scrollPhase("cleanup")
            observation.close()
            session.release.countDown()
        }
    }

    fun testVideoLifecycleBindingStaysWithRouteAcrossEditorAndActivityReplacement() {
        val host = fixture.controller.videoHost
        val first = fixture.database.create("default")
        val second = fixture.database.create("default")
        for ((index, conversation) in listOf(first, second, first, first).withIndex()) {
            mainThread { activity.select(conversation) }
            awaitControl("video route visible after selection") {
                host.state.visible && host.state.conversation == conversation.id.value
            }
            mainThread {
                assertTrue("single binding guard remains active", runCatching { host.bindLifecycle(activity) }.isFailure)
            }
            node("chat-draft").assertIsDisplayed()
            awaitControl("current composer controls survive subcomposition replacement #$index (${conversation.id.value})") {
                invokeHost(activity, "getVideoComposerControls") != null
            }
        }
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        mainThread { assertFalse(host.state.visible) }
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        awaitControl("video route restored after sidebar") { host.state.visible }
        openSettings()
        mainThread { assertFalse(host.state.visible) }
        backToChat(activity)
        awaitControl("video route restored after settings") { host.state.visible }
        val previous = activity
        activity = recreateActivity(activity)
        assertNotSame(previous, activity)
        awaitControl("replacement owns retained video route") {
            host.state.visible && host.state.conversation == first.id.value
        }
        mainThread {
            assertSame(host, fixture.controller.videoHost)
            assertTrue("replacement still has exactly one binding", runCatching { host.bindLifecycle(activity) }.isFailure)
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testCredentialFailureCanBeReenteredFromSettings() {
        val config = fixture.settings.load()
        fixture.application.getSharedPreferences("model-settings", 0).edit().remove("iv").commit()
        val text = "  保留草稿\n精确尾空格  "
        setDraft(text); node("chat-send").performClick()
        awaitTextSendResult(activity)
        assertDraft(text); assertTrue(fixture.database.conversations().isEmpty()); assertEquals(0, fixture.opens.get())
        openModels()
        modelField("Base URL").assertEditableText(config.endpoint)
        node("responses-path-select").assertDoesNotExist()
        node("settings-field:模型名").assertDoesNotExist()
        modelField("API Key").assertEditableText("")
        editModel("API Key", "replacement-key"); saveModel()
        assertEquals(config.copy(apiKey = "replacement-key"), fixture.settings.load())
        awaitModelEditor()
        backToChat(activity)
        assertDraft(text); assertEquals(text, fixture.database.draft()); assertEquals(0, fixture.opens.get())
    }

    fun testSelectionSemanticsKeepTraversalAndToolbarRangesAndCollapsedCursor() {
        setDraft("选择范围回归")
        setSelection(1, 3, relativeToOriginalText = true)
        setSelection(2, 4, relativeToOriginalText = false)
        node("chat-draft").assertIsFocused()
        setSelection(4, 4, relativeToOriginalText = false)
        setSelection(1, 3, relativeToOriginalText = true)
        assertDraft("选择范围回归")
        assertSelection(1, 3)
        assertEquals(0, fixture.opens.get())
    }

    fun testDraftSlotsRunningSwitchAndActivityRecreation() {
        val preferences = fixture.application.getSharedPreferences("model-settings", 0)
        val originalIv = checkNotNull(preferences.getString("iv", null))
        preferences.edit().remove("iv").commit()
        val unattached = " 未创建\n草稿  "
        setDraft(unattached); setSelection(2, 4, relativeToOriginalText = true); node("chat-send").performClick()
        awaitTextSendResult(activity)
        assertDraft(unattached); assertSelection(2, 4); assertTrue(fixture.database.conversations().isEmpty())
        val a = fixture.database.create("default"); val b = fixture.database.create("default")
        mainThread { activity.select(a) }; setDraft("A草稿"); setSelection(1, 2, relativeToOriginalText = true)
        val firstAEditor = retainedControls(activity)
        mainThread { activity.select(b) }; setDraft(" B草稿\n "); setSelection(0, 1, relativeToOriginalText = true)
        val oldBEditor = retainedControls(activity)
        mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.NEW_CHAT) }; ui.waitForIdle()
        mainThread { oldBEditor.onTextChange("stale B"); oldBEditor.onSelectionChange(0, 0) }
        mainThread {
            val created = fixture.database.conversations().single { it.id != a.id && it.id != b.id }
            assertEquals(created.id.value, fixture.controller.preferences.getString("selected", null))
            assertTrue(fixture.database.messages(created.id).isEmpty())
            assertEquals("unattached slot survives the menu action", unattached, fixture.database.draft())
            assertEquals("previous slot survives the menu action", " B草稿\n ", fixture.database.conversations().single { it.id == b.id }.draft)
        }
        assertDraft(""); assertSelection(0, 0)
        mainThread { activity.select(null) }
        assertDraft(unattached); assertSelection(2, 4)
        mainThread {
            activity.select(a)
            firstAEditor.onTextChange("stale A after round trip"); firstAEditor.onSelectionChange(0, 0)
        }
        assertDraft("A草稿"); assertSelection(1, 2)
        assertTrue(preferences.edit().putString("iv", originalIv).commit())
        val session = fixture.session("A回复", holdSeconds = 120)
        val beforeSendEditor = retainedControls(activity)
        node("chat-send").performClick(); assertTrue(session.entered.await(5, TimeUnit.SECONDS))
        awaitTextSendResult(activity)
        mainThread { beforeSendEditor.onTextChange("stale sent text"); beforeSendEditor.onSelectionChange(1, 1) }
        node("chat-draft").assertEditableText(""); assertSelection(0, 0)
        setDraft("A下一条")
        mainThread { activity.select(b) }; assertDraft(" B草稿\n ")
        setDraft(" B新稿\n "); setSelection(1, 2, relativeToOriginalText = true)
        node("chat-control").assertDoesNotExist()
        // A still owns its live assistant; merely switching to B must not submit B's draft.
        assertEquals(a.id, fixture.controller.activeFor(a.id)?.conversationId)
        assertNull(fixture.controller.activeFor(b.id))
        assertDraft(" B新稿\n "); assertEquals(1, fixture.opens.get())
        session.release.countDown(); awaitControl("A completed") { fixture.controller.active == null }
        ui.waitForIdle(); assertDraft(" B新稿\n "); assertSelection(1, 2)
        ui.onNodeWithText("A回复").assertDoesNotExist(); assertTrue(fixture.database.messages(b.id).isEmpty())
        fun selectionCheckpoint(phase: String) {
            val range = node("chat-draft").fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
            mainThread {
                fun endpoint(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(activity)
                android.util.Log.d("DaiyuSelection", "$phase ui=(${range.start},${range.end}) " +
                    "host=(${endpoint("selectionStart")},${endpoint("selectionEnd")}) retained=${fixture.controller.selections[b.id]}")
            }
        }
        selectionCheckpoint("before-hide")
        activity = recreateActivity(activity, afterImeHidden = {
            selectionCheckpoint("after-hide-before-recreate")
            assertDraft(" B新稿\n "); assertSelection(1, 2)
        }, afterDestroyed = {
            mainThread { android.util.Log.d("DaiyuSelection", "after-destroy retained=${fixture.controller.selections[b.id]}") }
        })
        selectionCheckpoint("replacement-focused")
        assertDraft(" B新稿\n "); assertSelection(1, 2)
        mainThread { activity.select(a) }; assertDraft("A下一条"); ui.onNodeWithText("A回复").assertExists()
        mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.NEW_CHAT) }; assertDraft(""); assertSelection(0, 0)
        assertEquals(4, fixture.database.conversations().size)
        mainThread { activity.select(null) }; assertDraft(unattached); assertSelection(2, 4)
        mainThread {
            val expected = highestSupportedRefreshRate(activity.window.decorView.display?.supportedModes?.map { it.refreshRate }.orEmpty())
            assertTrue(expected > 0f); assertEquals(expected, activity.window.attributes.preferredRefreshRate, 0f)
            val pause = MainActivity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }
            val resume = MainActivity::class.java.getDeclaredMethod("onResume").apply { isAccessible = true }
            pause.invoke(activity)
            assertEquals(expected, activity.window.attributes.preferredRefreshRate, 0f)
            val mode = activity.window.attributes.preferredDisplayModeId
            resume.invoke(activity); assertEquals(expected, activity.window.attributes.preferredRefreshRate, 0f)
            pause.invoke(activity); assertEquals(expected, activity.window.attributes.preferredRefreshRate, 0f)
            assertEquals(mode, activity.window.attributes.preferredDisplayModeId)
            resume.invoke(activity)
            val external = activity.window.attributes; external.preferredRefreshRate = 17f; activity.window.attributes = external
            val retry = MainActivity::class.java.getDeclaredField("refreshRateRequest").apply { isAccessible = true }
                .get(activity) as Runnable
            retry.run(); assertEquals(17f, activity.window.attributes.preferredRefreshRate, 0f)
            retry.run(); assertEquals(17f, activity.window.attributes.preferredRefreshRate, 0f)
            pause.invoke(activity); assertEquals(17f, activity.window.attributes.preferredRefreshRate, 0f)
            resume.invoke(activity); pause.invoke(activity); assertEquals(17f, activity.window.attributes.preferredRefreshRate, 0f)
            resume.invoke(activity)
        }
    }

    fun testImportDraftSurvivesBusyActivityReplacementAndSelection() {
        val source = testContext(instrumentation.targetContext, "backup-source-${UUID.randomUUID()}-")
        val from = ConversationDatabase(source)
        val imported = " 导入的未创建草稿\n  "
        from.draft(imported); val backup = from.exportBackup()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            mainThread { fixture.controller.dataTask(importing = true, work = {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS)); fixture.database.importBackup(backup); "完成"
            }) }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); node("chat-draft").assertIsNotEnabled()
            assertNull(fixture.controller.send(null, "busy attempt"))
            mainThread {
                try { activity.select(null); fail("busy selection must reject") } catch (_: IllegalStateException) {}
            }
            activity = recreateActivity(activity)
            ui.onNodeWithTag("chat-draft", useUnmergedTree = true).assertIsNotEnabled()
            release.countDown(); awaitControl("import completes") { !fixture.controller.dataBusy && fixture.controller.dataRevision > 0 }
            ui.waitForIdle(); node("chat-draft").assertIsEnabled(); assertDraft(imported)
            mainThread { retainedControls(activity).onMenuAction(ChatMenuAction.NEW_CHAT) }; assertDraft("")
            assertEquals(imported, fixture.database.draft())
            val conversation = fixture.database.create(); fixture.database.organize(conversation.id, "测试文件夹", true)
            mainThread { activity.select(conversation); activity.select(null) }; assertDraft(imported)
            val organized = fixture.database.conversations().single { it.id == conversation.id }
            assertTrue(organized.pinned); assertEquals("测试文件夹", organized.folder)
            assertEquals(2, fixture.database.conversations().size)
            assertEquals(0, fixture.opens.get())
            mainThread { fixture.controller.dataTask(work = { error("synthetic failure") }) }
            awaitControl("failure clears busy") { !fixture.controller.dataBusy }
        } finally { release.countDown(); from.close(); source.deleteDatabase("conversations.db") }
    }

    fun testMessagesVersionIsHiddenAndPreservedWhenSavingAndReopening() {
        val original = fixture.settings.load()
        for (version in listOf(null, "2023-06-02")) {
            val initial = original.copy(protocol = ProviderProtocol.MESSAGES, responsesPath = "",
                requestOptions = original.requestOptions.copy(speedMode = null, codex = false, anthropicVersion = version))
            fixture.settings.save(initial, protocolChangeAuthorized = true)
            openModels()
            assertModelSecret(initial.apiKey)
            node("settings-field:Anthropic 版本").assertDoesNotExist()
            editModel("API Key", "hidden-version-synthetic-key"); saveModel()
            val saved = initial.copy(apiKey = "hidden-version-synthetic-key")
            assertEquals(saved, fixture.settings.load())
            awaitModelEditor()
            backToChat(activity)
            openModels()
            assertModelSecret(saved.apiKey)
            node("settings-field:Anthropic 版本").assertDoesNotExist()
            assertEquals(saved, fixture.settings.load())
            backToChat(activity)
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testProtocolSelectionPreservesFieldsExplicitSaveRebindsAndSurvivesReopen() {
        val config = fixture.settings.load().copy(responsesPath = "/responses")
        fixture.settings.save(config)
        setDraft("协议切换保留草稿"); openModels()
        chooseProviderProtocol("OpenAI Chat Completions")
        assertProviderProtocol("OpenAI Chat Completions")
        assertModelSecret(config.apiKey)
        node("responses-path-select").assertDoesNotExist()
        node("settings-field:Anthropic 版本").assertDoesNotExist()
        assertEquals(config, fixture.settings.load())
        node("settings-switch:重输密钥并绑定").assertDoesNotExist()
        saveModel()
        val chat = config.copy(protocol = ProviderProtocol.CHAT_COMPLETIONS)
        assertEquals(chat, fixture.settings.load())
        awaitModelEditor()
        backToChat(activity)
        openModels(); assertProviderProtocol("OpenAI Chat Completions")
        assertModelSecret(config.apiKey)
        chooseProviderProtocol("OpenAI Responses")
        assertProviderProtocol("OpenAI Responses")
        assertModelSecret(config.apiKey)
        node("responses-path-select").assertDoesNotExist()
        assertEquals(chat, fixture.settings.load())
        node("settings-switch:重输密钥并绑定").assertDoesNotExist()
        saveModel()
        assertEquals(config, fixture.settings.load())
        assertFalse(fixture.application.getSharedPreferences("model-settings", 0).contains("protocol"))
        awaitModelEditor()
        backToChat(activity)
        openModels(); assertProviderProtocol("OpenAI Responses"); assertModelSecret(config.apiKey)
        assertEquals(config, fixture.settings.load())
        backToChat(activity)
        assertDraft("协议切换保留草稿"); assertTrue(fixture.database.conversations().isEmpty()); assertEquals(0, fixture.opens.get())
    }
}
