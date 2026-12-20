package app.daiyu.android.model.generation

import junit.framework.TestCase

/** Same randomized fixtures as the JVM suite, using Android JSON, URI and HTML handling.
 * No network, user settings or real generation request. */
class MediaLookupFlowDeviceTest : TestCase() {
    fun testFourModesFromSearchCardToSingleUseRequest() {
        MediaPublicFlowTest().documentSelectionThroughSingleUsePlacementInAllFourModes()
    }

    fun testPageChoiceAndEvidence() {
        MediaPageReadTest().apply {
            numberOnlyAfterRankingTheFinalCandidatesInAllModes()
            staticArticleInsteadOfShortContainerRejectsHiddenEvidence()
            shortPageCanUseOnlyDeclaredSamePageRepresentation()
            versionAndInputMustMatchTheRequestNotTheResponse()
            cancellationIsNotARenderFallback()
        }
    }
}
