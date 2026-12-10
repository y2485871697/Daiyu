package app.daiyu.android.model

import app.daiyu.android.domain.ArkAgentPlanEndpoint
import java.net.URI

/** Ark Agent Plan uses Bearer auth even for the Anthropic wire format. */
internal fun setMessagesCredential(endpoint: URI, apiKey: String, setHeader: (String, String) -> Unit) {
    if (ArkAgentPlanEndpoint.matches(endpoint,
            "${ArkAgentPlanEndpoint.MESSAGES_PREFIX}/messages", "${ArkAgentPlanEndpoint.MESSAGES_PREFIX}/models")) {
        setHeader("Authorization", "Bearer $apiKey")
    } else {
        setHeader("x-api-key", apiKey)
    }
}
