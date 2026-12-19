package app.daiyu.android

import android.app.Instrumentation
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.Message
import app.daiyu.android.storage.MessageActionSnapshot

/** Private, offline, disposable fixture only. Enter through the real callback; never save or send.
 * The paired reference is the former row digest operation, not an older APK or a frame time. */
internal class PrivateEditReplay(private val host: MainActivity, private val driver: Instrumentation) {
    private fun <T> main(block: () -> T) = syntheticMain(driver, block)
    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun method(name: String, vararg args: Class<*>) = MainActivity::class.java.getDeclaredMethod(name, *args).apply { isAccessible = true }
    private val snapshot = field("messageActionSnapshot")
    private val ready = field("selectionReady")
    private val shown = field("shown")
    private val editor = method("getInlineMessageEditor")
    private val display = method("messageEditTargetForDisplay", editor.returnType)
    private val current = method("messageEditTargetCurrent", editor.returnType)
    private val choose = method("selectPaneConversation", String::class.java)
    private val publish = method("publishChat")
    private fun await(ms: Long, predicate: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000L
        do { if (main(predicate)) return true; Thread.sleep(50) } while (System.nanoTime() < end)
        return false
    }
    fun run(chats: List<Conversation>, log: (String) -> Unit) {
        check(host.packageName == "app.daiyu.android.synthetic")
        check(await(30000) { ready.getBoolean(host) && host.hasWindowFocus() })
        log("edit_ready=1")
        for (chat in chats.take(12)) {
            main { choose.invoke(host, chat.id.value) }
            if (!await(8500) { (snapshot.get(host) as? MessageActionSnapshot)?.conversationId == chat.id && ready.getBoolean(host) }) continue
            Thread.sleep(450)
            val key = main {
                val snap = snapshot.get(host) as? MessageActionSnapshot
                snap?.takeIf { it.conversationId == chat.id }?.renderedTargets?.entries?.lastOrNull {
                    it.value.role == Message.USER_ROLE
                }?.key
            } ?: continue
            log("edit_attempt=1")
            main { host.buildChatActions({}).onEditUser(key) }
            if (!await(6500) { editor.invoke(host) != null }) continue
            check(await(12000) { host.buildChatActions({}).editingMessageKey == key && display.invoke(host, editor.invoke(host)) == true })
            Thread.sleep(600)
            log("edit_open=1")
            val frames = SyntheticFrameCollector(driver, host.window)
            val motion = ComplexMotionReplay(host, driver, frames, false)
            val start = System.nanoTime()
            val end: Long
            try {
                repeat(4) { motion.editDrag(it % 2 != 0); Thread.sleep(250) }
                end = System.nanoTime()
                Thread.sleep(350)
            } finally { motion.close(); frames.close() }
            frames.editStats(start, end, log)
            log("edit_moves=${motion.editMoves()}")
            check(main { host.buildChatActions({}).editingMessageKey == key })
            repeat(12) { i ->
                main {
                    val e = checkNotNull(editor.invoke(host))
                    val snap = snapshot.get(host) as MessageActionSnapshot
                    @Suppress("UNCHECKED_CAST")
                    val rows = shown.get(host) as List<Pair<Long, Message>>
                    fun timed(label: String, checkRows: () -> Boolean) {
                        val t = System.nanoTime()
                        check(checkRows())
                        val us = (System.nanoTime() - t) / 1000L
                        log("edit_${label}_us=$us")
                    }
                    fun old() = timed("digest") { snap.matchesRendered(rows.map { it.second }) }
                    fun fast() = timed("display") { display.invoke(host, e) == true }
                    if (i % 2 == 0) { old(); fast() } else { fast(); old() }
                    timed("publish") { publish.invoke(host); true }
                    check(snap === snapshot.get(host) && editor.invoke(host) === e)
                }
                Thread.sleep(60)
            }
            main {
                check(current.invoke(host, editor.invoke(host)) == true)
                host.buildChatActions({}).onCancelMessageEdit()
            }
            check(await(3000) { editor.invoke(host) == null })
            log("edit_cancel=1")
            check(motion.editMoves() > 0L)
            return
        }
        error("no_editable_selection")
    }
}
