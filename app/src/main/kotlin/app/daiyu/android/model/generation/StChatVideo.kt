package app.daiyu.android.model.generation

import app.daiyu.android.GenerationHttpStatusException
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ConversationModelBinding
import app.daiyu.android.storage.ModelSettings
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Dedicated single-turn port. It owns the exact submitted originals, never replays chat history,
 * never requests tools or automatic continuation, and cannot open a second paid session. */
internal class StChatVideo(
    private val settings: ModelSettings,
    private val binding: ConversationModelBinding,
    private val turnKey: String,
    private val task: StVideoTask,
    private val send: MediaWireSend,
    private val user: Message,
    private val pictures: List<StVideoApi.Picture>,
    private val api: StVideoApi,
    private val pause: () -> Unit = api::pause,
) : ModelPort {
    private val prompt = user.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
    private val option = send.stOption(settings, pictures.isNotEmpty())
    init {
        require(user.role == Message.USER_ROLE && user.blocks.all { it is MessageBlock.Text || it is MessageBlock.Image })
        val refs = user.blocks.filterIsInstance<MessageBlock.Image>()
        require(refs.size == pictures.size && refs.zip(pictures).all { (block, pic) ->
            val ref = block.reference
            ref.owner == MessageImageOwner(user.conversationId.value, user.id.value) && ref.mime == pic.mime &&
                ref.bytes.toLong() == pic.source.bytes && ref.sha256 == pic.source.sha256
        })
        StVideoApi.validate(settings, prompt, pictures, option)
    }
    override fun open(history: List<Message>, definitions: List<ToolDefinition>) = open(history)
    override fun open(history: List<Message>, tools: Set<ReadOnlyTool>) = open(history)
    override fun open(history: List<Message>): ModelSession {
        val last = history.last { it.role == Message.USER_ROLE }
        require(last.id == user.id && last.conversationId == user.conversationId && last.runId == user.runId)
        return object : ModelSession {
            private val started = AtomicBoolean()
            override fun cancel() = api.cancel()
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                check(outputs.isEmpty() && started.compareAndSet(false, true))
                send.takeStPermit(settings, pictures.isNotEmpty())
                val prior = try { task.begin(binding, settings, option) }
                catch (failure: Exception) {
                    propagateCancellation(failure)
                    sink(ModelEvent.TextDelta(ITEM, "无法确认本地视频任务记录或原服务，未提交。请先核对原任务。"))
                    throw ModelRequestException(ModelFailure.INCOMPLETE)
                }
                val ticket = if (prior != null) prior else {
                    val id = try { api.submit(prompt, pictures, option) }
                    catch (failure: Exception) {
                        propagateCancellation(failure)
                        val code = (failure as? GenerationHttpStatusException)?.let { "（HTTP ${it.statusCode}）" }.orEmpty()
                        sink(ModelEvent.TextDelta(ITEM, "视频任务未取得有效编号$code。请先核对任务和消费记录，不要重复提交。"))
                        throw ModelRequestException(ModelFailure.REQUEST)
                    }
                    try { task.accepted(id) } catch (failure: Exception) {
                        propagateCancellation(failure)
                        sink(ModelEvent.TextDelta(ITEM, "视频已受理，但任务号未能保存。请到服务端查看原任务，不要重复提交。"))
                        throw ModelRequestException(ModelFailure.INCOMPLETE)
                    }
                }
                sink(ModelEvent.TextDelta(ITEM, PREFIX))
                try {
                    live.update { it + (turnKey to StProgress("等待任务状态", ticket.acceptedAt)) }
                    val status = try {
                        task.follow(api, ticket, prior == null, pause) { label -> live.update { it + (turnKey to StProgress(label, ticket.acceptedAt, System.currentTimeMillis())) } }
                    } catch (failure: Exception) {
                        propagateCancellation(failure)
                        "pending"
                    }
                    val storage = if (task.memoryOnly()) "任务记录暂未写入存储，请勿退出应用或重复提交。" else ""
                    val suffix = storage + when (status) {
                        "completed" -> "视频已生成。"
                        "failed" -> "生成失败，请查看服务端任务记录。"
                        else -> "查询已暂停，可继续查询原任务，无需重新生成。"
                    }
                    sink(ModelEvent.TextDelta(ITEM, suffix))
                    if (status == "failed") throw ModelRequestException(ModelFailure.REQUEST)
                    sink(ModelEvent.TextFinal(ITEM, PREFIX + suffix))
                } finally { live.update { it - turnKey } }
            }
        }
    }
    companion object {
        const val PREFIX = "视频任务已受理。"
        private const val ITEM = "video-generation"
        val live = MutableStateFlow<Map<String, StProgress>>(emptyMap())
        private fun propagateCancellation(failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is InterruptedException ||
                Thread.currentThread().isInterrupted) throw failure
        }
    }
}
