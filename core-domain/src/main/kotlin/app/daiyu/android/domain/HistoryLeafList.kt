package app.daiyu.android.domain

/** A structural read and a payload read share the same immutable slots. Only
 * the two final leaf implementations below can defer text. A plain supplier
 * (including an image or a video) is always evaluated. Not a revision proof. */
abstract class HistoryLeafList<T> protected constructor(slots: List<() -> T>) :
    AbstractList<T>(), java.util.RandomAccess {
    private val leaves = ArrayList(slots)
    final override val size get() = leaves.size
    final override fun get(index: Int): T = leaves[index]()
    protected fun leafAt(index: Int): () -> T = leaves[index]
    // Read the same frozen slot as get(), never a shape-only visit or a separate row.
    internal fun revisionLeaf(index: Int): () -> Any? = leaves[index]

    class PackedText(val id: String, val body: () -> String) : () -> MessageBlock.Text {
        override fun invoke() = MessageBlock.Text(id, body())
    }

    class PackedTool(val base: MessageBlock.Tool, val args: (() -> String)?, val output: (() -> String)?) :
        () -> MessageBlock.Tool {
        private fun call() = if (args == null) base.invocation else base.invocation.copy(arguments = args())
        override fun invoke() = MessageBlock.Tool(call(), output?.invoke() ?: base.result)
        fun position() = MessageBlock.Tool(call(), null)
    }

    // Text and tool callbacks see only immutable identity. No placeholder
    // message, tool result or argument can escape into a codec or request.
    internal fun visit(index: Int, text: (String) -> Unit, tool: (ToolCallId, String) -> Unit,
        ordinary: (MessageBlock) -> Unit) {
        val leaf: () -> Any? = leaves[index]
        when (leaf) {
            is PackedText -> text(leaf.id)
            is PackedTool -> tool(leaf.base.invocation.id, leaf.base.invocation.name)
            else -> ordinary(leaf() as MessageBlock)
        }
    }
}

internal fun List<MessageBlock>.visitStructure(text: (String) -> Unit, tool: (ToolCallId, String) -> Unit,
    other: (MessageBlock) -> Unit) {
    val ordinary: (MessageBlock) -> Unit = { block -> when (block) {
        is MessageBlock.Text -> text(block.itemId)
        is MessageBlock.Tool -> tool(block.invocation.id, block.invocation.name)
        is MessageBlock.Image, is MessageBlock.Video -> other(block)
    } }
    val cold = this as? HistoryLeafList<*>
    if (cold == null) forEach(ordinary) else for (i in indices) cold.visit(i, text, tool, ordinary)
}
