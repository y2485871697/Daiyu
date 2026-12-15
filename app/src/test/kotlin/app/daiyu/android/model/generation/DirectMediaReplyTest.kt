package app.daiyu.android.model.generation

import app.daiyu.android.GeneratedVideoLink
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.MarkdownParser
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class DirectMediaReplyTest {
    private val url = "https://media.example/v1/tasks/sample/artifacts/video/content?access=fixture%2B1&part=2"
    private val tag = """<video controls src="$url"></video>"""

    @Test fun directImageUsesFinalWireModelWithoutChangingChatOrReposting() {
        val image = "gpt-image-2.6-flare"
        for ((base, actual) in listOf(image to image, "alias" to "relay/$image", image to "gpt-5", "gpt-5" to "gpt-5")) {
            val options = if (base == actual) ProviderRequestOptions() else ProviderRequestOptions(JSONObject().put("model", actual).toString())
            val settings = ModelSettings("https://example.invalid/v1/responses", base, "fixture", false, requestOptions = options)
            val sent = ByteArrayOutputStream()
            var connections = 0
            val connection = object : HttpsURLConnection(URL(settings.endpoint)) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = sent
                override fun getInputStream() = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n".byteInputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
            }
            ResponsesModel(settings) { connections++; connection }.open(emptyList()).next(emptyList()) {}
            val body = JSONObject(sent.toString("UTF-8"))
            assertEquals(1, connections)
            assertEquals(actual, body.getString("model"))
            assertTrue(body.getBoolean("stream")); assertFalse(body.getBoolean("store"))
            if (actual == "gpt-5") assertEquals("reasoning.encrypted_content", body.getJSONArray("include").getString(0))
            else assertFalse(body.has("include"))
        }
    }

    @Test fun signedVideoIsOneExplicitLinkInLiveAndRestoredAnswers() {
        val link = MarkdownInline.Link(listOf(MarkdownInline.Text("▶ 打开视频 · media.example")), url)
        val expected = listOf(MarkdownBlock.Paragraph(listOf(link)))
        for (input in listOf(tag, "<video src='$url' controls></video>",
            "<video controls>\n<source src='${url.replace("&", "&amp;")}' type='video/mp4' />\n</video>")) {
            assertEquals(expected, MarkdownParser.parse(input))
            assertEquals(expected, MarkdownParser.parseStreaming(input))
            val doc = MarkdownParser.parseDocument(input)
            assertTrue(doc.window(0, input.length - 1).isEmpty())
            assertEquals(expected, doc.window(input.length - 1, input.length))
        }
    }

    @Test fun onlyCompleteStandaloneHttpsPlayersBecomeLinks() {
        for (invalid in listOf(tag.dropLast(1), tag + tag, "example: $tag", "`$tag`", "```html\n$tag\n```",
            tag.replace("controls", "onclick='run()'"), tag.replace(url, "javascript:alert(1)"),
            tag.replace(url, "https://user@media.example/video"), tag.replace("https:", "http:"),
            tag.replace(url, "https://media.example/" + "a".repeat(8200)))) {
            assertNull(GeneratedVideoLink.parse(invalid))
            assertFalse(MarkdownParser.parse(invalid).filterIsInstance<MarkdownBlock.Paragraph>().any { block ->
                block.content.any { it is MarkdownInline.Link }
            })
        }
    }

    @Test fun generationToolAcceptsPlainAndJsonPlayersButNeverPromptEchoes() {
        val payload = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", tag))))
        for (body in listOf(tag, payload.toString())) {
            val parsed = VideoGenerationParser.parse(body)
            assertEquals(url, parsed.videos.single().url)
            assertTrue(parsed.text.isEmpty())
        }
        assertTrue(VideoGenerationParser.parse(JSONObject().put("revised_prompt", tag).toString()).videos.isEmpty())
    }
}
