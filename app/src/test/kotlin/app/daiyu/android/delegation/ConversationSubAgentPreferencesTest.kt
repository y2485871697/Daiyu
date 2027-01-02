package app.daiyu.android.delegation

import android.content.SharedPreferences
import app.daiyu.android.delegation.ConversationSubAgentPreferences.WriteResult
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.ui.components.SubAgentProfileDraftSession
import app.daiyu.android.ui.components.ConversationSubAgentEditor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConversationSubAgentPreferencesTest {
    @Test fun presetSerializationAndLegacyMigrationNeverTransferAutomaticDelegation() {
        val disk = MemoryPreferences()
        val repo = ConversationSubAgentPreferences(disk)
        val preset = repo.addPreset("主从组")
        val key = SubAgentConfigKey.Preset(preset.id)
        val path = disk.all.keys.single { it.startsWith(ConversationSubAgentPreferences.OWNER_PREFIX + "p_") }
        val model = SubAgentParallelModel("p", "api")
        val member = SubAgentProfile("m", "测试", providerId = "p", modelId = "model")
        repo.update(key) { it.copy(enabled = true, profiles = listOf(member), parallelLimits = mapOf(model to 4)) }
        val payload = org.json.JSONObject(repo.export(key))
        assertFalse(payload.has("enabled")); assertFalse(payload.has("parked_enabled"))
        assertFalse(payload.has("preset_application_token"))
        payload.remove("mode")
        disk.edit().putString(path, payload.put("enabled", true).toString()).commit()
        val reloaded = ConversationSubAgentPreferences(disk)
        assertEquals(listOf(member), reloaded.presets().single().config.profiles)
        assertFalse(org.json.JSONObject(disk.getString(path, "")!!).has("enabled"))
        val conversation = SubAgentConfigKey.Conversation("own")
        reloaded.applyPreset(conversation, preset.id)
        assertFalse(reloaded.snapshot(conversation).enabled)
        assertEquals(4, reloaded.snapshot(conversation).parallelLimit(model))
        reloaded.update(conversation) { it.copy(enabled = true) }
        reloaded.applyPreset(conversation, reloaded.addPreset("另一组").id)
        assertTrue(reloaded.snapshot(conversation).enabled)
    }

    @Test fun peerAndDelegateAreIndependentAcrossGroupSwitchRestartBranchAndCleanup() {
        val disk = MemoryPreferences()
        val repo = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("branch")
        val initial = repo.createConversation(owner)
        assertFalse(initial.enabled); assertFalse(initial.switchTo(CollaborationKind.PEER).enabled)
        val delegate = repo.addPreset("主从")
        val peer = repo.addPreset("平级", CollaborationKind.PEER)
        val other = repo.addPreset("另一组", CollaborationKind.PEER)
        val member = SubAgentProfile("stable", "平级成员", "peer", "p", "m", parallelLimit = 3)
        val key = SubAgentConfigKey.Preset(peer.id)
        repo.update(key) { it.copy(profiles = listOf(member)) }
        val payload = org.json.JSONObject(repo.export(key))
        assertFalse(payload.has("enabled"))
        val json = payload.getJSONArray("agents").getJSONObject(0)
        for (field in listOf("enabled", "role", "tier", "permissions")) assertFalse(json.has(field))
        assertThrows(IllegalArgumentException::class.java) { repo.update(key) { it.copy(profiles = listOf(member.copy(role = "review"))) } }
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repo.applyPreset(owner, peer.id))
        repo.applyPreset(owner, delegate.id)
        repo.update(owner) { it.copy(enabled = true).switchTo(CollaborationKind.PEER) }
        repo.applyPreset(owner, peer.id)
        val selected = repo.snapshot(owner)
        assertFalse(selected.enabled); assertTrue(selected.parkedEnabled)
        assertEquals(listOf(member), selected.profiles)
        repo.update(owner) { it.copy(profiles = listOf(member.copy(name = "本地")), enabled = true)
            .applying(other, restoreLocal = true).switchTo(CollaborationKind.DELEGATE) }
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        val persisted = reopened.snapshot(owner)
        assertTrue(persisted.enabled); assertEquals(delegate.id, persisted.appliedPresetId)
        val peerSelection = persisted.switchTo(CollaborationKind.PEER)
        assertTrue(peerSelection.enabled); assertEquals(other.id, peerSelection.appliedPresetId)
        assertEquals("本地", peerSelection.applying(reopened.presets().single { it.id == peer.id }, true).profiles.single().name)
        assertEquals(member, reopened.snapshot(key).profiles.single())
        val branch = SubAgentConfigKey.Conversation("copy")
        reopened.importOwner(branch, reopened.exportForBranch(owner))
        val fork = reopened.snapshot(branch)
        assertFalse(fork.enabled); assertFalse(fork.parkedEnabled)
        assertEquals(persisted.allProfiles(), fork.allProfiles())
        val fresh = reopened.createConversation(SubAgentConfigKey.Conversation("new"), owner)
        assertFalse(fresh.enabled); assertFalse(fresh.parkedEnabled)
        assertEquals(3, reopened.removeDeletedModels(setOf("p" to "m"), emptySet()))
        assertTrue(reopened.snapshot(owner).allProfiles().isEmpty())
        assertEquals(member, reopened.snapshot(key).profiles.single())
    }

    @Test fun stagedSheetNeverPublishesBeforeDoneOrOverwritesAnotherRevision() {
        val disk = MemoryPreferences()
        val repo = ConversationSubAgentPreferences(disk)
        val key = SubAgentConfigKey.Conversation("a")
        val initial = repo.createConversation(key)
        val group = repo.addPreset("team", CollaborationKind.PEER)
        val before = disk.all.toMap()
        val original = repo.ownerState(key)
        val draft = initial.switchTo(CollaborationKind.PEER).copy(enabled = true).applying(group)
        assertEquals(before, disk.all)
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repo.commitSession(key, original, initial, draft, listOf(group)) { false })
        assertEquals(before, disk.all)
        assertTrue(repo.commitSession(key, original, initial, draft, listOf(group)) { true } is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(original.revision + 1, repo.ownerState(key).revision)
        assertEquals(draft, ConversationSubAgentPreferences(disk.reopen()).snapshot(key))
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repo.commitSession(key, original, initial, initial, emptyList()) { true })
        repo.removePreset(group.id)
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repo.commitSession(key, repo.ownerState(key), draft, initial, listOf(group)) { true })
        assertEquals(draft, repo.snapshot(key))
    }

    private class EditorCatalog(vararg entries: SubAgentModel) : SubAgentModelSource {
        val provider = SubAgentProvider("p", "P", entries.toList())
        override val providers = MutableStateFlow(listOf(provider))
        override val displayProviders = MutableStateFlow(providers.value)
        override val refreshing = MutableStateFlow(false)
    }

    @Test fun peerEditorRejectsStalePickerAndForgedBindingsWithoutWriting() = runBlocking {
        val repo = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Preset(repo.addPreset("team", CollaborationKind.PEER).id)
        val member = SubAgentProfile("member", "Member", "peer", "p", "text")
        repo.update(owner) { it.copy(profiles = listOf(member)) }
        val before = repo.ownerState(owner)
        val text = SubAgentModel("text", "shared-api")
        val option = text.copy(id = "option")
        val source = EditorCatalog(text, option)
        val editor = ConversationSubAgentEditor(owner, repo, source) { true }
        val draft = requireNotNull(SubAgentProfileDraftSession.open(editor, member))
        val selection = ModelFeatureSelection(true, "p", option.id)
        val forged = member.copy(modelId = option.id)
        for (stale in listOf(option.copy(supportsImageGeneration = true), option.copy(supportsVideoGeneration = true))) {
            source.providers.value = listOf(source.provider.copy(models = listOf(text, stale)))
            draft.selectModel(selection)
            assertEquals(member, draft.draft)
            assertSame(WriteResult.Rejected, editor.saveModel(member.id, selection, member))
            assertSame(WriteResult.Rejected, editor.updateProfile(member.id) { forged })
            assertSame(WriteResult.Rejected, editor.commitProfileDraft(forged, member, null, null))
        }
        source.providers.value = listOf(source.provider.copy(models = listOf(text.copy(supportsVideoGeneration = true))))
        assertSame(WriteResult.Rejected, editor.saveModel(member.id, member.selection, member))
        assertEquals(before, repo.ownerState(owner))
        assertEquals(member, repo.snapshot(owner).profiles.single())
        source.providers.value = listOf(source.provider)
        assertTrue(editor.saveModel(member.id, selection, member) is WriteResult.Saved)
    }

    @Test fun doneRechecksConfirmedPeerAgainstLiveCatalogAndKeepsTheDraftForRetry() = runBlocking {
        val disk = MemoryPreferences()
        val model = SubAgentModel("local", "api")
        val source = EditorCatalog(model)
        var invalidateDuringCommit = false
        val repo = ConversationSubAgentPreferences(disk) {
            if (invalidateDuringCommit) source.providers.value = emptyList()
            true
        }
        val owner = SubAgentConfigKey.Conversation("peer-session")
        repo.createConversation(owner)
        val before = disk.all.toMap()
        val editor = ConversationSubAgentEditor(owner, repo, source) { true }.beginSession()
        val switched = editor.switchMode(CollaborationKind.PEER) as WriteResult.Saved
        val scoped = editor.scoped(switched.config.presetApplicationToken)
        val draft = requireNotNull(SubAgentProfileDraftSession.open(scoped))
        draft.selectModel(ModelFeatureSelection(true, "p", model.id))
        assertTrue(scoped.commitProfileDraft(draft.draft, null, draft.expectedApplicationToken, null) is WriteResult.Saved)
        source.refreshing.value = true
        assertSame(WriteResult.Rejected, editor.saveSession())
        source.refreshing.value = false
        val provider = source.provider
        for (providers in listOf(emptyList(), listOf(provider.copy(isEnabled = false)), listOf(provider, provider),
            listOf(provider.copy(models = listOf(model, model.copy(isEnabled = false)))),
            listOf(provider.copy(models = listOf(model.copy(supportsImageGeneration = true)))),
            listOf(provider.copy(models = listOf(model.copy(supportsVideoGeneration = true)))))) {
            source.providers.value = providers
            assertSame(WriteResult.Rejected, editor.saveSession())
        }
        source.providers.value = listOf(provider)
        invalidateDuringCommit = true
        assertSame(WriteResult.Rejected, editor.saveSession())
        assertEquals(before, disk.all)
        invalidateDuringCommit = false
        source.providers.value = listOf(provider)
        assertTrue(editor.saveSession() is WriteResult.Saved)
        assertEquals(draft.draft, ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).profiles.single())
    }

    @Test fun peerPresetChecksEffectiveLocalCopyAndCannotParkNewInvalidBindings() {
        val repo = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("local")
        val bad = repo.addPreset("bad", CollaborationKind.PEER)
        val good = repo.addPreset("good", CollaborationKind.PEER)
        val member = SubAgentProfile("member", "Member", "peer", "p", "image")
        val valid = member.copy(modelId = "text")
        repo.update(SubAgentConfigKey.Preset(bad.id)) { it.copy(profiles = listOf(member)) }
        repo.update(SubAgentConfigKey.Preset(good.id)) { it.copy(profiles = listOf(valid)) }
        repo.update(owner) { it.switchTo(CollaborationKind.PEER).copy(profiles = listOf(member),
            localGroups = listOf(GroupSelection(CollaborationGroup(CollaborationKind.PEER, listOf(member)), good.id, good.name))) }
        val before = repo.ownerState(owner)
        val source = EditorCatalog(SubAgentModel("text", "api"), SubAgentModel("image", "api", supportsImageGeneration = true))
        val root = ConversationSubAgentEditor(owner, repo, source) { true }
        assertSame(WriteResult.Rejected, root.applyPreset(bad.id))
        val editor = root.beginSession()
        assertSame(WriteResult.Rejected, editor.applyPreset(bad.id))
        assertSame(WriteResult.Rejected, editor.applyPreset(good.id))
        assertSame(WriteResult.Rejected, editor.saveSession())
        assertTrue(editor.saveModel(member.id, valid.selection, member) is WriteResult.Saved)
        assertTrue(editor.switchMode(CollaborationKind.DELEGATE) is WriteResult.Saved)
        source.providers.value = emptyList()
        assertSame(WriteResult.Rejected, editor.saveSession())
        assertEquals(before, repo.ownerState(owner))
        source.providers.value = listOf(source.provider)
        assertTrue(editor.saveSession() is WriteResult.Saved)
    }

    @Test fun missingDirectoryAndUnchangedParkedPeersDoNotBreakDelegateMedia() = runBlocking {
        val repo = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("delegate")
        val hidden = SubAgentProfile("old", "Old", "peer", "p", "image")
        repo.update(owner) { it.switchTo(CollaborationKind.PEER).copy(profiles = listOf(hidden)) }
        val empty = ConversationSubAgentEditor(owner, repo, SubAgentModelSource.Empty) { true }.beginSession()
        empty.setEnabled(true)
        assertTrue(empty.saveSession() is WriteResult.Saved)
        val lookupOnly = ConversationSubAgentEditor(owner, repo, { error("no synchronous catalog") }) { true }.beginSession()
        lookupOnly.switchMode(CollaborationKind.DELEGATE)
        assertTrue(lookupOnly.saveSession() is WriteResult.Saved)
        val source = EditorCatalog(SubAgentModel("image", "i", supportsImageGeneration = true),
            SubAgentModel("video", "v", supportsVideoGeneration = true))
        val editor = ConversationSubAgentEditor(owner, repo, source) { true }.beginSession()
        val token = repo.snapshot(owner).presetApplicationToken
        for (role in listOf("image", "video")) {
            val draft = SubAgentProfile(role, role, "${role}_generation", "p", role)
            assertTrue(editor.commitProfileDraft(draft, null, token, null) is WriteResult.Saved)
        }
        assertTrue(editor.saveSession() is WriteResult.Saved)
        assertEquals(listOf("image", "video"), repo.snapshot(owner).profiles.map { it.id })
        assertEquals(hidden, repo.snapshot(owner).parked?.group?.profiles?.single())
    }

    @Test fun switchingToAnotherAgentsModelKeepsProfileAndIgnoresLegacyDefaultsAcrossReopen() = runBlocking {
        val legacy = """{"version":1,"models":[{"provider":"p","model":"b","enabled":true,"role":"review","tier":"","reasoning":"low","image_resolution":"","gpt_speed":"NORMAL","api_model":"other","parallel_limit":9}]}"""
        val disk = MemoryPreferences(mapOf(SubAgentModelDefaults.KEY to legacy))
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Preset(repository.addPreset("group").id)
        val first = SubAgentProfile("worker", "执行", providerId = "p", modelId = "a", tier = SubAgentTaskTier.COMPLEX,
            reasoning = ReasoningEffort.HIGH, gptSpeed = GptSpeedMode.FAST, parallelLimit = 0)
        val review = SubAgentProfile("review", "审查", "review", "p", "b", reasoning = ReasoningEffort.LOW, parallelLimit = 9)
        repository.updateConfirmedProfile(owner, review.id) { it.copy(profiles = listOf(first, review)) }
        val provider = SubAgentProvider("p", "P", listOf(SubAgentModel("a", "gpt-6", supportsGptSpeed = true), SubAgentModel("b", "other")))
        val editor = ConversationSubAgentEditor(owner, repository, { provider }) { true }
        val next = ModelFeatureSelection(true, "p", "b")
        assertTrue(editor.saveModel(first.id, next, first) is ConversationSubAgentPreferences.WriteResult.Saved)
        val switched = first.copy(modelId = "b")
        assertEquals(listOf(switched, review), ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).profiles)
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, editor.cycleGptSpeed(first.id, "p", "b"))
        val fresh = editor.newProfileDraft()
        assertEquals(fresh.copy(providerId = "p", modelId = "b"), editor.changeProfileModel(fresh, next))
        val session = requireNotNull(SubAgentProfileDraftSession.open(editor, switched))
        session.bindParallel(buildSubAgentModelConfig(provider, provider.models.last()))
        session.edit { it.copy(reasoning = ReasoningEffort.MEDIUM) }
        session.editParallel("")
        session.selectModel(first.selection)
        session.bindParallel(buildSubAgentModelConfig(provider, provider.models.first()))
        assertFalse(session.parallelIsValid())
        session.editParallel("4")
        session.selectModel(next)
        session.bindParallel(buildSubAgentModelConfig(provider, provider.models.last()))
        session.selectModel(first.selection)
        session.bindParallel(buildSubAgentModelConfig(provider, provider.models.first()))
        assertEquals("4", session.parallelValue)
        assertTrue(editor.commitProfileDraft(session.draft, switched, session.expectedApplicationToken, session.parallelChange())
            is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(first.copy(reasoning = ReasoningEffort.MEDIUM, parallelLimit = 4), review),
            ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).profiles)
        assertEquals(legacy, disk.getString(SubAgentModelDefaults.KEY, null))
    }

    @Test fun activeMediaBindingIgnoresUnrelatedEditsAndKeepsCompatibleChanges() {
        for (role in listOf("image_generation", "video_generation")) {
            val repository = ConversationSubAgentPreferences(MemoryPreferences())
            val owner = SubAgentConfigKey.Conversation("media-$role")
            val selected = SubAgentProfile("selected", "Selected", role, providerId = "provider", modelId = "model")
            val other = SubAgentProfile("other", "Other", "review")
            repository.update(owner) { it.copy(enabled = true, profiles = listOf(selected, other)) }
            val binding = CommittedMediaProfileBinding(repository.openRuntime(owner), selected)
            repository.update(owner) { it.copy(enabled = false,
                profiles = listOf(selected.copy(name = "Edited", providerId = "new-provider", modelId = "new-model"))) }
            assertTrue(binding.current())
        }
    }

    @Test fun committedMediaDeletionAndRoleRoundTripsNeverReviveAnOldTask() {
        for (role in listOf("image_generation", "video_generation")) for (deletion in listOf(false, true)) {
            val repository = ConversationSubAgentPreferences(MemoryPreferences())
            val owner = SubAgentConfigKey.Conversation("media-$role-$deletion")
            val selected = SubAgentProfile("selected", "Selected", role)
            repository.update(owner) { it.copy(enabled = true, profiles = listOf(selected)) }
            val binding = CommittedMediaProfileBinding(repository.openRuntime(owner), selected)
            repository.update(owner) { it.copy(profiles = if (deletion) emptyList() else listOf(selected.copy(role = "review"))) }
            repository.update(owner) { it.copy(profiles = listOf(selected)) }
            assertFalse(binding.current())
            assertFalse(binding.current())
        }
    }

    @Test fun sameModelAndRoleMediaNeverBridgeACommittedGroupSwitch() {
        for (role in listOf("image_generation", "video_generation")) {
            val repository = ConversationSubAgentPreferences(MemoryPreferences())
            val owner = SubAgentConfigKey.Conversation("media-$role")
            val selected = SubAgentProfile("selected", "Selected", role, providerId = "provider", modelId = "model")
            repository.update(owner) { it.copy(enabled = true, profiles = listOf(selected)) }
            val binding = CommittedMediaProfileBinding(repository.openRuntime(owner), selected)
            val preset = repository.addPreset("Replacement")
            repository.update(SubAgentConfigKey.Preset(preset.id)) { it.copy(enabled = true, profiles = listOf(selected)) }
            assertTrue(repository.applyPreset(owner, preset.id) is ConversationSubAgentPreferences.WriteResult.Saved)
            assertFalse(binding.current())
        }
    }

    @Test fun oldDisabledProfileHasNoDisableStateAndWritesEnabledCompatibilityFlag() {
        val profile = SubAgentProfile("legacy", "Legacy", "review", providerId = "provider", modelId = "model")
        val old = profile.toJson().put("enabled", false)
        val restored = SubAgentProfile.fromJson(old)
        assertEquals(profile, restored)
        assertTrue(restored.toJson().getBoolean("enabled"))
        assertEquals(profile, SubAgentProfile.fromJson(profile.toJson().also { it.remove("enabled") }))
    }

    @Test fun oldFalseProfilesImportReopenCopyAndDeleteWithoutChangingGroupSwitch() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val source = SubAgentConfigKey.Conversation("source")
        val profile = SubAgentProfile("legacy", "Legacy", "review", providerId = "provider", modelId = "model", parallelLimit = 2)
        repository.update(source) { it.copy(profiles = listOf(profile)) }
        for (groupEnabled in listOf(false, true)) {
            val owner = SubAgentConfigKey.Conversation("import-$groupEnabled")
            val old = org.json.JSONObject(repository.export(source)).put("enabled", groupEnabled)
            old.getJSONArray("agents").getJSONObject(0).put("enabled", false)
            assertTrue(repository.importOwner(owner, old.toString()))
            val reopened = ConversationSubAgentPreferences(disk.reopen())
            assertEquals(groupEnabled, reopened.snapshot(owner).enabled)
            assertEquals(listOf(profile), reopened.snapshot(owner).profiles)
            val exported = org.json.JSONObject(reopened.export(owner))
            assertTrue(exported.getJSONArray("agents").getJSONObject(0).getBoolean("enabled"))
            val copy = SubAgentConfigKey.Conversation("copy-$groupEnabled")
            assertTrue(reopened.importOwner(copy, exported.toString()))
            assertEquals(reopened.snapshot(owner), reopened.snapshot(copy))
            val lifetime = reopened.profileLifetime(owner, profile.id)
            assertTrue(reopened.removeProfile(owner, profile, null) is ConversationSubAgentPreferences.WriteResult.Saved)
            assertTrue(reopened.snapshot(owner).profiles.isEmpty())
            assertEquals(lifetime + 1, reopened.profileLifetime(owner, profile.id))
            assertEquals(listOf(profile), reopened.snapshot(copy).profiles)
        }
    }

    @Test fun legacyDisabledPresetLoadsAndAppliesButMalformedEnabledStillRejectsImport() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("Legacy group")
        val owner = SubAgentConfigKey.Preset(preset.id)
        val profile = SubAgentProfile("legacy", "Legacy")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        for ((key, value) in disk.all) {
            if (!key.startsWith(ConversationSubAgentPreferences.OWNER_PREFIX)) continue
            val json = org.json.JSONObject(value as String)
            val agents = json.getJSONArray("agents")
            for (index in 0 until agents.length()) agents.getJSONObject(index).put("enabled", false)
            disk.edit().putString(key, json.toString()).commit()
        }
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        assertEquals(listOf(profile), reopened.snapshot(owner).profiles)
        val target = SubAgentConfigKey.Conversation("target")
        assertTrue(reopened.applyPreset(target, preset.id) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(profile), reopened.snapshot(target).profiles)
        for (invalid in listOf<Any>("false", 0, org.json.JSONObject.NULL)) {
            val malformed = org.json.JSONObject(reopened.export(target))
            malformed.getJSONArray("agents").getJSONObject(0).put("enabled", invalid)
            assertThrows(IllegalArgumentException::class.java) { reopened.importOwner(SubAgentConfigKey.Conversation("invalid"), malformed.toString()) }
        }
    }

    @Test fun profileParallelLimitJsonRoundTripsLegacyUnlimitedAndRejectsMalformedValues() {
        val profile = SubAgentProfile("p", "Worker")
        for (limit in listOf(null, 0, 1, Int.MAX_VALUE)) {
            val saved = profile.copy(parallelLimit = limit)
            assertEquals(saved, SubAgentProfile.fromJson(org.json.JSONObject(saved.toJson().toString())))
        }
        val legacy = profile.toJson().also { it.remove("parallel_limit") }
        assertNull(SubAgentProfile.fromJson(legacy).parallelLimit)
        assertThrows(IllegalArgumentException::class.java) { profile.copy(parallelLimit = -1) }
        for (invalid in listOf<Any>(-1, "2", true, 1.5, 2147483648L)) {
            assertThrows(IllegalArgumentException::class.java) { SubAgentProfile.fromJson(profile.toJson().put("parallel_limit", invalid)) }
        }
    }

    @Test fun sameModelProfilesSaveOnlyTheirOwnLimitAndSurviveReopen() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("owner")
        val model = SubAgentParallelModel("provider", "api")
        val first = SubAgentProfile("first", "First", providerId = "provider", modelId = "selection", parallelLimit = 1)
        val second = first.copy(id = "second", name = "Second", parallelLimit = 0)
        repository.update(owner) { it.copy(profiles = listOf(first, second), parallelLimits = mapOf(model to 7)) }
        val editor = ConversationSubAgentEditor(owner, repository, { null }) { true }
        assertTrue(editor.saveParallelLimit(first, model.apiModel, 3, null, 1) is ConversationSubAgentPreferences.WriteResult.Saved)
        val stored = ConversationSubAgentPreferences(disk.reopen()).snapshot(owner)
        assertEquals(listOf(3, 0), stored.profiles.map { it.parallelLimit })
        assertEquals(3, stored.parallelLimit(first.id, model))
        assertEquals(0, stored.parallelLimit(second.id, model))
        assertEquals(mapOf(model to 7), stored.parallelLimits)
        assertFalse(disk.contains(SubAgentModelDefaults.KEY))
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.saveParallelLimit(first, model.apiModel, 5, null, 1))
        assertEquals(3, repository.snapshot(owner).profiles.first().parallelLimit)
        val before = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.saveParallelLimit(first.copy(parallelLimit = 3), model.apiModel, -1, null, 3))
        assertEquals(before, disk.all)
    }

    @Test fun legacySharedLimitsAreReadUntilEachProfileIsExplicitlySaved() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val model = SubAgentParallelModel("provider", "api")
        val first = SubAgentProfile("first", "First", providerId = "provider", modelId = "selection")
        val second = first.copy(id = "second", name = "Second")
        val legacy = ConversationSubAgentConfig(listOf(first, second), legacyParallelLimits = mapOf(model.legacyKey() to 4))
        assertEquals(4, legacy.parallelLimit(first.id, model))
        assertEquals(4, legacy.parallelLimit(second.id, model))
        assertEquals(6, legacy.copy(parallelLimits = mapOf(model to 6)).parallelLimit(first.id, model))
        repository.update(owner) { legacy }
        val editor = ConversationSubAgentEditor(owner, repository, { null }) { true }
        editor.saveParallelLimit(first, model.apiModel, 0, null, 4)
        val current = repository.snapshot(owner)
        assertEquals(0, current.parallelLimit(first.id, model))
        assertEquals(4, current.parallelLimit(second.id, model))
        assertEquals(legacy.legacyParallelLimits, current.legacyParallelLimits)
    }

    @Test fun confirmingOneProfileDoesNotConflictWithAnotherProfilesLimitEdit() = runBlocking {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val model = SubAgentModel("selection", "api")
        val provider = SubAgentProvider("provider", "Provider", listOf(model))
        val first = SubAgentProfile("first", "First", "review", providerId = provider.id, modelId = model.id, parallelLimit = 1)
        val second = first.copy(id = "second", name = "Second", parallelLimit = 2)
        repository.update(owner) { it.copy(profiles = listOf(first, second)) }
        val editor = ConversationSubAgentEditor(owner, repository, { provider }) { true }
        editor.saveParallelLimit(second, model.modelId, 5, null, 2)
        assertTrue(editor.commitProfileDraft(first.copy(parallelLimit = 0), first, null,
            app.daiyu.android.ui.components.SubAgentParallelLimitChange(SubAgentParallelModel(provider.id, model.modelId), 0, 1))
            is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(0, 5), repository.snapshot(owner).profiles.map { it.parallelLimit })
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.commitProfileDraft(first.copy(parallelLimit = 3), first, null, null))
    }

    @Test fun limitDialogRejectsReappliedPresetEvenWithIdenticalProfileData() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val preset = repository.addPreset("Preset")
        val owner = SubAgentConfigKey.Conversation("owner")
        val profile = SubAgentProfile("profile", "Worker", providerId = "provider", modelId = "selection", parallelLimit = 2)
        repository.update(SubAgentConfigKey.Preset(preset.id)) { it.copy(profiles = listOf(profile)) }
        repository.applyPreset(owner, preset.id)
        val editor = ConversationSubAgentEditor(owner, repository, { null }) { true }
        val openedToken = repository.snapshot(owner).presetApplicationToken
        repository.applyPreset(owner, preset.id)
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.saveParallelLimit(profile, "api", 3, openedToken, 2))
        assertEquals(2, repository.snapshot(owner).profiles.single().parallelLimit)
    }

    @Test fun legacyProfileKeepsItsEffectiveLimitWhenCardSwitchesModelBeforeAnyConfirmation() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val firstModel = SubAgentModel("selection", "api", defaultReasoning = ReasoningEffort.HIGH)
        val nextModel = SubAgentModel("next", "other-api")
        val provider = SubAgentProvider("provider", "Provider", listOf(firstModel, nextModel))
        val source = object : SubAgentModelSource {
            override val providers = kotlinx.coroutines.flow.MutableStateFlow(listOf(provider))
        }
        val profile = SubAgentProfile("profile", "Worker", "review", providerId = provider.id, modelId = firstModel.id)
        repository.update(owner) { it.copy(profiles = listOf(profile),
            parallelLimits = mapOf(SubAgentParallelModel(provider.id, firstModel.modelId) to 7,
                SubAgentParallelModel(provider.id, nextModel.modelId) to 3)) }
        val editor = ConversationSubAgentEditor(owner, repository, source) { true }
        assertTrue(editor.saveModel(profile.id, ModelFeatureSelection(true, provider.id, nextModel.id), profile)
            is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(7, repository.snapshot(owner).profiles.single().parallelLimit)
        assertEquals(ReasoningEffort.HIGH, repository.snapshot(owner).profiles.single().reasoning)
    }

    @Test fun modelChangesKeepOwnLimitAndNewProfilesDoNotInheritModelLimits() = runBlocking {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val firstModel = SubAgentModel("selection", "api")
        val nextModel = SubAgentModel("next", "other-api")
        val provider = SubAgentProvider("provider", "Provider", listOf(firstModel, nextModel))
        val first = SubAgentProfile("first", "First", "review", providerId = provider.id, modelId = firstModel.id, parallelLimit = 0)
        repository.update(owner) { it.copy(profiles = listOf(first), parallelLimits = mapOf(SubAgentParallelModel(provider.id, nextModel.modelId) to 7)) }
        val editor = ConversationSubAgentEditor(owner, repository, { provider }) { true }
        val selection = ModelFeatureSelection(true, provider.id, nextModel.id)
        assertTrue(editor.saveModel(first.id, selection, first) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(0, repository.snapshot(owner).profiles.single().parallelLimit)
        val draft = editor.changeProfileModel(editor.newProfileDraft(), selection)
        assertEquals(1, draft.parallelLimit)
        assertTrue(editor.commitProfileDraft(draft, null, null, null) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(0, 1), repository.snapshot(owner).profiles.map { it.parallelLimit })
    }


    @Test fun modelDeletionClearsIdleOwnersAndCardsWithoutWaitingForBusyConversation() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val a = SubAgentConfigKey.Conversation("busy")
        val b = SubAgentConfigKey.Conversation("idle")
        val draft = SubAgentConfigKey.Draft("draft")
        val profile = SubAgentProfile("p", "Review", role = "review", providerId = "slot", modelId = "deleted-local")
        val other = profile.copy(id = "other", modelId = "survivor-local")
        listOf(a, b, draft).forEach { owner -> repository.update(owner) { it.copy(profiles = listOf(profile, other)) } }
        val lifetime = repository.profileLifetime(a, profile.id)
        val deleted = setOf("slot" to "deleted-local")
        repository.removeDeletedModels(deleted, setOf(a.value to profile.id))
        assertEquals(listOf(profile, other), repository.snapshot(a).profiles)
        assertEquals(lifetime, repository.profileLifetime(a, profile.id))
        assertEquals(listOf(other), repository.snapshot(b).profiles)
        assertEquals(listOf(other), repository.snapshot(draft).profiles)
        // A restart has no live transports; catalog absence is still the cleanup receipt.
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        reopened.removeDeletedModels(deleted, emptySet())
        assertEquals(listOf(other), reopened.snapshot(a).profiles)
    }

    @Test fun modelDeletionDoesNotRemoveReboundProfileOrSameNameInAnotherProviderOrPreset() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val profile = SubAgentProfile("p", "Review", role = "review", providerId = "slot", modelId = "old-local")
        val preset = repository.addPreset("Preset")
        val presetOwner = SubAgentConfigKey.Preset(preset.id)
        repository.update(presetOwner) { it.copy(profiles = listOf(profile)) }
        repository.update(owner) { it.copy(profiles = listOf(profile, profile.copy(id = "q", providerId = "other-slot"))) }
        repository.removeDeletedModels(setOf("slot" to "old-local"), setOf(owner.value to profile.id))
        repository.update(owner) { it.copy(profiles = it.profiles.map { card -> if (card.id == "p") card.copy(modelId = "new-local") else card }) }
        repository.removeDeletedModels(setOf("slot" to "old-local"), emptySet())
        assertEquals(listOf("new-local", "old-local"), repository.snapshot(owner).profiles.map { it.modelId })
        assertEquals(listOf(profile), repository.snapshot(presetOwner).profiles)
    }

    @Test fun oneBusyCardDoesNotProtectAnotherIdleCardUsingTheSameDeletedModel() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("owner")
        val profile = SubAgentProfile("p", "Review", role = "review", providerId = "slot", modelId = "local")
        repository.update(owner) { it.copy(profiles = listOf(profile, profile.copy(id = "q"))) }
        repository.removeDeletedModels(setOf("slot" to "local"), setOf(owner.value to "p"))
        assertEquals(listOf("p"), repository.snapshot(owner).profiles.map { it.id })
        repository.removeDeletedModels(setOf("slot" to "local"), emptySet())
        assertTrue(repository.snapshot(owner).profiles.isEmpty())
    }

    @Test fun presetCreateRenameEditAndDeletePersist() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        assertTrue(repository.presets().isEmpty())
        val preset = repository.addPreset("执行组")
        assertTrue(repository.presetExists(preset.id))
        assertTrue(repository.renamePreset(preset.id, "审查组"))
        val owner = SubAgentConfigKey.Preset(preset.id)
        val profile = SubAgentProfile("profile", "审查", role = "review")
        assertTrue(repository.update(owner) { it.copy(profiles = listOf(profile)) } is ConversationSubAgentPreferences.WriteResult.Saved)
        val reopenedDisk = disk.reopen()
        val reopened = ConversationSubAgentPreferences(reopenedDisk)
        assertEquals("审查组", reopened.presets().single().name)
        assertEquals(listOf(profile), reopened.snapshot(owner).profiles)
        assertTrue(reopened.removePreset(preset.id))
        assertFalse(reopened.removePreset(preset.id))
        assertFalse(reopened.presetExists(preset.id))
        assertTrue(ConversationSubAgentPreferences(reopenedDisk.reopen()).presets().isEmpty())
    }

    @Test fun applyingPresetCopiesConfigurationAndNeverCreatesLiveLinks() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("组")
        val presetOwner = SubAgentConfigKey.Preset(preset.id)
        val model = SubAgentParallelModel("provider", "api-model")
        val profile = SubAgentProfile("profile", "执行", providerId = "provider", modelId = "selection",
            reasoning = ReasoningEffort.HIGH, parallelLimit = 3)
        repository.update(presetOwner) { it.copy(profiles = listOf(profile)) }
        val a = SubAgentConfigKey.Conversation("a")
        val b = SubAgentConfigKey.Conversation("b")
        assertTrue(repository.applyPreset(a, preset.id) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertTrue(repository.applyPreset(b, preset.id) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertNotEquals(repository.snapshot(a).presetApplicationToken, repository.snapshot(b).presetApplicationToken)
        repository.update(a) { it.copy(profiles = listOf(profile.copy(name = "会话修改", parallelLimit = 7))) }
        assertEquals("执行", repository.snapshot(presetOwner).profiles.single().name)
        assertEquals(3, repository.snapshot(b).parallelLimit(profile.id, model))
        repository.update(presetOwner) { it.copy(profiles = emptyList(), enabled = false) }
        assertEquals("会话修改", repository.snapshot(a).profiles.single().name)
        assertEquals(listOf(profile), repository.snapshot(b).profiles)
        assertFalse(repository.snapshot(a).enabled)
        repository.removePreset(preset.id)
        assertEquals(preset.id, repository.snapshot(a).appliedPresetId)
        assertEquals(listOf(profile), ConversationSubAgentPreferences(disk.reopen()).snapshot(b).profiles)
    }

    @Test fun automaticDelegationSwitchIsDurableAndOwnerLocal() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("组")
        val presetOwner = SubAgentConfigKey.Preset(preset.id)
        val owner = SubAgentConfigKey.Conversation("conversation")
        repository.applyPreset(owner, preset.id)
        repository.update(owner) { it.copy(enabled = false) }
        assertFalse(ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).enabled)
        assertFalse(repository.snapshot(presetOwner).enabled)
        repository.update(owner) { it.copy(enabled = true) }
        assertTrue(ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).enabled)
        assertTrue(repository.applyPreset(owner, preset.id) is ConversationSubAgentPreferences.WriteResult.Saved)
        repository.update(presetOwner) { it.copy(enabled = true) }
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        assertFalse(reopened.snapshot(presetOwner).enabled)
        assertTrue(reopened.snapshot(owner).enabled)
    }

    @Test fun branchArchiveCopiesEveryFieldOnceAndKeepsOwnersIndependentAcrossReopen() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val source = SubAgentConfigKey.Conversation("source")
        val target = SubAgentConfigKey.Conversation("branch")
        val pool = SubAgentParallelModel("provider", "api-model")
        val profile = SubAgentProfile("worker", "Worker", providerId = "provider", modelId = "local-model",
            tier = SubAgentTaskTier.COMPLEX, reasoning = ReasoningEffort.HIGH,
            gptSpeed = app.daiyu.android.model.GptSpeedMode.FAST, parallelLimit = 0)
        val image = SubAgentProfile("image", "Image", role = "image_generation", providerId = "media", modelId = "image-model", imageResolution = "high", parallelLimit = 2)
        val preset = repository.addPreset("Preset")
        val presetOwner = SubAgentConfigKey.Preset(preset.id)
        repository.update(presetOwner) { it.copy(profiles = listOf(profile, image), enabled = false,
            parallelLimits = mapOf(pool to 0), legacyParallelLimits = mapOf(pool.legacyKey() to 7)) }
        repository.applyPreset(source, preset.id)
        val captured = repository.snapshot(source)
        val archive = repository.export(source)
        repository.update(source) { it.copy(enabled = true, profiles = emptyList(), parallelLimits = mapOf(pool to 4)) }
        assertTrue(repository.importOwner(target, archive))
        assertEquals(captured, repository.snapshot(target))
        assertNotEquals(captured.poolKey(source, profile.id), captured.poolKey(target, profile.id))
        repository.update(target) { it.copy(profiles = listOf(profile.copy(name = "Branch worker"))) }
        assertTrue(repository.snapshot(source).profiles.isEmpty())
        assertEquals(0, repository.snapshot(target).parallelLimit(profile.id, pool))
        assertEquals(2, captured.profiles.single { it.id == image.id }.parallelLimit)
        val targetConfig = repository.snapshot(target)
        assertFalse(repository.importOwner(target, archive))
        assertEquals(targetConfig, repository.snapshot(target))
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        assertEquals(targetConfig, reopened.snapshot(target))
        assertEquals(repository.snapshot(source), reopened.snapshot(source))
        assertEquals(listOf(profile, image), reopened.snapshot(presetOwner).profiles)
    }

    @Test fun branchArchiveRetainsExplicitEmptyAndFailedImportDoesNotPublishConfig() {
        val disk = MemoryPreferences(); val repository = ConversationSubAgentPreferences(disk)
        val source = SubAgentConfigKey.Conversation("empty-source")
        val target = SubAgentConfigKey.Conversation("empty-branch")
        repository.update(source) { it.copy(enabled = false, profiles = emptyList()) }
        val archive = repository.export(source)
        val revision = repository.revision.value
        var published = 0
        val observation = repository.observeChanges { _, _ -> published++ }
        disk.failNextCommit = true
        try { repository.importOwner(target, archive); fail("must reject failed commit") }
        catch (_: IllegalStateException) { }
        assertEquals(revision, repository.revision.value)
        assertEquals(0, published)
        observation.close()
        assertTrue(repository.recoverDurability())
        assertFalse(repository.ownerState(target).exists)
        assertEquals(emptyList<SubAgentProfile>(), repository.snapshot(source).profiles)
        assertTrue(repository.importOwner(target, archive))
        assertTrue(repository.ownerState(target).exists)
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        assertTrue(reopened.ownerState(target).exists)
        assertFalse(reopened.snapshot(target).enabled)
        assertEquals(repository.snapshot(source), reopened.snapshot(target))
    }

    @Test fun readsAndRejectedEditsDoNotWrite() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk) { false }
        val owner = SubAgentConfigKey.Conversation("conversation")
        repository.presets()
        repository.snapshot(owner)
        assertTrue(disk.all.isEmpty())
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repository.update(owner) { it.copy(enabled = true) })
        assertTrue(disk.all.isEmpty())
    }

    @Test fun failedCommitRequiresExplicitRecoveryAndPreservesOriginal() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("原名")
        disk.failNextCommit = true
        try { repository.renamePreset(preset.id, "新名"); fail("commit must fail") } catch (_: IllegalStateException) { }
        try { repository.presets(); fail("read must remain fenced") } catch (_: IllegalStateException) { }
        assertTrue(repository.recoverDurability())
        assertEquals("原名", repository.presets().single().name)
    }


    @Test fun deletingProfileIsDurableAndPreservesOtherProfilesPoolsDefaultsAndAppliedCopies() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("group")
        val owner = SubAgentConfigKey.Preset(preset.id)
        val first = SubAgentProfile("first", "First", providerId = "provider", modelId = "selection", parallelLimit = 2)
        val neighbor = first.copy(id = "neighbor", name = "Neighbor", parallelLimit = 4)
        val pool = SubAgentParallelModel("provider", "api-model")
        repository.updateConfirmedProfile(owner, first.id, pool) {
            it.copy(profiles = listOf(first, neighbor), parallelLimits = mapOf(pool to 4))
        }
        assertFalse(disk.contains(SubAgentModelDefaults.KEY))
        val conversation = SubAgentConfigKey.Conversation("conversation")
        repository.applyPreset(conversation, preset.id)
        val copy = repository.snapshot(conversation)
        val result = repository.removeProfile(owner, first, repository.snapshot(owner).presetApplicationToken)
        assertTrue(result is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(neighbor), (result as ConversationSubAgentPreferences.WriteResult.Saved).config.profiles)
        val reopened = ConversationSubAgentPreferences(disk.reopen())
        assertEquals(listOf(neighbor), reopened.snapshot(owner).profiles)
        assertTrue(reopened.presetExists(preset.id))
        assertEquals(4, reopened.snapshot(owner).parallelLimit(neighbor.id, pool))
        assertFalse(disk.contains(SubAgentModelDefaults.KEY))
        assertEquals(copy, reopened.snapshot(conversation))
    }

    @Test fun deletingLastConversationProfileKeepsOwnerAndRejectsRepeatedDelete() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Unconfigured legacy profile")
        repository.update(owner) { it.copy(profiles = listOf(profile), enabled = true) }
        val token = repository.snapshot(owner).presetApplicationToken
        assertTrue(repository.removeProfile(owner, profile, token) is ConversationSubAgentPreferences.WriteResult.Saved)
        val after = repository.snapshot(owner)
        assertTrue(after.profiles.isEmpty())
        assertTrue(after.enabled)
        assertTrue(repository.ownerState(owner).exists)
        val diskAfter = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repository.removeProfile(owner, profile, token))
        assertEquals(diskAfter, disk.all)
        assertEquals(after, ConversationSubAgentPreferences(disk.reopen()).snapshot(owner))
    }

    @Test fun staleProfileAndReappliedGroupCannotBeDeletedThroughOldDialog() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("group")
        val profile = SubAgentProfile("profile", "Original")
        repository.update(SubAgentConfigKey.Preset(preset.id)) { it.copy(profiles = listOf(profile)) }
        val owner = SubAgentConfigKey.Conversation("conversation")
        repository.applyPreset(owner, preset.id)
        val opened = repository.snapshot(owner)
        repository.update(owner) { it.copy(profiles = listOf(profile.copy(name = "Changed"))) }
        val changed = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            repository.removeProfile(owner, profile, opened.presetApplicationToken))
        assertEquals(changed, disk.all)
        repository.applyPreset(owner, preset.id)
        assertEquals(profile, repository.snapshot(owner).profiles.single())
        assertNotEquals(opened.presetApplicationToken, repository.snapshot(owner).presetApplicationToken)
        val reapplied = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            repository.removeProfile(owner, profile, opened.presetApplicationToken))
        assertEquals(reapplied, disk.all)
    }

    @Test fun deletingProfileMergesUnrelatedProfileChangesInsteadOfRestoringOldSnapshot() {
        val repository = ConversationSubAgentPreferences(MemoryPreferences())
        val owner = SubAgentConfigKey.Conversation("conversation")
        val target = SubAgentProfile("target", "Target")
        val other = SubAgentProfile("other", "Other")
        repository.update(owner) { it.copy(profiles = listOf(target, other)) }
        val opened = repository.snapshot(owner)
        val updated = other.copy(name = "Updated elsewhere")
        repository.update(owner) { it.copy(profiles = listOf(target, updated), enabled = false) }
        assertTrue(repository.removeProfile(owner, target, opened.presetApplicationToken) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertEquals(listOf(updated), repository.snapshot(owner).profiles)
        assertFalse(repository.snapshot(owner).enabled)
    }

    @Test fun deletionRejectsRunningOwnerLostPermissionAndMissingDraftOrPresetWithoutWriting() {
        val disk = MemoryPreferences()
        var editable = true
        val repository = ConversationSubAgentPreferences(disk) { editable }
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Worker")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        var before = disk.all.toMap()
        editable = false
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repository.removeProfile(owner, profile, null))
        assertEquals(before, disk.all)
        editable = true
        var calls = 0
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            repository.removeProfile(owner, profile, null) { ++calls == 1 })
        assertEquals(2, calls)
        assertEquals(before, disk.all)
        val draft = repository.createDraft(owner)
        repository.delete(draft)
        val preset = repository.addPreset("removed")
        repository.removePreset(preset.id)
        before = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, repository.removeProfile(draft, profile, null))
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            repository.removeProfile(SubAgentConfigKey.Preset(preset.id), profile, null))
        assertEquals(before, disk.all)
    }

    @Test fun deletionCommitFailureUsesExistingRecoveryAndKeepsOriginalProfile() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Worker")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        val original = repository.snapshot(owner)
        disk.failNextCommit = true
        try { repository.removeProfile(owner, profile, null); fail("commit must fail") } catch (_: IllegalStateException) { }
        try { repository.snapshot(owner); fail("read must remain fenced") } catch (_: IllegalStateException) { }
        assertTrue(repository.recoverDurability())
        assertEquals(original, repository.snapshot(owner))
        assertEquals(original, ConversationSubAgentPreferences(disk.reopen()).snapshot(owner))
    }

    @Test fun editorDeletionDoesNotResolveUnavailableModelAndRefreshesItsOwnState() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Worker", providerId = "missing", modelId = "removed")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        val editor = ConversationSubAgentEditor(owner, repository, { error("deletion must not resolve a model") }) { true }
        assertTrue(editor.removeProfileDraft(profile, null) is ConversationSubAgentPreferences.WriteResult.Saved)
        assertTrue((editor.state as app.daiyu.android.ui.components.SubAgentEditorState.Loaded).config.profiles.isEmpty())
        assertTrue(ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).profiles.isEmpty())
    }

    @Test fun editorDeletionRejectsDisposedSessionAndRechecksItsCommitGate() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Worker")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        val editor = ConversationSubAgentEditor(owner, repository, { null }) { true }
        val before = disk.all.toMap()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, editor.removeProfileDraft(profile, null) { false })
        var calls = 0
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.removeProfileDraft(profile, null) { ++calls < 3 })
        assertEquals(3, calls)
        assertEquals(before, disk.all)
        editor.dispose()
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected, editor.removeProfileDraft(profile, null))
        assertEquals(before, disk.all)
    }

    @Test fun blankModelCannotBeSelectedOrCommittedButLegacyConfigurationStillLoadsAndDeletes() = runBlocking {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val owner = SubAgentConfigKey.Conversation("conversation")
        val profile = SubAgentProfile("profile", "Legacy blank model")
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        val editor = ConversationSubAgentEditor(owner, repository, { error("blank selection must not resolve a model") }) { true }
        val before = disk.all.toMap()
        try { editor.changeProfileModel(profile, ModelFeatureSelection(true, "", "")); fail("model required") }
        catch (_: IllegalArgumentException) { }
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.commitProfileDraft(profile, profile, null, null))
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.commitProfileDraft(profile.copy(id = "new"), null, null, null))
        assertSame(ConversationSubAgentPreferences.WriteResult.Rejected,
            editor.saveModel(profile.id, ModelFeatureSelection(true, "", ""), profile))
        assertEquals(before, disk.all)
        assertEquals(profile, ConversationSubAgentPreferences(disk.reopen()).snapshot(owner).profiles.single())
        assertTrue(editor.removeProfileDraft(profile, null) is ConversationSubAgentPreferences.WriteResult.Saved)
    }

    @Test fun newConversationCopiesCurrentOwnerIncludingLocalEditsLimitsAndPresetMetadata() {
        val disk = MemoryPreferences()
        val repository = ConversationSubAgentPreferences(disk)
        val preset = repository.addPreset("原组")
        val presetOwner = SubAgentConfigKey.Preset(preset.id)
        val model = SubAgentParallelModel("provider", "api-model")
        val profile = SubAgentProfile("execution", "原名称", providerId = "provider", modelId = "local-model",
            tier = SubAgentTaskTier.COMPLEX, reasoning = ReasoningEffort.HIGH,
            parallelLimit = 0)
        repository.update(presetOwner) { it.copy(profiles = listOf(profile)) }
        val source = SubAgentConfigKey.Conversation("source-for-new-chat")
        repository.applyPreset(source, preset.id)
        repository.update(source) { it.copy(enabled = false, profiles = listOf(profile.copy(name = "会话修改")),
            parallelLimits = mapOf(model to 5)) }
        val expected = repository.snapshot(source)
        val child = SubAgentConfigKey.Conversation("new-chat")
        assertEquals(expected, repository.createConversation(child, source))
        assertEquals(expected, ConversationSubAgentPreferences(disk.reopen()).snapshot(child))
        repository.update(child) { it.copy(enabled = true, profiles = emptyList()) }
        assertEquals(expected, repository.snapshot(source))
        assertEquals(listOf(profile), repository.snapshot(presetOwner).profiles)
        assertNotEquals(expected.poolKey(source, profile.id), expected.poolKey(child, profile.id))
    }

}

/** JVM preference fixture: commit is synchronous and reopen copies only serialized values. */
private class MemoryPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
    private val values = initial.toMutableMap()
    var failNextCommit = false
    fun reopen() = MemoryPreferences(values.toMap())
    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun contains(key: String?) = values.containsKey(key)
    override fun getString(key: String?, defValue: String?): String? = if (values.containsKey(key)) values[key] as String? else defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = (values[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int) = values[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long) = values[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float) = values[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean) = values[key] as? Boolean ?: defValue
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun edit(): SharedPreferences.Editor = Editor()
    private inner class Editor : SharedPreferences.Editor {
        private var clear = false
        private val changes = mutableMapOf<String, Any?>()
        override fun putString(key: String?, value: String?) = apply { changes[requireNotNull(key)] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { changes[requireNotNull(key)] = values?.toSet() }
        override fun putInt(key: String?, value: Int) = apply { changes[requireNotNull(key)] = value }
        override fun putLong(key: String?, value: Long) = apply { changes[requireNotNull(key)] = value }
        override fun putFloat(key: String?, value: Float) = apply { changes[requireNotNull(key)] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { changes[requireNotNull(key)] = value }
        override fun remove(key: String?) = apply { changes[requireNotNull(key)] = null }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            if (clear) values.clear()
            changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
            if (failNextCommit) { failNextCommit = false; return false }
            return true
        }
        override fun apply() { commit() }
    }


}
