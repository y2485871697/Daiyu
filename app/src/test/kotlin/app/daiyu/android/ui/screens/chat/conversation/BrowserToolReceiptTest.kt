package app.daiyu.android.ui.screens.chat.conversation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BrowserToolReceiptTest {
    @Test fun browserCloseCardShowsOnlyTheConfirmedClosedTab() {
        val args = """{"action":"close_tab"}"""
        fun card(result: String?) = ToolCardPresentations.presentForChat("browser_write", args, result)
        val result = JSONObject()
            .put("text", """{"closedTabId":1,"currentTabId":0}""")
            .put("browser_control", JSONObject().put("revision", 2)).toString()
        assertEquals("关闭标签页", card(result).title)
        assertEquals("已关闭标签页 · Tab 1", card(result).summary)
        assertFalse(card(null).summary.contains("已关闭标签页"))
        assertFalse(card("""{"error":"BROWSER_TAKEN_OVER"}""").summary.contains("已关闭标签页"))
        assertFalse(card(JSONObject(result).put("ok", false).toString()).summary.contains("已关闭标签页"))
    }

    @Test fun browserNavigationShowsTheLandedAddressAndKeepsRedirectDetailsRedacted() {
        val requested = "https://user:password@start.invalid/find?token=request-secret#start"
        val landed = "https://end.invalid/very/long/article/path?auth=result-secret#end"
        val args = JSONObject().put("action", "navigate").put("url", requested).toString()
        val result = JSONObject().put("text", "Navigated to $landed\n  Title: 页面标题\nDialog dismissed").toString()
        val body = toolBodyLayout("browser", ToolCardPresentations.presentForChat("browser_write", args, result).details)
        val page = body.browser as BrowserToolReceipt.Navigation
        assertEquals("页面标题\n页面地址：https://end.invalid/very/long/article/path\n请求地址：https://start.invalid/find\nDialog dismissed", page.document.text)
        assertTrue(body.inputs.isEmpty())
        assertTrue(body.documents.isEmpty())
        assertNull(body.prose)
    }

    @Test fun browserNavigationDoesNotRepeatSameAddressOrInventASuccessFromTheRequest() {
        val args = """{"action":"navigate","url":"https://site.invalid/page"}"""
        fun body(result: String?) = toolBodyLayout("browser", ToolCategoryDetails.project("browser", args, result))
        val receipt = body("""{"url":"https://site.invalid/page","title":"Site","text":"Navigated to https://site.invalid/page"}""")
        assertEquals("Site\n页面地址：https://site.invalid/page", (receipt.browser as BrowserToolReceipt.Navigation).document.text)
        assertNull(body(null).browser)
        assertNull(body("""{"ok":false,"text":"Navigated to https://site.invalid/page"}""").browser)
    }

    @Test fun browserBodyRemovesOnlyTheValidTrailingPaginationRecordFromTheDisplay() {
        val bodyText = "第一段\n[body offset=0 returned=0 total=0 next_offset=none; UTF-16 chars]\n第二段"
        val trailer = "[body offset=40 returned=${bodyText.length} total=200 next_offset=${40 + bodyText.length}; UTF-16 chars]"
        val raw = "$bodyText\n$trailer"
        val result = JSONObject().put("text", raw).toString()
        for (action in listOf("get_readable", "get_text")) {
            val args = JSONObject().put("action", action).put("offset", 40).toString()
            val details = ToolCategoryDetails.project("browser", args, result)
            val layout = toolBodyLayout("browser", details)
            val receipt = layout.browser as BrowserToolReceipt.Body
            assertEquals(bodyText, receipt.document.text)
            assertTrue(receipt.moreAvailable)
            assertFalse(receipt.document.code)
            assertTrue(layout.documents.isEmpty())
            assertEquals(raw, details.rich.documents.single().text)
        }
    }

    @Test fun browserBodyKeepsEmptyAndCompletePagesDistinctFromInvalidOrUnrelatedText() {
        fun layout(text: String, action: String = "get_text") = toolBodyLayout("browser", ToolCategoryDetails.project(
            "browser", JSONObject().put("action", action).toString(), JSONObject().put("text", text).toString()))
        val empty = layout("\n[body offset=3 returned=0 total=0 next_offset=none; UTF-16 chars]").browser as BrowserToolReceipt.Body
        assertEquals("", empty.document.text)
        assertFalse(empty.moreAvailable)
        val complete = "短文\n[body offset=0 returned=2 total=2 next_offset=none; UTF-16 chars]"
        assertEquals("短文", (layout(complete).browser as BrowserToolReceipt.Body).document.text)
        val inconsistent = "正文\n[body offset=4 returned=2 total=13 next_offset=12; UTF-16 chars]"
        assertEquals(inconsistent, (layout(inconsistent).browser as BrowserToolReceipt.Body).document.text)
        assertEquals(complete, layout(complete, "execute_js").documents.single().text)
    }
}
