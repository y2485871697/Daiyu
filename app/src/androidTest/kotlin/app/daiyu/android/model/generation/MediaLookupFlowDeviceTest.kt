package app.daiyu.android.model.generation

import junit.framework.TestCase

/** Same randomized fixtures as the JVM suite, using Android JSON, URI and HTML handling.
 * No network, user settings or real generation request. */
class MediaLookupFlowDeviceTest : TestCase() {
    fun testKeepPriorDocuments() {
        MediaResearchTest().keepPriorPagesAfterDocumentRejection()
    }

    fun testPendingPublicSearch() {
        MediaResearchTest().searchPendingIsDistinctFromTransportFailure()
    }

    fun testResearchAgent() {
        MediaResearchTest().apply {
            fourModesWithoutNative()
            nativeCitationsOnlySeedNavigation()
            rejectUnprovedActionsAndStopOnce()
        }
    }

    fun testFourModesFromSearchCardToSingleUseRequest() {
        MediaPublicFlowTest().documentSelectionThroughSingleUsePlacementInAllFourModes()
    }

    fun testNativeReceiptAndDocumentTraceRemainSeparate() {
        MediaDiscoveryTest().completedReplyWithoutSearchEvidenceUsesASeparateDocumentOnlyCall()
    }

    fun testPageChoiceAndEvidence() {
        MediaPageReadTest().apply {
            numberOnlyAfterRankingTheFinalCandidatesInAllModes()
            staticArticleInsteadOfShortContainerRejectsHiddenEvidence()
            shortPageCanUseOnlyDeclaredSamePageRepresentation()
            versionAndInputMustMatchTheRequestNotTheResponse()
            shortRenderRetainsEarlierRejectionsWithoutPageData()
            cancellationIsNotARenderFallback()
        }
    }
}
