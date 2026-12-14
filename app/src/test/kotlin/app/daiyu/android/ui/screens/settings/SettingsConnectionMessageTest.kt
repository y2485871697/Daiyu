package app.daiyu.android.ui.screens.settings

import app.daiyu.android.model.catalog.ModelConnectionResult
import app.daiyu.android.model.catalog.RemoteModelFailure
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsConnectionMessageTest {
    @Test fun speechSuccessIsConcise() {
        assertEquals("语音合成成功", connectionTestMessage(ModelConnectionResult.SpeechConnected, speechOnly = true))
    }

    @Test fun catalogSuccessKeepsActualModelCount() {
        for (count in listOf(0, 1, 11)) {
            assertEquals("连接成功，返回 $count 个模型", connectionTestMessage(ModelConnectionResult.Connected(count)))
        }
    }

    @Test fun everyFailureUsesOnlyTheMatchingShortResult() {
        for (reason in RemoteModelFailure.entries) {
            val result = ModelConnectionResult.Failed(reason)
            assertEquals("连接失败", connectionTestMessage(result))
            assertEquals("语音合成失败", connectionTestMessage(result, speechOnly = true))
        }
    }

    @Test fun officialArkPlanShowsDistinctSafeDiagnosticsForBothBaseUrls() {
        val origin = "https://ark.cn-beijing.volces.com"
        for (path in listOf("/api/plan", "/api/plan/v3/")) {
            val endpoint = origin + path
            assertEquals("鉴权失败，请检查 Agent Plan 的 API Key（HTTP 401）", connectionTestMessageForEndpoint(
                ModelConnectionResult.Failed(RemoteModelFailure.AUTHENTICATION, 401), endpoint))
            assertEquals("Agent Plan 接口不可用，请核对地址与上游格式（HTTP 404）", connectionTestMessageForEndpoint(
                ModelConnectionResult.Failed(RemoteModelFailure.ENDPOINT, 404), endpoint))
            assertEquals("无法连接上游，请检查网络", connectionTestMessageForEndpoint(
                ModelConnectionResult.Failed(RemoteModelFailure.NETWORK), endpoint))
            assertEquals("连接成功，返回 2 个模型", connectionTestMessageForEndpoint(ModelConnectionResult.Connected(2), endpoint))
        }
    }

    @Test fun authenticatedPlanDoesNotClaimCatalogOrInferenceSuccess() {
        val result = ModelConnectionResult.ArkPlanAuthenticated
        assertEquals("连接成功", connectionTestMessage(result))
        assertEquals("连接成功", connectionTestMessageForEndpoint(result, "https://ark.cn-beijing.volces.com/api/plan/v3"))
    }

    @Test fun diagnosticsDoNotApplyToMeteredArkOrLookalikeOrigins() {
        val failure = ModelConnectionResult.Failed(RemoteModelFailure.AUTHENTICATION, 401)
        for (endpoint in listOf("https://ark.cn-beijing.volces.com/api/v3",
            "https://ark.cn-beijing.volces.com.example.invalid/api/plan/v3", "not a URI")) {
            assertEquals("连接失败", connectionTestMessageForEndpoint(failure, endpoint))
        }
    }

}
