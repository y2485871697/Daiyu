package app.daiyu.android.model

import app.daiyu.android.diagnostics.putOutputItemDone
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ResponsesProtocolCompatibilityTest {
    @Test fun protocolDiagnosticsNameOnlyTheFixedEventStageAndRejectedCondition() {
        val canary = "PRIVATE_CONTENT_UNKNOWN_EVENT"
        fun frame(event: String) = "data: $event\n\n"
        val fixtures = listOf(
            frame("{invalid $canary}") to (ModelStreamStage.JSON_ENVELOPE to ModelStreamIssue.JSON_SHAPE),
            frame("""{"payload":"$canary"}""") to (ModelStreamStage.JSON_ENVELOPE to ModelStreamIssue.JSON_SHAPE),
            frame("""{"type":"response.output_text.delta","item_id":"$canary","delta":"x","content_index":-1}""") to
                (ModelStreamStage.TEXT_DELTA to ModelStreamIssue.INDEX_VALUE),
            frame("""{"type":"response.output_text.delta","item_id":"$canary"}""") to
                (ModelStreamStage.TEXT_DELTA to ModelStreamIssue.JSON_SHAPE),
            frame("""{"type":"response.output_item.done","item":{"type":"function_call","call_id":"$canary","name":"lookup","arguments":"not-json"}}""") to
                (ModelStreamStage.OUTPUT_ITEM_STOP to ModelStreamIssue.TOOL_ARGUMENTS),
            frame("""{"type":"response.completed","response":{"status":"failed","output":[]}}""") to
                (ModelStreamStage.RESPONSE_COMPLETED to ModelStreamIssue.RESPONSE_STATUS),
            frame("""{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call_output"}]}}""") to
                (ModelStreamStage.RESPONSE_COMPLETED to ModelStreamIssue.TOOL_OUTPUT_ECHO))
        for ((wire, expected) in fixtures) {
            val trace = ProviderRequestTrace()
            val events = mutableListOf<ModelEvent>()
            val failure = trace.reader(wire.byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, events::add) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            val transport = diagnosed.diagnostic!!.transport!!
            assertEquals(expected.first, transport.streamStage)
            assertEquals(expected.second, transport.streamIssue)
            assertEquals(ModelFailure.PROTOCOL, diagnosed.failure)
            assertFalse(transport.toString().contains(canary))
            assertFalse(diagnosed.detailedMessage.contains(canary))
            assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput || it is ModelEvent.Usage })
        }
    }

    @Test fun itemDoneFailureRecordsOnlyFixedKindsChecksAndCounts() {
        val canary = "PRIVATE_REJECTED_ITEM_CANARY"
        fun search() = event("web_search_call").put("id", canary).put("status", "completed")
        fun done(item: JSONObject) = event("response.output_item.done").put("item", item)
        val fixtures = listOf(
            event("response.output_item.done").put("item", canary) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.MISSING, ModelOutputItemDoneCheck.ITEM_ENVELOPE),
            done(search()) to ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.WEB_SEARCH_CALL,
                ModelOutputItemDoneCheck.SEARCH_VALIDATION, ModelSearchValidationCheck.CALL_FIELDS,
                ModelSearchCallField.ACTION, missingFields = 1, extraFields = 0),
            done(search().put(canary, canary).put("action", event("search"))) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.WEB_SEARCH_CALL,
                    ModelOutputItemDoneCheck.SEARCH_VALIDATION, ModelSearchValidationCheck.CALL_FIELDS,
                    missingFields = 0, extraFields = 1),
            done(search().put("action", event("search").put("sources", JSONArray().put(canary)))) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.WEB_SEARCH_CALL,
                    ModelOutputItemDoneCheck.SEARCH_VALIDATION, ModelSearchValidationCheck.SOURCE_FIELDS),
            done(search().put("action", event("open_page").put("url", "invalid-$canary"))) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.WEB_SEARCH_CALL,
                    ModelOutputItemDoneCheck.SEARCH_VALIDATION, ModelSearchValidationCheck.PAGE_ACTION_URL),
            done(event("reasoning").put("id", canary).put("summary", canary)) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.REASONING, ModelOutputItemDoneCheck.REASONING),
            done(call("not-json-$canary")) to
                ModelOutputItemDoneDiagnostic(ModelTerminalItemKind.FUNCTION_CALL, ModelOutputItemDoneCheck.TOOL_CALL),
        )
        for ((wire, expected) in fixtures) {
            val trace = ProviderRequestTrace()
            val emitted = mutableListOf<ModelEvent>()
            val failure = trace.reader(frame(wire).byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, emitted::add) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            val transport = diagnosed.diagnostic!!.transport!!
            assertEquals(ModelFailure.PROTOCOL, diagnosed.failure)
            assertEquals(ModelStreamStage.OUTPUT_ITEM_STOP, transport.streamStage)
            assertEquals(expected, transport.outputItemDone)
            assertTrue(emitted.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput })
            assertFalse(transport.toString().contains(canary))
            val row = JSONObject().apply { putOutputItemDone(transport) }
            assertFalse(row.toString().contains(canary))
            assertFalse(diagnosed.detailedMessage.contains(canary))
            val json = row.getJSONObject("output_item_done")
            assertEquals(expected.kind.name, json.getString("kind"))
            assertEquals(expected.check.name, json.getString("check"))
            assertEquals(expected.searchCheck?.name, json.opt("search_check"))
            assertEquals(expected.missingCallField?.name, json.opt("missing_call_field"))
            assertEquals(expected.missingFields, json.opt("missing_fields"))
            assertEquals(expected.extraFields, json.opt("extra_fields"))
            assertNull(trace.diagnostic(failure, ModelFailure.NETWORK).outputItemDone)
        }
    }

    @Test fun acceptedItemDoneDoesNotAnnotateLaterProtocolFailure() {
        val trace = ProviderRequestTrace()
        val search = event("web_search_call").put("id", "ws_search").put("status", "completed")
            .put("action", event("search").put("query", "test"))
        val wire = frame(event("response.output_item.done").put("item", search)) +
            frame(event("response.completed").put("response", JSONObject().put("status", "failed")))
        val failure = trace.reader(wire.byteInputStream()).use { reader ->
            assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, {}) }
        }
        val transport = trace.diagnostic(failure, ModelFailure.PROTOCOL)
        assertEquals(ModelStreamStage.RESPONSE_COMPLETED, transport.streamStage)
        assertNull(transport.outputItemDone)
        assertEquals(0, JSONObject().apply { putOutputItemDone(transport) }.length())
    }

    @Test fun consumerFailureNeverBecomesAProviderProtocolDiagnostic() {
        val trace = ProviderRequestTrace()
        val failure = org.json.JSONException("PRIVATE_SINK_FAILURE")
        val wire = "data: {\"type\":\"response.output_text.done\",\"item_id\":\"text\",\"text\":\"accepted\"}\n\n"
        trace.reader(wire.byteInputStream()).use { reader ->
            val caught = assertThrows(org.json.JSONException::class.java) {
                ResponsesStream.readBuffered(reader, { false }, { throw failure })
            }
            assertSame(failure, caught)
        }
        assertNull(trace.streamIssue)
    }

    private fun frame(value: JSONObject) = "data: $value\n\n"
    private fun event(type: String) = JSONObject().put("type", type)
    private fun call(arguments: String = "{}") = JSONObject().put("type", "function_call").put("call_id", "call").put("name", "lookup").put("arguments", arguments)
    private fun terminal(vararg items: JSONObject) = event("response.completed").put("response", JSONObject().put("status", "completed")
        .put("output", JSONArray(items.toList())))
    @Test fun optionalIndexesAndDoneWithoutTextPreserveDeltas() {
        val events = mutableListOf<ModelEvent>()
        val stream = frame(event("response.output_text.delta").put("item_id", "m").put("delta", "hello")) +
            frame(event("response.output_text.done").put("item_id", "m")) + frame(terminal())
        ResponsesStream.read(stream.reader().buffered(), { false }, events::add)
        assertEquals("hello", events.filterIsInstance<ModelEvent.TextFinal>().last().text)
    }
    @Test fun functionArgumentDeltasAreExposedAsModelOutput() {
        val events = mutableListOf<ModelEvent>()
        val stream = frame(event("response.function_call_arguments.delta").put("item_id", "item-call").put("delta", "{\"x\":")) +
            frame(event("response.function_call_arguments.delta").put("item_id", "item-call").put("delta", "1}")) +
            frame(terminal(call("{\"x\":1}")))
        ResponsesStream.read(stream.reader().buffered(), { false }, events::add)
        assertEquals(listOf("{\"x\":", "1}"), events.filterIsInstance<ModelEvent.OutputDelta>().map { it.text })
    }

    @Test fun summaryIndexFallsBackToContentIndexAndDoneCanBeEmpty() {
        val events = mutableListOf<ModelEvent>()
        val stream = frame(event("response.reasoning_summary_text.delta").put("item_id", "r").put("content_index", 2).put("delta", "summary")) +
            frame(event("response.reasoning_summary_text.done").put("item_id", "r")) + frame(terminal())
        ResponsesStream.read(stream.reader().buffered(), { false }, events::add)
        assertEquals("summary", events.filterIsInstance<ModelEvent.ReasoningDelta>().last().text)
    }
    @Test fun terminalOnlyCallsAreConfirmedOnce() {
        val events = mutableListOf<ModelEvent>()
        val out = ResponsesStream.read(frame(terminal(call())).reader().buffered(), { false }, events::add)
        assertEquals(1, out.size); assertEquals(1, events.filterIsInstance<ModelEvent.ToolReady>().size)
    }
    @Test fun itemDoneWithoutTerminalAndServerOutputsCannotExecuteLocally() {
        val item = frame(event("response.output_item.done").put("item", call()))
        for (stream in listOf(item, frame(terminal(call(), JSONObject().put("type", "function_call_output").put("call_id", "call").put("output", "remote"))))) {
            val events = mutableListOf<ModelEvent>()
            assertThrows(ModelRequestException::class.java) { ResponsesStream.read(stream.reader().buffered(), { false }, events::add) }
            assertTrue(events.none { it is ModelEvent.ToolReady })
        }
    }
    @Test fun emptyTerminalListAdoptsOnlyCompletedStreamItemsAtTheirSlots() {
        val message = JSONObject().put("type", "message").put("id", "msg")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "before")))
        for (indexed in listOf(false, true)) {
            fun done(slot: Int, item: JSONObject) = frame(event("response.output_item.done").apply { if (indexed) put("output_index", slot) }.put("item", item))
            val events = mutableListOf<ModelEvent>()
            // Indexed arrival is reversed and skips slot 1 to prove ordering follows output_index.
            val wire = if (indexed) done(3, call()) + done(0, message) else done(0, message) + done(1, call())
            val out = ResponsesStream.readBuffered((wire + frame(terminal())).reader().buffered(), { false }, events::add)
            assertEquals(listOf("message", "function_call"), out.map { JSONObject(it).getString("type") })
            assertEquals("call", events.filterIsInstance<ModelEvent.ToolReady>().single().invocation.id.value)
            assertEquals("before", events.filterIsInstance<ModelEvent.TextFinal>().last().text)
        }
        // Mixed indexed and unindexed items cannot prove an order, so the call still stays unconfirmed.
        val gap = frame(event("response.output_item.done").put("item", message)) +
            frame(event("response.output_item.done").put("output_index", 1).put("item", call()))
        val trace = ProviderRequestTrace()
        val events = mutableListOf<ModelEvent>()
        val failure = trace.reader((gap + frame(terminal())).byteInputStream()).use { reader ->
            assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, events::add) }
        }
        val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
        assertEquals(ModelStreamIssue.TOOL_UNCONFIRMED, diagnosed.diagnostic!!.transport!!.streamIssue)
        assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput })
        // A text item whose slot would shift after a skipped slot is not rebuilt either.
        val shifted = frame(event("response.output_item.done").put("output_index", 0).put("item", call())) +
            frame(event("response.output_item.done").put("output_index", 2).put("item", message))
        val shiftedEvents = mutableListOf<ModelEvent>()
        assertThrows(ModelRequestException::class.java) {
            ResponsesStream.readBuffered((shifted + frame(terminal())).reader().buffered(), { false }, shiftedEvents::add)
        }
        assertTrue(shiftedEvents.none { it is ModelEvent.ToolReady })
    }
    @Test fun repeatedDoneIsIdempotentAndFinalArgumentsCompareAsJson() {
        val events = mutableListOf<ModelEvent>()
        val item = frame(event("response.output_item.done").put("item", call("{\"a\":1,\"b\":2}")))
        ResponsesStream.read((item + item + frame(terminal(call("{\"b\":2,\"a\":1}")))).reader().buffered(), { false }, events::add)
        assertEquals(1, events.filterIsInstance<ModelEvent.ToolReady>().size)
    }
    @Test fun terminalToolConflictsReportTheExactConditionWithoutPublishingAnyTools() {
        val privateName = "PRIVATE_TOOL_NAME"
        val privateArguments = "{\"secret\":\"PRIVATE_ARGUMENTS\"}"
        val done = frame(event("response.output_item.done").put("item", call(privateArguments).put("name", privateName)))
        val fixtures = listOf(
            done + frame(terminal(JSONObject().put("type", "message").put("id", "m").put("content", JSONArray()))) to
                ModelStreamIssue.TOOL_UNCONFIRMED,
            done + frame(terminal(call(privateArguments).put("name", "changed"))) to ModelStreamIssue.TOOL_NAME_MISMATCH,
            done + frame(terminal(call("{}").put("name", privateName))) to ModelStreamIssue.TOOL_ARGUMENT_MISMATCH,
            done + frame(terminal(call(privateArguments).put("name", privateName),
                call(privateArguments).put("name", privateName))) to ModelStreamIssue.TOOL_DUPLICATE_ID,
            done + frame(terminal(call(privateArguments).put("name", privateName).put("call_id", "different"))) to
                ModelStreamIssue.TOOL_UNCONFIRMED,
            done + frame(terminal(call(privateArguments).put("name", privateName),
                JSONObject().put("type", "function_call_output").put("call_id", "call").put("output", "PRIVATE_OUTPUT"))) to
                ModelStreamIssue.TOOL_OUTPUT_ECHO,
        )
        for ((wire, issue) in fixtures) {
            val trace = ProviderRequestTrace()
            val events = mutableListOf<ModelEvent>()
            val failure = trace.reader(wire.byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, events::add) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            assertEquals(ModelFailure.PROTOCOL, diagnosed.failure)
            assertEquals(ModelStreamStage.RESPONSE_COMPLETED, diagnosed.diagnostic!!.transport!!.streamStage)
            assertEquals(issue, diagnosed.diagnostic!!.transport!!.streamIssue)
            assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput || it is ModelEvent.Usage })
            for (secret in listOf(privateName, "PRIVATE_ARGUMENTS", "PRIVATE_OUTPUT")) {
                assertFalse(diagnosed.diagnostic.toString().contains(secret))
                assertFalse(diagnosed.detailedMessage.contains(secret))
            }
        }
    }

    @Test fun rejectedTerminalBatchRollsBackBeforeReplay() {
        val state = ResponsesStream.State()
        val packet = terminal(call()).put("sequence_number", 1)
        packet.getJSONObject("response").put("id", "resp_fixture")
        assertThrows(ModelDeliveryRejectedException::class.java) {
            state.read(frame(packet).reader().buffered(), { false }, acknowledgedSink = { ModelDeliveryAck.REJECTED })
        }
        val batches = mutableListOf<ModelEventBatch>()
        state.read(frame(packet).reader().buffered(), { false }, acknowledgedSink = { batches.add(it); ModelDeliveryAck.ACCEPTED })
        assertEquals(1, batches.single().events.filterIsInstance<ModelEvent.ToolReady>().size)
        assertEquals(1L, state.acknowledgedSequence)
    }
    @Test fun invalidIndexesRemainProtocolFailures() {
        for (index in listOf<Any>(-1, "0", 0.5)) {
            val data = event("response.output_text.delta").put("item_id", "m").put("content_index", index).put("delta", "x")
            assertThrows(ModelRequestException::class.java) { ResponsesStream.read((frame(data) + frame(terminal())).reader().buffered(), { false }, {}) }
        }
    }
    @Test fun unconfirmedToolReportsOnlyBoundedTerminalSlotKinds() {
        val events = mutableListOf<ModelEvent>()
        val announced = frame(event("response.output_item.done").put("output_index", 1).put("item", call()))
        val terminal = frame(terminal(JSONObject().put("type", "message").put("id", "PRIVATE_ID")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "PRIVATE_TEXT"))),
            JSONObject().put("type", "PRIVATE_TYPE")))
        val trace = ProviderRequestTrace()
        val failure = trace.reader((announced + terminal).byteInputStream()).use { reader ->
            assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, events::add) }
        }
        val transport = (providerTransportFailure(failure, false, trace) as ModelRequestException).diagnostic!!.transport!!
        assertEquals(ModelStreamIssue.TOOL_UNCONFIRMED, transport.streamIssue)
        assertEquals(mapOf(ModelTerminalItemKind.MESSAGE to 1, ModelTerminalItemKind.OTHER to 1), transport.terminalItemKinds)
        assertEquals(mapOf(ModelTerminalItemKind.OTHER to 1), transport.unconfirmedSlotKinds)
        assertFalse(transport.toString().contains("PRIVATE_"))
        assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput })
    }

    @Test fun missingToolConfirmationReportsOnlyCountsAndDistinguishesOmissionFromRekey() {
        for ((items, expected) in listOf(
            emptyList<JSONObject>() to listOf(1, 0, 0),
            listOf(call().put("call_id", "PRIVATE_OTHER_ID")) to listOf(1, 1, 0))) {
            // An empty list with mixed indexed/unindexed done items is not rebuilt.
            val mixed = if (items.isEmpty()) frame(event("response.output_item.done").put("item",
                JSONObject().put("type", "message").put("id", "m").put("content", JSONArray()))) else ""
            val announced = mixed + frame(event("response.output_item.done").put("output_index", 0).put("item", call()))
            val trace = ProviderRequestTrace()
            val events = mutableListOf<ModelEvent>()
            val failure = trace.reader((announced + frame(terminal(*items.toTypedArray()))).byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { ResponsesStream.readBuffered(reader, { false }, events::add) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            val transport = diagnosed.diagnostic!!.transport!!
            assertEquals(ModelStreamIssue.TOOL_UNCONFIRMED, transport.streamIssue)
            assertEquals(expected, listOf(transport.announcedToolCalls, transport.confirmedToolCalls, transport.matchedToolCalls))
            val kind = if (items.isEmpty()) ModelTerminalItemKind.MISSING else ModelTerminalItemKind.DIFFERENT_FUNCTION_CALL
            assertEquals(mapOf(kind to 1), transport.unconfirmedSlotKinds)
            assertEquals(items.size, transport.terminalOutputCount)
            assertEquals(0, transport.announcedSlotMin)
            assertEquals(0, transport.announcedSlotMax)
            assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput || it is ModelEvent.Usage })
            assertFalse(transport.toString().contains("PRIVATE_OTHER_ID"))
            assertFalse(diagnosed.detailedMessage.contains("PRIVATE_OTHER_ID"))
        }
    }

}
