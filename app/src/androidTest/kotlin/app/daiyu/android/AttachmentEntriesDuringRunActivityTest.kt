package app.daiyu.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import app.daiyu.android.attachments.OpenAttachmentActivity
import app.daiyu.android.attachments.OpenedFileStore
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.Conversation
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Runs through the attachment sheet and the real ACTION_SEND receiver with a held model reply. */
class AttachmentEntriesDuringRunActivityTest : WiredActivityTestCase() {
    fun testParallelReplyElsewhereDoesNotBlockNewChatAttachments() = verifyEntries(parallel = true, standalone = true)
    fun testNonParallelReplyElsewhereDoesNotBlockAnotherChatAttachments() = verifyEntries(parallel = false, standalone = false)
    fun testCurrentConversationRunStillBlocksAllThreeEntries() = verifyEntries(parallel = false, standalone = false, sameOwner = true)

    private fun verifyEntries(parallel: Boolean, standalone: Boolean, sameOwner: Boolean = false) {
        val context = instrumentation.targetContext
        val running = fixture.database.create("default")
        val target = when {
            standalone -> null
            sameOwner -> running
            else -> fixture.database.create("default")
        }
        val body = "unsent draft for attachment reproduction"
        if (target != null) fixture.database.draft(target.id, body)
        awaitControl("initial editor ready") { !fixture.controller.dataBusy }
        mainThread {
            activity.select(target)
            if (target == null) retainedControls(activity).onTextChange(body)
        }
        assertDraft(body)
        dismissIme()
        val originalDiagnostics = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.enabled = true
        val root = File(context.filesDir, "opened-attachments")
        val directory = File(root, UUID.randomUUID().toString()).apply { check(mkdirs()) }
        val name = "share-repro-${directory.name}.txt"
        val uri = Uri.Builder().scheme("content").authority("${context.packageName}.opened.attachments")
            .appendPath(directory.name).build()
        val content = File(directory, "content").apply { writeText("local fixture; never sent to a model") }
        File(directory, "metadata.json").writeText(JSONObject().put("name", name).put("mime", "text/plain")
            .put("size", content.length()).toString())
        val launches = CopyOnWriteArrayList<String>()
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                val action = intent.action ?: return null
                if (action != Intent.ACTION_OPEN_DOCUMENT && action != Intent.ACTION_OPEN_DOCUMENT_TREE) return null
                launches += action
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(picker)
        val model = fixture.session(holdSeconds = 120)
        val since = System.currentTimeMillis()
        var acceptedCopy: OpenedFileStore.Document? = null
        val store = OpenedFileStore(context)
        try {
            startRun(running, parallel)
            awaitControl("background model entered and stays active") { model.entered.count == 0L && !fixture.controller.dataBusy }
            val run = checkNotNull(fixture.controller.activeFor(running.id))
            assertEquals(run.runId, fixture.controller.active?.runId)
            assertEquals(if (sameOwner) run.runId else null, fixture.controller.activeFor(target?.id)?.runId)
            assertEquals(target?.id?.value, fixture.controller.preferences.getString("selected", null))
            val before = draftOf(target)
            if (!sameOwner) assertEquals(body, before)
            val messages = if (sameOwner) null else target?.let { fixture.database.messages(it.id) }

            for ((index, pair) in pickerRoutes.withIndex()) {
                val (tag, route) = pair
                openPicker(tag)
                if (sameOwner) {
                    awaitEntry(since, route, "LAUNCH_BLOCKED", "ACTIVE_RUN")
                    assertTrue("$route must not launch against its own active run", launches.isEmpty())
                } else {
                    awaitEntry(since, route, "LAUNCH_REQUESTED")
                    ui.waitUntil(10_000) { launches.size == index + 1 }
                    awaitEntry(since, route, "RESULT_CANCELLED")
                }
            }
            mainThread {
                activity.startActivity(Intent(Intent.ACTION_SEND).setClass(activity, OpenAttachmentActivity::class.java)
                    .setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                    .apply { clipData = ClipData.newRawUri("fixture", uri) }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            awaitEntry(since, "EXTERNAL_OPEN", "COPY_FINISHED", count = 1)
            awaitEntry(since, "EXTERNAL_OPEN", "HANDOFF_QUEUED", count = 1)
            if (sameOwner) {
                awaitEntry(since, "EXTERNAL_OPEN", "CHAT_BLOCKED", "ACTIVE_RUN")
                assertEquals(before, draftOf(target))
            } else {
                awaitEntry(since, "EXTERNAL_OPEN", "DRAFT_ADDED", count = 1)
                val draft = draftOf(target)
                val reference = draft.lineSequence().single { it.startsWith("文件引用（未读取）：") }
                val copyUri = Uri.parse(reference.substringAfter('：'))
                val copied = store.document(copyUri)
                acceptedCopy = copied
                assertFalse(uri == copyUri)
                assertEquals(name, copied.name)
                assertEquals("$before\n${copied.reference()}", draft)
                assertDraft(before)
                node("chat-reference:0").assertIsDisplayed()
                assertEquals(messages, target?.let { fixture.database.messages(it.id) })
                assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT_TREE), launches.toList())
            }
            assertEquals(run.runId, fixture.controller.activeFor(running.id)?.runId)
            assertEquals(1L, model.cancelled.count)
            assertEquals(1, fixture.opens.get())
            android.util.Log.i("AttachmentRunRepro", "All three verified: parallel=$parallel standalone=$standalone sameOwner=$sameOwner")
        } finally {
            model.release.countDown()
            instrumentation.removeMonitor(picker)
            RuntimeDiagnostics.enabled = originalDiagnostics
            acceptedCopy?.let(store::remove)
            directory.deleteRecursively()
        }
    }

    private fun draftOf(target: Conversation?): String = if (target == null) fixture.database.draft()
        else fixture.database.conversations().single { it.id == target.id }.draft

    private fun startRun(running: Conversation, parallel: Boolean) {
        val prompt = "run in a different chat"
        if (!parallel) {
            assertEquals(running.id, fixture.controller.send(running, prompt)?.id)
            return
        }
        val ticket = ChatController.TextSendTicket()
        val result = AtomicReference<ChatController.TextSendResult>()
        fixture.database.draft(running.id, prompt)
        mainThread {
            assertTrue(fixture.controller.sendText(running, 1, 1, prompt, ticket) {
                fixture.controller.acknowledgeTextSend(ticket)
                result.set(it)
            })
        }
        awaitControl("unrelated parallel send accepted") { result.get() != null }
        assertTrue(result.get() is ChatController.TextSendResult.Accepted)
    }

    private fun openPicker(tag: String) {
        node("chat-attach").assertIsEnabled().performClick()
        awaitUniqueTag("chat-attachment:$tag")
        node("chat-attachment:$tag").assertIsDisplayed().performClick()
    }

    private fun awaitEntry(since: Long, route: String, phase: String, reason: String? = null, count: Int? = null) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 8_000L
        var observed = emptyList<JSONObject>()
        do {
            val trace = RuntimeDiagnostics.export()
            observed = (0 until trace.length()).map(trace::getJSONObject)
                .filter { it.optString("stage") == "ATTACHMENT_ENTRY" && it.optLong("time_ms") >= since }
                .mapNotNull { it.optJSONObject("attachment") }.filter { it.optString("route") == route }
            if (observed.any { it.optString("phase") == phase && (reason == null || it.optString("reason") == reason) &&
                    (count == null || it.optInt("count", -1) == count) }) return
            // Wait for the real sheet exit callback to be delivered, not just the click semantics.
            ui.waitForIdle()
            Thread.sleep(50)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        fail("Expected $route $phase reason=$reason count=$count; observed=$observed")
    }

    private val pickerRoutes = listOf("ATTACH_FILE" to "FILE_PICKER", "ATTACH_FOLDER" to "FOLDER_PICKER")
}
