package app.daiyu.android.ui.components.subagent

import app.daiyu.android.delegation.SubAgentModel
import app.daiyu.android.delegation.SubAgentProfile
import app.daiyu.android.delegation.SubAgentProvider
import app.daiyu.android.delegation.projectSubAgentProvider
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.catalog.CatalogModelParameters
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.catalog.SavedCatalogModel
import app.daiyu.android.model.catalog.SavedModelCatalogSnapshot
import org.junit.Assert.*
import org.junit.Test

class SubAgentModelPickerProjectorTest {
    @Test fun peerPickerUsesGenerationNotVisionAndRejectsAmbiguousSelectionsBeforeFiltering() {
        val row = SavedCatalogModel("image-video-reader", "Vision", CatalogModelParameters(visionOverride = true,
            generationOutput = CatalogOutput.OTHER))
        val projected = projectSubAgentProvider(SavedModelCatalogSnapshot("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 1, listOf(row)),
            ProviderProtocol.RESPONSES)
        val text = projected.models.single()
        val image = text.copy(id = "image", supportsImageGeneration = true)
        val video = text.copy(id = "video", supportsVideoGeneration = true)
        val provider = projected.copy(models = listOf(text, image, video, text.copy(id = "duplicate"),
            image.copy(id = "duplicate"), text.copy(id = "disabled", isEnabled = false), text.copy(id = "blank", modelId = "")))
        val peer = SubAgentProfile("peer", "Peer", "peer", provider.id, image.id)
        val state = SubAgentModelPickerProjector.project(listOf(provider), peer)
        assertEquals(listOf(text.id), state.providerGroups.single().models.map { it.id })
        assertNull(state.selectedModel)
        assertTrue(SubAgentModelPickerProjector.project(listOf(provider, provider.copy(isEnabled = false)), peer).providerGroups.isEmpty())
        for (media in listOf(image, video)) {
            val delegate = peer.copy(role = "${media.id}_generation", modelId = media.id)
            assertEquals(media.id, SubAgentModelPickerProjector.project(listOf(provider), delegate).selectedModel?.id)
        }
    }

    @Test fun identicalApiAndDisplayNamesDoNotMergeDifferentSavedSelections() {
        val first = SubAgentModel("selection-a", "same-api", "Same")
        val second = first.copy(id = "selection-b")
        val state = SubAgentModelPickerProjector.project(listOf(SubAgentProvider("provider", "Provider", listOf(first, second))),
            "provider", "selection-b")
        assertEquals(listOf("selection-a", "selection-b"), state.providerGroups.single().models.map { it.id })
        assertEquals("selection-b", state.selectedModel?.id)
        assertEquals(listOf("same-api", "same-api"), state.providerGroups.single().models.map { it.apiModelId })
    }

    @Test fun caseDistinctApiModelsKeepOrderAndSelectionIdentity() {
        val first = SubAgentModel("upper", "Model-A")
        val second = SubAgentModel("lower", "model-a")
        val state = SubAgentModelPickerProjector.project(listOf(SubAgentProvider("provider", "Provider", listOf(first, second))),
            "provider", "lower")
        assertEquals(listOf("Model-A", "model-a"), state.providerGroups.single().models.map { it.displayName })
        assertEquals("lower", state.selectedModel?.id)
    }

    @Test fun duplicateSelectionAndUnavailableModelsDoNotBecomeExtraChoices() {
        val first = SubAgentModel("selection", "model")
        val provider = SubAgentProvider("provider", "Provider", listOf(first, first.copy(modelId = "unexpected"),
            first.copy(id = "disabled", isEnabled = false), first.copy(id = "speech", supportsSpeechSynthesis = true)))
        val state = SubAgentModelPickerProjector.project(listOf(provider, provider.copy(id = "off", isEnabled = false)), "provider", "speech")
        assertEquals(listOf("selection"), state.providerGroups.single().models.map { it.id })
        assertNull(state.selectedModel)
    }
}
