package app.daiyu.android.domain

import java.net.URI

/** The subscription routes are distinct from the metered Ark /api/v3 routes. */
object ArkAgentPlanEndpoint {
    const val MESSAGES_BASE_PATH = "/api/plan"
    const val MESSAGES_PREFIX = "$MESSAGES_BASE_PATH/v1"
    const val OPENAI_BASE_PATH = "/api/plan/v3"

    /** Match only the official HTTPS origin and an exact (not decoded) path. */
    fun matches(uri: URI, vararg paths: String): Boolean =
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("ark.cn-beijing.volces.com", ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443) && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && uri.rawPath.orEmpty().trimEnd('/') in paths
}
