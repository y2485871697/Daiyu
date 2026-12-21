package app.daiyu.android.storage

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.math.BigInteger

open class CheckpointJsonWriterTest {
    @Test fun independentMessageColumnsMatchPlatformIncludingDirtyTailAndLoneSurrogates() {
        val writer = CheckpointJsonWriter.MessageColumnText()
        val text = "A".repeat(262143) + "</\"\\\r\n\t\u0000\u2028中文🙂"
        val first = JSONArray().put(JSONObject().put("result", text).put("extra", JSONObject.NULL))
        val output = writer.write(first)
        val expected = first.toString()
        assertEquals(expected, output)
        for (column in listOf(
            JSONArray().put("B".repeat(262150)),
            JSONArray().put(JSONArray().put(text).put(true).put(-0.0).put(12345678901L)),
            JSONArray().put(text + "\udfff").put("\ud800"),
            JSONArray().put(JSONObject().put("\ud800", text)),
            JSONArray().put("x".repeat(4 * 1024 * 1024 - 4)),
            JSONArray().put("z".repeat(4 * 1024 * 1024 - 3)),
            JSONArray().put("end/"), JSONArray()
        )) assertEquals(column.toString(), writer.write(column))
        first.put("mutation")
        assertEquals(first.toString(), writer.write(first))
        assertEquals(expected, output)
    }

    @Test fun columnSpanBelongsToTheValueNotAnEqualSiblingKeyOrCachedSlab() {
        val text = "x".repeat(65_535) + "中\n\"🙂</尾<"
        val equal = fresh(text)
        assertNotSame(text, equal)
        val prefix = JSONObject().put(text, "键").put("copy", equal)
        val row = JSONArray().put(prefix).put(JSONArray().put(text)).put("末尾")
        val raw = row.toString().toByteArray()
        val expected = JSONObject.quote(text).drop(1).dropLast(1).toByteArray()
        val start = ("[" + prefix.toString() + ",[\"").toByteArray().size
        val limit = 1024 * 1024
        val hot = CheckpointJsonWriter().also { it.writeJsonUtf8(row, limit) }
        val evicted = CheckpointJsonWriter().also {
            it.writeJsonUtf8(row, limit)
            assertTrue(it.retainedUtf8Bytes > 0L)
            it.trimOptionalText(0)
            assertEquals(0L, it.optionalTextBytes)
        }
        val pressure = CheckpointCachePressure(heap = 512L * 1024 * 1024,
            usage = CheckpointCachePressure.Usage { 512L * 1024 * 1024 })
        val paused = CheckpointJsonWriter(pressure = pressure).also { it.trimBeforeCheckpoint() }
        assertTrue(pressure.paused)
        for (writer in listOf(hot, evicted, paused, CheckpointJsonWriter(maxEntries = 0))) {
            var found: CheckpointJsonWriter.Spelling? = null
            val padded = raw + ByteArray(4095) { 32 }
            assertTrue(writer.matchesColumn(row, padded, text) { assertNull(found); found = it })
            val spelling = checkNotNull(found)
            assertSame(text, spelling.source)
            assertEquals(start, spelling.start)
            assertEquals(expected.size, spelling.bytes)
            assertArrayEquals(expected, padded.copyOfRange(start, start + spelling.bytes))
            assertTrue(writer.matchesColumn(row, raw, fresh(text)) { fail("equal but not identical") })
            val onlyKey = JSONArray().put(prefix)
            assertTrue(writer.matchesColumn(onlyKey, onlyKey.toString().toByteArray(), text) { fail("key") })
            val next = text + "/新🙂"
            writer.beginAppend(next, spelling, padded)
            // Cross the stable checkpoint boundary independently of the column size.
            val root = JSONObject().put("history", "h".repeat(512 * 1024)).put("message", next)
            val bytes = writer.writeRunningUtf8(root, limit)
            val copy = checkNotNull(writer.copiedSpan())
            assertSame(next, copy.source)
            assertEquals(spelling.bytes, copy.bytes)
            assertArrayEquals(expected, bytes.copyOfRange(copy.start, copy.start + copy.bytes))
            assertArrayEquals(CheckpointJsonWriter().writeRunningUtf8(root, limit), bytes)
            writer.endAppend()
            assertNull(writer.copiedSpan())
            assertArrayEquals(raw, padded.copyOf(raw.size))
        }
        assertEquals(0L, paused.optionalTextBytes)
    }

    @Test fun runningColumnsBorrowOnlyTheFinishedPayloadAndRecheckAllBytes() {
        val limit = 2 * 1024 * 1024
        val old = "x".repeat(530_017) + "中\n🙂<"
        val next = old + "/\u0000新🙂\""
        val writer = CheckpointJsonWriter(maxEntries = 0)
        val row = JSONArray().put(old)
        val oldBytes = writer.writeRunningColumnUtf8(row, limit)
        var previous: CheckpointJsonWriter.Spelling? = null
        assertTrue(writer.matchesColumn(row, oldBytes, old) { previous = it })
        val span = checkNotNull(previous)
        writer.beginAppend(next, span, oldBytes)
        val output = writer.writeRunningUtf8(JSONObject().put("message", next), limit)
        val loan = checkNotNull(writer.columnPrefix())
        writer.endAppend()
        assertNull(writer.columnPrefix())
        oldBytes.fill(0)
        val body = JSONArray().put(next)
        val history = JSONArray().put(JSONObject().put("text", next))
        val before = writer.appendedPrefixBytes
        writer.withColumnPrefix(loan, output.copyOf()) { writer.writeRunningColumnUtf8(body, limit) }
        assertEquals(before, writer.appendedPrefixBytes)
        writer.withColumnPrefix(loan, output) {
            for (tree in listOf(body, history)) {
                val raw = writer.writeRunningColumnUtf8(tree, limit)
                assertArrayEquals(CheckpointJsonWriter().writeRunningColumnUtf8(tree, limit), raw)
                assertTrue(writer.matchesColumn(tree, raw))
                raw[raw.size / 2] = 0
                assertFalse(writer.matchesColumn(tree, raw))
            }
            writer.writeRunningColumnUtf8(JSONArray().put(fresh(next)), limit)
            assertEquals(before + span.bytes * 2L, writer.appendedPrefixBytes)
            output[loan.old.start + 32768] = 0
            val damaged = writer.writeRunningColumnUtf8(body, limit)
            assertFalse(writer.matchesColumn(body, damaged))
        }
        assertTrue(runCatching { writer.withColumnPrefix(loan, output) {
            writer.writeRunningColumnUtf8(body, 100)
        } }.isFailure)
        assertArrayEquals(CheckpointJsonWriter().writeRunningColumnUtf8(body, limit),
            writer.writeRunningColumnUtf8(body, limit))
    }

    @Test fun directColumnProofChecksEveryLaneAndResumesAtTheOriginalEscape() {
        val writer = CheckpointJsonWriter(maxEntries = 0)
        for (edge in listOf(65_535, 65_536, 65_537)) {
            val text = "x".repeat(edge - 1) + "</中🙂\n\\\"" + "z".repeat(5_000)
            val spell = JSONObject.quote(text).toByteArray()
            for (tree in listOf(JSONArray().put(text), JSONArray().put(JSONObject().put("body", text)))) {
                val raw = tree.toString().toByteArray()
                var span: CheckpointJsonWriter.Spelling? = null
                assertTrue(writer.matchesColumn(tree, raw, text) { span = it })
                val at = checkNotNull(span).start
                assertEquals(spell.size - 2, checkNotNull(span).bytes)
                assertArrayEquals(spell, raw.copyOfRange(at - 1, at - 1 + spell.size))
                for (delta in (0..7).toList() + listOf(4095, 4096, edge - 1, edge, edge + 1, edge + 4, spell.size - 3)) {
                    val pos = at + delta
                    val saved = raw[pos]
                    raw[pos] = (saved.toInt() xor 128).toByte()
                    assertFalse(writer.matchesColumn(tree, raw, text) { fail("damaged lane $delta") })
                    raw[pos] = saved
                }
                assertFalse(writer.matchesColumn(tree, raw.copyOf(at + 4096), text) { fail("short") })
                assertTrue(writer.matchesColumn(tree, raw + byteArrayOf(32), text) { span = it })
            }
        }
        val invalid = "x".repeat(65_536) + "\ud800"
        val row = JSONArray().put(invalid)
        val lossy = writer.writeRunningColumnUtf8(row, 100_000)
        assertFalse(writer.matchesColumn(row, lossy, invalid) { fail("malformed suffix") })
    }

    @Test fun evictedSpanIsNotPublishedBeforeTheWholeColumnMatches() {
        val text = "a".repeat(65_536)
        val writer = CheckpointJsonWriter(retainUtf8Fragments = false)
        val row = JSONArray().put(text).put("after")
        val bytes = writer.writeJsonUtf8(row, 128 * 1024)
        for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes.copyOf().apply { this[lastIndex - 2] = 88 },
            bytes + byteArrayOf(32, 9), bytes + ByteArray(4096) { 32 })) {
            assertFalse(writer.matchesColumn(row, bad, text) { fail("late mismatch") })
        }
        val lossy = JSONArray().put(text).put("\ud800")
        val replacement = writer.writeJsonUtf8(lossy, 128 * 1024)
        assertFalse(writer.matchesColumn(lossy, replacement, text) { fail("unpaired surrogate after span") })
        var count = 0
        assertTrue(writer.matchesColumn(row, bytes, text) { count++ })
        assertEquals(1, count)
    }

    @Test fun extremeReframedEvidenceOwnsBothEdgesAndScansNewSurrogates() {
        val writer = CheckpointJsonWriter()
        val storage = PackedSqlBytes.Encoder()
        val memo = ScreenHistoryReceiptReuse()
        val limit = 512 * 1024
        var text = "p".repeat(220000) + "中🙂<"
        fun column(head: String) = JSONArray().put(head).put(text).put("after")
        fun span(root: JSONArray, raw: ByteArray): CheckpointJsonWriter.Spelling {
            var result: CheckpointJsonWriter.Spelling? = null
            check(writer.matchesColumn(root, raw, text) { result = it })
            return checkNotNull(result)
        }
        var root = column("before")
        var raw = writer.writeRunningColumnUtf8(root, limit)
        var saved = span(root, raw)
        var packed = checkNotNull(storage.pack(raw, limit))
        repeat(16) { n ->
            val old = text
            text += "/中文🙂$n"
            writer.beginAppend(text, saved, raw)
            val proof = checkNotNull(CheckpointJsonWriter.Accepted.from(writer))
            memo.rememberPrefix(proof)
            assertEquals(old.length, memo.checkedUnits(text))
            assertEquals(0, memo.checkedUnits(text.toCharArray().concatToString()))
            root = column("header".repeat(n + 1))
            val bytes = writer.writeRunningColumnUtf8(root, limit)
            writer.endAppend()
            val current = span(root, bytes)
            assertNull(packed.reframe(proof, saved, bytes, limit))
            packed = checkNotNull(packed.reframe(proof, current, bytes, limit))
            saved = current
            raw.fill(0)
            raw = ByteArray(bytes.size).also(packed::restore)
            assertArrayEquals(bytes, raw)
            bytes.fill(0)
            assertArrayEquals(CheckpointJsonWriter().writeRunningColumnUtf8(root, limit), raw)
        }
        val invalid = text + "\ud800"
        writer.beginAppend(invalid, saved, raw)
        memo.rememberPrefix(checkNotNull(CheckpointJsonWriter.Accepted.from(writer)))
        assertEquals(text.length, memo.checkedUnits(invalid))
        memo.clear()
        assertEquals(0, memo.checkedUnits(invalid))
        writer.endAppend()
        writer.beginAppend(text.replaceRange(10003,10004,"z") + "x", saved, raw)
        assertNull(CheckpointJsonWriter.Accepted.from(writer))
    }

    @Test fun extremeQueuedPrefixCannotProveAnEvictedOrEditedOperand() {
        val w = CheckpointJsonWriter()
        val old = "a".repeat(65537) + "🙂Aa<"
        val next = old + "/new"
        val previous = CheckpointJsonWriter.Spelling(old, 0, old.length)
        val proof = checkNotNull(CheckpointJsonWriter.PrefixCheck.inspect(previous, next))
        assertTrue(proof.covers(previous, next))
        val changed = old.replace("Aa", "BB")
        val fresh = CheckpointJsonWriter.Spelling(changed, 0, old.length)
        val raw = ByteArray(old.length)
        assertFalse(proof.covers(fresh, next))
        assertFalse(proof.covers(previous, next.toCharArray().concatToString()))
        assertNull(CheckpointJsonWriter.PrefixCheck.inspect(fresh, next))
        w.beginAppend(next, fresh, raw, proof)
        assertNull(CheckpointJsonWriter.Accepted.from(w))
        w.beginAppend(changed + "x", previous, raw, proof)
        assertNull(CheckpointJsonWriter.Accepted.from(w))
        w.beginAppend(next, previous, raw.copyOf(raw.size - 1), proof)
        assertNull(CheckpointJsonWriter.Accepted.from(w))
        w.beginAppend(next, previous, raw, proof)
        assertNotNull(CheckpointJsonWriter.Accepted.from(w))
        w.endAppend()
    }

    @Test fun extremeUnalignedColumnComparesAllRangesAndNeverCapturesDamage() {
        val writer = CheckpointJsonWriter()
        val slab = CheckpointJsonWriter.UTF8_CHUNK_CHARS
        for (tail in listOf(0, 1, 63, 64, 65, slab - 1)) {
            val text = "a".repeat(17 * slab + tail)
            val column = JSONArray().put("unaligned").put(text).put("end")
            val bytes = writer.writeRunningColumnUtf8(column, 200000)
            var span: CheckpointJsonWriter.Spelling? = null
            assertTrue(writer.matchesColumn(column, bytes, text) { span = it })
            val s = checkNotNull(span)
            assertEquals(text.length, s.bytes)
            assertNotEquals(0, s.start % 8)
            for (index in listOf(s.start - 1, s.start, s.start + slab - 1, s.start + slab,
                    s.start + 17 * slab, s.start + s.bytes - 1, s.start + s.bytes, bytes.lastIndex)) {
                val keep = bytes[index]
                bytes[index] = (keep.toInt() xor 128).toByte()
                assertFalse(writer.matchesColumn(column, bytes, text) { fail("captured damage") })
                bytes[index] = keep
            }
            assertFalse(writer.matchesColumn(column, bytes.copyOf(s.start + s.bytes - 1), text) { fail() })
            assertTrue(writer.matchesColumn(column, bytes, text) { span = it })
        }
    }

    @Test fun extremePrefixBulkComparisonChecksEverySlabAndPartialTail() {
        val writer = CheckpointJsonWriter()
        val text = "ab中".repeat(24001) + "🙂<"
        val column = JSONArray().put("head").put(text)
        val raw = writer.writeRunningColumnUtf8(column, 1024 * 1024)
        var span: CheckpointJsonWriter.Spelling? = null
        assertTrue(writer.matchesColumn(column, raw, text) { span = it })
        val old = checkNotNull(span)
        for (i in listOf(0, 1, 8191, 8192, 8193, 16384, 65535, 65536, text.length - 4, text.lastIndex)) {
            writer.beginAppend(text.replaceRange(i, i + 1, "!") + "x", old, raw)
            assertNull(CheckpointJsonWriter.Accepted.from(writer))
            writer.endAppend()
        }
        val next = text + "/🙂"
        writer.beginAppend(next, old, raw)
        assertNotNull(CheckpointJsonWriter.Accepted.from(writer))
        val array = JSONArray().put(next)
        val encoded = writer.writeRunningColumnUtf8(array, 1024 * 1024)
        writer.endAppend()
        raw.fill(0)
        assertArrayEquals(CheckpointJsonWriter().writeRunningColumnUtf8(array, 1024 * 1024), encoded)
        assertArrayEquals(encoded, writer.writeRunningColumnUtf8(array, 1024 * 1024))
    }

    @Test fun extremeVerifiedAppendMatchesColdEncodingAndRejectsChangedOrLossyPrefixes() {
        val limit = 2 * 1024 * 1024
        for (n in listOf(65536, 65537, 69631)) {
            val writer = CheckpointJsonWriter()
            val old = "x".repeat(n) + "中\n🙂\\\"Aa<"
            val array = JSONArray().put("before").put(old).put("after")
            val raw = writer.writeRunningColumnUtf8(array, limit)
            var span: CheckpointJsonWriter.Spelling? = null
            assertTrue(writer.matchesColumn(array, raw, old) { span = it })
            val saved = requireNotNull(span)
            val damaged = raw.copyOf().also { it[saved.start + 32768] = 33 }
            assertFalse(writer.matchesColumn(array, damaged, old) { fail("changed column") })
            val changed = old.replace("Aa", "BB") + "/tail"
            writer.beginAppend(changed, saved, raw)
            fun encoded(text: String) = writer.writeRunningColumnUtf8(JSONArray().put(text), limit)
            fun cold(text: String) = CheckpointJsonWriter().writeRunningColumnUtf8(JSONArray().put(text), limit)
            assertArrayEquals(cold(changed), encoded(changed))
            assertEquals(0L, writer.appendedPrefixBytes)
            writer.endAppend()
            val next = old + "/\u0000🙂\"" + "a".repeat(4097)
            writer.beginAppend(next, saved, raw)
            assertArrayEquals(cold(next), encoded(next))
            assertEquals(saved.bytes.toLong(), writer.appendedPrefixBytes)
            writer.endAppend()
            raw.fill(0)
            assertArrayEquals(cold(next), encoded(next))
            val invalid = old + "\ud800"
            val bad = JSONArray().put(invalid)
            val bytes = writer.writeRunningColumnUtf8(bad, limit)
            assertFalse(writer.matchesColumn(bad, bytes, invalid) { fail("lossy spelling") })
        }
    }

    @Test fun highHeapInsertionBudgetOnlyTightensExistingLimits() {
        val w = CheckpointJsonWriter(checkpointBuffers=RuntimeCheckpointReuse())
        assertEquals(CheckpointJsonWriter.MAX_UTF8_CACHE_BYTES,w.insertionBudget(74,100))
        assertEquals(3*1024*1024,w.insertionBudget(75,100))
        assertEquals(3*1024*1024,w.insertionBudget(100,100))
        val ref = CheckpointJsonWriter(maxEntries=0,retainUtf8Fragments=false)
        repeat(5) { n ->
            val column = JSONArray().put("x".repeat(1_120_000)+n+"中🙂")
            val bytes = w.writeRunningColumnUtf8(column,2_000_000)
            assertArrayEquals(ref.writeRunningColumnUtf8(column,2_000_000),bytes)
            assertTrue(w.retainedUtf8Bytes<=CheckpointJsonWriter.MAX_UTF8_CACHE_BYTES)
            check(w.matchesColumn(column,bytes))
        }
    }

    @Test fun columnProofRejectsLossyCachedSurrogatesMismatchesAndBadPadding() {
        val writer = CheckpointJsonWriter()
        val body = "a".repeat(1_120_000) + "中🙂\"\r\n\\/Aa"
        fun array(text: String) = JSONArray().put(JSONObject().put("v",text))
        val root = array(body)
        val raw = writer.writeRunningColumnUtf8(root,2_000_000)
        val size = raw.size - writer.paddingBytes
        val retained = writer.retainedUtf8Bytes
        assertTrue(retained > 1_000_000)
        assertTrue(writer.matchesColumn(array(body.toCharArray().concatToString()),raw))
        for (pos in listOf(0,4095,4096,1048576,size-1,raw.lastIndex)) {
            val broken = raw.copyOf(); broken[pos] = (broken[pos].toInt() xor 1).toByte()
            assertFalse(writer.matchesColumn(root,broken))
        }
        assertFalse(writer.matchesColumn(root,raw.copyOf(size-1)))
        assertFalse(writer.matchesColumn(root,raw.copyOf(size)+ByteArray(4096) { 32 }))
        assertFalse(writer.matchesColumn(array(body.dropLast(2)+"BB"),raw))
        assertEquals(retained,writer.retainedUtf8Bytes)
        for (bad in listOf("\ud800", "\udcff")) {
            val lossy = array(body + bad)
            val replaced = writer.writeRunningColumnUtf8(lossy,2_000_000)
            assertFalse(writer.matchesColumn(lossy,replaced))
            assertTrue(writer.matchesColumn(array(body+"?"),replaced))
            writer.clear()
            assertFalse(writer.matchesColumn(lossy,replaced))
        }
        Thread.currentThread().interrupt()
        try { assertThrows(java.util.concurrent.CancellationException::class.java) { writer.matchesColumn(root,raw) } }
        finally { Thread.interrupted() }
        assertTrue(writer.matchesColumn(root,raw))
    }

    @Test fun largeRunningBucketsAbsorbAppendsButNeverConsumeRecoveryHeadroom() {
        val writer = CheckpointJsonWriter()
        for ((base, bucket) in listOf(1024 * 1024 to 8192, 2 * 1024 * 1024 to 65536, 4 * 1024 * 1024 to 131072)) {
            val root = JSONObject().put("history", "h".repeat(base)).put("message", "x")
            val limit = base + 2 * bucket
            val before = writer.writeRunningUtf8(root, limit)
            assertEquals(base + bucket, before.size)
            root.put("message", "x".repeat(bucket / 2))
            val after = writer.writeRunningUtf8(root, limit)
            assertEquals(before.size, after.size)
            val raw = writer.measureUtf8(root, limit)
            assertEquals(after.size - raw, writer.paddingBytes)
            assertTrue((raw until after.size).all { after[it] == 32.toByte() })
            assertEquals(raw + 7, writer.writeRunningUtf8(root, raw + 7).size)
            assertEquals(7, writer.paddingBytes)
            assertEquals(raw, writer.writeUtf8(root, limit).size)
            assertEquals(0, writer.paddingBytes)
            try { writer.writeRunningUtf8(root, raw - 1); fail("oversized snapshot") }
            catch (_: CheckpointJsonWriter.ByteLimitExceeded) { }
        }
    }

    private fun assertLegacy(root: JSONObject, writer: CheckpointJsonWriter): String {
        val legacy = root.toString()
        val actual = writer.write(root)
        assertEquals(legacy, actual)
        assertArrayEquals(legacy.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
        val bytes = writer.writeUtf8(root, Int.MAX_VALUE)
        assertArrayEquals(legacy.toByteArray(Charsets.UTF_8), bytes)
        assertEquals(bytes.size, writer.utf8PayloadBytes)
        assertTrue(writer.utf8FragmentBytes <= CheckpointJsonWriter.UTF8_CHUNK_CHARS * 6 + 2)
        return actual
    }

    @Test fun platformEscapesNullNumbersAndKeyOrderOnTheSameTree() {
        val strings = listOf("", "中文🙂", "\u0000\u0001\b\t\n\u000c\r\u001f", "\"\\/</script>",
            "\u2028\u2029", "\ud800", "\udfff", "a\ud800z\udfff", "\ud83d\ude42")
        val numbers = listOf<Number>(0, -1, Long.MIN_VALUE, Long.MAX_VALUE, -0.0, -0.0f,
            0.0, 1.0, 1.25, Double.MIN_VALUE, Double.MAX_VALUE, 1e-7, 1e20,
            Float.MIN_VALUE, Float.MAX_VALUE, BigDecimal("123.4500"), BigInteger("1234567890123456789012345"))
        val array = JSONArray().put(JSONObject.NULL).put(null as Any?).put(true).put(false)
        strings.forEach { array.put(it) }
        numbers.forEach { array.put(it) }
        val root = JSONObject().put("z", array).put("a", JSONObject.NULL)
            .put("null", "null").put("boolean", "true")
        strings.forEachIndexed { index, key -> root.put("$index$key", key) }
        root.put("nested", JSONObject().put("last", JSONArray().put(JSONObject()).put(JSONArray())))
        for (writer in listOf(CheckpointJsonWriter(minCacheChars = 1),
            CheckpointJsonWriter(maxEntries = 0), CheckpointJsonWriter(maxRetainedChars = 0))) {
            repeat(2) { assertLegacy(root, writer) }
        }
    }

    @Test fun thirtyKResultQuotedOnceAcrossFourPlacesAndOneHundredFreshStreamingTrees() {
        val result = ("screen 中文🙂\n\"\\/\u0000".repeat(2500)).take(30_000)
        val writer = CheckpointJsonWriter()
        repeat(100) { tick ->
            // Equal content, different String instances, and no retained outer tree.
            fun copy() = String(result.toCharArray())
            val root = JSONObject().put("message", JSONArray().put(copy()))
                .put("history", JSONArray().put(copy()))
                .put("tools", JSONArray().put(JSONObject().put("id", "same-id").put("result", copy())))
                .put("outputs", JSONArray().put(JSONObject().put("id", "same-id").put("output", copy())))
                .put("text", "stream-" + "x".repeat(tick))
            assertLegacy(root, writer)
        }
        assertEquals(1L, writer.largeStringQuoteCalls)
        assertEquals(1, writer.cachedEntryCount)
        assertEquals(result.length.toLong() + JSONObject.quote(result).length, writer.retainedChars)
        writer.clear()
        assertEquals(0, writer.cachedEntryCount)
        assertEquals(0L, writer.retainedChars)
        assertEquals(0L, writer.quoteCalls)
        assertLegacy(JSONObject().put("result", result), writer)
        assertEquals(1L, writer.largeStringQuoteCalls)
    }

    @Test fun contentNotIdOrMutableGraphDeterminesReuse() {
        val first = "a".repeat(30_000)
        val second = "b".repeat(30_000)
        val writer = CheckpointJsonWriter()
        val row = JSONObject().put("id", "unchanged-call-id").put("result", first)
        val root = JSONObject().put("tools", JSONArray().put(row))
        assertLegacy(root, writer)
        row.put("result", second)
        assertTrue(assertLegacy(root, writer).contains(second))
        row.put("result", String(first.toCharArray()))
        assertLegacy(root, writer)
        assertEquals(2L, writer.largeStringQuoteCalls)
        assertEquals(2, writer.cachedEntryCount)
    }

    @Test fun entryLimitUsesAccessOrderAndSmallStringsDoNotDisplaceHotResults() {
        val writer = CheckpointJsonWriter(maxEntries = 2)
        val a = "a".repeat(2048)
        val b = "b".repeat(2048)
        val c = "c".repeat(2048)
        fun write(text: String) = assertLegacy(JSONObject().put("result", text), writer)
        write(a); write(b); write(String(a.toCharArray()))
        repeat(100) { write("short streaming $it") }
        write(c) // b, not the recently hit a, must be evicted.
        write(a)
        assertEquals(3L, writer.largeStringQuoteCalls)
        write(b)
        assertEquals(4L, writer.largeStringQuoteCalls)
        assertEquals(2, writer.cachedEntryCount)
        assertTrue(writer.retainedChars <= 4L * 1024 * 1024)
    }

    @Test fun freshLongStreamingStringsDoNotThrashARepeatedResult() {
        val result = "screen-result".repeat(2500)
        val writer = CheckpointJsonWriter(maxEntries = 2)
        repeat(100) { tick ->
            val stream = "new long streaming text $tick " + "x".repeat(2048 + tick)
            val root = JSONObject().put("events", JSONArray().put(result).put(stream).put(fresh(result)))
            assertLegacy(root, writer)
        }
        // One result plus one genuinely new long string per checkpoint. The previous
        // text, not the repeatedly hit result, is evicted when admitting the next text.
        assertEquals(101L, writer.largeStringQuoteCalls)
        assertEquals(2, writer.cachedEntryCount)
    }

    @Test fun equalHashCodesStillRequireExactStringContent() {
        val a = "Aa".repeat(1024)
        val b = "BB".repeat(1024)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, b)
        val writer = CheckpointJsonWriter()
        repeat(2) { assertLegacy(JSONObject().put("values", JSONArray().put(a).put(b)), writer) }
        assertEquals(2L, writer.largeStringQuoteCalls)
        assertEquals(2, writer.cachedEntryCount)
    }

    @Test fun utf8ChunkEdgesPreserveSlashContextSurrogatePairsAndPlatformReplacement() {
        val edge = CheckpointJsonWriter.UTF8_CHUNK_CHARS
        val values = listOf(
            "x".repeat(edge - 1) + "</script>",
            "x".repeat(edge - 1) + "\ud83d\ude42/中",
            "x".repeat(edge - 1) + "\ud800z\udfff",
            "\u0000".repeat(edge + 1),
            "x".repeat(edge - 2) + "<\ud83d\ude42/",
        )
        val root = JSONObject().put("values", JSONArray(values))
        values.forEach { root.put(it, it) }
        assertLegacy(root, CheckpointJsonWriter())
    }

    @Test fun groupedPlainRunsNeverMaskEscapesSurrogatesOrNeighboringLanes() {
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        for (base in listOf('0','O',']','x','|')) for (lane in 0..7) {
            val text = buildString {
                repeat(4096) { append(base) }
                for (c in 0..255) {
                    repeat(8) { append(if (it == lane) c.toChar() else base) }
                    append("</中🙂")
                }
                append("\uD800")
            }
            val array = JSONArray().put(text)
            val expected = array.toString().toByteArray(Charsets.UTF_8)
            assertEquals(expected.size, writer.measureUtf8(array, expected.size))
            assertArrayEquals(expected, writer.writeJsonUtf8(array, expected.size))
            assertFalse(writer.matchesUtf8(array, expected.inputStream()) {})
        }
    }

    @Test fun plainAsciiRunsKeepExactSlabSizesCountsAndFullSqlComparison() {
        val edge = CheckpointJsonWriter.UTF8_CHUNK_CHARS
        val alphabet = (32..126).map { it.toChar() }.joinToString("")
        val comparison = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        for (delta in -4..4) {
            val text = "x".repeat(edge + delta) + "</a>\n中🙂\u007f\u0000\u2028" +
                "a".repeat(2 * edge - delta) + alphabet + "b".repeat(edge)
            val root = JSONObject().put("text", text)
            val expected = root.toString().toByteArray(Charsets.UTF_8)
            val writer = CheckpointJsonWriter()
            assertEquals(expected.size, writer.measureUtf8(root, expected.size))
            assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
            assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
            assertThrows(CheckpointJsonWriter.ByteLimitExceeded::class.java) {
                writer.measureUtf8(root, expected.size - 1)
            }
            assertTrue(comparison.matchesUtf8(root, expected.inputStream()) {})
            for (position in listOf(edge - 1, edge, edge + 1, expected.lastIndex - 2)) {
                val changed = expected.copyOf()
                changed[position] = (changed[position].toInt() xor 1).toByte()
                assertFalse(comparison.matchesUtf8(root, changed.inputStream()) {})
            }
        }
        val broken = JSONObject().put("text", "x".repeat(edge) + "\ud800")
        val replacement = comparison.writeUtf8(broken, edge + 64)
        assertFalse(comparison.matchesUtf8(broken, replacement.inputStream()) {})
    }

    @Test fun screenshotSizedUtf8OutputReusesBoundedFragmentsAndOneExactBuffer() {
        val image = "x".repeat(1_800_000) + "中"
        val imageBytes = image.toByteArray(Charsets.UTF_8)
        val root = JSONObject().put("images", JSONArray().apply { repeat(8) { put(image) } })
        val expected = java.security.MessageDigest.getInstance("SHA-256")
        expected.update("{\"images\":[".toByteArray())
        repeat(8) { index ->
            if (index != 0) expected.update(','.code.toByte())
            expected.update('"'.code.toByte()); expected.update(imageBytes); expected.update('"'.code.toByte())
        }
        expected.update("]}".toByteArray())
        val digest = expected.digest()
        val writer = CheckpointJsonWriter()
        repeat(3) {
            val encoded = writer.writeUtf8(root, 16 * 1024 * 1024)
            assertTrue(encoded.size > 14_000_000)
            assertEquals(encoded.size, writer.utf8PayloadBytes)
            assertArrayEquals(digest, java.security.MessageDigest.getInstance("SHA-256").digest(encoded))
            assertTrue(writer.utf8FragmentBytes <= CheckpointJsonWriter.UTF8_CHUNK_CHARS * 6 + 2)
            assertEquals(0, writer.cachedEntryCount)
            assertEquals(0L, writer.retainedChars)
            assertEquals(imageBytes.size.toLong(), writer.retainedUtf8Bytes)
            assertEquals(1L, writer.utf8StringQuoteCalls)
        }
    }

    @Test fun oneShotArchiveEncodingDoesNotRetainUtf8FragmentCopies() {
        val root = JSONObject().put("large", "中文🙂".repeat(400_000))
        val expected = root.toString().toByteArray(Charsets.UTF_8)
        val writer = CheckpointJsonWriter(retainUtf8Fragments = false)
        assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
        assertEquals(0L, writer.retainedUtf8Bytes)
        assertTrue(writer.utf8FragmentBytes <= CheckpointJsonWriter.UTF8_CHUNK_CHARS)
    }

    @Test fun utf8BudgetIsExactAndFailureDoesNotPublishAPartialBuffer() {
        val root = JSONObject().put("unicode", "中🙂\u0000/".repeat(1024))
        val expected = root.toString().toByteArray(Charsets.UTF_8)
        val writer = CheckpointJsonWriter()
        assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
        assertTrue(runCatching { writer.writeUtf8(root, expected.size - 1) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0, writer.utf8PayloadBytes)
        assertTrue(runCatching { writer.writeUtf8(root, -1) }.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
    }

    private fun fresh(value: String) = String(value.toCharArray())

    @Test fun exactCombinedCharacterBudgetZeroBudgetAndOversizedBypass() {
        val source = "\u0000".repeat(1024)
        val cost = source.length + JSONObject.quote(source).length
        val exact = CheckpointJsonWriter(maxRetainedChars = cost)
        val root = JSONObject().put("result", source)
        repeat(2) { assertLegacy(root, exact) }
        assertEquals(cost.toLong(), exact.retainedChars)
        assertEquals(1L, exact.largeStringQuoteCalls)
        for (disabled in listOf(CheckpointJsonWriter(maxEntries = 0),
            CheckpointJsonWriter(maxRetainedChars = 0), CheckpointJsonWriter(maxRetainedChars = cost - 1))) {
            repeat(2) { assertLegacy(root, disabled) }
            assertEquals(0, disabled.cachedEntryCount)
            assertEquals(0L, disabled.retainedChars)
            assertEquals(2L, disabled.largeStringQuoteCalls)
        }
        val writer = CheckpointJsonWriter(maxEntries = 8, maxRetainedChars = cost)
        val small = JSONObject().put("result", "a".repeat(1024))
        assertLegacy(small, writer)
        val retained = writer.retainedChars
        val tooLarge = JSONObject().put("result", "\u0000".repeat(1025))
        repeat(2) { assertLegacy(tooLarge, writer) }
        assertEquals(retained, writer.retainedChars)
        assertLegacy(small, writer)
        assertEquals(3L, writer.largeStringQuoteCalls)
        // Character budget independently forces eviction even below the entry cap.
        assertLegacy(root, writer)
        assertEquals(1, writer.cachedEntryCount)
        assertEquals(cost.toLong(), writer.retainedChars)
        assertLegacy(small, writer)
        assertEquals(5L, writer.largeStringQuoteCalls)
        assertTrue(writer.retainedChars <= cost)
    }
    @Test fun unpooledCheckpointSizesOnceWithoutCachingMutableTreesOrPoolingKeys() {
        val value = "中a".repeat(120_000)
        val root = JSONObject().put("message", JSONArray().put(value)).put(value, true).put("tools", 2)
        for (running in listOf(false, true)) {
            val writer = CheckpointJsonWriter(maxEntries = 0)
            val limit = RunCheckpointCodec.MAX_BYTES - RunCheckpointCodec.RECOVERY_RESERVE
            val reference = CheckpointJsonWriter()
            fun expected() = if (running) reference.writeRunningUtf8(root, limit) else reference.writeUtf8(root, limit)
            assertArrayEquals(expected(), writer.writeCheckpointUtf8(root, limit, running))
            // One long key, one equal string value, no cache: exactly one measurement per occurrence.
            assertEquals(2L, writer.measuredLargeStrings)
            root.put("changed", if (running) "different" else "now")
            assertArrayEquals(expected(), writer.writeCheckpointUtf8(root, limit, running))
            val exact = reference.measureUtf8(root, limit)
            assertThrows(CheckpointJsonWriter.ByteLimitExceeded::class.java) {
                writer.writeCheckpointUtf8(root, exact - 1, running)
            }
            assertEquals(exact, writer.writeCheckpointUtf8(root, exact, running).size)
        }
    }

    @Test fun fusedScanKeepsDepthAndChecksPackedEnvelopeBeforeWriting() {
        val writer = CheckpointJsonWriter()
        fun nested(depth: Int): JSONObject {
            var item: Any = "end"
            repeat(depth - 1) { item = JSONArray().put(item) }
            return JSONObject().put("rows", item)
        }
        writer.writeCheckpointUtf8(nested(64), 1000, running = true)
        assertThrows(IllegalArgumentException::class.java) { writer.writeCheckpointUtf8(nested(65), 1000, false) }
        val text = "x".repeat(CheckpointStringPool.MIN_CHARS)
        val key = "k".repeat(CheckpointStringPool.MIN_CHARS + 100)
        val root = JSONObject().put(key, JSONArray().put(text).put(text))
        // Repeating the long key in each reference makes the envelope larger than the original.
        val logical = writer.measureUtf8(root, RunCheckpointCodec.MAX_BYTES)
        assertThrows(CheckpointJsonWriter.ByteLimitExceeded::class.java) {
            writer.writeCheckpointUtf8(root, logical, running = true)
        }
    }

    @Test fun pooledLargeStringsStaySelfContainedAndLogicalBudgetStillApplies() {
        val text = "screen 中文🙂\"\\/\n".repeat(100_000)
        val writer = CheckpointJsonWriter()
        val root = JSONObject().put("rows", JSONArray().apply { repeat(7) { put(String(text.toCharArray())) } })
        val logical = writer.measureUtf8(root, RunCheckpointCodec.MAX_BYTES)
        assertThrows(IllegalArgumentException::class.java) { writer.writeCheckpointUtf8(root, logical - 1, running = false) }
        val bytes = writer.writeCheckpointUtf8(root, RunCheckpointCodec.MAX_BYTES, running = false)
        val packed = JSONObject(String(bytes, Charsets.UTF_8))
        assertTrue(bytes.size < logical / 4)
        assertEquals(1, packed.getJSONArray("strings").length())
        val restored = CheckpointStringPool.unpack(JSONObject(String(bytes, Charsets.UTF_8)), logical)
        repeat(7) { assertEquals(text, restored.getJSONArray("rows").getString(it)) }
        assertSame(restored.getJSONArray("rows").getString(0), restored.getJSONArray("rows").getString(6))
        assertThrows(IllegalArgumentException::class.java) {
            CheckpointStringPool.unpack(JSONObject(String(bytes, Charsets.UTF_8)), logical - 1)
        }
        val before = writer.measuredLargeStrings
        writer.measureUtf8(restored, logical)
        assertEquals(before, writer.measuredLargeStrings)
    }

    @Test fun poolReferencesRejectDuplicatesWrongTypesAndDifferentContentHashCollisions() {
        val a = "Aa".repeat(40_000)
        val b = "BB".repeat(40_000)
        assertEquals(a.hashCode(), b.hashCode())
        val writer = CheckpointJsonWriter()
        val root = JSONObject().put("rows", JSONArray(listOf(a, b, a, b)))
        val bytes = writer.writeCheckpointUtf8(root, RunCheckpointCodec.MAX_BYTES, running = false)
        assertEquals(2, JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("strings").length())
        val restored = CheckpointStringPool.unpack(JSONObject(String(bytes, Charsets.UTF_8)), RunCheckpointCodec.MAX_BYTES)
        assertEquals(listOf(a, b, a, b), (0..3).map { restored.getJSONArray("rows").getString(it) })
        for (mode in 0..3) {
            val invalid = JSONObject(String(bytes, Charsets.UTF_8))
            val refs = invalid.getJSONArray("references")
            when (mode) {
                0 -> refs.put(1, refs.get(0))
                1 -> refs.getJSONArray(0).put(1, 9000)
                2 -> refs.getJSONArray(0).put(1, "0")
                3 -> invalid.put("checkpoint_storage", 2)
            }
            assertThrows(RuntimeException::class.java) { CheckpointStringPool.unpack(invalid, RunCheckpointCodec.MAX_BYTES) }
        }
        val plain = JSONObject().put("small", "unchanged").put("null", JSONObject.NULL)
        assertArrayEquals(writer.writeUtf8(plain, 1000), writer.writeCheckpointUtf8(plain, 1000, running = false))
    }

    @Test fun screenshotReceiptsReuseExactUtf8ChunksAcrossStreamingWrites() {
        val first = "a/\\\"中🙂".repeat(150_000)
        val second = "b/".repeat(580_000)
        val writer = CheckpointJsonWriter()
        var baselineQuotes = 0L
        repeat(20) { index ->
            val root = JSONObject().put("first", first).put("second", second).put("delta", "文字$index")
            val encoded = writer.writeUtf8(root, 16 * 1024 * 1024)
            assertArrayEquals(root.toString().toByteArray(Charsets.UTF_8), encoded)
            if (index == 0) baselineQuotes = writer.utf8StringQuoteCalls
            else assertEquals(baselineQuotes, writer.utf8StringQuoteCalls)
            assertTrue(writer.retainedUtf8Bytes <= CheckpointJsonWriter.MAX_UTF8_CACHE_BYTES)
            assertTrue(writer.utf8FragmentBytes <= CheckpointJsonWriter.UTF8_CHUNK_CHARS * 6 + 2)
        }
        writer.clear()
        assertEquals(0L, writer.retainedUtf8Bytes)
        assertEquals(0L, writer.utf8StringQuoteCalls)
    }

    @Test fun evictedFullFragmentsAreOverwrittenWithoutAliasingPreviousOutputOrTail() {
        val writer = CheckpointJsonWriter(maxEntries = 1)
        val first = JSONObject().put("x", "h".repeat(150_001))
        val second = JSONObject().put("x", "中🙂\n\\".repeat(11000) + "tail")
        val a = writer.writeUtf8(first, 300_000)
        assertEquals(0L, writer.recycledFragmentBytes)
        val b = writer.writeUtf8(second, 300_000)
        assertTrue(writer.recycledFragmentBytes >= 100_000L)
        assertEquals(0L, writer.recycledFragmentBytes % CheckpointJsonWriter.UTF8_CHUNK_CHARS)
        assertArrayEquals(first.toString().toByteArray(), a)
        assertArrayEquals(second.toString().toByteArray(), b)
        assertArrayEquals(b, writer.writeUtf8(second, 300_000))
        assertEquals(0L, writer.recycledFragmentBytes)
        assertArrayEquals(a, writer.writeUtf8(first, 300_000))
        assertArrayEquals(second.toString().toByteArray(), b)
        writer.clear()
        assertEquals(0L, writer.recycledFragmentBytes)
        assertEquals(0L, writer.retainedUtf8Bytes)
    }

    @Test fun utf8ChunkCacheIsBoundedAndChangedStringsNeverReuseAnOldFragment() {
        val writer = CheckpointJsonWriter(maxEntries = 2)
        val values = listOf("x".repeat(3_000_000), "y".repeat(3_000_000), "z".repeat(3_000_000))
        values.forEach { value ->
            val root = JSONObject().put("value", value)
            assertArrayEquals(root.toString().toByteArray(Charsets.UTF_8), writer.writeUtf8(root, 4 * 1024 * 1024))
            assertTrue(writer.retainedUtf8Bytes <= CheckpointJsonWriter.MAX_UTF8_CACHE_BYTES)
        }
        val quotes = writer.utf8StringQuoteCalls
        val root = JSONObject().put("value", values.first())
        assertArrayEquals(root.toString().toByteArray(Charsets.UTF_8), writer.writeUtf8(root, 4 * 1024 * 1024))
        assertEquals(quotes + 1, writer.utf8StringQuoteCalls)
    }

    @Test fun everyUtf16CodeUnitAndPairMatchesThePlatformWithoutQuotingChunks() {
        val text = buildString {
            for (code in 0..0xffff) { append(code.toChar()); append('x') }
            append("</script>\u0080\u009f\u2000\u2028\u20ff\u2100")
            append("\ud83d\ude42\ud800x\udfff")
        }
        val root = JSONObject().put("all", text).put(text, text)
        val writer = CheckpointJsonWriter(maxEntries = 0)
        val expected = root.toString().toByteArray(Charsets.UTF_8)
        assertEquals(expected.size, writer.measureUtf8(root, expected.size))
        assertArrayEquals(expected, writer.writeUtf8(root, expected.size))
        assertTrue(writer.utf8FragmentBytes <= CheckpointJsonWriter.UTF8_CHUNK_CHARS)
        assertEquals(0L, writer.retainedUtf8Bytes)
        assertEquals(0L, writer.quoteCalls)
        assertThrows(IllegalArgumentException::class.java) { writer.writeUtf8(root, expected.size - 1) }
    }

}

// Exercise Android's own org.json rules too, not just the host org.json dependency.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], manifest = Config.NONE)
class AndroidCheckpointJsonWriterTest : CheckpointJsonWriterTest()
