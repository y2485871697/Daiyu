package app.daiyu.android.delegation

import app.daiyu.android.domain.*
import app.daiyu.android.model.*
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.domain.tools.SessionCapabilities
import app.daiyu.android.domain.tools.TaskAuthorization
import app.daiyu.android.storage.ModelSettings
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class SavedSubAgentRuntimeBindingsTest {
    @Test fun peerProtocolUsesMemberIdsWithoutTiersAndOffMeansNoAdmission() {
        val peer = profile.copy(role = "peer", id = "member")
        val group = config.copy(mode = CollaborationKind.PEER, enabled = true, profiles = listOf(peer))
        val bindings = SavedSubAgentRuntimeBindings { noNetwork }
        val models = bindings.freeze(owner, group, listOf(provider), { _, _ -> saved })
        assertEquals(ChildModelRole.PEER, models.getValue(peer.id).role)
        val routing = models.descriptors.single().routingJson()
        assertEquals("peer", routing.getString("role"))
        assertEquals(peer.id, routing.getString("profile_id"))
        assertFalse(routing.has("task_tier"))
        assertTrue(routing.getJSONArray("dispatch_tools").toString().contains("run_child_models"))
        assertTrue(bindings.freeze(owner, group.copy(enabled = false), listOf(provider), { _, _ -> saved }).isEmpty())
    }

    @Test fun peerActionRechecksToolCeilingAndCannotSurviveCommittedGroupRoundTrip() {
        val peer = profile.copy(role = "peer", id = "one")
        val group = config.copy(mode = CollaborationKind.PEER, enabled = true,
            profiles = listOf(peer, peer.copy(id = "two", name = "Other")))
        val prefs = ConversationSubAgentPreferences(HotConfigurationPreferences())
        prefs.update(owner) { group }
        val start = prefs.openRuntime(owner)
        val models = SavedSubAgentRuntimeBindings { noNetwork }.freeze(owner, start.config, listOf(provider),
            { _, _ -> saved }, runtimeStart = start, latestConfig = { prefs.snapshot(owner) },
            latestModel = { error("must never reassign") }, latestModels = { error("must not refresh roster") })
        val member = models.getValue(peer.id).forTask()
        val run = ChildRunOwner(owner.value, "parent", "group", 1L, "child", "assistant")
        val session = SessionCapabilities("session", setOf("read"))
        val authorization = TaskAuthorization("session", "parent")
        val scope = ChildRunScope.capture(run, session, authorization, setOf("read"))
        var allowed = true
        val factory = object : ChildToolAssemblyFactory {
            override fun restrict(session: SessionCapabilities, access: ChildToolAccess) =
                if (allowed) access else ChildToolAccess.NONE
            override fun create(owner: ChildRunOwner, parentSession: SessionCapabilities,
                parentAuthorization: TaskAuthorization, access: ChildToolAccess): ChildToolAssembly = error("no I/O")
        }
        fun guard(id: String) = PeerActionGuard(member, id, scope, session, authorization,
            ChildToolAccess.of(setOf("read", "run_child_models")), factory)
        val action = guard(peer.id)
        assertTrue(action.permits("read"))
        assertFalse(action.permits("run_child_models"))
        assertFalse(action.permits("write"))
        assertFalse(guard("two").permits("read"))
        allowed = false
        assertFalse(action.permits("read"))
        allowed = true
        prefs.update(owner) { it.copy(profiles = listOf(peer.copy(name = "Replacement"))) }
        prefs.update(owner) { group }
        assertFalse(action.permits("read"))
        assertFalse(member.acceptsNewTask())
        assertTrue(runCatching { member.currentCandidates() }.isFailure)
        assertTrue(models.forNewRequests().isEmpty())
    }

    @Test fun committedPeerEditChangesOnlyNextTransportAndRetainsOriginalAdmission() {
        val first = profile.copy(role = "peer", id = "one")
        val sibling = first.copy(id = "two", name = "Other")
        val group = config.copy(mode = CollaborationKind.PEER, profiles = listOf(first, sibling))
        val prefs = ConversationSubAgentPreferences(HotConfigurationPreferences())
        prefs.update(owner) { group }
        val alternate = child.copy(id = "next-id", modelId = "next-api")
        val source = listOf(provider, provider.copy(id = "alternate", models = listOf(alternate)))
        val opens = mutableListOf<String>()
        val responses = mutableListOf<String>()
        val bindings = SavedSubAgentRuntimeBindings { snapshot -> ModelPort {
            opens.add(snapshot.model)
            object : ModelSession {
                override fun cancel() = error("no cancellation during edit")
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    responses.add(snapshot.model)
                    sink(ModelEvent.TextFinal("answer", snapshot.model))
                }
            }
        } }
        fun resolve(slot: String, id: String) = saved.copy(model = source.single { it.id == slot }.models.single { it.id == id }.modelId)
        val start = prefs.openRuntime(owner)
        var refreshes = 0
        val models = bindings.freeze(owner, group, source, ::resolve, bindingsCurrent = { prefs.snapshot(owner) == group },
            latestConfig = { prefs.snapshot(owner) }, runtimeStart = start, currentLifetime = { prefs.profileLifetime(owner, it) },
            refreshPeers = { next ->
                refreshes++
                bindings.freeze(owner, next, source, ::resolve, bindingsCurrent = { prefs.snapshot(owner) == next },
                    runtimeStart = prefs.openRuntime(owner))
            })
        val member = models.getValue(first.id).forTask()
        val inFlight = member.current().create().open(emptyList())
        val changed = first.copy(providerId = "alternate", modelId = alternate.id)
        val next = group.copy(profiles = listOf(changed, sibling))
        assertEquals(child.modelId, member.current().requestModel!!.modelId)
        assertTrue(prefs.commitSession(owner, prefs.ownerState(owner), group, next, emptyList()) { true }
            is ConversationSubAgentPreferences.WriteResult.Saved)
        assertSame(models, models.forNewRequests())
        assertEquals(listOf(child.modelId), opens)
        inFlight.next(emptyList()) {}
        assertTrue(member.acceptsNewTask())
        assertEquals(first.id, member.currentCandidates().single().profileId)
        assertEquals("alternate", member.current().requestModel!!.providerId)
        assertFalse(member.select(models.getValue(sibling.id).current()))
        assertEquals(child.modelId, models.getValue(sibling.id).current().requestModel!!.modelId)
        member.current().create().open(emptyList()).next(emptyList()) {}
        assertEquals(listOf(child.modelId, alternate.modelId), opens)
        assertEquals(opens, responses)
        assertEquals(1, refreshes)
        prefs.update(owner) { it.copy(enabled = false) }
        prefs.update(owner) { next }
        assertFalse(member.isValid())
        assertTrue(models.forNewRequests().isEmpty())
    }

    @Test fun mediaOrRacingPeerEditCannotReuseOldModelOrRouteToAnotherMember() {
        val peer = profile.copy(role = "peer")
        val group = config.copy(mode = CollaborationKind.PEER, profiles = listOf(peer))
        for (type in listOf("image", "video", "race")) {
            val nextModel = child.copy(id = "next", modelId = "next-model", supportsImageGeneration = type == "image",
                supportsVideoGeneration = type == "video")
            val catalog = listOf(provider.copy(models = listOf(child, nextModel)))
            val changed = group.copy(profiles = listOf(peer.copy(modelId = nextModel.id)))
            var configNow = group
            val bindings = SavedSubAgentRuntimeBindings { error("must never send") }
            val frozen = bindings.freeze(owner, group, catalog, { _, _ -> saved }, latestConfig = { configNow },
                refreshPeers = { next ->
                    bindings.freeze(owner, next, catalog, { _, _ -> saved.copy(model = nextModel.modelId) }).also {
                        if (type == "race") configNow = group
                    }
                })
            configNow = changed
            val original = frozen.getValue(peer.id)
            assertTrue(runCatching { original.current() }.isFailure)
            assertFalse(original.acceptsNewTask())
            assertTrue(frozen.forNewRequests().isEmpty())
            assertTrue(runCatching { original.create() }.isFailure)
        }
    }

    @Test fun childContextFactoryUsesEachFrozenSelectionWithoutOpeningTheModel() {
        var contexts = 0
        val initial = Message(MessageId("child-message"), ConversationId("conversation"), RunId("child-run"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val bindings = SavedSubAgentRuntimeBindings { error("model must remain unopened") }
        val definition = bindings.freeze(owner, config, listOf(provider), { _, _ -> saved },
            createContext = { snapshot, message ->
                assertEquals(initial, message); assertEquals(saved.model, snapshot.model)
                contexts++
                null
            }).getValue(profile.id)
        assertEquals(0, contexts)
        definition.current().contextFor(initial)
        assertEquals(1, contexts)
    }

    @Test fun checkedBindingSnapshotPublishesRoleAndTierWithoutOpeningModelsOrLeakingCredentials() {
        val created = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { created += it; noNetwork }
        val executor = profile.copy(id = "executor", name = "审查", role = "implementation", tier = SubAgentTaskTier.COMPLEX)
        val reviewer = profile.copy(name = "执行")
        var latest = config.copy(profiles = listOf(executor, reviewer))
        val initial = bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved },
            latestConfig = { latest }, latestModel = { error("description must not resolve a model") },
            latestModels = { bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved }) })
        val execution = initial.descriptors.single { it.profileId == "executor" }
        assertEquals("implementation", execution.role); assertEquals(SubAgentTaskTier.COMPLEX, execution.taskTier)
        assertEquals(initial.getValue("executor").role.name.lowercase(), execution.role)
        val review = initial.descriptors.single { it.profileId == profile.id }
        assertEquals("review", review.role); assertNull(review.taskTier)
        val routing = execution.routingJson()
        assertFalse(review.routingJson().has("model_id"))
        assertFalse(routing.has("model_id"))
        assertFalse(routing.toString().contains(saved.apiKey))
        assertFalse(routing.toString().contains(saved.endpoint))
        latest = latest.copy(profiles = listOf(executor.copy(name = "new name", tier = SubAgentTaskTier.SIMPLE)))
        val updated = initial.forNewRequests().descriptors.single()
        assertEquals("new name", updated.name); assertEquals(SubAgentTaskTier.SIMPLE, updated.taskTier)
        assertEquals(SubAgentTaskTier.COMPLEX, initial.descriptors.first().taskTier)
        assertTrue(created.isEmpty())
    }

    @Test fun deletedModelKeepsAcceptedSnapshotButRejectsNewAdmissionsAndNeverReadsMissingCatalog() {
        var deleted = false; var reads = 0
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val definition = bindings.freeze(owner, config, listOf(provider), { _, _ -> saved },
            latestConfig = { config }, latestModel = { reads++; error("catalog was deleted") },
            modelDeleted = { deleted }).getValue(profile.id)
        deleted = true
        assertFalse(definition.acceptsNewTask())
        definition.current().create()
        assertEquals(0, reads)
        assertEquals(saved.model, captured.single().model)
        assertEquals(saved.apiKey, captured.single().apiKey)
    }

    @Test fun deletionWhileResolverWaitedUsesLastAcceptedSnapshotWithoutRetryOrSwitch() {
        var deleted = false
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val definition = bindings.freeze(owner, config, listOf(provider), { _, _ -> saved },
            latestConfig = { config }, latestModel = { deleted = true; error("missing catalog") },
            modelDeleted = { deleted }).getValue(profile.id)
        definition.current().create()
        assertFalse(definition.acceptsNewTask())
        assertEquals(listOf(saved.model), captured.map { it.model })
    }

    @Test fun childDisablesNativeSearchWithoutRemovingOrdinarySearchPreference() {
        val selectedProvider = provider.copy(models = listOf(child.copy(modelId = "qwen-plus")))
        val configurations = listOf(
            ProviderRequestOptions(openAiWebSearchEnabled = true),
            ProviderRequestOptions(customBody = """{"enable_search":true}""",
                openAiWebSearchEnabled = true, preferNativeSearch = false),
        )
        configurations.forEach { options ->
            val captured = mutableListOf<ProviderSnapshot>()
            val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
            val configured = saved.copy(endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1", model = "qwen-plus",
                protocol = ProviderProtocol.CHAT_COMPLETIONS, requestOptions = options)
            bindings.freeze(owner, config, listOf(selectedProvider), { _, _ -> configured }).getValue(profile.id).current().create()
            val childSettings = captured.single().asModelSettings()
            assertTrue(childSettings.requestOptions.searchToolsEnabled)
            assertFalse(childSettings.requestOptions.preferNativeSearch)
            val wire = childSettings.requestOptions.apply(NativeCompletionRequest.body(childSettings, org.json.JSONArray(), emptyList(), null),
                childSettings.protocol, false)
            assertFalse(wire.has("enable_search"))
            val childBody = if (childSettings.requestOptions.customBody.isEmpty()) org.json.JSONObject()
                else org.json.JSONObject(childSettings.requestOptions.customBody)
            assertEquals(options.customBody.isNotEmpty(), childBody.has("enable_search"))
            if (options.customBody.isNotEmpty()) assertTrue(childBody.getBoolean("enable_search"))
            assertEquals(options, configured.requestOptions)
        }
    }

    private val owner = SubAgentConfigKey.Conversation("conversation")
    private val child = SubAgentModel("selected-record", "exact-api-model")
    private val provider = SubAgentProvider("explicit-provider", "Explicit", listOf(child))
    private val profile = SubAgentProfile("review", "Reviewer", "review", providerId = provider.id, modelId = child.id)
    private val config = ConversationSubAgentConfig(listOf(profile), enabled = true)
    private val saved = ModelSettings("https://example.invalid", child.modelId, "fixture-key", false)
    private val noNetwork = ModelPort { error("no network") }

    @Test fun hotSwitchUsesOneMillionWindowSavedBeforeSwitchEvenIfPreviousProviderWasRetired() {
        val preferences = ConversationSubAgentPreferences(HotConfigurationPreferences())
        preferences.update(owner) { config }
        val b = child.copy(id = "b-record", modelId = "b-model")
        val other = provider.copy(id = "b-provider", models = listOf(b))
        val source = listOf(provider, other)
        var bSettings = saved.copy(model = b.modelId, contextWindowOverride = 200_000)
        var removed: String? = null
        val windows = mutableListOf<Long?>()
        val bindings = SavedSubAgentRuntimeBindings { noNetwork }
        val resolve: (String, String) -> ModelSettings = { slot, _ ->
            check(slot != removed)
            if (slot == other.id) bSettings else saved.copy(contextWindowOverride = 200_000)
        }
        fun latest() = preferences.snapshot(owner)
        val definition = bindings.freeze(owner, latest(), source, resolve, latestConfig = ::latest,
            latestModel = { id -> bindings.freeze(owner, latest(), source, resolve, createContext = { snapshot, _ ->
                val settings = app.daiyu.android.context.ProductionCompressionSettings().childSettings(snapshot)
                windows += app.daiyu.android.context.ProductionCompressionPolicyResolver.resolve(settings).contextTokens
                null
            }).getValue(id) }, modelDeleted = { it.providerId == removed },
            runtimeStart = preferences.openRuntime(owner)).getValue(profile.id).forTask()
        val initial = Message(MessageId("child-message"), ConversationId("conversation"), RunId("child-run"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        definition.current().contextFor(initial)
        bSettings = bSettings.copy(contextWindowOverride = 1_000_000)
        removed = provider.id
        assertFalse(definition.acceptsNewTask())
        definition.current().contextFor(initial)
        preferences.update(owner) { config.copy(profiles = listOf(profile.copy(providerId = other.id, modelId = b.id))) }
        val selected = definition.currentCandidates().single()
        assertTrue(definition.select(selected))
        assertEquals(other.id, definition.current().requestModel?.providerId)
        definition.current().contextFor(initial)
        assertEquals(listOf(200_000L, 200_000L, 1_000_000L), windows)
    }

    @Test fun deletionAfterHotModelChangeRetainsTheLastSuccessfulModelNotTheInitialOne() {
        var latest = config; var deletedModel: String? = null
        val changed = child.copy(id = "new-record", modelId = "new-api-model")
        val source = listOf(provider.copy(models = listOf(child, changed)))
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val definition = bindings.freeze(owner, config, source, { _, _ -> saved },
            latestConfig = { latest }, latestModel = { id ->
                check(latest.profiles.single().modelId != deletedModel)
                bindings.freeze(owner, latest, source, { _, _ -> saved.copy(model = changed.modelId) }).getValue(id)
            }, modelDeleted = { it.modelId == deletedModel }).getValue(profile.id)
        latest = config.copy(profiles = listOf(profile.copy(modelId = changed.id)))
        definition.current().create()
        deletedModel = changed.id
        assertFalse(definition.acceptsNewTask())
        definition.current().create()
        assertEquals(listOf(changed.modelId, changed.modelId), captured.map { it.model })
    }

    @Test fun committedPresetCanChangeRequestOptionsWithoutRejectingTheTask() {
        for (differentBody in listOf(false, true)) {
            val disk = HotConfigurationPreferences()
            val repository = ConversationSubAgentPreferences(disk)
            repository.update(owner) { config }
            val other = child.copy(id = "other-record")
            val source = listOf(provider.copy(models = listOf(child, other)))
            val preset = repository.addPreset("replacement")
            repository.update(SubAgentConfigKey.Preset(preset.id)) {
                it.copy(profiles = listOf(profile.copy(id = "replacement", modelId = other.id)))
            }
            val resolve: (String, String) -> ModelSettings = { _, id ->
                if (differentBody && id == other.id) saved.copy(requestOptions = saved.requestOptions.copy(customBody = """{"temperature":0.3}""")) else saved
            }
            val captured = mutableListOf<ProviderSnapshot>()
            val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
            fun latest() = repository.snapshot(owner)
            val definition = bindings.freeze(owner, latest(), source, resolve,
                latestConfig = ::latest,
                latestModel = { id -> bindings.freeze(owner, latest(), source, resolve).getValue(id) },
                runtimeStart = repository.openRuntime(owner)).getValue(profile.id)
            repository.applyPreset(owner, preset.id)
            assertTrue(definition.isValid())
            val selected = definition.current()
            assertEquals("replacement", selected.profileId)
            selected.create()
            assertEquals(child.modelId, captured.single().model)
            val body = captured.single().requestOptions.customBody.let { if (it.isEmpty()) JSONObject() else JSONObject(it) }
            if (differentBody) assertEquals(0.3, body.getDouble("temperature"), 0.0)
            else assertFalse(body.has("temperature"))
        }
    }

    @Test fun committedPresetUsesTheEditedSelectionEvenWithoutAnIntermediateRequest() {
        for (matchesEdited in listOf(true, false)) {
            val repository = ConversationSubAgentPreferences(HotConfigurationPreferences())
            repository.update(owner) { config }
            val changed = child.copy(id = "edited-record", modelId = "edited-api-model")
            val source = listOf(provider.copy(models = listOf(child, changed)))
            val preset = repository.addPreset("replacement")
            repository.update(SubAgentConfigKey.Preset(preset.id)) {
                it.copy(profiles = listOf(profile.copy(id = "replacement",
                    modelId = if (matchesEdited) changed.id else child.id)))
            }
            val resolve: (String, String) -> ModelSettings = { _, id ->
                if (id == changed.id) saved.copy(model = changed.modelId) else saved
            }
            val bindings = SavedSubAgentRuntimeBindings { noNetwork }
            fun latest() = repository.snapshot(owner)
            val definition = bindings.freeze(owner, latest(), source, resolve,
                latestConfig = ::latest,
                latestModel = { id -> bindings.freeze(owner, latest(), source, resolve).getValue(id) },
                runtimeStart = repository.openRuntime(owner)).getValue(profile.id)
            repository.update(owner) { it.copy(profiles = listOf(profile.copy(modelId = changed.id))) }
            repository.applyPreset(owner, preset.id)
            assertTrue(definition.isValid())
            val selected = definition.current()
            assertEquals("replacement", selected.profileId)
            assertEquals(if (matchesEdited) changed.modelId else child.modelId, selected.display?.modelId)

        }
    }

    @Test fun forkedTasksSelectIndependentlyAcrossProvidersAndPreferActualApiModel() {
        val repository = ConversationSubAgentPreferences(HotConfigurationPreferences())
        repository.update(owner) { config }
        val secondModel = child.copy(id = "other-record")
        val otherProvider = provider.copy(id = "other-provider", models = listOf(secondModel))
        val different = child.copy(id = "different-record", modelId = "different-api")
        val source = listOf(provider.copy(models = listOf(child, different)), otherProvider)
        val a = profile.copy(id = "a", parallelLimit = 2)
        val b = profile.copy(id = "b", providerId = otherProvider.id, modelId = secondModel.id, parallelLimit = 1)
        val c = profile.copy(id = "c", modelId = different.id)
        val preset = repository.addPreset("mixed")
        repository.update(SubAgentConfigKey.Preset(preset.id)) { it.copy(profiles = listOf(c, a, b)) }
        val resolve: (String, String) -> ModelSettings = { providerId, modelId ->
            saved.copy(endpoint = if (providerId == otherProvider.id) "https://other.invalid" else saved.endpoint,
                model = if (modelId == different.id) different.modelId else child.modelId)
        }
        val bindings = SavedSubAgentRuntimeBindings { noNetwork }
        fun latest() = repository.snapshot(owner)
        val prototype = bindings.freeze(owner, config, source, resolve, latestConfig = ::latest,
            latestModel = { id -> bindings.freeze(owner, latest(), source, resolve).getValue(id) },
            runtimeStart = repository.openRuntime(owner)).getValue(profile.id)
        val first = prototype.forTask(); val second = prototype.forTask()
        assertNotSame(first, second)
        repository.applyPreset(owner, preset.id)
        val firstChoices = first.currentCandidates()
        assertEquals(setOf("a", "b"), firstChoices.map { it.profileId }.toSet())
        assertTrue(first.select(firstChoices.single { it.profileId == "b" }))
        assertEquals("b", first.current().profileId)
        assertEquals("a", second.current().profileId)
        assertEquals(1, first.current().parallelLimit)
        assertEquals(2, second.current().parallelLimit)
        assertEquals(otherProvider.id, first.current().requestModel!!.providerId)
        repository.update(SubAgentConfigKey.Preset(preset.id)) { it.copy(profiles = listOf(c)) }
        repository.applyPreset(owner, preset.id)
        assertTrue(first.isValid()); assertEquals("c", first.current().profileId)
        assertEquals(different.modelId, first.current().requestModel!!.modelId)
    }

    @Test fun liveSameRoleEditsStayWithAAndOnlyOrphaningHandsOffToB() {
        for (journaled in listOf(false, true)) for (delete in listOf(false, true)) {
            val repository = ConversationSubAgentPreferences(HotConfigurationPreferences())
            val a = profile.copy(id = "a"); val b = profile.copy(id = "b", parallelLimit = 1)
            repository.update(owner) { config.copy(profiles = listOf(a, b)) }
            val bindings = SavedSubAgentRuntimeBindings { noNetwork }
            fun latest() = repository.snapshot(owner)
            val definition = bindings.freeze(owner, latest(), listOf(provider), { _, _ -> saved }, latestConfig = ::latest,
                latestModel = { id -> bindings.freeze(owner, latest(), listOf(provider), { _, _ -> saved }).getValue(id) },
                runtimeStart = if (journaled) repository.openRuntime(owner) else null,
                currentLifetime = { repository.profileLifetime(owner, it) }).getValue("a").forTask()
            repository.update(owner) { it.copy(profiles = listOf(a.copy(name = "edited", parallelLimit = 2), b)) }
            assertEquals("a", definition.current().profileId)
            assertEquals(listOf("a"), definition.currentCandidates().map { it.profileId })
            val peer = bindings.freeze(owner, latest(), listOf(provider), { _, _ -> saved }).getValue("b")
            assertFalse(definition.select(peer))
            repository.update(owner) { it.copy(profiles = if (delete) listOf(b) else listOf(a.copy(role = "implementation"), b)) }
            assertTrue(definition.isValid())
            assertEquals("b", definition.current().profileId)
            assertEquals(listOf("b"), definition.currentCandidates().map { it.profileId })
        }
    }

    @Test fun orphanHandoffWithoutJournalOrLifetimeRevalidatesTheNewAgent() {
        for (delete in listOf(false, true)) {
            var latest = config.copy(profiles = listOf(profile.copy(id = "a"), profile.copy(id = "b")))
            val bindings = SavedSubAgentRuntimeBindings { noNetwork }
            val definition = bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved }, latestConfig = { latest },
                latestModel = { id -> bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved }).getValue(id) },
                profileCurrent = { id -> latest.profiles.any { it.id == id && it.role == "review" } }).getValue("a").forTask()
            latest = latest.copy(profiles = if (delete) latest.profiles.filter { it.id != "a" }
                else latest.profiles.map { if (it.id == "a") it.copy(role = "implementation") else it })
            assertTrue(definition.isValid())
            assertEquals("b", definition.current().profileId)
            assertEquals(listOf("b"), definition.currentCandidates().map { it.profileId })
        }
    }

    @Test fun renamingKeepsTheSameAgentAndDoesNotRequireAnotherModelRequest() {
        var latest = config.copy(profiles = listOf(profile.copy(id = "a"), profile.copy(id = "b")))
        val bindings = SavedSubAgentRuntimeBindings { noNetwork }
        val definition = bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved }, latestConfig = { latest },
            latestModel = { id -> bindings.freeze(owner, latest, listOf(provider), { _, _ -> saved }).getValue(id) }).getValue("a").forTask()
        val before = definition.current()
        latest = latest.copy(profiles = latest.profiles.map { if (it.id == "a") it.copy(name = "renamed") else it })
        val after = definition.current()
        assertEquals("a", after.profileId)
        assertEquals("renamed", after.display!!.agentName)
        assertEquals(before.poolKey, after.poolKey)
        assertTrue(before.sameRequest(after))
        assertEquals(listOf("a"), definition.currentCandidates().map { it.profileId })
    }

    @Test fun savedSelectionWorksWithoutShieldAndOldDefinitionsKeepTheirSnapshot() {
        var current = saved
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val resolve: (String, String) -> ModelSettings = { slot, selection ->
            assertEquals(provider.id, slot); assertEquals(child.id, selection); current
        }
        val first = bindings.freeze(owner, config, listOf(provider), resolve)
        assertTrue(captured.isEmpty())
        current = saved.copy(apiKey = "replacement-key")
        assertFalse(first.isCurrent())
        val second = bindings.freeze(owner, config, listOf(provider), resolve)
        first.getValue(profile.id).create(); second.getValue(profile.id).create()
        assertEquals(listOf("fixture-key", "replacement-key"), captured.map { it.apiKey })
        assertEquals(child.modelId, first.getValue(profile.id).display?.modelId)
        assertEquals(profile.name, first.getValue(profile.id).display?.agentName)
        assertTrue(captured.all { it.tools.isEmpty() })
    }

    @Test fun compatibleModelAndAdditionsUpdateOnlyCurrentSelectionNotOriginalFactory() {
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val changed = child.copy(id = "new-record", modelId = "new-api-model")
        val source = listOf(provider.copy(models = listOf(child, changed)))
        var latest = config
        val resolve: (String, String) -> ModelSettings = { _, id ->
            if (id == changed.id) saved.copy(model = changed.modelId) else saved
        }
        val original = bindings.freeze(owner, config, source, resolve,
            latestConfig = { latest }, latestModel = { id ->
                bindings.freeze(owner, latest.copy(profiles = latest.profiles.filter { it.id == id }), source, resolve).getValue(id)
            }).getValue(profile.id)
        latest = config.copy(profiles = listOf(profile.copy(modelId = changed.id),
            profile.copy(id = "added", name = "Added", providerId = "unavailable", modelId = "missing")))
        original.current().create(); original.create()
        assertEquals(listOf(changed.modelId, child.modelId), captured.map { it.model })
        latest = config.copy(profiles = listOf(profile.copy(modelId = changed.id, parallelLimit = 0)))
        original.current().create()
        assertEquals(changed.modelId, captured.last().model)
        latest = config.copy(profiles = listOf(profile.copy(role = "implementation")))
        assertThrows(IllegalStateException::class.java) { original.current().create() }
    }

    @Test fun newDispatchAndOldSelectionsShareTheSameStrictPolicy() {
        val changed = child.copy(id = "new-record", modelId = "new-api-model")
        val source = listOf(provider.copy(models = listOf(child, changed)))
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val resolve: (String, String) -> ModelSettings = { _, id ->
            if (id == changed.id) saved.copy(model = changed.modelId) else saved
        }
        var latest = config
        fun freezeNext() = bindings.freeze(owner, latest, source, resolve)
        val prepared = bindings.freeze(owner, config, source, resolve,
            latestConfig = { latest }, latestModel = { id -> freezeNext().getValue(id) },
            latestModels = { freezeNext() })
        val original = prepared.getValue(profile.id)
        val extra = profile.copy(id = "added", name = "Added", modelId = changed.id)
        for (allowed in listOf(
            config.copy(profiles = listOf(profile.copy(modelId = changed.id))),
            config.copy(profiles = config.profiles + extra),
            config.copy(profiles = listOf(profile.copy(modelId = changed.id), extra))
        )) {
            latest = allowed
            val dispatched = prepared.forNewRequests()
            assertEquals(allowed.profiles.map { it.id }.toSet(), dispatched.keys)
            dispatched.getValue(profile.id).create(); original.current().create()
            assertEquals(captured[captured.size - 2].model, captured.last().model)
        }
        latest = config.copy(profiles = listOf(profile.copy(name = "Renamed", modelId = changed.id, parallelLimit = 2), extra),
            appliedPresetId = "preset")
        assertEquals("Renamed", prepared.forNewRequests().getValue(profile.id).display?.agentName)
        assertEquals(2, original.current().parallelLimit)
        latest = config.copy(enabled = false)
        assertTrue(prepared.forNewRequests().isEmpty())
        // Old task selection is supplied independently of new-admission enabled flags.
        latest = config.copy(profiles = listOf(extra))
        assertEquals(setOf(extra.id), prepared.forNewRequests().keys)
        assertThrows(IllegalStateException::class.java) { original.current() }
    }

    @Test fun originalLifetimeIsRecheckedAfterLatestResolverReturns() {
        var valid = true
        val prepared = SavedSubAgentRuntimeBindings().freeze(owner, config, listOf(provider), { _, _ -> saved },
            latestConfig = { config }, latestModel = {
                valid = false
                app.daiyu.android.domain.delegation.ChildModelDefinition("replacement", 1) { error("must not open") }
            }, profileCurrent = { valid })
        assertThrows(IllegalStateException::class.java) { prepared.getValue(profile.id).current() }
    }

    @Test fun configurationRaceRejectsBeforeCreatingAnObsoleteModel() {
        var latest = config.copy(profiles = listOf(profile.copy(modelId = "new-record")))
        val changed = child.copy(id = "new-record", modelId = "new-api-model")
        val source = listOf(provider.copy(models = listOf(child, changed)))
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val resolve: (String, String) -> ModelSettings = { _, id ->
            if (id == changed.id) saved.copy(model = changed.modelId) else saved
        }
        val prepared = bindings.freeze(owner, config, source, resolve,
            latestConfig = { latest }, latestModel = { id ->
                val selected = bindings.freeze(owner, latest, source, resolve).getValue(id)
                latest = latest.copy(enabled = false)
                selected
            })
        assertThrows(IllegalStateException::class.java) { prepared.getValue(profile.id).current().create() }
        assertTrue(captured.isEmpty())
    }

    @Test fun configurationRaceCannotAdmitAnUncheckedModelOrProfileSet() {
        var latest = config.copy(profiles = listOf(profile.copy(modelId = "new-record")))
        val changed = child.copy(id = "new-record", modelId = "new-api-model")
        val source = listOf(provider.copy(models = listOf(child, changed)))
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val resolve: (String, String) -> ModelSettings = { _, id ->
            if (id == changed.id) saved.copy(model = changed.modelId) else saved
        }
        val prepared = bindings.freeze(owner, config, source, resolve,
            latestConfig = { latest }, latestModel = { id ->
                val selected = bindings.freeze(owner, latest, source, resolve).getValue(id)
                latest = latest.copy(enabled = false)
                selected
            }, latestModels = {
                val selected = bindings.freeze(owner, latest, source, resolve)
                latest = latest.copy(appliedPresetId = "preset")
                selected
            })
        assertThrows(IllegalStateException::class.java) { prepared.getValue(profile.id).current().create() }
        assertTrue(captured.isEmpty())
        latest = config.copy(profiles = listOf(profile.copy(modelId = changed.id)))
        assertThrows(IllegalStateException::class.java) { prepared.forNewRequests() }
        assertTrue(captured.isEmpty())
    }

    @Test fun legacyDisabledProfileAdmitsAndCreatesUntilItIsDeleted() {
        val restored = SubAgentProfile.fromJson(profile.toJson().put("enabled", false))
        val selection = config.copy(profiles = listOf(restored))
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val frozen = bindings.freeze(owner, selection, listOf(provider), { _, _ -> saved })
        assertEquals(setOf(profile.id), frozen.keys)
        frozen.getValue(profile.id).create()
        assertEquals(saved.model, captured.single().model)
        assertTrue(bindings.freeze(owner, selection.copy(profiles = emptyList()), listOf(provider),
            { _, _ -> error("deleted profile must not resolve credentials") }).isEmpty())
    }

    @Test fun unavailableNeighborsCannotBlockAnAvailableProfileOrReadTheirCredentials() {
        val offline = provider.copy(id = "offline", isEnabled = false)
        val hidden = child.copy(id = "disabled-record", isEnabled = false)
        val source = listOf(offline, provider.copy(models = listOf(child, hidden)))
        val mixed = config.copy(profiles = listOf(profile.copy(id = "a", providerId = offline.id),
            profile.copy(id = "b", modelId = hidden.id), profile.copy(id = "c", modelId = "missing"), profile))
        val frozen = SavedSubAgentRuntimeBindings { error("must not open model") }.freeze(owner,
            mixed.withAvailableModels(source), source, { slot, id ->
                assertEquals(profile.providerId, slot); assertEquals(profile.modelId, id); saved
            })
        assertEquals(setOf(profile.id), frozen.keys)
        assertTrue(mixed.withAvailableModels(emptyList()).profiles.isEmpty())
    }

    @Test fun disabledAdmissionReturnsEmptyWithoutReadingCredentials() {
        val bindings = SavedSubAgentRuntimeBindings()
        listOf(config.copy(enabled = false), config.copy(profiles = emptyList())).forEach { selection ->
            assertTrue(bindings.freeze(owner, selection, listOf(provider), { _, _ -> error("credentials must not be read") }).isEmpty())
        }
    }

    @Test fun unavailableSelectionsAndMediaRejectBeforeReadingCredentials() {
        var reads = 0
        val bindings = SavedSubAgentRuntimeBindings()
        val resolver: (String, String) -> ModelSettings = { _, _ -> reads++; saved }
        for ((configured, source) in listOf(
            config to provider.copy(id = "other"),
            config to provider.copy(isEnabled = false),
            config to provider.copy(models = emptyList()),
            config to provider.copy(models = listOf(child.copy(isEnabled = false))),
            config to provider.copy(models = listOf(child.copy(supportsImageGeneration = true))),
            config.copy(profiles = listOf(profile.copy(role = "image_generation"))) to provider,
            config.copy(profiles = listOf(profile.copy(role = "video_generation"))) to provider,
        )) assertThrows(IllegalArgumentException::class.java) {
            bindings.freeze(owner, configured, listOf(source), resolver)
        }
        assertEquals(0, reads)
    }

    @Test fun implementationAndReviewBothBindTheExplicitSavedModel() {
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        for (role in listOf("implementation", "review")) {
            val definition = bindings.freeze(owner, config.copy(profiles = listOf(profile.copy(role = role))),
                listOf(provider), { _, _ -> saved }).getValue(profile.id)
            assertEquals(if (role == "implementation") app.daiyu.android.domain.delegation.ChildModelRole.IMPLEMENTATION
                else app.daiyu.android.domain.delegation.ChildModelRole.REVIEW, definition.role)
            definition.create()
        }
        assertEquals(listOf(child.modelId, child.modelId), captured.map { it.model })
    }

    @Test fun changedOwnerOrCatalogRevisionInvalidatesPreparationWithoutChangingOldModels() {
        var revision = 1
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val prepared = bindings.freeze(owner, config, listOf(provider), { _, _ -> saved }, bindingsCurrent = { revision == 1 })
        assertTrue(prepared.isCurrent())
        revision = 3
        assertFalse(prepared.isCurrent())
        prepared.getValue(profile.id).create()
        assertEquals("fixture-key", captured.single().apiKey)
    }

    @Test fun actualApiModelAndCustomModelMustMatchSavedSelection() {
        val bindings = SavedSubAgentRuntimeBindings()
        for (settings in listOf(saved.copy(model = "parent-model"), saved.copy(requestOptions =
            ProviderRequestOptions("""{"model":"unexpected"}""")), saved.copy(requestOptions =
            ProviderRequestOptions("""{"service_tier":"fast"}""")))) {
            assertThrows(IllegalArgumentException::class.java) {
                bindings.freeze(owner, config, listOf(provider), { _, _ -> settings })
            }
        }
    }

    @Test fun providerChangeDuringPreparationRejectsBeforeAnyModelIsCreated() {
        var reads = 0; var opens = 0
        val bindings = SavedSubAgentRuntimeBindings { opens++; noNetwork }
        assertThrows(IllegalArgumentException::class.java) {
            bindings.freeze(owner, config, listOf(provider), { _, _ ->
                if (++reads == 1) saved else saved.copy(apiKey = "replacement-key")
            })
        }
        assertEquals(0, opens)
    }

    @Test fun profilesUsingSameProviderApiHaveIndependentLimitsAndConversationScopedPools() {
        val firstProfile = profile.copy(parallelLimit = 1)
        val second = profile.copy(id = "second", parallelLimit = 0)
        val configured = config.copy(profiles = listOf(firstProfile, second))
        val bindings = SavedSubAgentRuntimeBindings()
        val first = bindings.freeze(owner, configured, listOf(provider), { _, _ -> saved })
        val other = bindings.freeze(SubAgentConfigKey.Conversation("other"), configured, listOf(provider), { _, _ -> saved })
        assertNotEquals(first.getValue(profile.id).poolKey, first.getValue(second.id).poolKey)
        assertNotEquals(first.getValue(profile.id).poolKey, other.getValue(profile.id).poolKey)
        assertEquals(1, first.getValue(profile.id).parallelLimit)
        assertEquals(0, first.getValue(second.id).parallelLimit)
        val changed = bindings.freeze(owner, configured.copy(profiles = listOf(firstProfile.copy(parallelLimit = 4), second)),
            listOf(provider), { _, _ -> saved })
        assertEquals(first.getValue(profile.id).poolKey, changed.getValue(profile.id).poolKey)
        assertEquals(4, changed.getValue(profile.id).parallelLimit)
        assertEquals(0, changed.getValue(second.id).parallelLimit)
    }

    private fun capture(selected: SubAgentProfile, settings: ModelSettings, model: SubAgentModel = child): ProviderSnapshot {
        var result: ProviderSnapshot? = null
        val bindings = SavedSubAgentRuntimeBindings { result = it; noNetwork }
        bindings.freeze(owner, config.copy(profiles = listOf(selected)), listOf(provider.copy(models = listOf(model))),
            { _, _ -> settings }).getValue(selected.id).create()
        return requireNotNull(result)
    }

    @Test fun reasoningAndSpeedRemainIndependentAndDoNotMutateSavedSettings() {
        val high = profile.copy(reasoning = ReasoningEffort.HIGH)
        val response = capture(high, saved)
        assertEquals("high", JSONObject(response.requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
        assertEquals("", saved.requestOptions.customBody)
        val messages = capture(high, saved.copy(protocol = ProviderProtocol.MESSAGES))
        assertEquals("adaptive", JSONObject(messages.requestOptions.customBody).getJSONObject("thinking").getString("type"))
        assertEquals("high", JSONObject(messages.requestOptions.customBody).getJSONObject("output_config").getString("effort"))
        val chat = capture(high, saved.copy(protocol = ProviderProtocol.CHAT_COMPLETIONS))
        assertEquals("high", JSONObject(chat.requestOptions.customBody).getString("reasoning_effort"))
        assertEquals("none", JSONObject(capture(profile, saved).requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
        assertEquals("none", JSONObject(capture(profile.copy(reasoning = ReasoningEffort.DEFAULT), saved).requestOptions.customBody)
            .getJSONObject("reasoning").getString("effort"))
        assertEquals("high", JSONObject(capture(profile, saved, child.copy(defaultReasoning = ReasoningEffort.HIGH)).requestOptions.customBody)
            .getJSONObject("reasoning").getString("effort"))
        val off = capture(profile.copy(reasoning = ReasoningEffort.OFF), saved)
        assertEquals("none", JSONObject(off.requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
    }

    @Test fun nonGptRequestNeverReceivesTheProfilesSpeed() {
        val selected = profile.copy(gptSpeed = GptSpeedMode.FAST, reasoning = ReasoningEffort.HIGH)
        val frozen = capture(selected, saved)
        assertNull(frozen.requestOptions.speedMode)
        assertEquals("high", JSONObject(frozen.requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
        assertEquals(GptSpeedMode.FAST, selected.gptSpeed)
    }

    @Test fun changedSpeedOnlyAffectsTheNextFrozenDefinition() {
        val gpt = child.copy(modelId = "gpt-6.1-sol", supportsGptSpeed = true, defaultReasoning = ReasoningEffort.HIGH)
        val fast = profile.copy(gptSpeed = GptSpeedMode.FAST)
        val normal = fast.copy(gptSpeed = GptSpeedMode.NORMAL)
        val captured = mutableListOf<ProviderSnapshot>()
        val bindings = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        val source = listOf(provider.copy(models = listOf(gpt)))
        val resolve: (String, String) -> ModelSettings = { _, _ -> saved.copy(model = gpt.modelId) }
        val first = bindings.freeze(owner, config.copy(profiles = listOf(fast)), source, resolve)
        val second = bindings.freeze(owner, config.copy(profiles = listOf(normal)), source, resolve)
        first.getValue(profile.id).create(); second.getValue(profile.id).create()
        assertEquals(listOf(GptSpeedMode.FAST, GptSpeedMode.NORMAL), captured.map { it.requestOptions.speedMode })
    }

    @Test fun codexAndOAuthFreezeAllThreeSpeedModesAndPreserveAuthentication() {
        val gpt = child.copy(modelId = "gpt-6.1-sol", supportsGptSpeed = true, defaultReasoning = ReasoningEffort.HIGH)
        val auth = app.daiyu.android.model.oauth.CodexAuth("00000000-0000-0000-0000-000000000001")
        for (oauth in listOf(false, true)) for (speed in GptSpeedMode.entries) {
            val settings = saved.copy(model = gpt.modelId,
                endpoint = if (oauth) app.daiyu.android.model.oauth.CodexOAuthProtocol.BASE_URL else saved.endpoint,
                responsesPath = if (oauth) "/responses" else "", apiKey = if (oauth) "" else saved.apiKey,
                oauth = auth.takeIf { oauth }, requestOptions = ProviderRequestOptions(codex = !oauth,
                    customBody = """{"metadata":{"fixture":"kept"}}"""))
            val frozen = capture(profile.copy(gptSpeed = speed), settings, gpt)
            assertEquals(settings.oauth, frozen.oauth)
            assertEquals(settings.apiKey, frozen.apiKey)
            assertEquals(settings.requestOptions.codex, frozen.requestOptions.codex)
            assertEquals("kept", JSONObject(frozen.requestOptions.customBody).getJSONObject("metadata").getString("fixture"))
            assertEquals("high", JSONObject(frozen.requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
            assertEquals("""{"metadata":{"fixture":"kept"}}""", settings.requestOptions.customBody)
            assertEquals(speed, frozen.requestOptions.speedMode)
            val request = frozen.requestOptions.apply(JSONObject().put("model", gpt.modelId)
                .put("stream", true).put("input", "test"), ProviderProtocol.RESPONSES)
            if (oauth) app.daiyu.android.model.oauth.CodexRequestPolicy.apply(request, speed)
            val wire = request
            when (speed) {
                GptSpeedMode.NORMAL -> assertFalse(wire.has("service_tier"))
                GptSpeedMode.FAST -> assertEquals("priority", wire.getString("service_tier"))
                GptSpeedMode.ULTRA_FAST -> assertEquals("ultrafast", wire.getString("service_tier"))
            }
        }
    }

    @Test fun absentProfileOverrideInheritsSavedSpeedAndExplicitNormalWins() {
        val gpt = child.copy(modelId = "gpt-6.1-sol", supportsGptSpeed = true, defaultReasoning = ReasoningEffort.HIGH)
        for (speed in GptSpeedMode.entries) {
            val settings = saved.copy(model = gpt.modelId, requestOptions = ProviderRequestOptions(speedMode = speed))
            val inherited = capture(profile, settings, gpt)
            assertEquals(speed, inherited.requestOptions.speedMode)
            val explicit = capture(profile.copy(gptSpeed = GptSpeedMode.NORMAL), settings, gpt)
            assertEquals(GptSpeedMode.NORMAL, explicit.requestOptions.speedMode)
            assertEquals(speed, inherited.requestOptions.speedMode)
            assertEquals(speed, settings.requestOptions.speedMode)
            assertNull(profile.gptSpeed)
        }
    }
    @Test fun everyChildPreferenceReachesItsFactoryDespiteMandatoryModelMetadata() {
        val required = child.copy(modelId = "gpt-6.1-sol", reasoningMandatory = true, reasoningCanDisable = false)
        val captured = mutableListOf<ProviderSnapshot>()
        val binding = SavedSubAgentRuntimeBindings { captured += it; noNetwork }
        for (effort in ReasoningEffort.textChoices(required.modelId)) {
            val selected = profile.copy(reasoning = effort)
            val frozen = binding.freeze(owner, config.copy(profiles = listOf(selected)),
                listOf(provider.copy(models = listOf(required))), { _, _ -> saved.copy(model = required.modelId, reasoningOverride = false) })
            frozen.getValue(selected.id).create()
            assertEquals(if (effort == ReasoningEffort.OFF) "none" else effort.wireValue,
                JSONObject(captured.last().requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
            assertEquals(effort, selected.reasoning)
        }
        assertEquals(7, captured.size)
    }

}
