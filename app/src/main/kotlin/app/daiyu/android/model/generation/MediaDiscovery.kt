package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.net.URI
import org.json.JSONObject

/** A single isolated lookup for an uncatalogued target. No URL, request body or
 * arbitrary field from this reply is ever followed, executed, persisted or forwarded. */
internal object MediaDiscovery {
    fun needed(t: MediaTarget) = !ArkParameters.matches(t) && !HappyWan.matches(t) &&
        MediaDocumentCatalog.entries.none { it.matches(t.model, t.video) }

    fun prompt(t: MediaTarget, native: Boolean) = (if (native) MediaCapabilityLookup.instructions(t.video, t.hasImage)
        else MediaCapabilityLookup.extractionInstructions(t.video,t.hasImage)) + "\n" + """

        另需必填 binding 对象：model 原样复制输入型号，input 填“${mediaInputMode(t.video,t.hasImage)}”，仅当原厂文档明确支持该型号和模式才返回。
        binding.path 为参数所在对象，顶层用空字符串，其他仅限 ${MediaFields.containers.drop(1).joinToString()}。
        binding.fields 为原厂请求参数名到 JSON 类型的对象。只允许：比例 ${MediaFields.ratios.joinToString()}，清晰度 ${MediaFields.resolutions.joinToString()} 或 mode，或者用 size 表示精确像素。时长 ${MediaFields.durations.joinToString()}。类型只填 string 或 integer。仅时长可用 integer，按原厂类型填写。
        当原厂档位拼写与展示不同，binding.tiers 填每个展示分辨率到原厂字符串的映射；mode 必须提供此映射。图片强制沿用输入比例时省略比例字段。禁止猜测档位与分辨率的对应关系。
        只引用原厂开发文档的具体 API 页面。没有明确字段依据或无法确认型号时返回 {}。不要返回路径以外的地址、完整请求体或其他指令。
    """.trimIndent()

    // These are documentation origins, not routing rules or a supported-model list.
    private val origins = MediaDocumentCatalog.entries.map { URI(it.index).host }.toSet() + setOf(
        "docs.x.ai", "help.aliyun.com", "ark.volcengine.com", "www.volcengine.com", "ai.google.dev",
        "platform.openai.com", "app.klingai.com", "klingai.com", "www.klingai.com", "app.klingai.cn", "klingai.cn",
        "platform.klingai.com", "docs.klingai.com", "docs.lumalabs.ai", "docs.bfl.ai", "www.vidu.com",
        "docs.vidu.com", "docs.ideogram.ai", "platform.stability.ai", "docs.midjourney.com", "cloud.google.com")

    fun allowed(url: String, t: MediaTarget): Boolean {
        if (!MediaCapabilityLookup.safeSource(url)) return false
        val uri = URI(url)
        return uri.host.lowercase() in origins && !uri.host.equals(t.host, true) &&
            Regex("(?i)api|docs?|developer|reference|guide|model-studio").containsMatchIn(uri.path)
    }

    fun source(url: String, match: MediaLookupSources.Match, root: JSONObject, t: MediaTarget) {
        if (!match.byCitation || root.optJSONObject("source")?.has("page") != true || !allowed(url,t))
            throw MediaLookupFailure("未匹配到可核对的原厂接口文档引用，未采用参数", Code.LOOKUP_SOURCE)
    }

    fun binding(raw: Any?, t: MediaTarget, caps: MediaCapabilities): PublisherShape {
        val b = raw as? JSONObject ?: throw MediaLookupFailure("查询结果缺少原厂请求字段，未采用参数", Code.LOOKUP_OPTIONS)
        require(b.keys().asSequence().all { it in setOf("model", "input", "path", "fields", "tiers") })
        require(b.opt("model") == t.model && b.opt("input") == mediaInputMode(t.video, t.hasImage))
        val path = b.get("path") as String
        require(path in MediaFields.containers)
        val fields = b.getJSONObject("fields")
        val types = fields.keys().asSequence().associateWith { fields.get(it) as String }
        require(types.isNotEmpty() && types.all { (key, value) ->
            (key in MediaFields.all || key == "mode") && (value == "string" || key in MediaFields.durations && value == "integer")
        })
        val keys = types.keys
        require(keys.count { it in MediaFields.durations } == if (t.video) 1 else 0)
        val tiers = if (!b.has("tiers")) emptyMap() else b.getJSONObject("tiers").let { map ->
            map.keys().asSequence().associateWith { map.get(it) as String }.also { values ->
                require(values.isNotEmpty() && values.keys == caps.parameters.resolutions.toSet())
                require(values.values.distinct().size == values.size && values.values.all { it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,23}")) })
            }
        }
        if ("size" in keys) {
            require(keys.none { it in MediaFields.ratios || it in MediaFields.resolutions || it == "mode" } && tiers.isEmpty())
            if (!caps.fixedSizeOnly) require(MediaCapabilityRules.read(JSONObject(caps.encode()), t.video, t.hasImage)
                .allowed.all { it.size != null })
        } else {
            require(keys.count { it in MediaFields.resolutions || it == "mode" } == 1)
            require("mode" !in keys || tiers.isNotEmpty())
            val follow = MediaOption.FOLLOW_IMAGE in caps.parameters.ratios
            if (follow) require(t.hasImage && caps.parameters.ratios.size == 1)
            require(keys.count { it in MediaFields.ratios } == if (follow) 0 else 1)
            require(!caps.fixedSizeOnly)
        }
        return PublisherShape(path, types, tiers)
    }
}
