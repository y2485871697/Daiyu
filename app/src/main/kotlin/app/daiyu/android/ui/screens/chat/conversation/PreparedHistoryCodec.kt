package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.timeline.ChatTimelineEntry
import com.google.gson.GsonBuilder
import com.google.gson.Gson
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.io.Reader

/** Versioned private display cache; subtype tags are a closed list, never JVM class names from disk. */
internal object PreparedHistoryCodec {
    // Old cached archive headers omitted the frozen reply identity.
    const val VERSION = 3

    private val gson = GsonBuilder()
        .sealedTypes<ChatTurnUi>(ChatTurnUi.User::class.java, ChatTurnUi.Assistant::class.java)
        .sealedTypes<MessageContentUi>(MessageContentUi.Text::class.java, MessageContentUi.Image::class.java,
            MessageContentUi.Video::class.java, MessageContentUi.Reasoning::class.java, MessageContentUi.Tool::class.java)
        .sealedTypes<ChatTimelineEntry>(ChatTimelineEntry.Compression::class.java, ChatTimelineEntry.Stopped::class.java,
            ChatTimelineEntry.ContextLimit::class.java, ChatTimelineEntry.Reconnect::class.java)
        .create()

    private inline fun <reified T : Any> GsonBuilder.sealedTypes(vararg types: Class<out T>): GsonBuilder =
        registerTypeAdapterFactory(Envelope(T::class.java, types))

    // VERSION 3 writers always emit t before v. An unknown or malformed envelope is a
    // cache miss; never instantiate a type named by the payload. Delegate directly to
    // the concrete adapter, so nested blocks do not build and reparse a JsonElement tree.
    private class Envelope<T : Any>(val base: Class<T>, val types: Array<out Class<out T>>) : TypeAdapterFactory {
        @Suppress("UNCHECKED_CAST")
        override fun <R> create(gson: Gson, type: TypeToken<R>): TypeAdapter<R>? {
            if (type.rawType != base) return null
            val adapters = types.map { gson.getAdapter(it) }
            return object : TypeAdapter<T>() {
                override fun read(input: JsonReader): T {
                    input.beginObject()
                    require(input.nextName() == "t")
                    val tag = input.nextInt()
                    require(tag in adapters.indices && input.nextName() == "v")
                    val item = checkNotNull(adapters[tag].read(input))
                    input.endObject()
                    return item
                }

                override fun write(output: JsonWriter, value: T) {
                    val tag = types.indexOfFirst { it == value.javaClass }
                    require(tag >= 0)
                    output.beginObject().name("t").value(tag.toLong()).name("v")
                    // Only the exact runtime class chosen above can reach this writer.
                    (adapters[tag] as TypeAdapter<T>).write(output, value)
                    output.endObject()
                }
            }.nullSafe() as TypeAdapter<R>
        }
    }

    fun encode(item: IndexedChatHistory.Content): String = gson.toJson(item)
    fun decode(payload: String): IndexedChatHistory.Content = decode(payload.reader())
    fun decode(payload: Reader): IndexedChatHistory.Content = try {
        checkNotNull(gson.fromJson(payload, IndexedChatHistory.Content::class.java)).also {
            require(it.turns.isNotEmpty() && it.bytes > 0)
        }
    } catch (failure: com.google.gson.JsonSyntaxException) {
        // Gson wraps IllegalStateException from a Reader, including cancellation.
        // A revoked read must not be retried as a corrupt display cache miss.
        val cause = failure.cause
        if (cause is java.util.concurrent.CancellationException) throw cause
        throw failure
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
