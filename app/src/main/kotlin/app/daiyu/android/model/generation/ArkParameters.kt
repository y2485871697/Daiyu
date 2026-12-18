package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Ark publishes complete typed tables. Read only fixed, index-listed pages; no extractor
 * call is needed, and no caller-controlled model string is used to construct a URL. */
internal object ArkParameters {
    private const val INDEX = "https://ark.volcengine.com/llms.txt"
    private const val DOCS = "https://ark.volcengine.com/region:cn-beijing/docs/"
    private const val MODELS = "${DOCS}model-list.md"
    const val IMAGE = "${DOCS}image-generation-api.md"
    const val VIDEO = "${DOCS}create-video-generation-task-api.md"
    private const val HOST = "ark.cn-beijing.volces.com"
    private fun id(t: MediaTarget) = t.model.substringAfterLast('/').lowercase().removePrefix("doubao-")
    fun matches(t: MediaTarget) = id(t).matches(if (t.video) Regex("seedance-[0-9][a-z0-9.-]*")
        else Regex("seedream-[0-9][a-z0-9.-]*"))
    fun isHost(host: String?) = host.equals(HOST, true)
    fun direct(t: MediaTarget) = matches(t) && isHost(t.host)
    private fun suffix(video: Boolean) = if (video) GenerationProtocol.ARK_CONTENTS_JSON.suffix
        else GenerationProtocol.OPENAI_IMAGES_JSON.suffix

    fun endpoint(settings: ModelSettings, video: Boolean): String {
        val uri = GenerationRequestPlan.checkedHttps(settings.endpoint)
        require(isHost(uri.host) && uri.port in setOf(-1,443))
        val path = uri.rawPath.trimEnd('/').removeSuffix("/responses").removeSuffix("/chat/completions")
            .removeSuffix("/messages").removeSuffix(suffix(video))
        require(path in setOf("", "/api/v3", "/api/coding/v3"))
        return "https://${uri.rawAuthority}/api/v3${suffix(video)}"
    }

    fun checkCustom(raw: String) {
        if (raw.isBlank()) return
        val body = MessagesRequest.jsonObject(raw, 32, true)
        // Dedicated requests never inherit arbitrary chat instructions, callback URLs or batch options.
        require(body.keys().asSequence().all { it in setOf("daiyu_image_config", "daiyu_media_reasoning") })
    }

    suspend fun load(t: MediaTarget, http: GenerationHttp = app.daiyu.android.GenerationPublicNetworkHttp()): MediaLookupEvidence {
        require(matches(t))
        return MediaLookupIdleTimeout().withDocument { _, progress ->
            try {
                val directory = MediaLookupDocument.read(http, INDEX, 384 * 1024, "目录")
                val source = if (t.video) VIDEO else IMAGE
                for (link in listOf(MODELS, source)) require(directory.lineSequence().count {
                    it.startsWith("- [") && it.substringAfter("](").substringBefore(')') == link
                } == 1)
                progress()
                val models = MediaLookupDocument.read(http, MODELS, 256 * 1024, "型号表")
                val name = id(t).replaceFirst(Regex("^(seedance|seedream)-([0-9])[.]([0-9])"), "$1-$2-$3")
                val model = models.lineSequence().filter { it.startsWith("|[doubao-") }
                    .map { it.substringAfter("|[doubao-").substringBefore(']') }.filter {
                        it == name || it.removeSuffix(it.takeLast(7)) == name && it.takeLast(7).matches(Regex("-[0-9]{6}"))
                    }.distinct().single()
                val version = model.replace(Regex("-[0-9]{6}$"), "").replaceFirst(Regex("-([0-9])-([0-9])"), "-$1.$2")
                progress()
                val page = MediaLookupDocument.read(http, source, 256 * 1024, "文档")
                require("`POST https://$HOST/api/v3${suffix(t.video)}`" in page)
                val rows = if (t.video) video(t, version, page) else image(t, version, page)
                MediaLookupEvidence(t, rows, byCitation = false, document = true)
            } catch (e: CancellationException) { throw e }
            catch (e: MediaLookupFailure) { throw e }
            catch (_: Exception) { throw MediaLookupFailure("方舟当前公开文档未能核实该版本或生成方式，未调用生成接口", Code.LOOKUP_DOCUMENT) }
        }
    }

    private fun image(t: MediaTarget, version: String, page: String): MediaCapabilities {
        val name = version.replaceFirstChar { it.uppercase() }
        val header = when (name) {
            "Seedream-4.0" -> "**Seedream-4.0**"
            "Seedream-5.5" -> "**Seedream-5.5（图片生成场景）**"
            "Seedream-5.0-pro", "Seedream-5.0-flash" -> "**Seedream-5.0-pro / Seedream-5.0-flash（图片生成场景）**"
            else -> error("unsupported version")
        }
        val modes = page.substringBefore("## 鉴权").split("\n* **").single { name in it.substringBefore('\n') }
        require(mediaInputMode(false, t.hasImage) in modes && "**image** `string / string[]`" in page)
        val section = page.substringAfter("**size** `string`", "").substringAfter("\n$header\n", "").substringBefore("\n**")
        val table = section.substringAfter("| 分辨率 | 宽高比 | 宽高像素值 |", "").trim().lines().drop(1)
        val options = JSONArray()
        var tier = ""
        for (line in table.takeWhile { it.startsWith('|') }) {
            val cells = line.trim().removeSurrounding("|").split('|').map { it.trim() }
            require(cells.size == 3)
            if (cells[0] !in setOf("", "^^")) tier = cells[0]
            require(tier.matches(Regex("[124](?:[.]5)?K")) && "`$tier`" in section)
            options.put(MediaOption(cells[1], tier, size = cells[2]).encode())
        }
        return MediaCapabilities.parse(JSONObject().put("source", IMAGE).put("options", options).toString(), t)
    }

    private fun video(t: MediaTarget, version: String, page: String): MediaCapabilities {
        val name = version.replaceFirstChar { it.uppercase() }
        val newer = name in setOf("Seedance-2.6", "Seedance-2.5", "Seedance-2.5-flash")
        require(newer || name in setOf("Seedance-2.0", "Seedance-2.0-mini", "Seedance-2.0-fast"))
        val mode = if (t.hasImage) "图生视频-首帧" else "文生视频"
        val intro = page.substringBefore("**参数传入方式说明**").split("\n* **Doubao-")
        require(mode in intro.single { (if (newer) "Seedance-2.5" else "Seedance-2.0") in it.substringBefore('\n') })
        val res = page.substringAfter("**resolution** `string`", "").substringBefore("**ratio**")
            .lines().single { it.startsWith("* **$name**：") }.substringAfter("可选值", "")
        val tiers = Regex("`([0-9]+[pk])`").findAll(res).map { it.groupValues[1].replace('k','K') }.toList()
        val section = page.substringAfter("**ratio** `string`", "").substringBefore("**duration**")
        val row = section.lines().single { it.startsWith("* 可选值：") }
        val ratios = if (newer && t.hasImage) {
            require("首帧 / 首尾帧生视频任务" in section && "仅支持配置`ratio`为 `adaptive`" in section)
            listOf(MediaOption.FOLLOW_IMAGE)
        } else Regex("`([0-9]+:[0-9]+)`").findAll(row).map { it.groupValues[1] }.toList()
        val rule = page.substringAfter("**duration** `integer`", "").substringBefore("**generate_audio**").lines()
            .single { it.startsWith(if (newer) "* **Seedance-2.6、Seedance-2.5 系列**" else "* **Seedance-2.0 系列**") }
        val range = requireNotNull(Regex("取值范围 `\\[([0-9]+), ([0-9]+)]`").find(rule)).groupValues
        val axes = JSONObject().put("ratios", JSONArray(ratios)).put("resolutions", JSONArray(tiers))
            .put("durationRange", JSONObject().put("min", range[1].toInt()).put("max", range[2].toInt()).put("step", 1))
        return MediaCapabilities.parse(JSONObject().put("source", VIDEO).put("parameters", axes)
            .put("allow", JSONArray().put(axes)).toString(), t)
    }

    fun body(t: MediaTarget, prompt: String, images: List<String>, option: MediaOption): JSONObject {
        val body = JSONObject().put("model", t.model)
        require(images.isNotEmpty() == t.hasImage)
        if (!t.video) {
            require(images.size <= if (id(t).startsWith("seedream-4")) 14 else 10)
            if (images.isNotEmpty()) body.put("image", JSONArray(images))
            return body.put("prompt", prompt).put("response_format", "b64_json")
        }
        require(images.size <= 9)
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        for ((i, data) in images.withIndex()) {
            val role = when {
                images.size == 1 -> "first_frame"
                option.ratio != MediaOption.FOLLOW_IMAGE -> "reference_image"
                images.size == 2 -> if (i == 0) "first_frame" else "last_frame"
                else -> error("跟随原图仅支持首帧或首尾帧")
            }
            content.put(JSONObject().put("type", "image_url").put("role", role).put("image_url", JSONObject().put("url", data)))
        }
        return body.put("content", content)
    }
}
