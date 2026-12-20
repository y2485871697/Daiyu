package app.daiyu.android

import android.test.InstrumentationTestCase
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.media.video.VideoAttachmentOwner
import app.daiyu.android.model.DirectMediaPlan
import app.daiyu.android.model.DirectMediaRoute
import app.daiyu.android.model.ResponsesRequest
import app.daiyu.android.model.catalog.CatalogMediaInputs
import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** No provider connections. Exercise the controller handoff in addition to the wire fixtures. */
@Suppress("DEPRECATION")
class ControllerResponsesVideoTraceTest : InstrumentationTestCase() {
    private val settings = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic-key", false)

    fun testDraftOriginalBoundAtRealSessionOpen() {
        val plan = AtomicReference<DirectMediaPlan?>()
        val actual = AtomicReference<ModelSettings>()
        val fixture = RunControlFixture(instrumentation.targetContext, initialSettings = settings,
            onSession = { provider, _, context -> actual.set(provider.asModelSettings()); plan.set(context.directMedia) })
        val text = "watch"
        val editor = ControllerVideoEditor(null, 1, 1, text, true)
        val ui = object : ControllerVideoUi { override fun editor() = editor }
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            val clip = File(fixture.application.filesDir, "trace-fixture.mp4")
            encodeOfflineBackupMp4(clip)
            val owner = VideoAttachmentOwner(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            val video = fixture.controller.videoAttachments.store.import(owner, clip.inputStream())
            fixture.database.draft(text)
            val request = VideoDraftRequest(null, owner, 7, text, listOf(video))
            val receipt = AtomicReference<VideoDraftReceipt?>()
            val session = fixture.session(holdSeconds = 60)
            controlMain {
                fixture.controller.attachVideoUi(ui)
                assertTrue(fixture.controller.sendVideos(null, request, editor) { result, _ -> receipt.set(result) })
            }
            assertTrue(session.entered.await(20, TimeUnit.SECONDS))
            awaitControl("accepted video") { receipt.get() != null }
            assertEquals(VideoDraftOutcome.ACCEPTED, receipt.get()?.outcome)
            val history = fixture.histories.single()
            val bound = checkNotNull(checkNotNull(plan.get()).forHistory(actual.get(), history))
            assertTrue(bound.responseVideos.single().open().use { it.readBytes() }.contentEquals(clip.readBytes()))
            val body = ResponsesRequest.history(history, direct = bound).toString()
            assertTrue(body.contains("input_video_reference"))
            assertFalse(body.contains("视频没有直接上传"))
            controlMain { fixture.controller.acknowledgeVideoSend(request) }
            session.release.countDown()
            awaitControl("completed") { fixture.controller.active == null }
        } finally {
            controlMain { fixture.controller.detachVideoUi(ui) }
            fixture.close()
        }
    }

    private fun video(id: String, size: Long) = MessageVideoReference(MessageVideoOwner("room", id),
        UUID.randomUUID().toString(), "video/mp4", size, "a".repeat(64), 842, 1080, 2344)
    private fun row(ref: MessageVideoReference) = Message(MessageId(ref.owner.messageId), ConversationId("room"),
        RunId("run-${ref.owner.messageId}"), Message.USER_ROLE, listOf(MessageBlock.Text("user", "watch"),
            MessageVideoBlockCodec.fromAsset(ref)), RunStatus.COMPLETED)

    fun testPreviousOversizedVideoDoesNotConsumeCurrentBudget() {
        val old = video("old", 19533309)
        val current = video("current", 819183)
        val events = mutableListOf<DiagnosticEvent>()
        val direct = checkNotNull(DirectMediaPlan.capture(settings, row(current), { error("open") },
            { error("open") }, { events.add(it) }))
        val rows = videoFileModelHistory(listOf(row(old), row(current)), listOf(old, current).map {
            ControllerVideoFile(it.owner, it, "/workspace/${it.owner.messageId}", "/host/${it.owner.messageId}")
        })
        val input = ResponsesRequest.history(rows, direct = checkNotNull(direct.forHistory(settings, rows)))
        assertTrue(input.getJSONObject(0).toString().contains("视频没有直接上传"))
        assertFalse(input.getJSONObject(0).toString().contains("input_video_reference"))
        assertTrue(input.getJSONObject(1).toString().contains("input_video_reference"))
        assertFalse(input.getJSONObject(1).toString().contains("视频没有直接上传"))
        assertEquals(listOf(DiagnosticEvent.RESPONSES_VIDEO_PLAN_READY), events)
    }

    fun testReferenceReasonsBeforeOpeningVideo() {
        val small = row(video("current", 819183))
        fun reason(user: Message, config: ModelSettings = settings): DiagnosticEvent {
            val events = mutableListOf<DiagnosticEvent>()
            assertNull(DirectMediaPlan.capture(config, user, { error("unexpected video") },
                { error("unexpected file") }, { events.add(it) }))
            return events.single()
        }
        assertTrue(DirectMediaRoute.from(settings).acceptsVideo("video/mp4", 819183))
        assertEquals(DiagnosticEvent.RESPONSES_VIDEO_SIZE_LIMIT, reason(row(video("large", 19533309))))
        assertEquals(DiagnosticEvent.RESPONSES_VIDEO_OWNER_MISMATCH, reason(small.copy(id = MessageId("other"))))
        assertEquals(DiagnosticEvent.RESPONSES_VIDEO_COUNT_LIMIT, reason(small.copy(blocks = List(5) { small.blocks.last() })))
        assertEquals(DiagnosticEvent.RESPONSES_VIDEO_CATALOG_DISABLED,
            reason(small, settings.copy(catalogMediaInputs = CatalogMediaInputs(true, false))))
        assertEquals(DiagnosticEvent.RESPONSES_VIDEO_FILES_ROUTE,
            reason(small, settings.copy(responsesPath = "/custom")))
    }
}
