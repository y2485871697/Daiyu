package app.daiyu.android.model.catalog

/** Each success describes only its probe, not general model or media/tool support. */
internal sealed interface ModelConnectionResult {
    data class Connected(val modelCount: Int) : ModelConnectionResult
    data object ArkPlanAuthenticated : ModelConnectionResult
    data object SpeechConnected : ModelConnectionResult
    data class Failed(val reason: RemoteModelFailure, val httpStatus: Int? = null) : ModelConnectionResult
}
