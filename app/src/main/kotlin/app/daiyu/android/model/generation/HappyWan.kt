package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Never query a relay or post media to identify a model. Parse only the named publisher's
 * input parameter section, not task results, script data or example defaults. */
internal object HappyWan {
    const val PAGE = "https://help.aliyun.com/zh/model-studio/happywan-video-generation-api-reference"
    private val family = Regex("happywan(?:-[a-z0-9.]+)*")
    private val chat = Regex("(?:^|-)(?:chat|vl|vision|instruct|understanding|caption|reader|qa)(?:-|$)")
    fun matches(model: String): Boolean {
        val id = model.substringAfterLast('/').lowercase()
        return family.matches(id) && !chat.containsMatchIn(id)
    }
    fun matches(t: MediaTarget) = t.video && matches(t.model)

    suspend fun load(t: MediaTarget, http: GenerationHttp): MediaLookupEvidence {
        require(matches(t))
        return MediaLookupIdleTimeout().withDocument { _, _ ->
            try {
                val page = MediaLookupDocument.read(http, PAGE, 512 * 1024, "参数表")
                parse(t, page)
            } catch (e: CancellationException) { throw e }
            catch (e: MediaLookupFailure) { throw e }
            catch (_: Exception) { throw MediaLookupFailure("未能核实 HappyWan 当前型号的参数范围，未发起生成", Code.LOOKUP_DOCUMENT) }
        }
    }

    internal fun parse(t: MediaTarget, page: String): MediaLookupEvidence {
        require(matches(t))
        val id = t.model.substringAfterLast('/').lowercase()
        val main = page.substringAfter("<main ", "").substringBefore("</main>", "")
        val models = main.substringAfter("模型名称。可选值：", "").substringBefore("</ul>", "")
        require("<li><code>$id</code>" in models)
        require((if (t.hasImage) "<code>first_frame</code>" else "文生视频") in main)
        val parameters = main.substringAfter("<strong>parameters</strong>", "").substringBefore("<strong>audio</strong>")
        fun values(label: String, pattern: String): List<String> {
            val list = parameters.substringAfter("<strong>$label</strong> <code>string</code>", "")
                .substringAfter("可选值：</p><ul>", "").substringBefore("</ul>", "")
            return Regex("<li><code>($pattern)</code></li>").findAll(list).map { it.groupValues[1] }.toList()
        }
        val limits = Regex("""<code>([0-9.]+[PK])</code> 仅 <code>([a-z0-9.-]+)</code> 支持""")
            .findAll(parameters).groupBy({ it.groupValues[1] }, { it.groupValues[2] })
        val excluded = if (!t.hasImage) emptySet() else Regex("图生视频任务不支持输出([^。]+)。")
            .findAll(parameters).flatMap { row -> Regex("[0-9.]+[PK]").findAll(row.groupValues[1]).map { it.value } }.toSet()
        val tiers = values("resolution", "[0-9.]+[PK]").filter { tier ->
            tier !in excluded && (tier !in limits || limits.getValue(tier).single() == id)
        }.map { it.replace('P', 'p') }
        val aliases = Regex("""<li><code>([A-Z]{2,12})</code>：([0-9.]+[PK]) 分辨率专用，对应 ([0-9]+:[0-9]+) 画幅。""")
            .findAll(parameters).map { it.groupValues }.toList()
        val codes = mutableMapOf<String, String>()
        val ratios = values("ratio", "[0-9]+:[0-9]+")
        val duration = parameters.substringAfter("<strong>duration</strong> <code>integer</code>", "").substringBefore("</p><p>传 <code>-1</code>")
        val bounds = requireNotNull(Regex("传具体秒数时，取值范围为 \\[([0-9]+), *([0-9]+)] 的整数").find(duration)).groupValues
        require("<code>reference_task_type</code>" in parameters && "<code>auto</code>" in parameters)
        // Read real pairs, not the Cartesian product of the two independent lists.
        val table = main.substringAfterLast("视频宽高比与像素值", "").substringAfter("<tbody>", "").substringBefore("</tbody>", "")
        val pairs = linkedMapOf<String, MutableList<String>>()
        var tier = ""
        var remaining = 0
        for (row in table.split("</tr>")) {
            if (row.isBlank()) continue
            val cells = row.substringAfter("<tr>", "")
            val header = Regex("""<td rowspan="([0-9]{1,3})">([0-9.]+[PK])</td>""").matchAt(cells, 0)
            if (header != null) {
                require(remaining == 0)
                remaining = header.groupValues[1].toInt()
                tier = header.groupValues[2].replace('P', 'p')
            }
            require(remaining-- > 0)
            if (tier !in tiers) continue
            val label = cells.removePrefix(header?.value.orEmpty()).substringAfter("<td>", "").substringBefore("</td>", "")
            val ratio = if (label in ratios) label else {
                val code = aliases.single { it[2].replace('P','p') == tier && label == "${it[1]}（${it[3]}）" }
                if (code[3] !in ratios) require(codes.put("$tier/${code[3]}", code[1]) == null)
                code[3]
            }
            pairs.getOrPut(tier) { mutableListOf() }.add(ratio)
        }
        require(remaining == 0 && pairs.keys == tiers.toSet() && pairs.isNotEmpty())
        fun axes(r: List<String>, res: List<String>) = JSONObject().put("ratios", JSONArray(r)).put("resolutions", JSONArray(res))
            .put("durationRange", JSONObject().put("min", bounds[1].toInt()).put("max", bounds[2].toInt()).put("step", 1))
        val allow = JSONArray()
        for ((res, r) in pairs) allow.put(axes(r, listOf(res)))
        val caps = MediaCapabilities.parse(JSONObject().put("source", PAGE)
            .put("parameters", axes(pairs.values.flatten().distinct(), tiers)).put("allow", allow).toString(), t)
        return MediaLookupEvidence(t, caps, false, document = true, policy = MediaDocumentPolicy(ratioCodes = codes.toMap()))
    }

    fun placement(t: MediaTarget, o: MediaOption, policy: MediaDocumentPolicy): MediaPlacement {
        require(matches(t) && o.ratio != MediaOption.FOLLOW_IMAGE && o.size == null)
        val ratio = policy.ratioCodes["${o.resolution}/${o.ratio}"] ?: o.ratio
        return MediaPlacement("parameters", mapOf("ratio" to ratio, "resolution" to o.resolution.uppercase(),
            "duration" to requireNotNull(o.duration), "reference_task_type" to "auto"), "画幅、分辨率和时长将随请求发送")
    }
}
