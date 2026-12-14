package app.daiyu.android.domain

import org.junit.Assert.*
import org.junit.Test

class ModelFailureDetailsTest {
    @Test fun chineseDetailsKeepRawCodesAndUsefulNetworkEvidence() {
        val detail = ModelRequestDiagnostic(429, providerDetail = ModelProviderDetail.sanitized(
            code = "quota_exceeded_123", type = "insufficient_quota", message = "Insufficient balance", requestId = "req-42"),
            transport = ModelTransportDiagnostic(ModelTransportPhase.READING_STREAM, ModelTransportCause.SOCKET,
                ModelRequestKind.RESUME, 1200, 1000, 3, 400, true, false, socketDetail = ModelSocketDetail.RESET))
        val value = modelFailureDetails(ModelFailure.RATE_LIMIT, detail)
        for (part in listOf("HTTP 429", "quota_exceeded_123", "req-42", "账户余额或可用额度不足", "服务商原文：Insufficient balance")) assertTrue(part, value.contains(part))
        assertFalse(value.contains("READING_STREAM")); assertFalse(value.contains("true"))
        assertTrue(modelFailureDetails(ModelFailure.NETWORK).startsWith("NETWORK\n"))
        for (noise in listOf("传输诊断", "错误分类", "本地错误码", "1200 毫秒")) assertFalse(value.contains(noise))
    }
    @Test fun selectedFieldsAreBoundedAndCredentialsAreRemovedBeforeGenericRules() {
        val input = "联系 Alice https://internal.invalid/A123"
        val detail = ModelProviderDetail.sanitized(code = "E123", message = "Rejected $input Cookie: sid=AbCdEf123; token=HiddenValue", secrets = listOf(input, "AbCdEf123", "HiddenValue"))!!
        for (privateValue in listOf("Alice", "internal.invalid", "AbCdEf123", "HiddenValue")) assertFalse(detail.toString().contains(privateValue))
        assertEquals("E123", detail.code)
        assertNull(ModelProviderDetail.sanitized(message = "x".repeat(4097)))
        assertNull(ModelProviderDetail.sanitized(message = "private", secrets = listOf("")))
        assertEquals("NETWORK", ModelRequestException(ModelFailure.NETWORK).detailedMessage.lineSequence().first())
    }
    @Test fun childDetailsUseOneBoundAcrossRunningAndFailedRecords() {
        val owner = app.daiyu.android.domain.delegation.ChildRunOwner("conversation", "run", "group", 1, "child", "message")
        val record = app.daiyu.android.domain.delegation.ChildTaskRecord(owner, "parent", "owner", 0, "profile", "task")
        val limit = app.daiyu.android.domain.delegation.ChildTaskRecord.MAX_DETAIL_CHARS
        for (length in listOf(201, limit)) assertEquals(length, record.copy(detail = "详".repeat(length)).detail!!.length)
        try { record.copy(detail = "详".repeat(limit + 1)); fail("oversized details accepted") }
        catch (_: IllegalArgumentException) {}
    }

    @Test fun deadlineRetainsLastDetailedCauseWhileKeepingItsShortNotice() {
        val cause = modelFailureDetails(ModelFailure.SERVER, ModelRequestDiagnostic(503))
        val failure = TransportReconnectDeadlineException(failureDetails = cause)
        assertTrue(failure.detailedMessage.startsWith(failure.userMessage + "\n\n"))
        assertTrue(failure.detailedMessage.contains("HTTP 503"))
    }
    @Test fun exactUnsupportedReasoningIsNotReplacedByGenericProviderTranslation() {
        val diagnostic = ModelRequestDiagnostic(422, RequestRejection.UNSUPPORTED_VALUE, RequestField.REASONING,
            RequestReasoningEffort.LOW, providerDetail = ModelProviderDetail.sanitized(
                code = "unsupported_value", message = "This model does not support low reasoning", requestId = "req-low"))
        val detail = modelFailureDetails(ModelFailure.REQUEST, diagnostic)
        assertTrue(detail.startsWith("unsupported_value · HTTP 422\n\n模型不支持低思考（reasoning）"))
        assertTrue(detail.contains("服务商原文：This model does not support low reasoning"))
        assertTrue(detail.contains("请求 ID：req-low"))
    }

    @Test fun providerBillingExplanationSurvivesGenericPayloadStatus() {
        val diagnostic = ModelRequestDiagnostic(413, RequestRejection.PAYLOAD_TOO_LARGE,
            providerDetail = ModelProviderDetail.sanitized(code = "vendor_901", type = "billing_error",
                message = "Insufficient balance", requestId = "req-456"))
        val details = modelFailureDetails(ModelFailure.REQUEST, diagnostic)
        assertTrue(details.startsWith("vendor_901 · HTTP 413\n\n账户余额或可用额度不足"))
        assertTrue(details.contains("服务商原文：Insufficient balance"))
        assertTrue(details.contains("请求 ID：req-456"))
        assertEquals(RequestRejection.PAYLOAD_TOO_LARGE, diagnostic.rejection)
        assertEquals("REQUEST · HTTP 413\n\n" + RequestRejection.PAYLOAD_TOO_LARGE.userMessage,
            modelFailureDetails(ModelFailure.REQUEST, diagnostic.copy(providerDetail = null)))
    }

    @Test fun timeoutKeepsItsDiagnosticCodeAndUsesAShortSummary() {
        assertEquals("请求超时", ModelFailure.TIMEOUT.userMessage)
        assertEquals("TIMEOUT\n\n模型请求超时。", modelFailureDetails(ModelFailure.TIMEOUT))
    }

    @Test fun emptyToolTerminalExplainsTheMissingOutputWithoutSuggestingAutomaticReplay() {
        val transport = ModelTransportDiagnostic(
            ModelTransportPhase.DECODING, ModelTransportCause.PROTOCOL, ModelRequestKind.POST,
            100, 80, 54, 2, true, false, streamStage = ModelStreamStage.RESPONSE_COMPLETED,
            streamIssue = ModelStreamIssue.TOOL_UNCONFIRMED, terminalOutputCount = 0)
        for (count in listOf(0, 1, null)) {
            val details = modelFailureDetails(ModelFailure.PROTOCOL,
                ModelRequestDiagnostic(transport = transport.copy(terminalOutputCount = count)))
            assertEquals(count == 0, details.contains("最终输出列表为空"))
            assertFalse(details.contains("自动重发"))
            assertTrue(details.contains("请尝试其他模型或接口"))
        }
    }

    @Test fun toolConfirmationDetailsDescribeOnlyTheRejectedCondition() {
        val reasons = mapOf(
            ModelStreamIssue.TOOL_OUTPUT_ECHO to "工具结果当作新调用",
            ModelStreamIssue.TOOL_DUPLICATE_ID to "重复的工具调用编号",
            ModelStreamIssue.TOOL_UNCONFIRMED to "缺少此前声明的工具调用",
            ModelStreamIssue.TOOL_NAME_MISMATCH to "不同的工具名称",
            ModelStreamIssue.TOOL_ARGUMENT_MISMATCH to "不同的工具参数",
        )
        for ((issue, description) in reasons) {
            val diagnostic = ModelRequestDiagnostic(transport = ModelTransportDiagnostic(
                ModelTransportPhase.DECODING, ModelTransportCause.PROTOCOL, ModelRequestKind.POST,
                100, 80, 54, 2, true, false, streamStage = ModelStreamStage.RESPONSE_COMPLETED, streamIssue = issue))
            val details = modelFailureDetails(ModelFailure.PROTOCOL, diagnostic)
            assertTrue(details.startsWith("PROTOCOL\n\n"))
            assertTrue(details.contains(description))
            assertFalse(details.contains("未执行"))
            assertFalse(details.contains(issue.name))
            assertFalse(details.contains("DECODING"))
        }
    }

}
