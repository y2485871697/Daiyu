package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.timeline.ChatTimelineEntry
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializer
import com.google.gson.JsonObject
import com.google.gson.JsonSerializer

/** Versioned private display cache; subtype tags are a closed list, never JVM class names from disk. */
internal object PreparedHistoryCodec {
    // Old cached archive headers omitted the frozen reply identity.
    const val VERSION = 2

    private val gson = GsonBuilder()
        .sealedTypes<ChatTurnUi>(ChatTurnUi.User::class.java, ChatTurnUi.Assistant::class.java)
        .sealedTypes<MessageContentUi>(MessageContentUi.Text::class.java, MessageContentUi.Image::class.java,
            MessageContentUi.Video::class.java, MessageContentUi.Reasoning::class.java, MessageContentUi.Tool::class.java)
        .sealedTypes<ChatTimelineEntry>(ChatTimelineEntry.Compression::class.java, ChatTimelineEntry.Stopped::class.java,
            ChatTimelineEntry.ContextLimit::class.java, ChatTimelineEntry.Reconnect::class.java)
        .create()

    private inline fun <reified T : Any> GsonBuilder.sealedTypes(vararg types: Class<out T>): GsonBuilder =
        registerTypeAdapter(T::class.java, JsonSerializer<T> { value, _, context ->
            val type = types.indexOfFirst { it == value.javaClass }
            require(type >= 0)
            JsonObject().apply { addProperty("t", type); add("v", context.serialize(value, types[type])) }
        }).registerTypeAdapter(T::class.java, JsonDeserializer<T> { json, _, context ->
            val envelope = json.asJsonObject
            context.deserialize<T>(envelope.get("v"), types[envelope.get("t").asInt])
        })

    fun encode(item: IndexedChatHistory.Content): String = gson.toJson(item)
    fun decode(payload: String): IndexedChatHistory.Content =
        checkNotNull(gson.fromJson(payload, IndexedChatHistory.Content::class.java)).also {
            require(it.turns.isNotEmpty() && it.bytes > 0)
        }
}

/** The viewport keeps only settled tool headers. Full, scrubbed detail is rebuilt on explicit expansion. */
internal fun ChatTurnUi.archiveSummary(): ChatTurnUi {
    if (this !is ChatTurnUi.Assistant) return this
    fun WorkStepUi.header() = copy(sections = emptyList(), categoryDetails = null)
    fun List<MessageContentUi>.headers() = map { block ->
        if (block is MessageContentUi.Tool) MessageContentUi.Tool(block.step.header()) else block
    }
    return copy(content = content.headers(),
        workProcess = workProcess?.let { work -> work.copy(segments = work.segments.map { it.copy(steps = it.steps.map { step -> step.header() }) }) },
        reconnectSource = reconnectSource?.let { it.copy(content = it.content.headers()) })
}

private fun List<ChatTurnUi>.archivedSteps(): Sequence<WorkStepUi> = asSequence()
    .filterIsInstance<ChatTurnUi.Assistant>().flatMap { turn ->
        sequenceOf(turn.content, turn.reconnectSource?.content.orEmpty()).flatten()
            .filterIsInstance<MessageContentUi.Tool>().map { it.step } +
            turn.workProcess?.segments.orEmpty().asSequence().flatMap { it.steps.asSequence() }
    }

internal fun List<ChatTurnUi>.archivedToolDetail(key: String): WorkStepUi? =
    archivedSteps().firstOrNull { it.renderKey == key }

internal fun List<ChatTurnUi>.archivedToolDetails(keys: Set<String>): Map<String, WorkStepUi> = buildMap {
    for (step in archivedSteps()) {
        val key = step.renderKey
        if (key in keys && key !in this) put(key, step)
        if (size == keys.size) break
    }
}
