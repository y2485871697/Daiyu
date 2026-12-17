package app.daiyu.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.*
import app.daiyu.android.attachments.OpenAttachmentActivity
import app.daiyu.android.attachments.OpenedFileStore
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.platform.PlatformSafGrants
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Runs through the attachment sheet and the real ACTION_SEND receiver with a held model reply. */
class AttachmentEntriesDuringRunActivityTest : WiredActivityTestCase() {
    fun testParallelReplyElsewhereDoesNotBlockNewChatAttachments() = verifyEntries(parallel = true, standalone = true)
    fun testNonParallelReplyElsewhereDoesNotBlockAnotherChatAttachments() = verifyEntries(parallel = false, standalone = false)
    fun testCurrentReplyAllowsAllThreeEntriesAndKeepsItsNextDraft() = verifyEntries(parallel = true, standalone = false, sameOwner = true)

    fun testReferencesAndMediaStayInTheSameComposerDraft() = verifyEntries(parallel = true, standalone = false,
        sameOwner = true, mixedMedia = true)

    private fun verifyEntries(parallel: Boolean, standalone: Boolean, sameOwner: Boolean = false, mixedMedia: Boolean = false) {
        val context = instrumentation.targetContext
        val running = fixture.database.create("default")
        val target = when {
            standalone -> null
            sameOwner -> running
            else -> fixture.database.create("default")
        }
        val body = "unsent draft for attachment reproduction"
        val prompt = "only this text is submitted to the model"
        val initialDraft = if (sameOwner) prompt else body
        if (target != null) fixture.database.draft(target.id, initialDraft)
        awaitControl("initial editor ready") { !fixture.controller.dataBusy }
        mainThread {
            activity.select(target)
            if (target == null) retainedControls(activity).onTextChange(body)
        }
        assertDraft(initialDraft)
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
        val tree = Uri.parse("content://reference-fixture.invalid/tree/selected%20directory")
        val fixturePrefs = "attachment-test-${directory.name}"
        val persisted = CopyOnWriteArrayList<Uri>()
        val fixtureGrants = PlatformSafGrants(context.getSharedPreferences(fixturePrefs, 0),
            { persisted.toList() }, { assertTrue(persisted.addIfAbsent(it)) }, { persisted.remove(it); Unit },
            resolvePath = { _, folder -> if (folder) "/storage/emulated/0/Documents/test" else "/storage/emulated/0/Documents/$name" })
        // A synthetic picker result cannot create an Android system grant; substitute only the grant backend.
        // MainActivity still launches/settles the real contracts and persists the normal draft references.
        val grantsField = MainActivity::class.java.getDeclaredField("platformSaf\$delegate").apply { isAccessible = true }
        lateinit var oldGrantDelegate: Any
        mainThread {
            oldGrantDelegate = checkNotNull(grantsField.get(activity))
            grantsField.set(activity, lazyOf(fixtureGrants))
        }
        val launches = CopyOnWriteArrayList<String>()
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                val action = intent.action ?: return null
                val selected = when (action) {
                    Intent.ACTION_OPEN_DOCUMENT -> uri
                    Intent.ACTION_OPEN_DOCUMENT_TREE -> tree
                    else -> return null
                }
                launches += action
                val read = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                assertEquals(read, intent.flags and read)
                assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(selected).addFlags(read))
            }
        }
        instrumentation.addMonitor(picker)
        val model = fixture.session(holdSeconds = 120)
        val since = System.currentTimeMillis()
        val store = OpenedFileStore(context)
        try {
            if (sameOwner) node("chat-send").assertIsEnabled().performClick() else startRun(running, parallel)
            awaitControl("fixture model entered and send receipt settled") {
                model.entered.count == 0L && !fixture.controller.dataBusy && fixture.controller.textSendState() == null
            }
            val run = checkNotNull(fixture.controller.activeFor(running.id))
            assertEquals(run.runId, fixture.controller.active?.runId)
            assertEquals(if (sameOwner) run.runId else null, fixture.controller.activeFor(target?.id)?.runId)
            assertEquals(target?.id?.value, fixture.controller.preferences.getString("selected", null))
            if (sameOwner) {
                assertDraft("")
                mainThread { retainedControls(activity).onTextChange(body) }
                assertDraft(body)
                dismissIme()
            }
            assertEquals(body, draftOf(target))
            val sent = userMessages(running)
            val targetBefore = target?.let(::userMessages)
            if (sameOwner) {
                assertEquals(listOf(prompt), sent.single().blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
                assertEquals(listOf(prompt), fixture.histories.single().filter { it.role == Message.USER_ROLE }
                    .flatMap { it.blocks.filterIsInstance<MessageBlock.Text>().map { block -> block.text } })
            }

            // Image -> file reference -> video -> directory reference -> external share.
            val image = if (mixedMedia) {
                importDraftMedia(root, "image.png", "image/png") { content ->
                    val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
                    try { content.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                    finally { bitmap.recycle() }
                }
                draftImageHost().session.attachments.state.value.ready.single()
            } else null
            for ((index, pair) in pickerRoutes.withIndex()) {
                val (tag, route) = pair
                openPicker(tag)
                awaitEntry(since, route, "LAUNCH_REQUESTED")
                ui.waitUntil(10_000) { launches.size == index + 1 }
                awaitEntry(since, route, "DRAFT_ADDED")
                node("chat-reference:$index").assertIsDisplayed()
                assertEquals(run.runId, fixture.controller.activeFor(running.id)?.runId)
                if (mixedMedia && index == 0) {
                    val withFileReference = draftOf(target)
                    importDraftMedia(root, "clip.mp4", "video/mp4") { encodeOfflineBackupMp4(it) }
                    assertEquals(withFileReference, draftOf(target))
                    node("chat-reference:0").assertExists()
                }
            }
            val video = if (mixedMedia) fixture.controller.videoHost.state.items.single() as VideoChatHost.Item.Ready else null
            assertEquals(listOf(uri, tree), persisted.toList())
            assertEquals(setOf(uri, tree), fixtureGrants.grants().toSet())
            val afterPickers = draftOf(target)
            assertTrue(afterPickers.startsWith("$body\n文件引用（未读取）：/storage/emulated/0/Documents/$name\n"))
            assertTrue(afterPickers.contains("\n目录引用（未读取）：/storage/emulated/0/Documents/test\n"))
            mainThread {
                activity.startActivity(Intent(Intent.ACTION_SEND).setClass(activity, OpenAttachmentActivity::class.java)
                    .setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                    .apply { clipData = ClipData.newRawUri("fixture", uri) }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            awaitEntry(since, "EXTERNAL_OPEN", "COPY_FINISHED", count = 1)
            awaitEntry(since, "EXTERNAL_OPEN", "HANDOFF_QUEUED", count = 1)
            awaitEntry(since, "EXTERNAL_OPEN", "DRAFT_ADDED", count = 1)
            assertEquals("the original reply must still be live when the share is added",
                run.runId, fixture.controller.activeFor(running.id)?.runId)
            val draft = draftOf(target)
            val reference = draft.lineSequence().last { it.startsWith("文件引用（未读取）：") }
            val copyUri = Uri.parse(reference.substringAfter('：'))
            val copied = store.document(copyUri)
            assertEquals(uri, copyUri)
            assertEquals(name, copied.name)
            assertEquals("$afterPickers\n${copied.reference()}", draft)
            assertDraft(body)
            // The last chip can be outside the horizontal viewport. Scrolling invokes an animation
            // and can wait for live-reply UI idling past the model fixture's deadline.
            node("chat-reference:2").assertExists()
            fun assertMediaIntact() {
                if (image != null && video != null) {
                    assertEquals(listOf(image), draftImageHost().session.attachments.state.value.ready)
                    assertEquals(listOf(video), fixture.controller.videoHost.state.items)
                    node("image_attachments_item:${image.key.id}").assertExists()
                    node("video_attachments_item:${video.key}").assertExists()
                }
            }
            assertMediaIntact()
            assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT_TREE), launches.toList())
            assertEquals(run.runId, fixture.controller.activeFor(running.id)?.runId)
            assertEquals(1L, model.cancelled.count)
            assertEquals(sent, userMessages(running))
            assertEquals(targetBefore, target?.let(::userMessages))
            assertEquals(1, fixture.opens.get())
            if (sameOwner) {
                model.release.countDown()
                awaitControl("same reply finished without consuming the draft") { fixture.controller.activeFor(running.id) == null }
                assertEquals(draft, draftOf(target))
                assertMediaIntact()
                assertEquals(sent, userMessages(running))
                assertEquals(1, fixture.opens.get())
            }
            android.util.Log.i("AttachmentRunRepro", "All three added to draft: parallel=$parallel standalone=$standalone sameOwner=$sameOwner mixedMedia=$mixedMedia")
        } finally {
            model.release.countDown()
            instrumentation.removeMonitor(picker)
            RuntimeDiagnostics.enabled = originalDiagnostics
            mainThread { grantsField.set(activity, oldGrantDelegate) }
            context.deleteSharedPreferences(fixturePrefs)
            directory.deleteRecursively()
        }
    }

    private fun draftImageHost(): ImageChatHost = MainActivity::class.java.getDeclaredMethod("getImageHost")
        .apply { isAccessible = true }.invoke(activity) as ImageChatHost

    // Bypass only the system pickers for media; both hosts still copy, validate and publish real media.
    private fun importDraftMedia(root: File, name: String, mime: String, write: (File) -> Unit) {
        val directory = File(root, UUID.randomUUID().toString()).apply { check(mkdirs()) }
        try {
            val content = File(directory, "content").also(write)
            File(directory, "metadata.json").writeText(JSONObject().put("name", name).put("mime", mime)
                .put("size", content.length()).toString())
            val uri = Uri.Builder().scheme("content").authority("${activity.packageName}.opened.attachments")
                .appendPath(directory.name).build()
            val images = draftImageHost()
            val videos = fixture.controller.videoHost
            val image = mime.startsWith("image/")
            mainThread {
                if (image) {
                    images.requestSelection(images.session.attachments.state.value.draft) { }
                    assertTrue(images.selecting)
                    images.picked(listOf(uri))
                } else assertTrue(videos.picked(checkNotNull(videos.requestSelection()), listOf(uri)))
            }
            awaitControl("$mime imported into the draft") {
                if (image) images.session.attachments.state.value.ready.size == 1
                else videos.state.items.singleOrNull() is VideoChatHost.Item.Ready
            }
        } finally { directory.deleteRecursively() }
    }

    private fun draftOf(target: Conversation?): String = if (target == null) fixture.database.draft()
        else fixture.database.conversations().single { it.id == target.id }.draft

    private fun userMessages(conversation: Conversation) = fixture.database.messages(conversation.id)
        .map { it.second }.filter { it.role == Message.USER_ROLE }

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
