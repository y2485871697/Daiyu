package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.storage.HistoryStringReader
import app.daiyu.android.storage.SendHistoryBudget
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class PhysicalSendRevisionTest {
    @Test fun onlyOwnedRowsRetainTheMeasuredRevision() {
        val id = MessageId("a")
        val blocks = mutableListOf<MessageBlock>(MessageBlock.Text("m", "原文"))
        val wire = mutableListOf("Aa")
        val reasons = mutableListOf(ReportedReasoning("k", "before"))
        val segments = mutableListOf(MessageHistorySegment(id, Message.ASSISTANT_ROLE, blocks, wire,
            reportedReasoning = reasons))
        val values = mutableListOf(Message(id, ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            blocks, RunStatus.COMPLETED, protocolItems = wire, historySegments = segments))
        val external = Collections.unmodifiableList(values)
        val owned = freezeContextMessages(external)
        val measured = physicalSendRevision(owned)
        assertEquals(ContextRevision.digest(external), measured)
        assertSame(owned, freezeContextMessages(owned))
        var last = measured
        fun change(edit: () -> Unit) {
            edit()
            val current = ContextRevision.digest(external)
            assertNotEquals(last, current)
            assertEquals(current, physicalSendRevision(external))
            assertEquals(current, physicalSendRevision(values))
            assertEquals(current, physicalSendRevision(freezeContextMessages(values)))
            assertSame(measured, physicalSendRevision(owned))
            assertEquals(measured, ContextRevision.digest(owned))
            last = current
        }
        change { wire[0] = "BB" }
        change { blocks[0] = MessageBlock.Text("m", "更正") }
        change { reasons[0] = ReportedReasoning("k", "after") }
        change { segments.clear() }
        change { values[0] = values[0].copy(error = "late") }
        change { values.clear() }
    }

    @Test fun escapedRunsMatchStrictReaderAcrossSlabBoundaries() {
        val unit = "\\\"\\\\\\/\\b\\f\\n\\r\\t中😃"
        for (scratch in listOf(HistoryStringReader.Scratch(windowColumn = true),
            HistoryStringReader.Scratch(sendBudget = SendHistoryBudget({ false })), HistoryStringReader.Scratch())) {
            fun decode(raw: String): List<String> {
                val input = HistoryStringReader(raw.reader(), scratch)
                val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
                reader.beginArray()
                val values = buildList { while (reader.hasNext()) add(input.restore(reader.nextString())) }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
                input.finish()
                return values
            }
            for (offset in 0..3) {
                val token = "a".repeat(8188 + offset) + unit.repeat(1600) + "\\u5c3e\\\"end"
                val plain = "a".repeat(8188 + offset) + "\"\\/\b\u000c\n\r\t中😃".repeat(1600) + "尾\"end"
                val raw = "[\"$token\",\"x\",\"$token\"]"
                assertEquals(listOf(plain, "x", plain), decode(raw))
            }
            val dense = unit.repeat(2500)
            for (tail in listOf("\\", "\\q\"]", "\\u001\"]", "\u0001\"]", "\"]{}")) {
                try { decode("[\"$dense$tail"); fail("expected strict rejection") }
                catch (_: java.io.IOException) { } catch (_: IllegalArgumentException) { }
                assertEquals(listOf("ok"), decode("[\"ok\"]"))
            }
        }
    }

    @Test fun columnScratchPreservesQuotedKeysValuesAndStrictEnd() {
        for (scratch in listOf(HistoryStringReader.Scratch(windowColumn = true),
            HistoryStringReader.Scratch(sendBudget = SendHistoryBudget({ false })))) {
            fun parse(raw: String): JSONObject {
                val source = HistoryStringReader(raw.reader(), scratch)
                val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
                val value = readJsonValue(reader, 0, Int.MAX_VALUE, source::restore)
                require(reader.peek() == JsonToken.END_DOCUMENT)
                source.finish()
                return value as JSONObject
            }
            val key = "k".repeat(8190)
            val prefix = "p".repeat(65_534)
            val encoded = prefix + "\\\"\\\\\\/\\n\\u754c😃"
            val decoded = prefix + "\"\\/\n界😃"
            val raw = "{\"$key\":\"$encoded\",\"n\":1,\"items\":[\"next\",\"$prefix\"]}"
            repeat(2) {
                val value = parse(raw)
                assertEquals(decoded, value.getString(key))
                assertEquals(prefix, value.getJSONArray("items").getString(1))
                assertEquals("next", value.getJSONArray("items").getString(0))
            }
            for (invalid in listOf(raw + "[]", "{\"v\":\"$prefix\\q\"}", "{\"v\":\"$prefix\\",
                "{\"$key\":1,\"$key\":2}", "{\"v\":\"$prefix\n\"}")) {
                try { parse(invalid); fail("invalid JSON was accepted") } catch (_: java.io.IOException) {
                } catch (_: IllegalArgumentException) { }
                assertEquals("clean", parse("{\"v\":\"clean\"}").getString("v"))
            }
        }
    }
}
