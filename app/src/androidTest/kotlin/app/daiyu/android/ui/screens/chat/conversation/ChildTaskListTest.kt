package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.ui.app.AgentAppTheme

class ChildTaskListTest : WiredActivityTestCase() {
    private fun task(index: Int, status: ChildTaskStatus = ChildTaskStatus.COMPLETED) = ChildTaskRecord(
        ChildRunOwner("conversation", "run", "group", 1, "internal-child-$index", "answer"),
        "message", "owner", index, "internal-profile", "检查第 ${index + 1} 项布局", status,
        text = if (status == ChildTaskStatus.COMPLETED) "第 ${index + 1} 项结果" else "",
        detail = if (status == ChildTaskStatus.FAILED) "test_failure" else null,
        display = ChildTaskDisplay("审查", "internal-model", "冻结模型"))

    private fun show(rows: List<SubAgentStatusRow>, records: List<ChildTaskRecord>) {
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.statusBarsPadding().verticalScroll(rememberScrollState())) { ChildTaskList(rows, records) }
            }
        } }
        ui.waitForIdle()
        assertNoTaskControls()
    }

    private fun assertPreviewLayout(tag: String, lines: Int, overflow: Boolean) {
        val layouts = mutableListOf<TextLayoutResult>()
        ui.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        assertEquals(lines, layout.lineCount)
        assertEquals(overflow, layout.hasVisualOverflow)
        assertEquals(overflow, layout.isLineEllipsized(lines - 1))
    }

    fun testRetainedReconnectAndDetachedQueuePresentation() {
        val running = task(0, ChildTaskStatus.RUNNING).copy(detail = "正在重连 · 第 1 次 · 1 秒后重试模型请求")
        val records = listOf(running, task(1, ChildTaskStatus.QUEUED), task(2), task(3, ChildTaskStatus.FAILED))
        val rows = subAgentStatusRows(records, listOf(RetainedChildTask(running, false, false, false)))
        assertEquals(listOf("正在重连", "状态未确认", "已完成", "失败"), rows.map { it.status })
        show(rows, records)
        ui.onNodeWithText("正在重连", substring = true).assertIsDisplayed()
        val directory = java.io.File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics")
        directory.mkdirs()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            java.io.File(directory, "child-recovery.png").outputStream().use {
                check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { screenshot.recycle() }
    }

    fun testCompletedStatusMatchesExecutionReceiptColorInBothThemes() {
        val record = task(0)
        val rows = subAgentStatusRows(listOf(record), emptyList())
        val details = ToolCategoryDetails.project("child_control", "{}", org.json.JSONObject()
            .put("agent_name", "审查").put("status", "COMPLETED")
            .put("text", record.text).toString(), "get_child_task")
        for (mode in listOf(AppearanceThemeMode.LIGHT, AppearanceThemeMode.DARK)) {
            var expected = Color.Unspecified
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = mode), applyInterfaceScale = false) {
                    expected = conversationColors().muted
                    Column {
                        ChildTaskList(rows, listOf(record))
                        ChildTaskReceiptContent(details)
                    }
                }
            } }
            ui.waitForIdle()
            assertTrue(expected != Color.Unspecified)
            val targets = listOf(
                ui.onNodeWithTag("tool-child-status:internal-child-0", useUnmergedTree = true),
                ui.onNode(hasText("已完成") and hasAnyAncestor(hasTestTag("tool-child-receipt:0")), useUnmergedTree = true),
            )
            for (target in targets) {
                val layouts = mutableListOf<TextLayoutResult>()
                target.assertTextEquals("已完成").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(layouts))
                }
                assertEquals("completed status theme=$mode", expected, layouts.single().layoutInput.style.color)
            }
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = mode), applyInterfaceScale = false) {
                    SubAgentStatusDialog(rows, loading = false, failed = false, onDismiss = {})
                }
            } }
            ui.waitForIdle()
            awaitDialogEnter(ui.onNodeWithTag("subagent-status", useUnmergedTree = true))
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText("已完成", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertEquals("completed dialog theme=$mode", expected, layouts.single().layoutInput.style.color)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitForIdle()
        }
    }

    fun testDelegationShowsPromptAndReadReceiptShowsResultForTheSameTask() {
        val record = task(0).copy(prompt = "主代理下发的任务提示词", text = "子代理返回的结论")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ChildTaskList(subAgentStatusRows(listOf(record), emptyList()), listOf(record),
                    mapOf(record.owner to "不应出现的实时结果"), showPrompt = true)
            }
        } }
        ui.waitForIdle()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0").assertTextEquals(record.prompt)
        ui.onNodeWithText(record.text).assertDoesNotExist()
        ui.onNodeWithText("不应出现的实时结果").assertDoesNotExist()
        val details = ToolCategoryDetails.project("child_control", "{}", org.json.JSONObject()
            .put("agent_name", "审查").put("status", "COMPLETED").put("prompt", record.prompt)
            .put("text", record.text).toString(), "get_child_task")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { ChildTaskReceiptContent(details) }
        } }
        ui.waitForIdle()
        ui.onNodeWithTag("tool-child-receipt-header:0").performClick()
        ui.onNodeWithTag("tool-child-progress:receipt-0").assertTextEquals(record.text)
        ui.onNodeWithText(record.prompt).assertDoesNotExist()
    }

    fun testCompletedBatchStartsWithOnlyNamesStatusesAndIndependentArrows() {
        val records = (0 until 10).map { task(it) }
        show(subAgentStatusRows(records, emptyList()), records)
        ui.onNodeWithTag("tool-child-batch-summary").assertDoesNotExist()
        for (index in 0 until 10) {
            ui.onNodeWithTag("tool-child-arrow:internal-child-$index", useUnmergedTree = true).assertExists()
            ui.onNodeWithTag("tool-child-summary:internal-child-$index")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠"))
            ui.onNodeWithTag("tool-child-progress:internal-child-$index").assertDoesNotExist()
        }
        ui.onNodeWithTag("tool-child-summary:internal-child-0").scrollToVisible().performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0")
            .assertIsDisplayed().assertTextEquals("第 1 项结果").assertHasNoClickAction()
        ui.onNodeWithTag("tool-child-progress:internal-child-1").assertDoesNotExist()
        ui.onNodeWithText("展开").assertDoesNotExist()
        ui.onNodeWithText("收起").assertDoesNotExist()
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
        ui.onNodeWithText("internal-profile", substring = true).assertDoesNotExist()
    }

    fun testLiveArrowShowsSixLinePreviewAndDialogWithoutChangingOtherTasks() {
        val body = (1..8).joinToString("\n") { "第${it}段执行结果" }
        val records = listOf(task(0).copy(text = body), task(1))
        show(subAgentStatusRows(records, emptyList()), records)
        val header = ui.onNodeWithTag("tool-child-summary:internal-child-0")
        val preview = ui.onNodeWithTag("tool-child-progress:internal-child-0")
        val closed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠")
        val open = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开")
        header.assert(closed)
        ui.onNodeWithTag("tool-child-arrow:internal-child-0", useUnmergedTree = true).assertExists()
        preview.assertDoesNotExist()
        header.performClick()
        header.assert(open)
        preview.assertTextEquals(body).assertHasClickAction()
        assertPreviewLayout("tool-child-progress:internal-child-0", 6, true)
        preview.performClick()
        ui.onNodeWithTag("tool-output-title", useUnmergedTree = true).assertTextEquals("审查")
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(body)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        header.assert(open)
        assertPreviewLayout("tool-child-progress:internal-child-0", 6, true)
        ui.onNodeWithTag("tool-child-summary:internal-child-1").assert(closed)
        ui.onNodeWithTag("tool-child-progress:internal-child-1").assertDoesNotExist()
        header.scrollToVisible().performClick()
        header.assert(closed)
        preview.assertDoesNotExist()
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
    }

    fun testReadReceiptArrowShowsSixLinePreviewAndNamedDialogOnlyWhenExpanded() {
        val body = (1..9).joinToString("\n") { "第${it}段审查结论" }
        val details = ToolCategoryDetails.project("child_control", "{}",
            org.json.JSONObject().put("agent_name", "历史审查").put("status", "COMPLETED").put("text", body).toString(), "get_child_task")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) { ChildTaskReceiptContent(details) }
            }
        } }
        ui.waitForIdle()
        val header = ui.onNodeWithTag("tool-child-receipt-header:0")
        val preview = ui.onNodeWithTag("tool-child-progress:receipt-0")
        val closed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠")
        val open = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开")
        header.assert(closed)
        ui.onNodeWithTag("tool-child-receipt-arrow:0", useUnmergedTree = true).assertExists()
        preview.assertDoesNotExist()
        header.performClick()
        header.assert(open)
        assertPreviewLayout("tool-child-progress:receipt-0", 6, true)
        preview.assertHasClickAction().performClick()
        ui.onNodeWithTag("tool-output-title", useUnmergedTree = true).assertTextEquals("历史审查")
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(body)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        header.assert(open)
        preview.assertIsDisplayed()
        header.scrollToVisible().performClick()
        header.assert(closed)
        preview.assertDoesNotExist()
        ui.onNodeWithText("子任务记录").assertDoesNotExist()
    }

    fun testUnknownTaskCannotBeCollapsedAsACompletedBatch() {
        val records = listOf(task(0), task(1, ChildTaskStatus.UNKNOWN).copy(detail = "transport_lost"))
        show(subAgentStatusRows(records, emptyList()), records)
        ui.onNodeWithTag("tool-child-batch-summary").assertDoesNotExist()
        ui.onNodeWithText("已完成 1 项 · 结果未知 1 项").assertDoesNotExist()
        ui.onNodeWithText("状态未确认").assertIsDisplayed()
        ui.onNodeWithTag("tool-child-summary:internal-child-1").scrollToVisible().assertIsDisplayed()
    }

    private fun assertNoTaskControls() {
        for (label in listOf(ToolCardAction.PAUSE_TASK.label, ToolCardAction.STOP_TASK.label,
            ToolCardAction.RESUME_TASK.label, "压缩并继续")) ui.onNodeWithText(label).assertDoesNotExist()
    }

    fun testContextLimitedTaskOnlyShowsItsStatusAndDetails() {
        val record = task(0, ChildTaskStatus.RUNNING)
        val live = RetainedChildTask(record, false, false, false, ChildTaskPauseState.PAUSED, contextLimited = true)
        show(subAgentStatusRows(listOf(record), listOf(live)), listOf(record))
        ui.onNodeWithText("上下文超限").assertIsDisplayed()
        assertNoTaskControls()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0").assertIsDisplayed()
        assertNoTaskControls()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").scrollToVisible().performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0").assertDoesNotExist()
        assertNoTaskControls()
    }

    fun testRunningAndQueuedCardsNeverExposeTaskControlsWhenExpanded() {
        val running = task(0, ChildTaskStatus.RUNNING)
        val queued = task(1, ChildTaskStatus.QUEUED)
        val records = listOf(running, queued)
        val live = records.map { RetainedChildTask(it, false, false, false) }
        val rows = subAgentStatusRows(records, live)
        assertEquals(listOf("执行中", "排队中"), rows.map { it.status })
        show(rows, records)
        assertNoTaskControls()
        for (record in records) {
            ui.onNodeWithTag("tool-child-summary:${record.owner.childRunId}").scrollToVisible().performClick()
            ui.onNodeWithTag("tool-child-progress:${record.owner.childRunId}").assertIsDisplayed()
            assertNoTaskControls()
            ui.onNodeWithTag("tool-child-summary:${record.owner.childRunId}").scrollToVisible().performClick()
            ui.onNodeWithTag("tool-child-progress:${record.owner.childRunId}").assertDoesNotExist()
            assertNoTaskControls()
        }
    }

    fun testTerminalStatesOnlyShowTheirStatusAndDetails() {
        val records = listOf(ChildTaskStatus.COMPLETED, ChildTaskStatus.NOT_EXECUTED,
            ChildTaskStatus.UNKNOWN, ChildTaskStatus.FAILED).mapIndexed { index, status -> task(index, status) }
        show(subAgentStatusRows(records, emptyList()), records)
        for (record in records) {
            ui.onNodeWithTag("tool-child-summary:${record.owner.childRunId}").scrollToVisible().performClick()
            ui.onNodeWithTag("tool-child-progress:${record.owner.childRunId}").scrollToVisible().assertIsDisplayed()
            assertNoTaskControls()
            ui.onNodeWithTag("tool-child-summary:${record.owner.childRunId}").scrollToVisible().performClick()
            ui.onNodeWithTag("tool-child-progress:${record.owner.childRunId}").assertDoesNotExist()
            assertNoTaskControls()
        }
    }

    fun testPausedCardOnlyShowsItsStatusAndDetails() {
        val record = task(0, ChildTaskStatus.RUNNING)
        val live = RetainedChildTask(record, false, false, false, ChildTaskPauseState.PAUSED)
        show(subAgentStatusRows(listOf(record), listOf(live)), listOf(record))
        ui.onNodeWithText("已暂停").assertIsDisplayed()
        assertNoTaskControls()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0").assertIsDisplayed()
        assertNoTaskControls()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").scrollToVisible().performClick()
        ui.onNodeWithTag("tool-child-progress:internal-child-0").assertDoesNotExist()
        assertNoTaskControls()
    }

    fun testUnknownTaskHasOneFrameWithoutDebugDetailsOrResultPageAction() {
        val record = task(1, ChildTaskStatus.UNKNOWN).copy(detail = "child_result_unconfirmed")
        show(subAgentStatusRows(listOf(record), emptyList()), listOf(record))
        ui.onNodeWithTag("tool-child-frame:internal-child-1").assertIsDisplayed()
        ui.onNodeWithText("暂时无法确认任务状态").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-summary:internal-child-1").performClick()
        ui.onNodeWithText("暂时无法确认任务状态").assertIsDisplayed()
        for (text in listOf("child_result_unconfirmed", "冻结模型", record.prompt, "查看结果", "原因", "结果未知 1 项"))
            ui.onNodeWithText(text).assertDoesNotExist()
    }

    fun testReadResultKeepsBoundedPreviewAndOpensNamedFullBodyWithoutNavigation() {
        val text = (1..8).joinToString("\n") { "第${it}段任务进度" }
        val payload = org.json.JSONObject().put("agent_name", "审查").put("status", "COMPLETED")
            .put("text", text).put("progress", text).put("offset", 42).put("detail", "internal_debug").toString()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ToolCategoryContent("child_control", ToolCategoryDetails.project("child_control", "{}", payload, "get_child_task"))
                }
            }
        } }
        ui.waitForIdle()
        ui.onAllNodesWithTag("tool-child-receipt:0").assertCountEquals(1)
        ui.onNodeWithText("审查").assertIsDisplayed()
        ui.onNodeWithText("已完成").assertIsDisplayed()
        for (debug in listOf("已读取结果", "记录状态", "读取偏移", "internal_debug", "查看结果"))
            ui.onNodeWithText(debug).assertDoesNotExist()
        ui.onNodeWithText("展开").assertDoesNotExist()
        ui.onNodeWithText("收起").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-progress:receipt-0").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-receipt-header:0").performClick()
        assertPreviewLayout("tool-child-progress:receipt-0", 6, true)
        val frame = ui.onNodeWithTag("tool-child-receipt:0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val body = ui.onNodeWithTag("tool-child-progress:receipt-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(frame.left <= body.left && frame.right >= body.right)
        assertTrue(frame.top <= body.top && frame.bottom >= body.bottom)
        ui.onNodeWithTag("tool-child-progress:receipt-0").scrollToVisible().assertHasClickAction().performClick()
        ui.onNodeWithTag("tool-output-title", useUnmergedTree = true).assertTextEquals("审查")
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(text)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
        assertEquals(frame.height, ui.onNodeWithTag("tool-child-receipt:0", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.height, 1f)
        ui.onNodeWithText("子任务记录").assertDoesNotExist()
    }

    fun testShortContentDoesNotOpenDialogAndStatusHeaderIsCenteredAndCompact() {
        val record = task(0)
        show(subAgentStatusRows(listOf(record), emptyList()), listOf(record))
        val preview = ui.onNodeWithTag("tool-child-progress:internal-child-0")
        preview.assertDoesNotExist()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        preview.assertTextEquals("第 1 项结果").assertHasNoClickAction().performTouchInput { click() }
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        preview.assertDoesNotExist()
        val name = ui.onNodeWithTag("tool-child-name:internal-child-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = ui.onNodeWithTag("tool-child-status:internal-child-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val header = ui.onNodeWithTag("tool-child-summary:internal-child-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val frame = ui.onNodeWithTag("tool-child-frame:internal-child-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(name.center.y, status.center.y, 1f)
        assertEquals(header.center.y, name.center.y, 1f)
        val density = activity.resources.displayMetrics.density
        assertTrue("Compact short card: $frame", frame.height <= 90f * density)
    }

    fun testShortReadReceiptHasNoDetailsDialog() {
        val text = "测试完成：17+25=42。"
        val details = ToolCategoryDetails.project("child_control", "{}",
            org.json.JSONObject().put("agent_name", "执行").put("status", "COMPLETED").put("text", text).toString(), "get_child_task")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { ChildTaskReceiptContent(details) }
        } }
        ui.waitForIdle()
        ui.onNodeWithTag("tool-child-progress:receipt-0").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-receipt-header:0").performClick()
        ui.onNodeWithTag("tool-child-progress:receipt-0").assertTextEquals(text).assertHasNoClickAction()
            .performTouchInput { click() }
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-receipt-header:0")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开")).performClick()
        ui.onNodeWithTag("tool-child-progress:receipt-0").assertDoesNotExist()
    }

    fun testSoftWrappedOverflowUnderCharacterLimitOpensButFittingTextDoesNot() {
        val text = "任务处理正在核对返回状态".repeat(4)
        assertTrue(text.length < 240)
        assertFalse(toolOutputPreview(text).truncated)
        for (width in listOf(300.dp, 90.dp)) {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.width(width)) { ChildTaskProgressContent(text, "已完成", "soft-wrap", "历史执行") }
                }
            } }
            ui.waitForIdle()
            val preview = ui.onNodeWithTag("tool-child-progress:soft-wrap", useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            preview.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            assertEquals(width == 90.dp, layout.hasVisualOverflow)
            if (width == 90.dp) {
                assertEquals(6, layout.lineCount)
                assertTrue(layout.isLineEllipsized(5))
                preview.assertHasClickAction().performClick()
                ui.onNodeWithTag("tool-output-title", useUnmergedTree = true).assertTextEquals("历史执行")
                ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(text)
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.waitForIdle()
            } else {
                preview.assertHasNoClickAction().performTouchInput { click() }
                ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
            }
        }
    }

    fun testExactlySixLinesAreNotTruncatedOrClickableInLiveAndReceiptCards() {
        val body = (1..6).joinToString("\n") { "第${it}行" }
        val record = task(0).copy(text = body)
        val payload = org.json.JSONObject().put("agent_name", "读取代理").put("status", "COMPLETED").put("text", body).toString()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ChildTaskList(subAgentStatusRows(listOf(record), emptyList()), listOf(record))
                    ToolCategoryContent("child_control", ToolCategoryDetails.project("child_control", "{}", payload, "get_child_task"))
                }
            }
        } }
        ui.waitForIdle()
        for (tag in listOf("internal-child-0", "receipt-0"))
            ui.onNodeWithTag("tool-child-progress:$tag").assertDoesNotExist()
        ui.onNodeWithTag("tool-child-summary:internal-child-0").performClick()
        ui.onNodeWithTag("tool-child-receipt-header:0").scrollToVisible().performClick()
        for (tag in listOf("internal-child-0", "receipt-0")) {
            ui.onNodeWithTag("tool-child-progress:$tag").scrollToVisible().assertTextEquals(body)
                .assertHasNoClickAction().performTouchInput { click() }
            assertPreviewLayout("tool-child-progress:$tag", 6, false)
        }
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
    }

    fun testTaskToolReceiptsShareHeaderOnlyStateAndIndependentSixLinePreviews() {
        val body = (1..9).joinToString("\n") { "第${it}行批量任务结果" }
        for (tool in listOf("get_child_task", "control_child_task")) {
            val entries = org.json.JSONArray()
                .put(org.json.JSONObject().put("agent_name", "历史执行").put("status", "COMPLETED").put("text", body))
                .put(org.json.JSONObject().put("agent_name", "历史审查").put("status", "FAILED").put("text", "未完成"))
            val payload = org.json.JSONObject().put("tasks", entries).toString()
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        androidx.compose.runtime.key(tool) {
                            ToolCategoryContent("child_control", ToolCategoryDetails.project("child_control", "{}", payload, tool))
                        }
                    }
                }
            } }
            ui.waitForIdle()
            for (index in 0..1) {
                ui.onNodeWithTag("tool-child-progress:receipt-$index").assertDoesNotExist()
                ui.onNodeWithTag("tool-child-receipt-header:$index")
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠"))
            }
            ui.onNodeWithTag("tool-child-receipt-header:0").performClick()
            assertPreviewLayout("tool-child-progress:receipt-0", 6, true)
            ui.onNodeWithTag("tool-child-progress:receipt-1").assertDoesNotExist()
            ui.onNodeWithTag("tool-child-progress:receipt-0").performClick()
            ui.onNodeWithTag("tool-output-title", useUnmergedTree = true).assertTextEquals("历史执行")
            ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(body)
            ui.onNodeWithText("复制全文").assertIsDisplayed()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitForIdle()
            ui.onNodeWithTag("tool-child-receipt-header:0")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开")).performClick()
            ui.onNodeWithTag("tool-child-progress:receipt-0").assertDoesNotExist()
            ui.onNodeWithTag("tool-child-receipt-header:1").performClick()
            ui.onNodeWithTag("tool-child-progress:receipt-1").assertTextEquals("未完成").assertHasNoClickAction()
        }
    }

    fun testConfigurationAndTaskStatusReceiptsDoNotShareContent() {
        val payload = org.json.JSONObject().put("current_configuration_available", true)
            .put("available_profiles", org.json.JSONArray(listOf("execution", "review")))
            .put("available_profile_metadata", org.json.JSONArray()
                .put(org.json.JSONObject().put("name", "执行"))
                .put(org.json.JSONObject().put("name", "审查")))
            .put("total_count", 6).put("status_counts", org.json.JSONObject().put("FAILED", 3).put("COMPLETED", 1).put("UNKNOWN", 2))
            .put("tasks", org.json.JSONArray().put(org.json.JSONObject()
                .put("agent_name", "历史任务名称").put("status", "COMPLETED").put("text", "历史任务正文"))).toString()
        val status = "2个子代理•状态未确认\n1个子代理•成功\n3个子代理•失败"
        for (tool in listOf("list_subagents", "inspect_child_tasks")) {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    androidx.compose.runtime.key(tool) {
                        ToolCategoryContent("child_control", ToolCategoryDetails.project("child_control", "{}", payload, tool))
                    }
                }
            } }
            ui.waitForIdle()
            ui.onNodeWithText(if (tool == "list_subagents") "可用子代理：执行、审查" else status).assertIsDisplayed()
            ui.onNodeWithText(if (tool == "list_subagents") status else "可用子代理：执行、审查").assertDoesNotExist()
            ui.onNodeWithText("历史任务名称").assertDoesNotExist()
            ui.onNodeWithText("历史任务正文").assertDoesNotExist()
            ui.onNodeWithTag("tool-child-receipt-header:0").assertDoesNotExist()
        }
    }

    fun testFittingBodyOverOldCharacterWindowKeepsAllFiveLinesWithoutDialog() {
        val body = (1..5).joinToString("\n") { "i".repeat(60) }
        assertTrue(body.length > 240)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.width(300.dp)) { ChildTaskProgressContent(body, "已完成", "fitting", "执行") }
            }
        } }
        ui.waitForIdle()
        assertPreviewLayout("tool-child-progress:fitting", 5, false)
        ui.onNodeWithTag("tool-child-progress:fitting").assertTextEquals(body).assertHasNoClickAction()
            .performTouchInput { click() }
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
    }

}
