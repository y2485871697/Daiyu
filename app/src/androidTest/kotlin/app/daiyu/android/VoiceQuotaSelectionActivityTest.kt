package app.daiyu.android

import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.voice.account.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import okio.Buffer

/** Local quota fixtures; transport and playback require explicit per-test opt-in. */
class VoiceQuotaSelectionActivityTest : WiredActivityTestCase() {
    private val requests = AtomicInteger()
    private val plays = AtomicInteger()
    private val stops = AtomicInteger()
    private val roots = mutableListOf<File>()
    private val importAccountCleanup = mutableListOf<() -> Unit>()
    private var importQueryFails = false
    private var importVoiceQueryFails = false
    private val importActions = mutableListOf<String>()
    private val remoteImportAlias = "remote name"
    private var creationQueryFails = false
    private var creationRemoteIds = listOf("S_available")
    private var creationRemaining = 3
    private var creationRemoteState = "Unknown"
    private var creationRemoteName = ""
    private lateinit var index: File
    private lateinit var beforeIndex: String
    private lateinit var beforePreferences: Map<String, *>
    private lateinit var resources: VoiceAccountResources
    private lateinit var frozen: VoiceConfiguration

    private fun mount(available: Boolean, unavailable: Boolean = false, secondAvailable: Boolean = false,
        flow: String = "CREATE", ready: Boolean = false, uncertain: Boolean = false, queryStatus: Int? = null,
        active: Boolean = false, cloned: Boolean = false, verifySlot: Boolean = false, namePending: Boolean = false) {
        frozen = VoiceConfiguration(engine = "DOUBAO", provider = "quota-fixture",
            endpoint = "https://openspeech.bytedance.com", key = "synthetic-${UUID.randomUUID()}",
            model = "seed-tts-2.0", voice = app.daiyu.android.voice.providers.DoubaoVoices.DEFAULT_ID)
        val account = VoiceAccountIdentity.from(frozen.speech()).fingerprint
        val root = File(instrumentation.targetContext.cacheDir, "quota-picker-${UUID.randomUUID()}").apply { check(mkdirs()) }
        roots += root
        index = File(root, "voices.json")
        fun slot(id: String, owner: String, remaining: Int) = JSONObject().put("id", id).put("name", id)
            .put("account", owner).put("catalogState", if (active) "Active" else if (ready || flow == "IMPORT") "Success" else if (namePending) "Training" else "Unknown")
            .put("status", if (active) 4 else if (ready || flow == "IMPORT") 2 else if (namePending) 1 else -1).put("remaining", remaining)
            .put("models", if (ready) JSONArray().put(4) else JSONArray())
            .put("demo", if (ready) "https://preview.invalid/demo.mp3" else "").put("uncertain", uncertain)
            .put("nameSyncPending", namePending)
        index.writeText(JSONArray().apply {
            if (available) put(slot("S_available", account, 3))
            if (unavailable) put(slot("S_exhausted", account, 0))
            if (secondAvailable) put(slot("S_second", account, 3))
            if (cloned) put(slot("S_cloned", account, 3).put("name", "已复刻声音")
                .put("status", 2).put("catalogState", "Success"))
            put(slot("S_other_account", "0".repeat(64), 3))
        }.toString())
        beforeIndex = index.readText()
        val transport = AccountHttpTransport { request, _ ->
            requests.incrementAndGet()
            val result = if (flow == "IMPORT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                check(!body.has("audio")) { "Import must not upload" }
                if (request.url.host == "open.volcengineapi.com") {
                    check(!importQueryFails) { "Synthetic import query failure" }
                    val action = request.url.queryParameter("Action")!!
                    importActions += action
                    when (action) {
                        "BatchListMegaTTSTrainStatus" -> {
                            val state = body.getString("State")
                            val ids = when (state) {
                                "Unknown" -> listOf("S_unused")
                                "Training" -> listOf("S_training")
                                "Success" -> buildList {
                                    if (available) add("S_available")
                                    if (unavailable) add("S_exhausted")
                                    if (secondAvailable) add("S_second")
                                }
                                else -> emptyList()
                            }
                            JSONObject().put("Result", JSONObject().put("TotalCount", ids.size)
                                .put("Statuses", JSONArray().apply { ids.forEach {
                                    put(JSONObject().put("SpeakerID", it).put("State", state).put("Alias", it).put("AvailableTrainingTimes", if (it == "S_exhausted") 0 else 3))
                                } }))
                        }
                        else -> error("Unexpected import metadata action: $action")
                    }
                } else {
                    check(request.url.encodedPath.endsWith("/get_voice")) { "Import must not train" }
                    if (importVoiceQueryFails) throw PersonalVoiceQueryFailure(
                        "音色查询权限不足：HTTP 403，请核对语音 API Key 与音色所属项目。")
                    JSONObject().put("speaker_id", body.getString("speaker_id")).put("status", 2)
                        .put("available_training_times", if (body.getString("speaker_id") == "S_exhausted") 0 else 3)
                        .put("speaker_status", JSONArray().put(JSONObject().put("model_type", 4)))
                }
            } else if (verifySlot) {
                check(!creationQueryFails) { "Synthetic creation query failure" }
                check(request.url.host == "open.volcengineapi.com") { "Validation must not upload or train" }
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                check(!body.has("audio"))
                val state = body.getString("State")
                val ids = if (state == creationRemoteState) creationRemoteIds else emptyList()
                JSONObject().put("Result", JSONObject().put("TotalCount", ids.size)
                    .put("Statuses", JSONArray().apply { ids.forEach {
                        put(JSONObject().put("SpeakerID", it).put("State", state).put("Alias", creationRemoteName.ifBlank { it })
                            .put("AvailableTrainingTimes", creationRemaining))
                    } }))
            } else {
                check(queryStatus != null) { "No implicit request" }
                JSONObject().put("code", 0).put("status", queryStatus).put("speaker_status", JSONArray())
            }
            AccountResponse(200, result.toString().toByteArray())
        }
        resources = VoiceAccountResources(PersonalVoices(index, transport),
            VoiceCatalogPreferences(VoiceCatalogSecretStore(instrumentation.targetContext)), transport)
        if (flow == "IMPORT" || verifySlot) {
            val preferences = resources.preferences
            preferences.save(account, "synthetic-import-ak", "synthetic-import-sk", "default")
            importAccountCleanup += { preferences.clear(account) }
        }
        beforePreferences = instrumentation.targetContext
            .getSharedPreferences("voice_account_control_secret_v1", 0).all.toMap()
        val visit = Any()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { key(visit) {
                VoiceAccountPanel(frozen, resources, VoiceAccountPreviewPort { _, listener ->
                    plays.incrementAndGet(); check(ready) { "No playback" }; listener.started()
                    VoiceAccountPreviewPort.Lease { stops.incrementAndGet() }
                },
                    isCurrent = { it == frozen }, onSelect = { _, _ -> error("No TTS selection") }, onBack = {},
                    stopPreviewStrictly = { true })
            } }
        } }
        awaitUniqueTag("voice-account-add")
        awaitNodeWindowFocus(node("voice-account-add"))
        if (flow == "LIST") {
            awaitUniqueTag("voice-menu:S_available")
            reveal("voice-menu:S_available", "豆包语音")
            return
        }
        val tag = if (flow == "IMPORT") "voice-account-import" else "voice-account-add"
        ui.waitUntil(5_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().size == 1 }
        node(tag).performClick()
        awaitUniqueTag(if (flow == "IMPORT") "page:导入已有声音" else "page:用录音制作声音")
    }

    private fun creationSlot(): SemanticsNodeInteraction {
        reveal("voice-create-sync-card", "用录音制作声音")
        return ui.onNode(hasText("选择音色名额") and hasAnyAncestor(hasTestTag("voice-create-sync-card")))
            .assertHasClickAction()
    }

    private fun nextSample(): SemanticsNodeInteraction {
        reveal("voice-create-next-sample-card", "用录音制作声音")
        return ui.onNode(hasText("下一步：选择录音") and hasAnyAncestor(hasTestTag("voice-create-next-sample-card")))
            .assertHasClickAction()
    }

    private fun importSlot(): SemanticsNodeInteraction {
        // The tab has the same title as the action row.
        dismissIme()
        return ui.onNode(hasText("选取我的名额") and hasClickAction() and !isSelectable()).scrollToVisible()
    }

    private fun manualImport() {
        dismissIme()
        ui.onNode(hasText("输入音色 ID") and isSelectable()).scrollToVisible().performClick().assertIsSelected()
    }

    private fun enterDraftName(value: String) {
        reveal("settings-field:声音名称", "用录音制作声音").performTextReplacement(value)
        awaitImeFrame(node("settings-field:声音名称"), visible = true)
        dismissIme()
        awaitImeFrame(node("settings-field:声音名称"), visible = false)
    }
    private fun openPicker() {
        creationSlot().performClick()
        awaitUniqueTag("voice-create-slot-picker")
        val picker = node("voice-create-slot-picker")
        awaitDialogEnter(picker)
        awaitNodeWindowFocus(picker)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("正在查询云端音色名额…").fetchSemanticsNodes().isEmpty()
        }
    }
    private fun revealCreationSlot(id: String): SemanticsNodeInteraction {
        val tag = "voice-create-slot:$id"
        node("voice-tone-list").scrollToDescendant(hasTestTag(tag))
        return node(tag).assertIsDisplayed()
    }

    private fun assertCreationSlotOrder(first: String, second: String) {
        revealCreationSlot(second)
        val before = node("voice-create-slot:$first").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val after = node("voice-create-slot:$second").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Expected $first above $second without overlap: $before / $after",
            before.height > 0f && after.height > 0f && before.bottom <= after.top)
    }

    private fun awaitPickerClosed(tag: String = "voice-create-slot-picker") {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
    }
    private fun backFromPicker(tag: String = "voice-create-slot-picker") {
        awaitNodeWindowFocus(node(tag))
        dismissIme()
        pressBack()
        awaitPickerClosed(tag)
    }
    private fun assertNoSideEffects(expectedRequests: Int = 0) {
        assertEquals(beforeIndex, index.readText())
        assertEquals(beforePreferences, instrumentation.targetContext
            .getSharedPreferences("voice_account_control_secret_v1", 0).all)
        assertEquals(expectedRequests, requests.get())
        assertEquals(0, plays.get())
        assertEquals(0, fixture.opens.get())
    }

    fun testSelectionUsesSharedSheetUpdatesDraftAndKeepsDisabledAndForeignQuotasOut() {
        mount(available = true, unavailable = true, secondAvailable = true)
        enterDraftName("draft name")
        openPicker()
        node("voice-create-slot-picker").assert(hasAnyAncestor(hasTestTag("chat-selection-sheet")))
        node("voice-create-slot:S_other_account").assertDoesNotExist()
        node("voice-create-slot:S_exhausted").assertIsNotEnabled().performTouchInput { click() }
        node("voice-create-slot-picker").assertExists()
        node("voice-create-slot:S_exhausted").assertIsNotSelected()
        for (slot in listOf("S_available", "S_exhausted", "S_second")) {
            revealCreationSlot(slot).assertIsNotSelected().assertHeightIsAtLeast(48.dp)
        }
        assertCreationSlotOrder("S_available", "S_exhausted")
        assertCreationSlotOrder("S_exhausted", "S_second")
        ui.onAllNodesWithContentDescription("关闭").assertCountEquals(0)
        for ((id, previous) in listOf("S_second" to "S_available", "S_available" to "S_second", "S_second" to "S_available")) {
            revealCreationSlot(id).performClick()
            awaitPickerClosed()
            creationSlot().assertTextContains(id, substring = true)
            openPicker()
            revealCreationSlot(id).assertIsSelected()
            revealCreationSlot(previous).assertIsNotSelected()
        }
        backFromPicker()
        awaitUniqueTag("page:用录音制作声音")
        reveal("settings-field:声音名称", "用录音制作声音").assertTextContains("draft name")
        openPicker()
        node("preview-dialog-viewport").performTouchInput { click(Offset(2f, 2f)) }
        awaitPickerClosed()
        awaitUniqueTag("page:用录音制作声音")
        reveal("settings-field:声音名称", "用录音制作声音").assertTextContains("draft name")
        node("voice-create-manual-card").assertDoesNotExist()
        reveal("settings-row:高级：新建后付费音色", "用录音制作声音").assertExists()
        assertNoSideEffects()
    }

    fun testPostpaidHidesSelectionAndFallbackAndNeedsNoSlotQuery() {
        mount(available = true)
        enterDraftName("postpaid voice")
        openPicker()
        node("voice-create-slot:S_available").performClick()
        awaitPickerClosed()
        reveal("settings-row:高级：新建后付费音色", "用录音制作声音").performClick()
        reveal("settings-switch:新建后付费音色", "用录音制作声音").performClick()
        node("settings-switch:新建后付费音色").assertIsOn()
        node("voice-create-sync-card").assertDoesNotExist()
        node("voice-create-manual-card").assertDoesNotExist()
        nextSample().performClick()
        awaitUniqueTag("voice-training-sample")
        assertNoSideEffects()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("voice-create-name-card")
        reveal("settings-switch:新建后付费音色", "用录音制作声音").performClick()
        reveal("voice-create-sync-card", "用录音制作声音").assertExists()
        reveal("voice-create-manual-card", "用录音制作声音").assertExists()
        nextSample().assertIsNotEnabled()
        assertNoSideEffects()
    }

    private fun enterManualSlot(id: String) {
        reveal("settings-row:备用方式：从控制台复制 ID", "用录音制作声音").performClick()
        reveal("settings-field:名额 ID", "用录音制作声音").performTextReplacement(id)
        dismissIme()
    }

    fun testManualInputHidesOtherSourcesAndClearingRestoresThemWithoutCopyingSelection() {
        mount(available = true)
        enterManualSlot("S_manual")
        node("voice-create-advanced-card").assertDoesNotExist()
        node("voice-create-sync-card").assertDoesNotExist()
        reveal("settings-field:名额 ID", "用录音制作声音").assertTextContains("S_manual")
            .performTextReplacement("")
        dismissIme()
        reveal("voice-create-advanced-card", "用录音制作声音").assertExists()
        reveal("voice-create-sync-card", "用录音制作声音").assertExists()
        openPicker()
        node("voice-create-slot:S_available").performClick()
        awaitPickerClosed()
        node("voice-create-manual-card").assertDoesNotExist()
        assertNoSideEffects()
    }

    fun testManualSlotIsVerifiedBeforeRecordingWithoutUploadOrSave() {
        mount(available = false, verifySlot = true)
        enterDraftName("manual voice")
        enterManualSlot("S_available")
        nextSample().performClick()
        awaitUniqueTag("voice-training-sample")
        assertNoSideEffects(expectedRequests = 4)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("voice-create-name-card")
        node("voice-create-sync-card").assertDoesNotExist()
        reveal("settings-field:名额 ID", "用录音制作声音").assertTextContains("S_available")
        assertNoSideEffects(expectedRequests = 4)
    }

    fun testSelectedClonedSlotPassesFreshVerificationAndKeepsItsId() {
        creationRemoteState = "Success"
        mount(available = true, ready = true, verifySlot = true)
        enterDraftName("overwrite voice")
        openPicker()
        node("voice-create-slot:S_available").performClick()
        awaitPickerClosed()
        nextSample().performClick()
        awaitUniqueTag("voice-training-sample")
        assertNoSideEffects(expectedRequests = 8)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("voice-create-name-card")
        creationSlot().assertTextContains("S_available", substring = true)
        node("voice-create-manual-card").assertDoesNotExist()
        assertNoSideEffects(expectedRequests = 8)
    }

    private fun awaitCreationRejected(message: String) {
        val toast = instrumentation.uiAutomation.executeAndWaitForEvent(
            { nextSample().performClick() },
            { it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && it.text.any { text -> text.toString() == message } },
            5_000)
        try { assertTrue(toast.text.any { it.toString() == message }) }
        finally { toast.recycle() }
        node("voice-training-sample").assertDoesNotExist()
        nextSample().assertIsEnabled()
    }

    fun testMissingManualSlotToastsAndKeepsDraftOnFirstStep() {
        mount(available = true, verifySlot = true)
        enterDraftName("missing manual")
        enterManualSlot("S_missing")
        awaitCreationRejected("没有该名额 ID")
        reveal("settings-field:名额 ID", "用录音制作声音").assertTextContains("S_missing")
        assertNoSideEffects(expectedRequests = 4)
    }

    fun testSelectedSlotRemovedFromCloudIsNotTrustedFromLocalCache() {
        mount(available = true, verifySlot = true)
        enterDraftName("stale selection")
        openPicker()
        node("voice-create-slot:S_available").performClick()
        awaitPickerClosed()
        creationRemoteIds = emptyList()
        awaitCreationRejected("没有该名额 ID")
        creationSlot().assertTextContains("S_available", substring = true)
        assertNoSideEffects(expectedRequests = 8)
    }

    fun testCloudExhaustionRejectsWithoutTreatingSlotAsMissing() {
        creationRemaining = 0
        mount(available = true, verifySlot = true)
        enterDraftName("exhausted")
        enterManualSlot("S_available")
        awaitCreationRejected("该名额正在制作、已锁定或次数已用完")
        assertNoSideEffects(expectedRequests = 4)
    }

    fun testCloudFailureDoesNotAdvanceOrClaimTheIdIsMissing() {
        creationQueryFails = true
        mount(available = true, verifySlot = true)
        enterDraftName("query failure")
        enterManualSlot("S_available")
        nextSample().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("名额校验失败", substring = true).fetchSemanticsNodes().size == 1 }
        node("voice-training-sample").assertDoesNotExist()
        ui.onAllNodesWithText("没有该名额 ID").assertCountEquals(0)
        assertNoSideEffects(expectedRequests = 1)
    }

    fun testCloudCloneAppearsWithoutImportAndRefreshDoesNotSaveOrTrain() {
        creationRemoteState = "Success"
        creationRemoteName = "以前复刻的声音"
        mount(available = false, verifySlot = true)
        enterDraftName("keep draft")
        openPicker()
        node("voice-create-slot:S_available").assertTextContains("以前复刻的声音", substring = true)
            .assertTextContains("训练成功", substring = true).assertHasClickAction()
        assertNoSideEffects(expectedRequests = 4)
        node("voice-create-slot:S_available").performClick()
        awaitPickerClosed()
        creationSlot().assertTextContains("S_available", substring = true)
        reveal("settings-field:声音名称", "用录音制作声音").assertTextContains("keep draft")
        creationRemoteIds = emptyList()
        openPicker()
        node("voice-create-slot:S_available").assertDoesNotExist()
        ui.onNode(hasText("云端暂无可用音色名额。") and
            hasAnyAncestor(hasTestTag("voice-create-slot-picker"))).assertIsDisplayed()
        assertNoSideEffects(expectedRequests = 8)
    }

    fun testCreationReopenFailureClearsOldRemoteCandidates() {
        creationRemoteState = "Success"
        mount(available = false, verifySlot = true)
        openPicker()
        node("voice-create-slot:S_available").assertExists()
        backFromPicker()
        creationQueryFails = true
        openPicker()
        node("voice-create-slot:S_available").assertDoesNotExist()
        ui.onNode(hasText("音色名额查询失败", substring = true) and
            hasAnyAncestor(hasTestTag("voice-create-slot-picker"))).assertExists()
        assertNoSideEffects(expectedRequests = 5)
    }

    fun testEmptyQuotasNavigateToSyncWithoutReadingOrSavingAndPreserveDraft() {
        mount(available = false)
        enterDraftName("keep draft")
        creationSlot().performClick()
        awaitUniqueTag("page:同步音色名额")
        node("voice-create-slot-picker").assertDoesNotExist()
        reveal("voice-sync-read-card", "同步音色名额")
        ui.onNodeWithText("读取我的名额").assertDoesNotExist()
        ui.onNodeWithText("前往配置账户").assertIsEnabled().performClick()
        awaitUniqueTag("page:声音复刻账户")
        // This fixture has no key-change callback. It only permits replacing the access pair.
        node("settings-field:声音复刻 API Key").assertIsNotEnabled()
        node("settings-field:AK").assertIsEnabled()
        node("settings-field:SK").assertIsEnabled()
        node("voice-account-save").assertIsNotEnabled()
        node("voice-account-compact").performClick()
        ui.onNode(hasText("AK / SK") and hasClickAction()).assertTextContains("未配置")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("page:同步音色名额")
        awaitNodeWindowFocus(node("voice-sync-read-card"))
        assertNoSideEffects()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("page:用录音制作声音")
        reveal("settings-field:声音名称", "用录音制作声音").assertTextContains("keep draft")
        nextSample().assertIsNotEnabled()
        assertNoSideEffects()
    }

    fun testOnlyExhaustedCloneStillAppearsButCannotBeSelectedOrSubmitted() {
        mount(available = false, unavailable = true, ready = true)
        enterDraftName("keep draft")
        openPicker()
        node("voice-create-slot:S_exhausted").assertIsNotEnabled().performTouchInput { click() }
        node("voice-create-slot-picker").assertExists()
        node("voice-create-slot:S_exhausted").assertIsNotSelected()
        node("voice-create-slot:S_other_account").assertDoesNotExist()
        backFromPicker()
        nextSample().assertIsNotEnabled()
        assertNoSideEffects()
    }

    fun testExistingSuccessfulCloneUsesOriginalQuotaWithoutSelectionSideEffects() {
        mount(available = true, ready = true)
        enterDraftName("replacement voice")
        openPicker()
        val card = node("voice-create-slot:S_available").assertIsEnabled()
        card.assertTextContains("剩余 3 次", substring = true)
        card.assertTextContains("再次制作消耗本名额次数并覆盖已有声音", substring = true)
        card.performClick()
        awaitPickerClosed()
        openPicker()
        node("voice-create-slot:S_available").assertIsSelected()
        backFromPicker()
        creationSlot().assertTextContains("S_available", substring = true)
        nextSample().assertIsEnabled()
        reveal("settings-field:声音名称", "用录音制作声音").assertTextContains("replacement voice")
        assertNoSideEffects()
    }

    fun testClonedVoiceAppearsBeforeUnusedQuotasAndActivatedVoiceRemainsVisibleButLocked() {
        mount(available = true, cloned = true)
        openPicker()
        revealCreationSlot("S_cloned").assertIsEnabled()
        revealCreationSlot("S_available").assertIsEnabled()
        assertCreationSlotOrder("S_cloned", "S_available")
        assertNoSideEffects()
        backFromPicker()
        mount(available = true, ready = true, active = true)
        openPicker()
        node("voice-create-slot:S_available").assertIsNotEnabled()
            .assertTextContains("已激活，无法再次制作", substring = true).performTouchInput { click() }
        node("voice-create-slot-picker").assertExists()
        node("voice-create-slot:S_available").assertIsNotSelected()
        assertNoSideEffects()
    }

    fun testImportUsesFreshCloudCardsAndKeepsNameAndExistingIdDraftWithoutSave() {
        mount(available = true, unavailable = true, secondAvailable = true, flow = "IMPORT")
        reveal("settings-field:备注名称（可空）", "导入已有声音").performTextReplacement("import draft")
        awaitImeFrame(node("settings-field:备注名称（可空）"), visible = true)
        dismissIme()
        awaitImeFrame(node("settings-field:备注名称（可空）"), visible = false)
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        node("voice-import-slot-picker").assert(hasAnyAncestor(hasTestTag("chat-selection-sheet")))
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("voice-import-slot:S_second").fetchSemanticsNodes().size == 1 }
        node("voice-import-slot:S_other_account").assertDoesNotExist()
        node("voice-import-slot:S_unused").assertDoesNotExist()
        node("voice-import-slot:S_training").assertDoesNotExist()
        node("voice-import-slot:S_exhausted").assertIsEnabled()
        node("voice-import-slot:S_second").assertHeightIsAtLeast(48.dp).performClick()
        awaitPickerClosed("voice-import-slot-picker")
        importSlot().assertTextContains("S_second", substring = true).performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("voice-import-slot:S_second").fetchSemanticsNodes().size == 1 }
        node("voice-import-slot:S_second").assertIsSelected()
        node("preview-dialog-viewport").performTouchInput { click(Offset(2f, 2f)) }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("voice-import-slot-picker").fetchSemanticsNodes().isEmpty() }
        reveal("settings-field:备注名称（可空）", "导入已有声音").assertTextContains("import draft")
        importSlot().assertTextContains("S_second", substring = true)
        manualImport()
        reveal("settings-field:已有音色 ID", "导入已有声音").assertTextContains("")
        reveal("settings-field:备注名称（可空）", "导入已有声音").assertTextContains("import draft")
        assertNoSideEffects(expectedRequests = 14)
    }

    fun testImportEmptyCloudKeepsTheSameSheetAndDoesNotReuseLocalRecords() {
        mount(available = false, flow = "IMPORT")
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        val empty = hasText("云端暂无可导入的已复刻声音。") and
            hasAnyAncestor(hasTestTag("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodes(empty).fetchSemanticsNodes().size == 1 }
        ui.onNode(empty).assertIsDisplayed()
        node("voice-import-slot:S_other_account").assertDoesNotExist()
        node("voice-import-slot:S_unused").assertDoesNotExist()
        node("voice-import-slot:S_training").assertDoesNotExist()
        assertNoSideEffects(expectedRequests = 4)
    }

    fun testImportFailedReopenClearsPreviouslyVerifiedCards() {
        mount(available = true, flow = "IMPORT")
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("voice-import-slot:S_available").fetchSemanticsNodes().size == 1 }
        node("voice-import-slot:S_available").assertIsEnabled()
        backFromPicker("voice-import-slot-picker")
        importQueryFails = true
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        val error = hasText("已复刻名额查询失败", substring = true) and
            hasAnyAncestor(hasTestTag("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodes(error).fetchSemanticsNodes().size == 1 }
        ui.onNode(error).assertIsDisplayed()
        node("voice-import-slot:S_available").assertDoesNotExist()
        assertNoSideEffects(expectedRequests = 6)
    }

    fun testImportQueryReasonSurvivesPickerAndRecoversAfterReopen() {
        mount(available = true, flow = "IMPORT")
        importVoiceQueryFails = true
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        val reason = hasText("音色查询权限不足：HTTP 403，请核对语音 API Key 与音色所属项目。") and
            hasAnyAncestor(hasTestTag("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodes(reason).fetchSemanticsNodes().size == 1 }
        ui.onNode(reason).assertIsDisplayed()
        ui.onNode(hasText("已复刻名额查询失败", substring = true) and
            hasAnyAncestor(hasTestTag("voice-import-slot-picker"))).assertDoesNotExist()
        node("voice-import-slot:S_available").assertDoesNotExist()
        backFromPicker("voice-import-slot-picker")
        importVoiceQueryFails = false
        importSlot().performClick()
        awaitUniqueTag("voice-import-slot-picker")
        awaitNodeWindowFocus(node("voice-import-slot-picker"))
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("voice-import-slot:S_available").fetchSemanticsNodes().size == 1 }
        node("voice-import-slot:S_available").assertIsEnabled()
        ui.onNode(reason).assertDoesNotExist()
        assertNoSideEffects(expectedRequests = 10)
    }

    private fun importDirectly(remark: String) {
        reveal("settings-field:备注名称（可空）", "导入已有声音").performTextReplacement(remark)
        manualImport()
        reveal("settings-field:已有音色 ID", "导入已有声音").performTextReplacement("S_available")
        dismissIme()
        ui.onNode(hasText("导入声音") and hasClickAction()).scrollToVisible().assertIsEnabled().performClick()
        ui.onNodeWithText("确认本次操作").assertDoesNotExist()
    }

    private fun assertImportedVoiceReadyForUse() {
        val voice = resources.voices.state.value.single { it.id == "S_available" }
        reveal("voice-menu:${voice.id}", "豆包语音")
        ui.onNode(hasText(voice.name) and isSelectable()).assertIsEnabled().assertHasClickAction()
        ui.onNodeWithText("确认音色，允许正式合成").assertDoesNotExist()
        assertTrue(voice.accepted)
        assertNotNull(resources.voices.selected(voice.id, frozen.speech()))
    }

    fun testImportWithoutRemarkExecutesDirectlyWithoutAliasOrClone() {
        mount(available = true, flow = "IMPORT")
        importDirectly("")
        val success = "声音已导入；没有重新制作。"
        ui.waitUntil(5_000) { ui.onAllNodesWithText(success).fetchSemanticsNodes().size == 1 }
        assertImportedVoiceReadyForUse()
        assertEquals(1, requests.get())
        assertEquals("remote name", remoteImportAlias)
        assertEquals(0, plays.get()); assertEquals(0, fixture.opens.get())
    }

    fun testImportWithRemarkOnlyNamesTheLocalRecord() {
        mount(available = true, flow = "IMPORT")
        importDirectly("我的备注")
        val success = "声音已导入；没有重新制作。"
        ui.waitUntil(5_000) { ui.onAllNodesWithText(success).fetchSemanticsNodes().size == 1 }
        assertImportedVoiceReadyForUse()
        assertEquals(1, requests.get()); assertEquals("remote name", remoteImportAlias)
        val voice = resources.voices.state.value.single { it.id == "S_available" }
        assertEquals("我的备注", voice.name)
        assertEquals(0, plays.get()); assertEquals(0, fixture.opens.get())
    }

    fun testLegacyPendingNameCanBeRenamedLocallyWithoutCredentialsOrRequests() {
        mount(available = true, flow = "LIST", ready = true, namePending = true)
        ui.onNode(hasText("名称待同步", substring = true)).assertDoesNotExist()
        assertNoSideEffects()
        node("voice-menu:S_available").performClick()
        awaitUniqueTag("voice-choice-dialog")
        awaitNodeWindowFocus(node("voice-choice-dialog"))
        node("settings-radio:查看状态").assertIsEnabled()
        node("settings-radio:重试名称同步").assertDoesNotExist()
        node("settings-radio:修改名称").assertIsEnabled().performClick()
        awaitUniqueTag("settings-field:声音名称")
        awaitNodeWindowFocus(node("settings-field:声音名称"))
        assertNoSideEffects()
        node("settings-field:声音名称").performTextReplacement("少女")
        awaitImeFrame(node("settings-field:声音名称"), visible = true)
        dismissIme()
        awaitImeFrame(node("settings-field:声音名称"), visible = false)
        ui.onNodeWithText("保存名称").scrollToVisible().assertIsEnabled().performClick()
        ui.waitUntil(5_000) { resources.voices.state.value.any { it.id == "S_available" && it.name == "少女" } }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("settings-field:声音名称").fetchSemanticsNodes().isEmpty() }
        awaitNodeTouchReady(node("page:豆包语音"))
        reveal("voice-menu:S_available", "豆包语音")
        ui.onNode(hasText("少女") and isSelectable()).assertIsDisplayed()
        assertEquals(0, requests.get()); assertEquals(0, plays.get()); assertEquals(0, fixture.opens.get())
        val voice = resources.voices.state.value.single { it.id == "S_available" }
        assertEquals(2, voice.status); assertFalse(voice.uncertain)
        val restarted = PersonalVoices(index, AccountHttpTransport { _, _ -> error("No request on restart") })
        restarted.load(); assertEquals("少女", restarted.state.value.single { it.id == "S_available" }.name)
        assertEquals(beforePreferences, instrumentation.targetContext.getSharedPreferences("voice_account_control_secret_v1", 0).all)
    }

    fun testLegacyPendingDoesNotChangeTheOrdinaryStatusQuery() {
        mount(available = true, flow = "LIST", ready = false, namePending = true, queryStatus = 2)
        node("voice-menu:S_available").performClick()
        awaitUniqueTag("voice-choice-dialog")
        awaitNodeWindowFocus(node("voice-choice-dialog"))
        node("settings-radio:查看状态").assertIsEnabled().performClick()
        ui.onNodeWithText("确认本次操作").assertDoesNotExist()
        ui.waitUntil(5_000) { requests.get() == 1 && resources.voices.state.value.any { it.id == "S_available" && it.status == 2 } }
        val voice = resources.voices.state.value.single { it.id == "S_available" }
        assertEquals("S_available", voice.name); assertFalse(voice.uncertain)
        ui.onNode(hasText("名称待同步", substring = true)).assertDoesNotExist()
        assertEquals(1, requests.get()); assertEquals(0, plays.get()); assertEquals(0, fixture.opens.get())
    }

    fun testRecordHasIconActionsThreeMenuChoicesAndQueryUpdatesSummary() {
        mount(available = true, flow = "LIST", ready = true, queryStatus = 1)
        val play = node("voice-preview:S_available").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            .assertContentDescriptionEquals("播放试听").fetchSemanticsNode().boundsInRoot
        val menu = node("voice-menu:S_available").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            .assertContentDescriptionEquals("音色菜单").fetchSemanticsNode().boundsInRoot
        assertTrue(menu.left >= play.right - 1f)
        // The shared preview button has visible text; the individual recording uses just its icon.
        node("voice-preview").assertTextContains("试听")
        ui.onAllNodes(hasText("试听") and !hasTestTag("voice-preview")).assertCountEquals(0)
        ui.onAllNodesWithText("更多", substring = false).assertCountEquals(0)
        ui.onNode(hasText("S_available") and isSelectable()).assertTextContains("训练成功", substring = true).assertIsDisplayed()
        assertNoSideEffects()
        node("voice-menu:S_available").performClick()
        awaitUniqueTag("voice-choice-dialog")
        awaitNodeWindowFocus(node("voice-choice-dialog"))
        node("settings-radio:查看状态").assertIsEnabled()
        node("settings-radio:移除本机记录").assertIsEnabled()
        ui.onAllNodes(hasAnyAncestor(hasTestTag("voice-choice-dialog")) and hasClickAction()).assertCountEquals(3)
        node("settings-radio:用于朗读").assertDoesNotExist()
        node("settings-radio:错误详情").assertDoesNotExist()
        node("settings-radio:查看状态").performClick()
        ui.onNodeWithText("确认本次操作").assertDoesNotExist()
        ui.waitUntil(5_000) { requests.get() == 1 && resources.voices.state.value.any { it.id == "S_available" && it.status == 1 } }
        ui.onNode(hasText("S_available") and isSelectable()).assertTextContains("训练中", substring = true).assertIsDisplayed()
        val disabledPreview = node("voice-preview:S_available").assertIsNotEnabled().assertContentDescriptionEquals("播放试听")
        disabledPreview.performTouchInput { click() }
        assertEquals(1, requests.get()); assertEquals(0, plays.get()); assertEquals(0, fixture.opens.get())
        assertEquals(beforePreferences, instrumentation.targetContext.getSharedPreferences("voice_account_control_secret_v1", 0).all)
    }

    fun testPlayIconStopsExistingPreviewAndUncertainRecordCannotBeRemoved() {
        mount(available = true, flow = "LIST", ready = true)
        node("voice-preview:S_available").performClick()
        ui.waitUntil(5_000) { plays.get() == 1 }
        node("voice-preview:S_available").assertContentDescriptionEquals("停止试听").performClick()
        ui.waitUntil(5_000) { stops.get() == 1 }
        node("voice-preview:S_available").assertContentDescriptionEquals("播放试听")
        assertEquals(beforeIndex, index.readText()); assertEquals(0, requests.get())
        mount(available = true, flow = "LIST", ready = true, uncertain = true)
        val disabledPreview = node("voice-preview:S_available").assertIsNotEnabled().assertContentDescriptionEquals("播放试听")
        disabledPreview.performTouchInput { click() }
        node("voice-menu:S_available").performClick()
        awaitUniqueTag("voice-choice-dialog")
        awaitNodeWindowFocus(node("voice-choice-dialog"))
        node("settings-radio:查看状态").assertIsEnabled()
        node("settings-radio:移除本机记录").assertIsNotEnabled().performTouchInput { click() }
        node("voice-choice-dialog").assertExists()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertEquals(beforeIndex, index.readText()); assertEquals(0, requests.get())
        assertEquals(1, plays.get()); assertEquals(1, stops.get())
    }

    override fun cleanupAfterLegacy() {
        try {
            importAccountCleanup.forEach { it() }
            roots.forEach { it.deleteRecursively() }
        } finally { super.cleanupAfterLegacy() }
    }
}
