package app.daiyu.android

import android.test.InstrumentationTestCase
import app.daiyu.android.model.catalog.selectionFor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class ControllerProviderSaveNoticeTest : InstrumentationTestCase() {
    fun testSuccessfulProviderSaveHasNoNoticeAndStillCommits() = save(revoked = false)
    fun testRejectedProviderSaveKeepsFailureNoticeAndOldSettings() = save(revoked = true)

    fun testOtherDataTaskStillPublishesItsSuccessNotice() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            val completed = CountDownLatch(1)
            val result = AtomicReference<Boolean>()
            controlMain {
                fixture.controller.dataTask(completed = {
                    result.set(it)
                    completed.countDown()
                }, work = { "other task completed" })
            }
            assertTrue(completed.await(10, TimeUnit.SECONDS))
            assertEquals(true, result.get())
            controlMain {
                assertFalse(fixture.controller.dataBusy)
                assertEquals("other task completed", fixture.controller.consumeDataNotice())
            }
        } finally { fixture.close() }
    }

    fun testLocalModelEditCommitsSilentlyAndStaleEditKeepsItsReason() {
        val fixture = RunControlFixture(instrumentation.targetContext)
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            val editor = fixture.controller.providers.activeEditor()
            val snapshot = fixture.settings.modelCatalogSnapshot()
            val original = snapshot.models.first()
            val ticket = app.daiyu.android.model.catalog.CatalogModelSelection(
                snapshot.providerIdentity, snapshot.revision, original)
            val value = app.daiyu.android.model.catalog.CatalogModelEdit.from(original).copy(displayName = "Quiet local model")
            fun update(): app.daiyu.android.model.catalog.CatalogLocalEditResult {
                val completed = CountDownLatch(1)
                val result = AtomicReference<app.daiyu.android.model.catalog.CatalogLocalEditResult>()
                controlMain {
                    fixture.controller.updateProviderCatalogModel(editor, ticket, value, { false }) {
                        result.set(it); completed.countDown()
                    }
                    assertFalse(fixture.controller.dataBusy)
                    assertFalse(fixture.controller.providerConfigurationAvailable())
                }
                assertTrue(completed.await(10, TimeUnit.SECONDS))
                controlMain { assertFalse(fixture.controller.dataBusy) }
                return result.get()
            }
            assertEquals(app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED, update())
            controlMain { assertNull(fixture.controller.consumeDataNotice()) }
            val saved = fixture.settings.localModelCatalogSnapshot()!!
            assertEquals(value.applyTo(original), saved.models.single { it.id == original.id })
            assertEquals(app.daiyu.android.model.catalog.CatalogLocalEditResult.STALE, update())
            controlMain { assertEquals("目录已变化，请重新选择模型", fixture.controller.consumeDataNotice()) }
            assertEquals(saved, fixture.settings.localModelCatalogSnapshot())
            assertEquals(0, fixture.opens.get())
        } finally { fixture.close() }
    }

    fun testProviderSaveAndRegistrationDoNotInterruptStreaming() {
        val snapshots = java.util.concurrent.LinkedBlockingQueue<app.daiyu.android.model.ProviderSnapshot>()
        val fixture = RunControlFixture(instrumentation.targetContext, onSession = { provider, _, _ -> snapshots.add(provider) })
        try {
            val controller = fixture.controller
            awaitControl("controller ready") { controller.ready }
            val conversation = fixture.database.create("default")
            fun send(text: String, draftRevision: Long) {
                val ticket = ChatController.TextSendTicket()
                val receipt = AtomicReference<ChatController.TextSendResult>()
                fixture.database.draft(conversation.id, text)
                val current = fixture.database.conversations().single { it.id == conversation.id }
                controlMain {
                    assertTrue(controller.sendText(current, 1, draftRevision, text, ticket) { result ->
                        controller.acknowledgeTextSend(ticket)
                        receipt.set(result)
                    })
                }
                awaitControl("send receipt $draftRevision") { receipt.get() != null }
                assertTrue("send $draftRevision: ${receipt.get()?.javaClass?.simpleName}, ${controller.problem}",
                    receipt.get() is ChatController.TextSendResult.Accepted)
            }
            val first = fixture.session(holdSeconds = 90)
            send("use original connection", 1)
            assertTrue(first.entered.await(10, TimeUnit.SECONDS))
            val running = checkNotNull(controller.activeFor(conversation.id)).runId
            val original = checkNotNull(snapshots.poll(5, TimeUnit.SECONDS))
            val updated = fixture.settings.load().copy(apiKey = "synthetic-rotated-key")
            val editor = controller.providers.activeEditor()
            val editing = controller.providers.editing(editor)
            val catalog = controller.providers.catalogSnapshot(editor)
            val model = app.daiyu.android.model.catalog.CatalogModelEdit("new-during-run", "New during run")
            val appended = AtomicReference<app.daiyu.android.model.catalog.CatalogLocalEditResult>()
            controlMain {
                assertTrue(controller.providerConfigurationAvailable())
                assertFalse(controller.providerMaintenanceAvailable())
                controller.addProviderCatalogModel(editor, catalog.providerIdentity, catalog.revision, model,
                    { false }) { appended.set(it) }
                assertFalse(controller.dataBusy)
                assertFalse(controller.providerConfigurationAvailable())
            }
            awaitControl("catalog add finished") { appended.get() != null }
            assertEquals(app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED, appended.get())
            assertNotNull(controller.providers.catalogSnapshot(editor).selectionFor(model.id))
            assertEquals(original.model, controller.freezeConversationProvider(conversation.id).settings.model)
            assertEquals(running, controller.activeFor(conversation.id)?.runId)
            val saved = AtomicReference<Boolean>()
            controlMain {
                assertTrue(controller.providerConfigurationAvailable())
                controller.saveProviderSettings(editor, updated, editing, protocolChangeAuthorized = false,
                    requestOptionsReplacementAuthorized = false, owner = ModelSettingsSaveOwner()) { saved.set(it) }
                assertFalse(controller.dataBusy)
            }
            awaitControl("provider save finished") { saved.get() != null }
            assertEquals(true, saved.get())
            assertEquals(updated.apiKey, fixture.settings.load().apiKey)
            val before = controller.providers.snapshot()
            val added = AtomicReference<app.daiyu.android.storage.ProviderRegistrySnapshot>()
            val registered = CountDownLatch(1)
            controlMain {
                controller.registerProvider(before.revision, ModelSettingsSaveOwner(), "Concurrent provider",
                    updated, protocolChangeAuthorized = false, enabled = true,
                    register = { it() }, afterRegistration = { _, _ -> }) {
                    added.set(it); registered.countDown()
                }
                assertFalse(controller.dataBusy)
            }
            assertTrue(registered.await(10, TimeUnit.SECONDS))
            assertTrue(checkNotNull(added.get()).providers.any { it.name == "Concurrent provider" })
            assertEquals(before.activeSlotId, controller.providers.snapshot().activeSlotId)
            assertEquals(running, controller.activeFor(conversation.id)?.runId)
            assertEquals(1L, first.cancelled.count)
            assertEquals("synthetic-key", original.apiKey)
            first.release.countDown()
            awaitControl("first response persisted") { controller.activeFor(conversation.id) == null }
            // Changing a credential deliberately replaces catalog identities. Rebind only
            // after the old run drains; registration itself must not switch conversations.
            val replacement = controller.providers.activeEditor()
            val selection = checkNotNull(controller.providers.catalogSnapshot(replacement).selectionFor(updated.model))
            val selected = AtomicReference<Boolean>()
            controlMain {
                controller.selectActiveProviderCatalogModel(null, null, replacement, updated, selection,
                    cancelled = { false }, completed = { selected.set(it) }, conversation = conversation.id)
            }
            awaitControl("replacement model selected") { selected.get() != null }
            assertEquals(true, selected.get())
            val second = fixture.session(holdSeconds = 90)
            send("use saved connection", 2)
            assertTrue(second.entered.await(10, TimeUnit.SECONDS))
            assertEquals(updated.apiKey, checkNotNull(snapshots.poll(5, TimeUnit.SECONDS)).apiKey)
            val current = controller.providers.activeEditor()
            val currentEditing = controller.providers.editing(current)
            val disabled = AtomicReference<Boolean>()
            controlMain {
                controller.saveProviderSettings(current, updated, currentEditing, false, false,
                    ModelSettingsSaveOwner(), providerEnabled = false) { disabled.set(it) }
                assertFalse(controller.dataBusy)
            }
            awaitControl("disable while streaming") { disabled.get() != null }
            assertEquals(true, disabled.get())
            assertTrue(runCatching { controller.freezeConversationProvider(conversation.id) }.isFailure)
            val registry = controller.providers.snapshot()
            val slots = registry.providers.map { it.slotId }.toSet()
            val deleted = AtomicReference<Boolean>()
            controlMain {
                controller.mutateProviders(registry.revision, ModelSettingsSaveOwner(), { repo, revision, admit ->
                    repo.deleteSelected(revision, slots, admit)
                }) { deleted.set(it?.providers?.isEmpty() == true) }
                assertFalse(controller.dataBusy)
            }
            awaitControl("batch deletion while streaming") { deleted.get() != null }
            assertEquals(true, deleted.get())
            assertEquals(updated.apiKey, fixture.settings.load().apiKey)
            assertEquals(1L, second.cancelled.count)
            assertNotNull(controller.activeFor(conversation.id))
            assertTrue(controller.providers.pendingRetirements().contains(current.slotId))
            second.release.countDown()
            awaitControl("second response persisted") { controller.activeFor(conversation.id) == null }
            awaitControl("retired providers drained") { controller.providers.pendingRetirements().isEmpty() }
            assertTrue(fixture.settings.loadForEditing().settings.apiKey.isEmpty())
        } finally { fixture.close() }
    }

    private fun save(revoked: Boolean) {
        val fixture = RunControlFixture(instrumentation.targetContext)
        try {
            awaitControl("controller ready") { fixture.controller.ready }
            val before = fixture.settings.load()
            val editor = fixture.controller.providers.activeEditor()
            val editing = fixture.controller.providers.withEditor(editor) { it.loadForEditing() }
            val value = before.copy(model = "saved-provider-model")
            val owner = ModelSettingsSaveOwner()
            if (revoked) owner.revoke()
            val completed = CountDownLatch(1)
            val result = AtomicReference<Boolean>()
            controlMain {
                fixture.controller.saveProviderSettings(editor, value, editing,
                    protocolChangeAuthorized = false, requestOptionsReplacementAuthorized = false, owner = owner) {
                    result.set(it)
                    completed.countDown()
                }
                assertFalse(fixture.controller.dataBusy)
                assertFalse(fixture.controller.providerConfigurationAvailable())
            }
            assertTrue(completed.await(10, TimeUnit.SECONDS))
            assertEquals(!revoked, result.get())
            controlMain {
                assertTrue(fixture.controller.providerConfigurationAvailable())
                if (revoked) assertEquals("提供商或余额保存未完整确认；请重新打开详情核对", fixture.controller.consumeDataNotice())
                else assertNull(fixture.controller.consumeDataNotice())
            }
            if (revoked) assertEquals(before, fixture.settings.load())
            else assertEquals(value, fixture.settings.load())
            assertEquals(0, fixture.opens.get())
        } finally { fixture.close() }
    }
}
