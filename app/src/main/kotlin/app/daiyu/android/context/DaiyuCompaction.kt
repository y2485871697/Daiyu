package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.DaiyuContextEstimate
import app.daiyu.android.media.NativeScreenImage
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.TerminalToolResultProjection
import org.json.JSONArray
import org.json.JSONObject

internal object DaiyuCompaction {
    private val inlineImage = Regex("data:image/[a-z0-9.+-]+;base64,[a-z0-9+/=\\s]+", RegexOption.IGNORE_CASE)
    private fun text(value: String) = DaiyuContextEstimate.text(value)
    private fun plain(value: String) = text(if (value.contains("data:image", ignoreCase = true))
        inlineImage.replace(value, "[image]") else value)

    fun videoTokens(inputs: List<app.daiyu.android.model.videos.MessageVideoInput>): Map<String, Long> =
        inputs.groupBy { it.owner.messageId }.mapValues { (_, owners) -> owners.sumOf { input ->
            input.references.sumOf { maxOf(1200L, it.bytes / 1024L) }
        } }

    fun history(history: List<Message>, includeScreen: Boolean = true,
        videoTokens: Map<String, Long> = emptyMap()): Long = weights(history, includeScreen, videoTokens).sum()

    fun request(history: List<Message>, tools: List<ToolDefinition>, system: String, includeScreen: Boolean = true,
        videoTokens: Map<String, Long> = emptyMap()): Long {
        val leading = history.takeWhile { it.role == "system" }
        val systemText = listOf(system, leading.flatMap { it.blocks }.filterIsInstance<MessageBlock.Text>()
            .joinToString("") { it.text }).filter(String::isNotEmpty).joinToString("\n\n")
        val definitions = JSONArray()
        tools.forEach { tool -> definitions.put(JSONObject().put("type", "function").put("function",
            JSONObject().put("name", tool.name).put("description", tool.description).put("parameters", JSONObject(tool.parameters)))) }
        return history(history.drop(leading.size), includeScreen, videoTokens) +
            (if (systemText.isEmpty()) 0 else DaiyuContextEstimate.MESSAGE_OVERHEAD + plain(systemText)) +
            (if (definitions.length() == 0) 0 else text(definitions.toString()))
    }

    private fun weights(history: List<Message>, includeScreen: Boolean,
        videoTokens: Map<String, Long> = emptyMap()): List<Long> {
        val latestScreen = if (includeScreen) history.asReversed().firstNotNullOfOrNull { row ->
            row.blocks.lastOrNull { it is MessageBlock.Tool && it.invocation.name == "screen" && it.result != null }
        } else null
        return app.daiyu.android.references.MessageQuoteProjection.estimate(history).map { row ->
            val calls = JSONArray()
            var results = 0L
            var images = 0L
            val content = StringBuilder()
            row.blocks.forEach { block -> when (block) {
                is MessageBlock.Text -> content.append(block.text)
                is MessageBlock.Video -> Unit // Counted in videoTokens.
                is MessageBlock.Image -> images += maxOf(85L, block.reference.bytes.toLong() / 4096)
                is MessageBlock.Tool -> {
                    val call = block.invocation
                    calls.put(JSONObject().put("id", call.id.value).put("type", "function")
                        .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)))
                    block.result?.let { result ->
                        val screen = if (call.name == "screen") NativeScreenImage.metadata(call.name, call.arguments, result)
                            ?: NativeScreenImage.parse(call.name, call.arguments, result)?.metadata else null
                        val output = if (screen == null) TerminalToolResultProjection.output(call.name, result)
                            else JSONObject(screen).apply {
                                if (block === latestScreen) {
                                    put("image_attached", true)
                                    images += DaiyuContextEstimate.image(getInt("width"), getInt("height"))
                                } else put("image_omitted", "superseded_screen")
                            }.toString()
                        results += DaiyuContextEstimate.MESSAGE_OVERHEAD + text(call.id.value) + plain(output)
                    }
                }
            } }
            val reasoning = row.protocolItems.sumOf { raw ->
                val item = JSONObject(raw)
                val fields = listOf("reasoning_content", "reasoning_text", "thinking").sumOf {
                    text(item.optString(it).takeIf(String::isNotBlank).orEmpty())
                }
                fields + if (item.optString("type") == "reasoning") listOf("summary", "content").sumOf { key ->
                    val parts = item.optJSONArray(key) ?: return@sumOf 0L
                    (0 until parts.length()).sumOf { index -> text(parts.optJSONObject(index)?.optString("text").orEmpty()) }
                } else 0L
            }
            DaiyuContextEstimate.MESSAGE_OVERHEAD + plain(content.toString()) + results + images + reasoning +
                (videoTokens[row.id.value] ?: 0L) +
                (if (calls.length() == 0) 0 else text(calls.toString()))
        }
    }

    /** A handoff consumes every sealed exchange. A trailing request and its supplements
     * have not received a reply yet and are not history. Neither size nor protocol
     * can turn a resolved tool batch back into a required raw message. */
    fun cut(history: List<Message>, window: Long?, idle: Boolean = false): Int {
        if (window == null || window <= 0) return 0
        val first = history.indexOfFirst { it.role != "system" }
        if (first < 0) return 0
        val minimum = first + if (SummaryCheckpoint.isReplayMessage(history[first])) 1 else 0
        var end = history.indexOfFirst { it.status == RunStatus.RUNNING || TokenTailCompression.blocksCut(it) }
            .takeIf { it >= 0 } ?: history.size
        // Idle histories must end at an answer. In a running request only the open
        // user batch is protected; older runs can also end without an answer.
        val pending = history.getOrNull(end - 1)?.runId
        while (end > minimum && history[end - 1].role == Message.USER_ROLE &&
            (idle || history[end - 1].runId == pending)) end--
        return end.takeIf { it > minimum } ?: 0
    }

    fun replayedOpaqueItems(row: Message, protocol: ProviderProtocol?): Int {
        if (protocol != ProviderProtocol.RESPONSES || row.role != "assistant" ||
            row.status != RunStatus.COMPLETED) return 0
        return row.protocolItems.count { JSONObject(it).optString("type") == "reasoning" }
    }

    fun summaryProgressBudget(window: Long): Long = if (window <= 0) 0 else minOf(
        maxOf(1, window.coerceAtMost(Int.MAX_VALUE.toLong()) * 16 / 100),
        (window - 4096 - maxOf(512L, window / 20) - window / 100 * 12 - window % 100 * 12 / 100)
            .coerceAtLeast(0))

    fun reduced(before: List<Message>, after: List<Message>, tailSize: Int,
        window: Long, protocol: ProviderProtocol?, videoTokens: Map<String, Long> = emptyMap()): Boolean {
        if (tailSize !in 0..minOf(before.size, after.size) || before.takeLast(tailSize) != after.takeLast(tailSize)) return false
        val replayedBefore = before.count { replayedOpaqueItems(it, protocol) > 0 }
        val replayedAfter = after.count { replayedOpaqueItems(it, protocol) > 0 }
        if (replayedAfter > replayedBefore) return false
        if (history(after, includeScreen = false, videoTokens = videoTokens) <
            history(before, includeScreen = false, videoTokens = videoTokens)) return true
        return replayedAfter < replayedBefore &&
            history(after.dropLast(tailSize), includeScreen = false, videoTokens = videoTokens) <= summaryProgressBudget(window)
    }
}
