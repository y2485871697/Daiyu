package app.daiyu.android

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.SemanticsActions
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicInteger
import app.daiyu.android.model.ProviderProtocol

class SettingsProductActivityTest : WiredActivityTestCase() {
    fun testBackupPageHasOnlyTwoActionsAndImportUsesSinglePicker() {
        setDraft("product backup unsent")
        val before = fixture.database.exportBackup()
        openSettings()
        node("settings-search").assertDoesNotExist()
        reveal("settings-row:数据备份", "设置").performClick()
        reveal("backup-export", "备份与导入").assertExists().assertIsEnabled()
        reveal("backup-import", "备份与导入").assertExists().assertIsEnabled()
        for (title in listOf("导出精简备份", "导出完整备份", "导入精简备份", "导入完整备份",
            "打开旧版兼容资料库", "预览模型配置", "恢复配置"))
            node("settings-row:$title").assertDoesNotExist()
        val launches = AtomicInteger()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_OPEN_DOCUMENT) return null
                assertEquals("*/*", intent.type)
                assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
                assertEquals(listOf("application/json", "application/zip", "application/octet-stream", "text/plain"),
                    intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
                launches.incrementAndGet()
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, Intent())
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            reveal("backup-import", "备份与导入").performClick()
            ui.waitUntil(5_000) { launches.get() == 1 }
            ui.waitForIdle()
            assertEquals(1, launches.get())
            node("dialog-confirm").assertDoesNotExist()
        } finally { instrumentation.removeMonitor(monitor) }
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        backToChat(activity)
        assertDraft("product backup unsent")
    }

    fun testProductModelFormExcludesDeviceToolsAndCancelsCacheDuration() {
        setDraft("product models unsent")
        val savedSettings = fixture.settings.load().copy(protocol = ProviderProtocol.MESSAGES)
        fixture.settings.save(savedSettings, protocolChangeAuthorized = true)
        val before = fixture.database.exportBackup()
        openModels()
        for (title in listOf("电量查询", "设备状态查询"))
            node("settings-switch:$title").assertDoesNotExist()
        node("settings-field:自定义请求体").assertDoesNotExist()
        cacheRetention("1h")
        cacheRetention("none", change = true)
        node("model-body-fields").assertDoesNotExist()
        node("model-body-field-add").assertDoesNotExist()
        node("model-body-fields-list").assertDoesNotExist()
        node("model-body-field-editor-list").assertDoesNotExist()
        node("settings-switch:Provider 托管网页搜索").assertDoesNotExist()
        assertEquals(savedSettings, fixture.settings.load())
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        backToChat(activity); assertDraft("product models unsent")
        openModels()
        cacheRetention("1h")
        assertEquals(savedSettings, fixture.settings.load())
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        backToChat(activity)
        assertDraft("product models unsent")
    }
}
