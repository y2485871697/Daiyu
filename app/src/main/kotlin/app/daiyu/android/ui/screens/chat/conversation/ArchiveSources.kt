package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownSourceDocument
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.MarkdownSourceCoordinates
import app.daiyu.android.domain.ReportedReasoning

/** Worker-local scratch for ONE archive build. Never retained by published rows.
 * The disk codec is a tree, so decoding can duplicate long bodies across the
 * visible, final, reconnect and copy lanes. Restore sharing by exact equality,
 * never by message ID, render key or hash alone. No live state or actions here. */
internal class ArchiveSources {
    private val strings = HashMap<String, String>()
    // When the archive pool fills, keep sharing copies inside each later physical
    // row without growing a second archive-wide map or discarding early entries.
    private var overflow: HashMap<String, String>? = null
    private val coordinates = HashMap<MarkdownSourceCoordinates, MarkdownSourceCoordinates>()
    private val blocks = HashMap<String, List<MarkdownBlock>>()
    private val documents = HashMap<String, MarkdownSourceDocument>()
    var sharedChars = 0L
        private set

    private fun text(value: String): String {
        if (value.length < 16) return value
        val previous = strings[value] ?: overflow?.get(value)
        if (previous != null) {
            if (previous !== value) sharedChars += value.length
            return previous
        }
        if (strings.size < 8192) strings[value] = value else {
            val local = overflow ?: HashMap<String, String>().also { overflow = it }
            if (local.size < 256) local[value] = value
        }
        return value
    }

    fun blocks(source: String, parse: () -> List<MarkdownBlock>) =
        documents[source]?.blocks ?: blocks[source] ?: parse().also { if (blocks.size < 4096) blocks[source] = it }
    fun document(source: String, parse: () -> MarkdownSourceDocument) =
        documents[source] ?: parse().also { if (documents.size < 1024) documents[source] = it }

    private fun window(value: MarkdownSourceWindow?): MarkdownSourceWindow? {
        if (value == null) return null
        val source = text(value.source)
        // The disk tree repeats the raw-to-display map in each segment. Share
        // only equal offsets, never the segment boundaries or streaming phase.
        val map = value.coordinates?.let { current ->
            coordinates[current] ?: current.also { if (coordinates.size < 1024) coordinates[it] = it }
        }
        return if (source === value.source && map === value.coordinates) value
            else value.copy(source = source, coordinates = map)
    }
    private fun reasoning(value: ReportedReasoning): ReportedReasoning {
        val source = text(value.text)
        return if (source === value.text) value else value.copy(text = source)
    }
    private fun part(value: MessageContentUi.Text): MessageContentUi.Text {
        val source = text(value.text)
        val cut = window(value.markdownWindow)
        return if (source === value.text && cut === value.markdownWindow) value
            else value.copy(text = source, markdownWindow = cut)
    }
    private inline fun <T> List<T>.sharing(transform: (T) -> T): List<T> {
        var copy: MutableList<T>? = null
        for (i in indices) {
            val item = this[i]
            val next = transform(item)
            if (next !== item) {
                val output = copy ?: toMutableList().also { copy = it }
                output[i] = next
            }
        }
        return copy ?: this
    }

    fun share(row: IndexedChatHistory.Content): IndexedChatHistory.Content {
        overflow?.clear()
        // Scope step equality to this physical row, including owner, occurrence,
        // status and every presentation field. Never merge two tool calls by id.
        var steps: HashMap<WorkStepUi, WorkStepUi>? = null
        fun header(value: WorkStepUi): WorkStepUi {
            val headers = steps ?: HashMap<WorkStepUi, WorkStepUi>().also { steps = it }
            return headers.getOrPut(value) { value }
        }
        fun block(item: MessageContentUi): MessageContentUi = when (item) {
            is MessageContentUi.Text -> part(item)
            is MessageContentUi.Reasoning -> {
                val body = reasoning(item.reported)
                val cut = window(item.markdownWindow)
                if (body === item.reported && cut === item.markdownWindow) item
                else item.copy(reported = body, markdownWindow = cut)
            }
            is MessageContentUi.Tool -> header(item.step).let { if (it === item.step) item else item.copy(step = it) }
            else -> item
        }
        val turns = row.turns.sharing { turn -> when (turn) {
            is ChatTurnUi.User -> {
                val body = text(turn.text)
                val parts = turn.content.sharing(::block)
                if (body === turn.text && parts === turn.content) turn else turn.copy(text = body, content = parts)
            }
            is ChatTurnUi.Assistant -> {
                // Avatars are serialized in every reply snapshot, including after a
                // rename. Share only exact PNG spellings, not the assistant identity.
                val identity = turn.assistantIdentity?.let { original ->
                    val avatar = original.avatarPng?.let(::text)
                    if (avatar === original.avatarPng) original else original.copy(avatarPng = avatar)
                }
                val body = text(turn.finalText)
                val parts = turn.content.sharing(::block)
                val final = turn.finalContent.sharing(::part)
                val leading = turn.leadingContent.sharing(::part)
                val reported = turn.reportedReasoning.sharing(::reasoning)
                val reconnect = turn.reconnectSource?.let { source ->
                    val items = source.content.sharing(::block)
                    if (items === source.content) source else source.copy(content = items)
                }
                val work = turn.workProcess?.let { process ->
                    val segments = process.segments.sharing { segment ->
                        val narration = segment.narration?.let(::text)
                        val headers = segment.steps.sharing(::header)
                        val reason = segment.reasoning?.let(::reasoning)
                        val narrationWindow = window(segment.narrationWindow)
                        val reasoningWindow = window(segment.reasoningWindow)
                        if (narration === segment.narration && headers === segment.steps && reason === segment.reasoning &&
                            narrationWindow === segment.narrationWindow && reasoningWindow === segment.reasoningWindow) segment
                        else segment.copy(narration = narration, steps = headers, reasoning = reason,
                            narrationWindow = narrationWindow, reasoningWindow = reasoningWindow)
                    }
                    if (segments === process.segments) process else process.copy(segments = segments)
                }
                if (identity === turn.assistantIdentity && body === turn.finalText &&
                    parts === turn.content && final === turn.finalContent &&
                    leading === turn.leadingContent && reported === turn.reportedReasoning &&
                    reconnect === turn.reconnectSource && work === turn.workProcess) turn
                else turn.copy(assistantIdentity = identity, finalText = body, content = parts,
                    finalContent = final, leadingContent = leading,
                    reportedReasoning = reported, reconnectSource = reconnect, workProcess = work)
            }
        } }
        // Gson restores even a single copy target as a tree map. The original
        // keys (including non-default list keys) remain authoritative.
        if (row.copyText.size == 1) {
            val entry = row.copyText.entries.first()
            val shared = text(entry.value)
            if (turns === row.turns && shared === entry.value) return row
            val copyText = if (shared === entry.value) row.copyText else mapOf(entry.key to shared)
            return row.copy(turns = turns, copyText = copyText)
        }
        var copies: MutableMap<String, String>? = null
        row.copyText.forEach { (key, value) ->
            val shared = text(value)
            if (shared !== value) {
                val target = copies ?: row.copyText.toMutableMap().also { copies = it }
                target[key] = shared
            }
        }
        if (turns === row.turns && copies == null) return row
        return row.copy(turns = turns, copyText = copies ?: row.copyText)
    }
}
