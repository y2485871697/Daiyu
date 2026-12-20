package app.daiyu.android.model

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

class PreparedRequestBodyTest {
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    @Test fun longFieldsMatchPlatformQuotingAtEveryKindOfChunkBoundary() {
        for (boundary in listOf("😀", "</", "\\\"", "\n\t", "\u0000中", "\u2028\u2029", "\uD800!", "!\uDC00")) {
            val key = "x".repeat(8191) + boundary
            val text = "a".repeat(8191) + boundary + "base64," + "正文😀</a>\r\n\"\\".repeat(3000)
            val request = JSONObject().put(key, text)
            val expected = ("{" + JSONObject.quote(key) + ":" + JSONObject.quote(text) + "}").toByteArray()
            PreparedRequestBody.prepare(request, emptyList()) { false }.use { body ->
                assertEquals(expected.size, body.size)
                assertEquals(hash(expected), body.sha256)
                repeat(2) {
                    val sent = ByteArrayOutputStream()
                    body.writeTo(sent) { false }
                    assertArrayEquals(expected, sent.toByteArray())
                }
            }
        }
    }

    @Test fun cancellationInsideLongTextRemovesPartialSpool() {
        val before = pendingSpools()
        var checks = 0
        val request = JSONObject().put("text", "中文".repeat(128 * 1024))
        assertThrows(InterruptedException::class.java) {
            PreparedRequestBody.prepare(request, emptyList()) { ++checks >= 16 }.close()
        }
        assertEquals(before, pendingSpools())
    }

    @Test fun base64TailsCrossChunksAndUnicodeRemainExactAndRepeatable() {
        for (size in listOf(1, 2, 3, 49151, 49152, 49153, 65537)) {
            val original = ByteArray(size) { (it * 17).toByte() }
            val source = StreamingMedia(size.toLong(), hash(original)) { original.inputStream() }
            val request = JSONObject().put("type", "input_image")
                .put("image_url", "data:image/png;base64,${source.token}").put("text", "中文😀\n\"\\")
            PreparedRequestBody.prepare(request, listOf(source)) { false }.use { body ->
                repeat(2) {
                    val sent = ByteArrayOutputStream(); body.writeTo(sent) { false }
                    val bytes = sent.toByteArray(); val result = JSONObject(bytes.toString(Charsets.UTF_8))
                    assertArrayEquals(original, Base64.getDecoder().decode(result.getString("image_url").substringAfter("base64,")))
                    assertEquals("中文😀\n\"\\", result.getString("text"))
                    assertEquals(bytes.size, body.size); assertEquals(hash(bytes), body.sha256)
                }
            }
        }
    }
    @Test fun sourceCorruptionMissingMarkersAndCancellationFailBeforeNetwork() {
        val bytes = byteArrayOf(1, 2)
        val source = StreamingMedia(3, hash(bytes)) { bytes.inputStream() }
        val request = JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,${source.token}")
        assertThrows(app.daiyu.android.media.ImageAttachmentException::class.java) { PreparedRequestBody.prepare(request, listOf(source)) { false } }
        assertThrows(IllegalArgumentException::class.java) { PreparedRequestBody.prepare(JSONObject(), listOf(source)) { false } }
        assertThrows(InterruptedException::class.java) { PreparedRequestBody.prepare(request, listOf(source)) { true } }
    }
    @Test fun encoderForwardsBulkWritesNotPerByteCalls() {
        val bytes = ByteArray(1024 * 1024) { 1 }
        val source = StreamingMedia(bytes.size.toLong(), hash(bytes)) { bytes.inputStream() }
        var singles = 0; var blocks = 0
        source.writeBase64(object : java.io.OutputStream() {
            override fun write(value: Int) { singles++ }
            override fun write(buffer: ByteArray, offset: Int, length: Int) { blocks++ }
        }) { false }
        assertTrue(singles < 10); assertTrue(blocks in 1..1000)
    }

    @Test fun largePayloadUsesBoundedReadsAndDiskNotABase64String() {
        val length = 12 * 1024 * 1024
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(48 * 1024) { 5 }
        repeat(length / block.size) { digest.update(block) }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val source = StreamingMedia(length.toLong(), sha) {
            object : java.io.InputStream() {
                var remaining = length
                override fun read(): Int = if (remaining-- > 0) 5 else -1
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    assertTrue(count <= 64 * 1024)
                    if (remaining == 0) return -1
                    val n = minOf(count, remaining); bytes.fill(5, offset, offset + n); remaining -= n; return n
                }
            }
        }
        val request = JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,${source.token}")
        assertTrue(request.toString().length < 256)
        PreparedRequestBody.prepare(request, listOf(source)) { false }.use { body ->
            var count = 0L
            body.writeTo(object : java.io.OutputStream() {
                override fun write(value: Int) { count++ }
                override fun write(buffer: ByteArray, offset: Int, length: Int) { count += length }
            }) { false }
            assertEquals(body.size.toLong(), count)
        }
    }
    private fun pendingSpools(): Set<String> = java.io.File(System.getProperty("java.io.tmpdir"))
        .listFiles().orEmpty().filter { it.name.startsWith("daiyu-request-") && it.name.endsWith(".pending") }
        .map { it.absolutePath }.toSet()

    @Test fun spoolIsAnonymousBeforeReadingAndRemovedAfterCloseOrEncodingFailure() {
        val before = pendingSpools()
        val bytes = byteArrayOf(1, 2, 3)
        val source = StreamingMedia(bytes.size.toLong(), hash(bytes)) {
            if (java.io.File.separatorChar != '\\') assertEquals(before, pendingSpools())
            bytes.inputStream()
        }
        val request = JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,${source.token}")
        val body = PreparedRequestBody.prepare(request, listOf(source)) { false }
        body.use {
            repeat(2) { body.writeTo(ByteArrayOutputStream()) { false } }
            assertThrows(java.io.IOException::class.java) {
                body.writeTo(object : java.io.OutputStream() {
                    override fun write(value: Int) { throw java.io.IOException("synthetic sink") }
                    override fun write(buffer: ByteArray, offset: Int, length: Int) { throw java.io.IOException("synthetic sink") }
                }) { false }
            }
        }
        assertEquals(before, pendingSpools())
        assertThrows(java.nio.channels.ClosedChannelException::class.java) {
            body.writeTo(ByteArrayOutputStream()) { false }
        }
        val broken = StreamingMedia(3, hash(bytes)) { throw java.io.IOException("synthetic source") }
        val brokenRequest = JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,${broken.token}")
        assertThrows(java.io.IOException::class.java) { PreparedRequestBody.prepare(brokenRequest, listOf(broken)) { false } }
        assertEquals(before, pendingSpools())
    }

    @Test fun cancellationAfterMediaOpenClosesAndRemovesSpool() {
        val before = pendingSpools()
        val bytes = byteArrayOf(1, 2, 3)
        var cancel = false
        val source = StreamingMedia(bytes.size.toLong(), hash(bytes)) { cancel = true; bytes.inputStream() }
        val request = JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,${source.token}")
        assertThrows(InterruptedException::class.java) { PreparedRequestBody.prepare(request, listOf(source)) { cancel } }
        assertTrue(cancel)
        assertEquals(before, pendingSpools())
    }

}
