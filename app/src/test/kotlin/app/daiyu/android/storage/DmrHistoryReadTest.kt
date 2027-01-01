package app.daiyu.android.storage

import app.daiyu.android.domain.*
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader
import java.util.concurrent.CancellationException

class DmrHistoryReadTest {
    private fun strings(raw: String, scratch: HistoryStringReader.Scratch = HistoryStringReader.Scratch(),
        width: Int = 8192, limit: Int = Int.MAX_VALUE): List<String> {
        val input = HistoryStringReader(object : StringReader(raw) {
            override fun read(buf: CharArray, off: Int, len: Int) = super.read(buf, off, minOf(width, len))
        }, scratch, limit)
        return JsonReader(input).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginArray()
            val values = buildList {
                while (reader.hasNext()) add(input.restore(reader.nextString()))
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT)
            input.finish()
            values
        }
    }

    @Test fun escapedUnicodeIsSharedOnlyAfterClosingQuoteAndFullComparison() {
        val body = "\u0000\u00ff界\ud800/\"\n".repeat(11_000)
        val spelling = "\\u0000\\u00Ff\\u754c\\uD800\\/\\\"\\n".repeat(11_000)
        val scratch = HistoryStringReader.Scratch(hint = body)
        for (width in listOf(1, 2049, 8192)) {
            val values = strings("[\"$spelling\",\"${spelling}x\",\"${spelling.dropLast(2)}\"]", scratch, width)
            assertSame(body, values[0])
            assertEquals(body + "x", values[1])
            assertEquals(body.dropLast(1), values[2])
        }
        for (bad in listOf("\\u000G\"]", "\\uＦＦＦＦ\"]", "\\", "\u0001\"]", "\"][]")) {
            assertTrue(runCatching { strings("[\"$spelling$bad", scratch) }.isFailure)
        }
        assertEquals(listOf("ok"), strings("[\"ok\"]", scratch))
    }

    @Test fun unboundedReaderHasNoGsonSuffixAtTheHistoryFieldLimit() {
        val value = "q".repeat(MessageHistoryCodec.FIELD_LIMIT)
        val raw = "[\"$value\\u754c\"]"
        assertEquals(value + "界", strings(raw).single())
        assertThrows(IllegalArgumentException::class.java) {
            strings(raw, limit = MessageHistoryCodec.FIELD_LIMIT)
        }
        var checks = 0
        val scratch = HistoryStringReader.Scratch(sendBudget = SendHistoryBudget({ ++checks == 40 }))
        assertThrows(CancellationException::class.java) { strings(raw, scratch) }
        assertEquals(listOf("ok"), strings("[\"ok\"]", scratch))
    }

    @Test fun pinnedAsciiStillChecksTheLastByteOfTheSecondPass() {
        val first = ByteArray(SQLiteText.CHUNK_BYTES) { 97 }
        val size = first.size + 13
        fun read(corrupt: Boolean): String {
            var loads = 0
            return SQLiteText.decodeColumnSlabs(size, first, {}) { slab, offset, count ->
                assertEquals(first.size, offset)
                slab.fill(98, 0, count)
                if (++loads == 2 && corrupt) slab[count - 1] = 0xc3.toByte()
                count
            }
        }
        assertEquals("a".repeat(first.size) + "b".repeat(13), read(false))
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { read(true) }
    }

    @Test fun stagedWireMismatchInsideAnEscapeRetainsOnlyTheVerifiedPrefix() {
        val head = "{\"role\":\"tool\",\"tool_call_id\":\"t\",\"content\":\""
        val first = "z".repeat(8192 - head.length - 1)
        val result = first + "\n" + "Aa".repeat(60_000)
        val raw = head + first + "\\n" + "Aa".repeat(60_000) + "\"}"
        fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
        for (wire in listOf(raw, raw.replace("\\n", "\\t"), raw.dropLast(4) + "BB\"}", raw + " ")) {
            val values = strings("[${quote(result)},${quote(wire)},${quote(wire)}]", width = 137)
            assertEquals(result, values[0])
            assertEquals(wire, values[1])
            assertSame(values[1], values[2])
        }
    }

    @Test fun mixedPagesRestoreAndValidateWithoutNeedingAFullBodyForTheWire() {
        val body = "z".repeat(ColdText.CHUNK - 1) + "🙂" + "\u0000/\n界\ud800".repeat(17_000)
        val escaped = body.replace("\u0000", "\\u0000").replace("/", "\\/").replace("\n", "\\n")
        val raw = "{\"type\":\"function_call_output\",\"call_id\":\"t\",\"output\":\"$escaped\"}"
        val pool = DmrHistoryPage.Pool {}
        val cold = try { checkNotNull(ColdText.make(body, PackedSqlBytes.Encoder(), pool)) }
            finally { pool.release() }
        assertTrue(cold.pageCapacity <= 64 * 1024)
        assertEquals(body, cold.restore())
        val wire = checkNotNull(ColdReceiptWire.match(raw, mapOf("t" to body)) { cold })
        assertEquals(raw, wire.rebuild())
        val slab = ByteArray(cold.pageCapacity)
        assertTrue(wire.matches(raw, slab))
        assertFalse(wire.matches(raw.dropLast(3) + "B\"}", slab))
        assertNull(ColdReceiptWire.match(raw.replace("\\/", "/"), mapOf("t" to body)) { cold })
    }

    @Test fun coldProofKeysStillRequireAllToolArgumentsAndExactWire() {
        val value = "Aa".repeat(70_000)
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("t"), "screen", value), value)
        val row = Message(MessageId("m"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            listOf(MessageBlock.Text("text", value), tool), RunStatus.COMPLETED,
            protocolItems = listOf("call", value))
        val cold = RetainedHistory().add(row)
        val reuse = ScreenHistoryReceiptReuse()
        assertTrue(reuse.validate(cold.protocolItems, cold.blocks, 1) { true })
        assertTrue(reuse.validate(row.protocolItems, listOf(tool), 1) { error("same fields") })
        val near = value.dropLast(2) + "BB"
        assertFalse(reuse.validate(listOf("call", near), cold.blocks, 1) { false })
        val changed = tool.copy(invocation = tool.invocation.copy(arguments = near))
        assertFalse(reuse.validate(cold.protocolItems, listOf(changed), 1) { false })
        assertFalse(reuse.validate(cold.protocolItems, cold.blocks, 0) { false })
        val oversized = MessageHistorySegment(row.id, row.role,
            listOf(MessageBlock.Text("x", "界".repeat(MessageHistoryCodec.FIELD_LIMIT / 3 + 1))))
        val packed = RetainedHistory().add(row.copy(historySegments = listOf(oversized)))
        assertThrows(IllegalArgumentException::class.java) { MessageHistoryCodec.validateSegment(packed.historySegments.single()) }
    }

    @Test fun receiptTrimNeverRetiresALiveLoanAndFailuresWipeEverything() {
        val pool = ReceiptScratchPool(16384)
        lateinit var prior: ByteArray
        assertThrows(CancellationException::class.java) {
            pool.use(8192, false, null) { raw ->
                prior = raw
                raw.fill(7)
                pool.clear()
                assertTrue(raw.all { it.toInt() == 7 })
                throw CancellationException()
            }
        }
        assertTrue(prior.all { it.toInt() == 0 })
        pool.use(8192, false, null) { current -> assertNotSame(prior, current) }
        pool.clear()
    }

    @Test fun receiptUtf8MustRoundTripExactlyBeforePacking() {
        val text = "界🙂\u0000".repeat(140_000)
        val encoder = PackedSqlBytes.Encoder()
        val evidence = app.daiyu.android.context.HistoryReceiptEvidence
        val packed = checkNotNull(evidence.packBody(text, encoder))
        assertEquals(text, evidence.restoreBody(packed, false))
        assertNull(evidence.packBody(text + "\ud800", encoder))
    }
}
