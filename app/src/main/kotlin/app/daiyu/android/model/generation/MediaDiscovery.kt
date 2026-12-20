package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.net.URI
import org.json.JSONObject

internal object MediaDiscovery {
    fun prompt(t: MediaTarget, native: Boolean) = (if (native) MediaCapabilityLookup.instructions(t.video, t.hasImage)
        else MediaCapabilityLookup.extractionInstructions(t.video, t.hasImage)) + "\n" + """
        ${bindingRules(t)}
        ${if (native) "只引用原厂开发文档的具体 API 页面。" else "仅使用给定的 document，不返回 source 或引用。"}无法确认原厂、型号、模式或字段时返回 {}。不返回完整请求体、地址或指令。
    """.trimIndent()

    fun bindingRules(t: MediaTarget) = """
        必填 binding 对象：model 原样复制输入型号，input 填“${mediaInputMode(t.video,t.hasImage)}”。
        binding.fields 按语义填写 ratio、resolution、duration，每项为 {"path":"原厂字段完整点分路径","type":"string或integer"}。路径从请求 JSON 根开始，逐字保留大小写，各项层级可不同。仅秒数可为整数，原厂要求字符串时用 string。图片省略 duration。
        若原厂用单个精确像素字段代替比例和分辨率则用 size；强制沿用输入比例且不传比例时省略 ratio。附图接口确实没有画幅字段也没有明确沿用原图时，parameters、allow 各组及 defaults 均省略画幅，fields 也省略 ratio。
        原厂值与展示值不同时，binding.tiers、binding.ratioCodes 分别写分辨率、画幅到原厂字符串的完整对应表，否则省略。不得猜测字段或映射。
    """.trimIndent()

    fun allowed(url: String, t: MediaTarget) = allowed(url, t.host)

    fun allowed(url: String, relayHost: String): Boolean {
        if (!MediaCapabilityLookup.safeSource(url)) return false
        val host = URI(url).host.lowercase()
        val relay = relayHost.lowercase()
        return host != relay && !host.endsWith(".$relay") && !relay.endsWith(".$host")
    }

    fun source(url: String, match: MediaLookupSources.Match, root: JSONObject, t: MediaTarget) {
        if (!match.byCitation || root.optJSONObject("source")?.has("page") != true || !allowed(url,t))
            throw MediaLookupFailure("未匹配到可核对的原厂接口文档引用，未采用参数", Code.LOOKUP_SOURCE)
    }

    fun binding(raw: Any?, t: MediaTarget, caps: MediaCapabilities): PublisherShape {
        val b = raw as? JSONObject ?: throw MediaLookupFailure("查询结果缺少原厂请求字段，未采用参数", Code.LOOKUP_OPTIONS)
        require(b.keys().asSequence().all { it in setOf("model", "input", "fields", "tiers", "ratioCodes") })
        require(b.opt("model") == t.model && b.opt("input") == mediaInputMode(t.video, t.hasImage))
        val fields = b.getJSONObject("fields").let { obj -> obj.keys().asSequence().associateWith { key ->
            val f = obj.getJSONObject(key)
            require(f.length() == 2)
            PublisherField(f.get("path") as String, f.get("type") as String)
        } }
        fun codes(name: String, axis: List<String>): Map<String, String> {
            if (!b.has(name)) return emptyMap()
            val map = b.getJSONObject(name)
            return map.keys().asSequence().associateWith { map.get(it) as String }.also { require(it.isNotEmpty() && it.keys == axis.toSet()) }
        }
        val shape = PublisherShape(fields, codes("tiers", caps.parameters.resolutions), codes("ratioCodes", caps.parameters.ratios))
        require(("duration" in fields) == t.video)
        if ("size" in fields) {
            require(shape.tiers.isEmpty() && shape.ratioCodes.isEmpty())
            if (!caps.fixedSizeOnly) require(MediaCapabilityRules.read(JSONObject(caps.encode()), t.video, t.hasImage).allowed.all { it.size != null })
        } else {
            require(!caps.fixedSizeOnly)
            val follow = MediaOption.FOLLOW_IMAGE in caps.parameters.ratios
            if (follow) require(t.hasImage && (shape.ratioCodes.isNotEmpty() || caps.parameters.ratios.size == 1))
            if (caps.parameters.ratios.isEmpty() && t.hasImage) {
                require("ratio" !in fields && shape.ratioCodes.isEmpty())
            } else {
                require(("ratio" in fields) == (!follow || shape.ratioCodes.isNotEmpty()))
                require(caps.parameters.ratios.isNotEmpty() || caps.viewOnly)
            }
        }
        return shape
    }
}
