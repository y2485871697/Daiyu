package app.daiyu.android.storage

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

// Independent correctness fixtures; changing these must not change the pressure corpus.
class PackedReceiptSpellingTest {
    @Test fun slabReadRequiresStrictEofContinuousLoadsAndIndependentEvidence() {
        val slab = ByteArray(65536)
        val text = "z".repeat(slab.size - 1) + "🙂中" + "q".repeat(SQLiteText.CHUNK_BYTES) + "尾"
        val raw = text.toByteArray()
        fun read(bytes: ByteArray, short: Boolean = false, early: Boolean = false, cancel: Boolean = false): SQLiteText.Streamed<String> {
            slab.fill(77)
            var next = 0
            val encoder = PackedSqlBytes.Encoder()
            return SQLiteText.readHistorySlab(bytes.size, slab, encoder.MatchedColumn(), {
                if (cancel && next >= 65536) throw java.util.concurrent.CancellationException()
            }, { offset, count ->
                assertEquals(next, offset)
                next += count
                bytes.copyInto(slab, 0, offset, next)
                if (short && next == bytes.size) count - 1 else count
            }) { if (early) it.read().toString() else it.readText() }
        }
        val result = read(raw)
        assertEquals(text, result.value)
        assertNull(result.witness)
        assertTrue(slab.all { it == 0.toByte() })
        assertTrue(runCatching { read(raw, short = true) }.isFailure)
        assertTrue(runCatching { read(raw, early = true) }.isFailure)
        assertTrue(runCatching { read(raw, cancel = true) }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertTrue(runCatching { read(raw + 0xc3.toByte()) }.isFailure)
        assertTrue(slab.all { it == 0.toByte() })
        val dense = ByteArray(SQLiteText.CHUNK_BYTES) { (33 + it % 80).toByte() }
        val miss = read(dense)
        assertNull(miss.foldedHistory)
        assertEquals(String(dense, Charsets.UTF_8), miss.value)
        val out = ByteArray(raw.size)
        checkNotNull(result.foldedHistory).restore(out)
        assertArrayEquals(raw, out)
    }

    @Test fun packedProtocolRestoresExactEnvelopeAndEscapesWithoutAliasingTheLoan() {
        fun rebuild(text: String, extra: String): Pair<String, String> {
            val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("tool"), "screen", "{}"), text)
            val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("/", "\\/")
            val raw = "{\"output\":\"$escaped\",\"extra\":\"$extra\"}"
            val items = listOf("call", raw)
            val part = MessageHistorySegment(MessageId("m"), "assistant", listOf(tool), items, createdAt = 4L)
            val row = Message(part.messageId, ConversationId("c"), RunId("r"), "assistant", part.blocks, RunStatus.COMPLETED,
                protocolItems = items, historySegments = listOf(part), createdAt = 4L)
            val compact = SharedReceiptProtocol.compact(row)
            val packed = checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, PackedSqlBytes.Encoder()))
            val view = packed.protocolItems as SharedReceiptProtocol
            val decoded = view.reconstructed()
            assertEquals(raw, decoded)
            assertEquals(raw, (packed.historySegments.single().protocolItems as SharedReceiptProtocol).reconstructed())
            assertSame((packed.blocks.single() as MessageBlock.Tool).result,
                (packed.historySegments.single().blocks.single() as MessageBlock.Tool).result)
            return raw to decoded
        }
        val first = rebuild("\"\\/" + "a".repeat(600000) + "/", "edge")
        rebuild("b".repeat(600000), "no escapes")
        rebuild(("c".repeat(130) + "\\\"/").repeat(4200), "dense")
        rebuild("d".repeat(600000) + "中🙂/", "tail")
        rebuild("e".repeat(600000), "界🙂")
        assertEquals(first.first, first.second)
    }

    @Test fun restoreAtLeavesBothSidesUntouchedForFoldedAndDeflatedData() {
        val encoder = PackedSqlBytes.Encoder()
        for (fold in listOf(false, true)) {
            val raw = ByteArray(600_017) { if (fold) 71.toByte() else (it % 131).toByte() }
            val packed = checkNotNull(encoder.pack(raw, 128 * 1024))
            assertEquals(!fold, packed.deflated)
            val target = ByteArray(raw.size + 307) { 97 }
            val expected = target.copyOf()
            raw.copyInto(expected, 203)
            packed.restoreAt(target, 203)
            assertArrayEquals(expected, target)
            assertTrue(runCatching { packed.restoreAt(target, 308) }.isFailure)
            assertTrue(runCatching { packed.restoreAt(target, -1) }.isFailure)
            assertArrayEquals(expected, target)
        }
    }

    @Test fun adjacentValidatedLeavesKeepOnlyExactAliasesAndNeverLendProofs() {
        val encoder = PackedSqlBytes.Encoder()
        val result = "a".repeat(600_000) + "/"
        val output = "{\"output\":\"$result\"}"
        fun pack(id: String, prior: Message? = null, raw: String = output, text: String = result,
            owner: String = "one"): Message {
            val tool = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "screen", "{}"), text)
            val items = listOf("call-$id", raw)
            val part = MessageHistorySegment(MessageId(id), "assistant", listOf(tool), items, createdAt = 4L)
            val row = Message(part.messageId, ConversationId(owner), RunId("run-$id"), "assistant", part.blocks,
                RunStatus.COMPLETED, protocolItems = items, historySegments = listOf(part), createdAt = 4L)
            val compact = SharedReceiptProtocol.compact(row)
            return checkNotNull((compact.protocolItems as SharedReceiptProtocol).packed(compact, encoder, prior)).also {
                assertEquals(row, it)
                assertEquals(raw, (it.protocolItems as SharedReceiptProtocol).reconstructed())
            }
        }
        val first = pack("first")
        val next = pack("next", first)
        val original = first.protocolItems as SharedReceiptProtocol
        val repeated = next.protocolItems as SharedReceiptProtocol
        assertTrue(original.sharesPackedBody(repeated) && original.sharesPackedOutput(repeated))
        assertNotSame(original, repeated)
        assertNotSame(next.blocks, first.blocks)
        assertNotSame(next.historySegments.single().protocolItems, repeated)
        val receipt = ScreenHistoryReceiptReuse()
        assertTrue(receipt.validate(first.protocolItems, first.blocks, 1) { true })
        val rebound = checkNotNull(receipt.compactCopy(first.historySegments.single()))
        assertFalse(rebound.provesSecond(next.historySegments.single()))
        assertNull(receipt.compactCopy(next.historySegments.single()))
        val escaped = pack("slash", next, output.replace("/", "\\/")).protocolItems as SharedReceiptProtocol
        assertTrue(repeated.sharesPackedBody(escaped))
        assertFalse(repeated.sharesPackedOutput(escaped))
        val copied = pack("copy", next, String(output.toCharArray())).protocolItems as SharedReceiptProtocol
        assertFalse(repeated.sharesPackedOutput(copied))
        for (unrelated in listOf(pack("foreign", next, owner = "two"),
            pack("distinct", next, text = String(result.toCharArray())),
            pack("different", next, output.replaceFirst('a','b'), result.replaceFirst('a','b')))) {
            val other = unrelated.protocolItems as SharedReceiptProtocol
            assertFalse(repeated.sharesPackedBody(other) || repeated.sharesPackedOutput(other))
        }
    }

    @Test fun matchedPagesRequireContinuousOffsetsExactEndsAndBoundedStorage() {
        val encoder = PackedSqlBytes.Encoder()
        val block = 1024 * 1024
        val slab = ByteArray(block)
        for (size in listOf(32768, block - 1, block, block + 1, 2 * block, 4 * block)) {
            val bytes = ByteArray(size) { 36 }.apply { this[0] = 13; this[lastIndex] = 99 }
            val stream = encoder.MatchedColumn()
            var at = 0
            while (at < size) {
                val n = minOf(size - at, block)
                bytes.copyInto(slab, 0, at, at + n)
                val packed = stream.append(slab, at.toLong(), n, at + n == size)
                slab.fill(17)
                if (at + n < size) assertNull(packed) else {
                    val raw = ByteArray(size)
                    checkNotNull(packed).restore(raw)
                    assertArrayEquals(bytes, raw)
                    assertEquals(checkNotNull(encoder.pack(bytes, 128 * 1024)).charge, packed.charge)
                    assertNull(stream.append(slab, size.toLong(), block, true))
                }
                at += n
            }
        }
        for (bad in listOf(-1L, 0L, block.toLong() + 1)) {
            val stream = encoder.MatchedColumn()
            assertNull(stream.append(slab, 0, block, false))
            assertNull(stream.append(slab, bad, block, true))
            assertNull(stream.append(slab, block.toLong(), block, true))
        }
        assertNull(encoder.MatchedColumn().append(slab, 0, 32767, true))
        val oversized = encoder.MatchedColumn()
        repeat(4) { assertNull(oversized.append(slab, it.toLong() * block, block, false)) }
        assertNull(oversized.append(slab, 4L * block, 1, true))
        java.util.Random(37L).nextBytes(slab)
        assertNull(encoder.MatchedColumn().append(slab, 0, slab.size, true))
    }
}
