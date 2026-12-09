# 压缩发送策略来源

`ConversationCompressionSendPolicy` 和对应测试来自代鱼原创代码，发布版本为 `f001fb82`，首次引入于 `94ffe9322cf8596b87eec26cccdba7c92a556bdf`。当前实现位于 `core-domain`：压缩只暂缓发起该任务的会话，其他会话可继续发送。
