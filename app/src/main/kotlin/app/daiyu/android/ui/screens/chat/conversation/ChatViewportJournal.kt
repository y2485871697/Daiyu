package app.daiyu.android.ui.screens.chat.conversation

import android.util.AtomicFile
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Semantic position only: no draft, message text, Compose object or transient animation. */
internal data class ChatViewportAnchor(val ownerMessageId: String, val listKey: String, val offsetPx: Int) {
    init {
        require(ownerMessageId.isNotBlank() && ownerMessageId.length <= 200)
        require(listKey.isNotBlank() && listKey.length <= 1024)
        require(offsetPx in 0..MAX_OFFSET)
    }

    fun navigation() = ChatScrollRequest(0, followBottom = false, listKey = listKey,
        ownerMessageId = ownerMessageId, viewportOffsetPx = offsetPx)

    companion object { const val MAX_OFFSET = 100_000 }
}

/** Controller-owned writer; an Activity pause/destroy never waits for it. */
internal class ChatViewportJournal(file: File) {
    private val disk = AtomicFile(file)
    private val io = Any()
    private val queue = Any()
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = LinkedHashMap<String, ChatViewportAnchor?>()
    private var scheduled = false
    private var closed = false
    private var persisted: LinkedHashMap<String, ChatViewportAnchor>? = null

    /** Only called from the existing background history read. */
    fun read(conversation: String): ChatViewportAnchor? {
        return synchronized(io) {
            synchronized(queue) { if (pending.containsKey(conversation)) return pending[conversation] }
            records()[conversation]
        }
    }

    /** null clears an old position once the reader returns to follow-bottom. */
    fun offer(conversation: String, anchor: ChatViewportAnchor?) = synchronized(queue) {
        if (closed || conversation.isBlank() || conversation.length > 200) return@synchronized
        pending.remove(conversation)
        pending[conversation] = anchor
        if (pending.size > LIMIT) pending.remove(pending.keys.first())
        if (!scheduled) {
            scheduled = true
            worker.execute(::drain)
        }
    }

    private fun drain() {
        while (true) synchronized(io) {
            val batch = synchronized(queue) {
                if (pending.isEmpty()) { scheduled = false; return }
                LinkedHashMap(pending).also { pending.clear() }
            }
            val previous = records()
            val next = LinkedHashMap(previous)
            for ((id, anchor) in batch) {
                if (next[id] == anchor) continue
                next.remove(id)
                if (anchor != null) next[id] = anchor
            }
            while (next.size > LIMIT) next.remove(next.keys.first())
            if (previous != next) {
                try {
                    val stream = disk.startWrite()
                    try {
                        val output = DataOutputStream(stream)
                        output.writeInt(VERSION)
                        output.writeInt(next.size)
                        next.forEach { (id, anchor) ->
                            output.writeUTF(id)
                            output.writeUTF(anchor.ownerMessageId)
                            output.writeUTF(anchor.listKey)
                            output.writeInt(anchor.offsetPx)
                        }
                        disk.finishWrite(stream)
                    } catch (failure: IOException) {
                        disk.failWrite(stream)
                        throw failure
                    }
                    persisted = next
                } catch (_: IOException) {
                    Log.w("DaiyuChatViewport", "Could not write optional reading position")
                }
            }
        }
    }

    private fun records(): LinkedHashMap<String, ChatViewportAnchor> = persisted ?: (try {
        DataInputStream(disk.openRead()).use { input ->
            require(input.readInt() == VERSION)
            val count = input.readInt().also { require(it in 0..LIMIT) }
            LinkedHashMap<String, ChatViewportAnchor>().apply {
                repeat(count) {
                    val id = input.readUTF().also { require(it.isNotBlank() && it.length <= 200) }
                    put(id, ChatViewportAnchor(input.readUTF(), input.readUTF(), input.readInt()))
                }
            }
        }
    } catch (_: IOException) { linkedMapOf() }
    catch (_: IllegalArgumentException) { linkedMapOf() }).also { persisted = it }

    fun close() = synchronized(queue) {
        closed = true
        worker.shutdown()
    }

    companion object {
        private const val VERSION = 1
        private const val LIMIT = 64
    }
}
