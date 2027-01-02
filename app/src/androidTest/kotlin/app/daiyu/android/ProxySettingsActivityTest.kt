package app.daiyu.android

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.haptics.HapticDelivery
import app.daiyu.android.domain.haptics.HapticKind
import app.daiyu.android.domain.haptics.HapticPort
import app.daiyu.android.domain.haptics.HapticRequest
import app.daiyu.android.haptics.HapticsRuntime
import app.daiyu.android.haptics.LocalHapticSettingsStore
import app.daiyu.android.proxy.*
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.haptics.TouchHaptics
import app.daiyu.android.ui.screens.settings.DaiyuSettingsScreen
import java.io.File

class ProxySettingsActivityTest : WiredActivityTestCase() {
    private fun capture(name: String, sheet: Boolean = false): Bitmap {
        ui.waitForIdle()
        val image = (if (sheet) node("chat-selection-sheet") else ui.onRoot()).captureToImage().asAndroidBitmap()
        File(activity.filesDir, "proxy-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        return image
    }

    // Sample the empty side of the model list, below the controls and rows.
    private fun pageLuminance(image: Bitmap): Float =
        Color.luminance(image.getPixel(image.width / 20, image.height * 3 / 4))

    private fun assertNoPreviewControls() {
        ui.onNodeWithContentDescription("切换明暗模式", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("代鱼", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("色模式", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }
    fun testChannelPickerScrollsAndUsesIds() {
        val names = listOf("WorkBuddy 国内版", "WorkBuddy 国际版", "Qoder 国际版", "Qoder 国内版", "Cline", "ZCode", "TRAE")
        val providers = names.mapIndexed { index, name ->
            app.daiyu.android.proxy.ProxyProvider("test-$index", name, if (index == 5) "qr" else "browser",
                if (index in 2..4) "设备授权" else "网页授权", "credits")
        }
        val selected = mutableListOf<String>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyProviderSheet(providers, {}) { selected.add(it) }
                }
            }
        }
        ui.onNodeWithText("添加渠道").assertIsDisplayed()
        ui.onNodeWithText(names.first()).assertIsDisplayed()
        capture("providers", true)
        ui.onNodeWithText(names.last()).scrollToVisible().assertIsDisplayed()
        ui.onNodeWithText("添加渠道").assertIsDisplayed()
        capture("providers-tail", true)
        node("settings-row:${names.last()}").performClick()
        ui.runOnIdle { assertEquals(listOf("test-6"), selected) }
    }
    fun testPreparingDoesNotShowRunning() {
        val state = app.daiyu.android.proxy.ProxyState(busy = true, status = ProxyRuntime.PACKAGES)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.SettingsScaffoldPage("反代", {}) {
                        item {
                            app.daiyu.android.ui.screens.settings.SettingsCard {
                                app.daiyu.android.ui.screens.settings.ProxyPowerRow(state) { error("busy") }
                            }
                        }
                    }
                }
            }
        }
        node("proxy-power").assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText(ProxyRuntime.PACKAGES).assertIsDisplayed()
        capture("preparing")
    }
    private fun checkinStatus(): CreditStatus {
        val providers = listOf("buddy" to "WorkBuddy 国内版", "trae" to "TRAE", "qoder" to "Qoder 国际版",
            "qodercn" to "Qoder 国内版", "zcode" to "ZCode", "cline" to "Cline").map { (id, name) ->
            ProxyProvider(id, name, "browser", "网页授权", "credits")
        }
        val auto = org.json.JSONObject("""{"checkins":{"buddy":0,"trae":1}}""")
        return CreditStatus(false, false, false, 180, "", "UTC", "", emptyList(),
            creditChannels(auto, providers))
    }
    fun testCreditsScheduleEditor() {
        val diagnostic = "签到失败：领取积分 · 请求过频 · 业务码 9074（HTTP 200）"
        val status = checkinStatus().copy(history = listOf(
            CreditRun("01-01 02:42 · 自动 · TRAE · 示例", diagnostic),
            CreditRun("01-01 01:44 · 自动补签 · TRAE · 示例", "签到失败：复查到账 · 仍显示未签到（HTTP 200）")
        ))
        assertEquals(1, status.count)
        val commands = mutableListOf<Pair<String, String>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.SettingsScaffoldPage("积分自动化", {}) {
                        item {
                            app.daiyu.android.ui.screens.settings.ProxyCreditsPanel(
                                status, false,
                            ) { op, value -> commands.add(op to value) }
                        }
                    }
                }
            }
        }
        node("proxy-auto").assertIsOff()
        ui.onNodeWithText("TRAE").assertIsDisplayed()
        ui.onNodeWithText("1 个账号").assertIsDisplayed()
        ui.onNodeWithText("0 个账号").assertIsDisplayed()
        ui.onNodeWithText("立即跑一轮").performClick()
        ui.runOnIdle { assertEquals(listOf("credits_run" to ""), commands); commands.clear() }
        for (name in listOf("Cline", "Qoder 国际版", "Qoder 国内版", "ZCode", "托管节奏")) {
            ui.onNodeWithText(name).assertDoesNotExist()
        }
        ui.onNodeWithText(diagnostic).scrollToVisible().assertIsDisplayed()
        capture("credits")
        reveal("settings-row:轮询间隔", "积分自动化").performClick()
        ui.onNodeWithText("每日定点").assertDoesNotExist()
        ui.onNodeWithText("固定间隔轮询").assertDoesNotExist()
        node("credits-value").assert(hasText("180"))
        capture("schedule", true)
        node("credits-value").performTextReplacement("4")
        ui.onNodeWithContentDescription("保存").performClick()
        ui.onNodeWithText("间隔需在 5–1440 分钟之间").assertExists()
        node("credits-value").performTextReplacement("45")
        ui.onNodeWithContentDescription("保存").performClick()
        ui.runOnIdle { assertEquals(listOf("credits_interval" to "45"), commands) }
    }
    fun testNoEnvironmentDoesNotStart() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    DaiyuSettingsScreen(onBack = {}, onRoute = { error("not local") })
                }
            }
        }
        val entry = reveal("settings-row:反代", "设置")
        fun textStart(text: String) = ui.onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
        assertEquals("Proxy title aligns with neighboring settings", textStart("MCP 服务器"), textStart("反代"), 1f)
        assertEquals("Proxy summary aligns with neighboring settings", textStart("外部工具与服务连接"), textStart("本机转发与模型管理"), 1f)
        capture("settings")
        entry.performClick()
        node("proxy-power").assertIsOff()
        capture("home")
        node("proxy-power").performClick()
        ui.waitUntil(20000) { !ProxyRuntime.state.value.busy && ProxyRuntime.state.value.status == "需要 Linux 环境" }
        node("proxy-power").assertIsOff()
        assertFalse(ProxyRuntime.state.value.running)
        assertTrue(ProxyRuntime.state.value.channels.isEmpty())
        capture("missing")
        val usage = reveal("settings-row:用量统计", "反代")
        fun scroll() = node("page:反代").fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
        val offset = scroll()
        assertTrue("Must leave the top before testing return", offset > 0f)
        val top = usage.fetchSemanticsNode().boundsInRoot.top
        capture("before-back")
        usage.performClick()
        ui.onNodeWithText("暂无用量数据").assertIsDisplayed()
        ui.onNodeWithText("请求次数").assertDoesNotExist()
        capture("usage")
        ui.onNodeWithContentDescription(activity.getString(R.string.action_back)).performClick()
        fun assertRestored(name: String) {
            awaitUniqueTag("page:反代")
            ui.waitForIdle()
            capture(name)
            // Do not reveal/scroll on return: measure the real first visible position.
            assertEquals("$name: scroll", offset, scroll(), 1f)
            assertEquals("$name: usage Y", top, usage.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        }
        assertRestored("after-back")
        usage.performClick()
        awaitUniqueTag("page:用量统计")
        androidx.test.espresso.Espresso.pressBack()
        assertRestored("system-back")
    }

    // Controlled renderer data only: never installs accounts or starts an authorization flow.
    private fun fixture(
        running: Boolean = true,
        withCreditChart: Boolean = false,
        usageExample: Boolean = false,
        busy: () -> Boolean = { false },
        appearance: () -> AppearanceSettings = { AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT) },
    ): MutableList<Pair<String, String>> {
        val provider = ProxyProvider("buddy", "WorkBuddy 国内版", "browser", "网页授权", "credits")
        val other = ProxyProvider("qodercn", "Qoder 国内版", "device", "设备授权", "credits")
        val primary = ProxyChannel(provider, true, listOf(ProxyAccount("测试账号", "可用", "526", "••••7231")),
            listOf("workbuddy:alpha", "workbuddy:beta"), setOf("workbuddy:beta"))
        val secondary = ProxyChannel(other, true, emptyList(), emptyList())
        val trae = provider.copy(id = "trae", name = "TRAE")
        val channels = if (usageExample) listOf(primary, secondary, ProxyChannel(trae, true, emptyList(), emptyList()))
        else if (withCreditChart) listOf(
            primary.copy(accounts = listOf(ProxyAccount("A", "可用", "200.25"), ProxyAccount("B", "可用", "99.75"))),
            secondary.copy(accounts = listOf(ProxyAccount("C", "可用", "100"), ProxyAccount("D", "可用", "—"))),
            ProxyChannel(other.copy(id = "qoder", name = "Qoder 国际版"), true, listOf(ProxyAccount("E", "待授权", "—")), emptyList()),
            ProxyChannel(other.copy(id = "cline", name = "Cline", unit = "dollars"), true, listOf(ProxyAccount("F", "可用", "9000")), emptyList()),
        ) else listOf(primary, secondary)
        val days = listOf(3L, 9L, 7L, if (usageExample) 75L else 4L, 11L, 5L, if (usageExample) 111L else 8L)
        val state = if (!running) ProxyState() else ProxyState(running = true, status = "运行中", channels = channels,
            providers = channels.map { it.provider }, days = days, tokens = 800L, stream = 4L,
            week = days.mapIndexed { index, hits ->
                when {
                    usageExample && index == 3 -> GatewayDay(75, 5975000, mapOf("buddy" to 48L, "trae" to 27L),
                        emptyMap(), mapOf("buddy" to "12.5".toBigDecimal(), "trae" to "3.25".toBigDecimal()))
                    usageExample && index == 6 -> GatewayDay(111, 9050000, mapOf("buddy" to 74L, "trae" to 37L),
                        emptyMap(), mapOf("buddy" to "0".toBigDecimal(), "trae" to "158.6".toBigDecimal()))
                    index == 5 -> GatewayDay(2, 500, mapOf("buddy" to 5L), emptyMap(), mapOf("buddy" to "2.5".toBigDecimal()))
                    else -> GatewayDay(hits / 2, hits * 100, mapOf("buddy" to hits), mapOf("buddy" to 325L))
                }
            },
            poolSettings = PoolSettings(), strategy = "优先级", floor = "6.5", threshold = "24", logs = listOf(GatewayLog("11:12:23", provider.name, 200, 325),
                GatewayLog("10:21:04", "TRAE 国服", 0, 12, authIssueLabel("code_format", 0)),
                GatewayLog("09:03:21", "本机网关", 503, 52)))
        val commands = mutableListOf<Pair<String, String>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(appearance(), true) {
                    app.daiyu.android.ui.screens.settings.ProxyPages(state.copy(busy = busy()), {}) { op, value -> commands.add(op to value) }
                }
            }
        }
        awaitUniqueTag("page:反代")
        return commands
    }
    private fun follow(name: String, from: String = "反代") {
        reveal("settings-row:$name", from).performClick()
        ui.waitForIdle()
    }
    private fun previousPage() {
        ui.onNodeWithContentDescription(activity.getString(R.string.action_back)).performClick()
        ui.waitForIdle()
    }
    private fun closeOverlay() {
        androidx.test.espresso.Espresso.pressBack()
        ui.waitForIdle()
        node("chat-selection-sheet").assertDoesNotExist()
    }
    fun testPendingLoginSheet() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyLoginSheet(ProxyLogin("WorkBuddy 国内版", ""), false) {}
                }
            }
        }
        ui.onNodeWithText("停止等待").assertIsDisplayed()
        capture("login", true)
    }
    fun testAccountExpiryAndDefaultRenewal() {
        val now = System.currentTimeMillis()
        val usage = AccountUsage.read(org.json.JSONObject().put("sampled", now).put("expiry", now + 77_400_000L)
            .put("amount", 434).put("week_amount", 434).put("used", 1286.5).put("renewable", true)
            .put("token_expiry", now + 1_123_200_000L))
        val provider = ProxyProvider("trae", "TRAE", "browser", "网页授权", "credits")
        val accounts = listOf(ProxyAccount("夏日来信", "可用", "1534", "••••8088", usage),
            ProxyAccount("云间", "可用", "562", "••••7b19", usage.copy(expiry = now + 345_600_000L, amount = "120", weekAmount = "120")),
            ProxyAccount("初遇", "可用", "2000", "••••074e"))
        val channel = ProxyChannel(provider, true, accounts, listOf("trae:alpha"))
        val state = ProxyState(running = true, status = "运行中", channels = listOf(channel),
            providers = listOf(provider), days = List(7) { 0L }, poolSettings = PoolSettings())
        val commands = mutableListOf<Pair<String, String>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyPages(state, {}) { op, value -> commands.add(op to value) }
                }
            }
        }
        awaitUniqueTag("page:反代")
        follow("渠道管理")
        capture("trae-entry")
        ui.onNodeWithText("渠道设置").assertDoesNotExist()
        ui.onNodeWithText("TRAE 国服设置").assertDoesNotExist()
        previousPage()
        follow("分配策略")
        reveal("settings-switch:临期优先", "分配策略").performClick()
        ui.onNodeWithText("手动选号保护").assertDoesNotExist()
        follow("临期范围", "分配策略")
        ui.onNodeWithText("未来 24 至 168", substring = true).assertDoesNotExist()
        ui.onNodeWithText("保存").assertDoesNotExist()
        ui.onNodeWithContentDescription("取消").assertIsDisplayed()
        ui.onNodeWithContentDescription("保存").assertIsDisplayed()
        capture("trae-range", true)
        node("proxy-number").performTextReplacement("23")
        ui.onNodeWithContentDescription("保存").performClick()
        ui.onNodeWithText("请输入 24 至 168 之间的整数").assertExists()
        capture("trae-range-error", true)
        node("proxy-number").performTextReplacement("72")
        ui.onNodeWithText("请输入 24 至 168 之间的整数").assertDoesNotExist()
        ui.onNodeWithContentDescription("保存").performClick()
        ui.waitForIdle()
        assertEquals(listOf("policy_expiry_first" to "false", "policy_window_hours" to "72"), commands)
        previousPage()
        follow("渠道管理")
        follow("TRAE", "渠道管理")
        ui.onNodeWithText("TRAE 国服设置").assertDoesNotExist()
        capture("trae-detail")
        follow("账号池", "渠道详情")
        ui.onNodeWithText("434 积分 · 约 21 小时后到期").assertIsDisplayed()
        ui.onNodeWithText("8088", substring = true).assertDoesNotExist()
        capture("trae-accounts")
        node("proxy-account:夏日来信").performClick()
        ui.onNodeWithText("标识").assertDoesNotExist()
        ui.onNodeWithText("8088", substring = true).assertDoesNotExist()
        ui.onNodeWithText("累计已用积分").assertExists()
        ui.onNodeWithText("1286.5").assertExists()
        ui.onNodeWithText("7 天内到期").assertDoesNotExist()
        ui.onNodeWithText("提前 7 天").assertExists()
        capture("trae-usage", true)
    }

    fun testTraeNativeAndPaste() {
        val submitted = mutableListOf<String>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyLoginSheet(
                        ProxyLogin("TRAE", "登录后复制 127.0.0.1:18080 回调链接"), false,
                        paste = { submitted.add(it) }, cancel = {})
                }
            }
        }
        ui.onNodeWithText("提交回调").assertIsNotEnabled()
        capture("trae-login", true)
        val url = "http://127.0.0.1:18080/authorize?code=offline"
        node("proxy-login-callback").performTextInput(url)
        ui.onNodeWithText("提交回调").performClick()
        ui.runOnIdle { assertEquals(listOf(url), submitted) }
        com.example.traework2api.TraeAgentV5Upstream.selfCheck()
        val bridge = app.daiyu.android.terminal.TraeBridge
        check(bridge.allowFallback(false, false, "agent:http:503"))
        check(!bridge.allowFallback(true, false, "agent:http:503"))
        check(!bridge.allowFallback(false, true, "agent:silent"))
        check(!bridge.allowFallback(false, false, "agent:4008"))
        check(bridge.allowFallback(false, false, "agent:4011"))
        for (reason in listOf("4011", "4011_denied", "image_remote", "image_invalid", "image_too_many",
            "image_too_large", "1001", "1005", "4001", "4023", "content_security")) {
            check(bridge.terminalFrame("agent:$reason") == "error:rejected\n")
        }
        for (reason in listOf("429", "http:429", "3004", "4017")) {
            check(bridge.terminalFrame("agent:$reason") == "error:rate\n")
        }
        check(bridge.terminalFrame("agent:1008") == "error:quota\n")
        check(bridge.terminalFrame("agent:http:503") == "error:upstream\n")
        check(bridge.terminalFrame(null) == "data: [DONE]\n\n")
    }

    fun testPowerSwitchesRespectTouchPreferenceAndBusyLock() {
        val busy = mutableStateOf(false)
        val commands = fixture(busy = { busy.value })
        val context = instrumentation.targetContext
        val name = "proxy-feedback-${System.nanoTime()}"
        val store = LocalHapticSettingsStore(context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE))
        val feedback = mutableListOf<HapticKind>()
        val port = object : HapticPort {
            override fun play(request: HapticRequest): HapticDelivery {
                feedback.add(request.kind)
                return HapticDelivery.PLAYED
            }
            override fun cancel() = Unit
        }
        var runtime: HapticsRuntime? = null
        var registration: AutoCloseable? = null
        fun checkSwitch(tag: String, op: String) {
            val control = node(tag).assertIsDisplayed()
            for ((touch, locked) in listOf(true to false, false to false, true to true)) {
                ui.runOnIdle {
                    busy.value = locked
                    check(store.write(store.read().copy(touch = touch)))
                    commands.clear()
                    feedback.clear()
                }
                if (locked) control.assertIsNotEnabled() else control.assertIsEnabled()
                control.performTouchInput { click() }
                ui.runOnIdle {
                    assertEquals(if (locked) emptyList<String>() else listOf(op), commands.map { it.first })
                    assertEquals(if (touch && !locked) listOf(HapticKind.CLICK) else emptyList<HapticKind>(), feedback)
                }
            }
            ui.runOnIdle { busy.value = false }
        }
        try {
            mainThread {
                runtime = HapticsRuntime(store) { port }
                registration = TouchHaptics.install(checkNotNull(runtime))
            }
            checkSwitch("proxy-power", "toggle")
            follow("模型管理")
            checkSwitch("proxy-power:alpha", "model_power")
            assertEquals(0, fixture.opens.get())
        } finally {
            mainThread {
                registration?.close()
                runtime?.close()
                TouchHaptics.install((context.applicationContext as ChatApplication).hapticsRuntime)
            }
            context.deleteSharedPreferences(name)
        }
    }

    fun testCopyKeyAndBusySwitchColors() {
        val saving = mutableStateOf(false)
        val commands = fixture(busy = { saving.value })
        val key = node("proxy-copy-key").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("访问密钥").assertDoesNotExist()
        ui.onNodeWithText("••••••••").assertIsDisplayed()
        key.performClick()
        ui.runOnIdle { assertEquals(listOf("key" to ""), commands) }
        fun track(tag: String): Bitmap {
            ui.waitForIdle()
            val row = node(tag).captureToImage().asAndroidBitmap()
            val x = row.width * 3 / 4
            return Bitmap.createBitmap(row, x, 0, row.width - x, row.height)
        }
        val power = track("proxy-power")
        ui.runOnIdle { saving.value = true }
        key.assertIsNotEnabled()
        node("proxy-power").assertIsNotEnabled().assertIsOn()
        assertTrue("Power track must not dim while busy", power.sameAs(track("proxy-power")))
        ui.runOnIdle { saving.value = false }
        follow("模型管理")
        val on = "proxy-power:alpha"
        val off = "proxy-power:beta"
        val beforeOn = track(on)
        val beforeOff = track(off)
        node(on).performClick()
        ui.runOnIdle { saving.value = true }
        node(on).assertIsOn().assertIsNotEnabled()
        node(off).assertIsOff().assertIsNotEnabled()
        assertTrue("Tapped switch must not dim", beforeOn.sameAs(track(on)))
        assertTrue("Other switches must not dim", beforeOff.sameAs(track(off)))
        capture("models-saving")
        ui.runOnIdle { saving.value = false }
        node(on).assertIsEnabled().assertIsOn()
        node(off).assertIsEnabled().assertIsOff()
        assertTrue(beforeOn.sameAs(track(on)))
        assertTrue(beforeOff.sameAs(track(off)))
        ui.runOnIdle { assertEquals(listOf("key", "model_power"), commands.map { it.first }) }
    }
    fun testNestedChannelsAndModels() {
        val appearance = mutableStateOf(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT))
        val commands = fixture { appearance.value }
        node("proxy-refresh").assertIsDisplayed()
        capture("populated")
        follow("渠道管理")
        ui.onNodeWithContentDescription("添加渠道").assertIsDisplayed()
        capture("channels")
        follow("WorkBuddy 国内版", "渠道管理")
        ui.onNodeWithContentDescription("添加账号").assertIsDisplayed()
        ui.onNodeWithText("8").assertIsDisplayed()
        ui.onNodeWithText("325 ms").assertIsDisplayed()
        capture("detail")
        follow("账号池", "渠道详情")
        node("proxy-add").assertIsDisplayed()
        ui.onNodeWithText("7231", substring = true).assertDoesNotExist()
        ui.onNodeWithText("可用").assertDoesNotExist()
        capture("accounts")
        node("proxy-account:测试账号").performClick()
        ui.onNodeWithText("标识").assertDoesNotExist()
        ui.onNodeWithText("7231", substring = true).assertDoesNotExist()
        ui.onNode(hasText("剩余积分") and hasAnyAncestor(hasTestTag("chat-selection-sheet"))).assertIsDisplayed()
        ui.onNodeWithText("总额度").assertDoesNotExist()
        capture("account", true)
        closeOverlay()
        previousPage()
        follow("管理模型", "渠道详情")
        capture("models")
        node("proxy-power:alpha").assertIsOn()
        ui.onNodeWithText("已关闭").performClick()
        node("proxy-power:alpha").assertDoesNotExist()
        assertNoPreviewControls()
        val light = pageLuminance(capture("closed"))
        node("proxy-power:beta").assertIsOff().performClick()
        ui.runOnIdle { assertTrue(commands.isEmpty()) }
        node("proxy-model:buddy:workbuddy:beta").assertIsOff().performClick()
        closeOverlay()
        ui.runOnIdle { assertEquals(listOf("model" to "[\"buddy\",\"workbuddy:beta\",true]"), commands) }
        ui.runOnIdle { appearance.value = appearance.value.copy(themeMode = AppearanceThemeMode.DARK) }
        node("proxy-tab:2").assertIsSelected()
        assertNoPreviewControls()
        val dark = pageLuminance(capture("models-dark"))
        assertTrue("Model settings should follow app appearance: light=$light, dark=$dark", light > .8f && dark < .3f)
        previousPage()
        awaitUniqueTag("page:渠道详情")
    }
    fun testGroupedModelRoutes() {
        fun channel(id: String, name: String, models: List<String>, closed: Set<String> = emptySet()) =
            ProxyChannel(ProxyProvider(id, name, "browser", "网页授权", "credits"), true,
                listOf(ProxyAccount("示例", "可用", "100")), models, closed)
        val state = ProxyState(running = true, status = "运行中", days = List(7) { 0L }, channels = listOf(
            channel("buddy", "WorkBuddy 国内版", listOf("workbuddy:deepseek-v4-flash", "workbuddy:auto", "workbuddy:lab:v1")),
            channel("trae", "TRAE 国服", listOf("trae:deepseek-v4-flash", "trae:lab:v1"), setOf("trae:deepseek-v4-flash")),
            channel("workbuddy", "WorkBuddy 国际版", listOf("workbuddy:deepseek-v4-flash", "workbuddy:default"), setOf("workbuddy:default")),
            channel("cline", "Cline", listOf("cline:deepseek-v4-flash")).copy(enabled = false),
        ))
        assertEquals(listOf("deepseek-v4-flash", "auto", "lab:v1"), state.models)
        assertEquals("vendor:beta", ProxyModelRoute(state.channels.first().provider, "vendor:beta", true).modelId)
        val current = mutableStateOf(state)
        val commands = mutableListOf<Pair<String, String>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyPages(current.value, {}) { op, value -> commands.add(op to value) }
                }
            }
        }
        awaitUniqueTag("page:反代")
        follow("模型管理")
        val mid = "deepseek-v4-flash"
        val group = "proxy-group:$mid"
        val power = "proxy-power:$mid"
        val buddy = "proxy-model:buddy:workbuddy:$mid"
        val trae = "proxy-model:trae:trae:$mid"
        ui.onNodeWithText(mid).assertIsDisplayed()
        node(power).assertIsOn()
        node(trae).assertDoesNotExist()
        ui.onNodeWithText("workbuddy:auto").assertDoesNotExist()
        ui.onNodeWithText("auto").assertIsDisplayed()
        ui.onNodeWithText("lab:v1").assertIsDisplayed()
        capture("models-grouped")
        node(group).performClick()
        node("chat-selection-sheet").assertIsDisplayed()
        node(buddy).assertIsOn()
        node(trae).assertIsOff()
        capture("models-expanded", true)
        node(buddy).performClick()
        val changed = state.copy(channels = state.channels.map {
            if (it.provider.id == "buddy") it.copy(closed = setOf("workbuddy:$mid")) else it
        })
        ui.runOnIdle {
            assertEquals(listOf("model" to "[\"buddy\",\"workbuddy:$mid\",false]"), commands)
            current.value = changed
        }
        node(buddy).assertIsOff()
        closeOverlay()
        node(power).assertIsOn().performClick()
        ui.runOnIdle {
            assertEquals("model_power" to "[\"$mid\",false]", commands.last())
            current.value = changed.copy(pausedModels = setOf(mid))
            assertFalse(mid in current.value.models)
        }
        node("chat-selection-sheet").assertDoesNotExist()
        node(power).assertIsOff().performClick()
        ui.runOnIdle {
            assertEquals("model_power" to "[\"$mid\",true]", commands.last())
            current.value = changed
        }
        node(group).performClick()
        node(buddy).assertIsOff()
        node(trae).assertIsOff()
        node("proxy-model:workbuddy:workbuddy:$mid").assertIsOn()
        closeOverlay()
        node("proxy-tab:2").performClick()
        node(group).assertDoesNotExist()
        node("proxy-power:default").assertIsOff()
        node("proxy-tab:1").performClick()
        node(group).assertExists()
        node("proxy-search").performTextReplacement("TRAE 国服")
        node(group).assertExists()
        node("proxy-power:auto").assertDoesNotExist()
        node("proxy-search").performTextReplacement("workbuddy:auto")
        node(group).assertDoesNotExist()
        node("proxy-power:auto").assertIsOn()
    }

    fun testHomeCreditsBreakdown() {
        fixture(withCreditChart = true)
        ui.onNodeWithText("今日请求").assertIsDisplayed()
        ui.onNodeWithText("流式").assertDoesNotExist()
        ui.onNodeWithText("非流式").assertDoesNotExist()
        ui.onNodeWithText("已知总积分").assertIsDisplayed()
        node("proxy-credit-total").assertTextEquals("400")
        node("proxy-credit:qoder").assertDoesNotExist()
        node("proxy-credit:cline").assertDoesNotExist()
        val first = node("proxy-credit:buddy").assertIsDisplayed()
        val second = node("proxy-credit:qodercn").assertIsDisplayed()
        val firstWidth = first.fetchSemanticsNode().boundsInRoot.width
        val secondWidth = second.fetchSemanticsNode().boundsInRoot.width
        assertEquals("Chart width follows the 3:1 balance ratio", secondWidth * 3, firstWidth, 4f)
        capture("credits-overview")
        first.performTouchInput { longClick() }
        node("proxy-credit-tooltip").assertIsDisplayed()
        ui.onNodeWithText("WorkBuddy 国内版").assertIsDisplayed()
        ui.onNodeWithText("300 积分").assertIsDisplayed()
        ui.onNodeWithText("已知积分占比").assertIsDisplayed()
        ui.onNodeWithText("75%").assertIsDisplayed()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(activity.filesDir, "proxy-credits-tooltip.png").outputStream().use {
            check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        androidx.test.espresso.Espresso.pressBack()
        node("proxy-credit-tooltip").assertDoesNotExist()
        second.performTouchInput { longClick() }
        ui.onNodeWithText("Qoder 国内版").assertIsDisplayed()
        ui.onNodeWithText("100 积分").assertIsDisplayed()
        ui.onNodeWithText("25%").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        node("proxy-credit-tooltip").assertDoesNotExist()
        ui.onNodeWithText("今日请求").performTouchInput { click() }
        awaitUniqueTag("page:用量统计")
    }

    fun testNestedUsageAndDiagnostics() {
        fixture(usageExample = true)
        follow("用量统计")
        val token = ui.onNodeWithText("Token").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val credits = ui.onNodeWithText("积分").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val stream = ui.onNodeWithText("流式").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(token.right < credits.left && credits.right < stream.left)
        ui.onNodeWithText("158.6").assertIsDisplayed()
        ui.onAllNodesWithText("111").assertCountEquals(2)
        ui.onNodeWithText("0").assertIsDisplayed()
        fun checkChannelValue(text: String) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            ui.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertEquals(1, layouts.single().lineCount)
            assertFalse(layouts.single().hasVisualOverflow)
        }
        checkChannelValue("74 次 · 0 积分")
        checkChannelValue("37 次 · 158.6 积分")
        capture("week")
        node("proxy-day:3").performClick()
        ui.onNodeWithText("15.75").assertIsDisplayed()
        checkChannelValue("48 次 · 12.5 积分")
        checkChannelValue("27 次 · 3.25 积分")
        node("proxy-day:4").performClick()
        ui.onNodeWithText("11 次 · — 积分").assertIsDisplayed()
        node("proxy-day:5").performClick()
        ui.onNodeWithText("500").assertIsDisplayed()
        ui.onNodeWithText("2.5").assertIsDisplayed()
        ui.onNodeWithText("5 次 · 2.5 积分").assertIsDisplayed()
        ui.onNodeWithText("37 次 · 158.6 积分").assertDoesNotExist()
        capture("yesterday")
        follow("WorkBuddy 国内版", "用量统计")
        follow("连接诊断", "渠道详情")
        capture("health")
        follow("Qoder 国内版", "连接诊断")
        capture("pending")
        follow("账号池", "渠道详情")
        capture("accounts-empty")
        repeat(4) { previousPage() }
        node("proxy-day:5").assertIsSelected()
    }
    fun testPolicyAndLogs() {
        val commands = fixture()
        follow("分配策略")
        capture("policy")
        follow("停用阈值", "分配策略")
        capture("floor", true)
        node("proxy-number").performTextReplacement("9.75")
        ui.onNodeWithContentDescription("保存").performClick()
        follow("降级阈值", "分配策略")
        capture("lower", true)
        node("proxy-number").performTextReplacement("22")
        ui.onNodeWithContentDescription("取消").performClick()
        node("chat-selection-sheet").assertDoesNotExist()
        previousPage()
        follow("运行日志")
        capture("events")
        node("proxy-tab:2").performClick()
        node("proxy-log:0").performClick()
        assertEquals("授权码换票失败 HTTP 403", authIssueLabel("pkce", 403))
        assertEquals("授权码换票失败 HTTP 400：服务端原因未识别", authIssueLabel("pkce:private", 400))
        assertEquals("授权码换票失败 HTTP 400：请求参数异常", authIssueLabel("pkce:params", 400))
        ui.onNodeWithText("无法识别回调中的授权码，未发送换票请求").assertIsDisplayed()
        capture("event", true)
        closeOverlay()
        ui.onNodeWithText("清空记录").performClick()
        capture("clear", true)
        ui.runOnIdle { assertEquals(listOf("floor" to "9.75"), commands) }
        ui.onNodeWithText("确认清空").performClick()
        ui.runOnIdle { assertEquals("clear", commands.last().first) }
    }
    fun testAccessAndEmptyPages() {
        fixture(false)
        node("proxy-copy-key").assertIsNotEnabled()
        node("proxy-credit-total").assertTextEquals("—")
        follow("接入设置")
        assertNoPreviewControls()
        capture("access")
        for ((title, name) in listOf("访问范围" to "scope", "接口说明" to "docs", "监听端口" to "port")) {
            follow(title, "接入设置")
            capture(name, true)
            closeOverlay()
        }
        node("page:接入设置").performScrollToKey("bottom_spacer")
        ui.onNodeWithText("反代运行时始终记录", substring = true).assertIsDisplayed()
        node("settings-switch:记录运行日志").assertDoesNotExist()
        capture("access-logs")
        assertNoPreviewControls()
        previousPage()
        for ((title, name) in listOf("渠道管理" to "channels-empty", "模型管理" to "models-empty", "运行日志" to "events-empty", "连接诊断" to "health-off")) {
            follow(title)
            capture(name)
            previousPage()
        }
    }
}
