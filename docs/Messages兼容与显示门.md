# Messages 结束兼容、显示门与暂停边界

本说明对应随文档同次提交的代码；验证状态统一登记在 `docs/重构清单.md`，不以静态阅读冒充运行通过。

## 实际参照了什么

核对固定上游 `rikkahub/rikkahub@17739023ec1b0785cce58256d09ac0ede3301da8` 的 `ai/src/main/java/me/rerere/ai/provider/`。这不是“全部换成 RikkaHub SDK”，也不是对服务商线上请求成功的声明。

| 上游类型 | 文本请求与鉴权 | 代鱼本轮范围 |
| --- | --- | --- |
| OpenAI 兼容 · Chat Completions | POST `baseUrl + chatCompletionsPath`，Bearer API key，`stream` 选择 SSE | 保留现有端点、冻结请求和原生历史；本轮不改线路 |
| OpenAI 兼容 · Responses | POST `baseUrl + responsesPath`，Bearer API key，Responses 事件流 | 保留既有移植；不误用 Chat Completions 路径 |
| Claude | POST `baseUrl + /messages`，`x-api-key`、`anthropic-version: 2023-06-01`，Messages SSE | 现有路径/头同类；本轮修复下面限定的结束事件兼容 |
| Google Gemini | 默认 `models/{model}:generateContent` 或 `:streamGenerateContent?alt=sse`；普通 Gemini 使用 `x-goog-api-key` | 保留现有 Gemini 线路，不整体迁到 Interactions |
| Google Vertex/Interactions | Interactions 由显式配置控制；Vertex 还要求服务账号和 global/us/eu 区域，否则走 generateContent。服务账号用 OAuth Bearer；Vertex API key 用 key query | 未新增 Vertex、服务账号或 Interactions；此前“Google 一律走 /interactions”的概括不准确 |
| ChatGPT 账号 | Codex 后端的 `/responses`，流式，OAuth Bearer 及账号/originator 头 | 本项目未开放账号提供商，不复制登录和刷新流程 |
| Grok 账号 | xAI `/responses`，OAuth Bearer | 本项目未开放账号提供商，不把 API-key 入口冒充账号入口 |

对应主文件为 `providers/openai/{ChatCompletionsAPI,ResponseAPI}.kt`、`providers/claude/{ClaudeProvider,ClaudeStreamDecoder}.kt`、`providers/google/{GoogleProvider,InteractionsAPI}.kt`、`providers/chatgpt/ChatGPTProvider.kt`、`providers/grok/GrokProvider.kt`。

## 本轮真正修改的 Messages 行为

- 前序 `1be8bb549` 实际增加了缓存/耗时和 `streamIssue` 诊断，没有移植 `message_stop` 宽松收束。不能把诊断记作协议修复。
- RikkaHub 的 Claude decoder 在 `message_stop` 事件或 `[DONE]` 上完成；缺 `stop_reason` 不会单独阻止它收束。代鱼此前要求开始标识、非空内容、所有块闭合及明确结束原因全部齐备。
- 本轮独立实现一个限定兼容分支：收到真实、完整帧的 `message_stop`，已有合法开始标识，所有块闭合，内容仅有 text/thinking/redacted_thinking 且至少一段非空白正文时，允许缺少 `stop_reason`，按 `end_turn` 收尾。思考签名和完整历史可重放校验仍执行。
- 不把 EOF、截断 SSE、未闭合块、空白回答、缺开始标识、`max_tokens` 或 `pause_turn` 当成功。存在本地或服务端工具时不推断结束原因；本地工具仍须显式 `tool_use` 和完整参数，原有调用确认/usage 提交保护保留。未添加自动续发或失败重发。
- 缓存诊断在推断前记录远端的真实 stop 条件，不伪造服务商发送了 `stop_reason`；失败诊断继续只输出封闭枚举、计数和布尔，不保留正文/密钥/原始载荷。

当前请求结构核对没有发现 Messages 路径/鉴权方式错配，结束事件校验存在明确兼容差异；本轮覆盖缺失 stop_reason 的安全文本场景，不声称所有线上协议错误都已定位或修复。

## 请求门和显示门各管什么

1. 请求门仍由阻塞、有序的 `ModelSession.next` 及 Runner 请求边界串行执行，不并发打开同一会话的新模型请求。
2. 每个成功请求结束后发布进程内 `ReplyAdmissionGate.Target`。它绑定会话、run、物理消息、展开后的正文/思考来源和单调 revision；工具结果结算和状态变化不假冒新的正文版本。
3. 只有新用户消息接入要等显示回执。运行中的追加消息继续停在可取消队列，直到上一回答版本完成解析、逐字显示、正文 ink 和实际列表最终绘制；主线程在该次 draw 返回后的 post 中回执。过期 revision、旧来源、旧编辑器/会话不能放行。
4. 普通工具调用后的续请求不等待逐字动画；开始下一个请求时作废上一请求未消费的显示回执。新用户在请求结束但动画仍播放期间提交，仍先排队；新一轮发送保持现有可取消准备状态，并显示“取消排队发送”。
5. 已后台、离开会话、页面隐藏、目标离屏或旧 Activity 销毁时不等不可见动画；完成/跳过当前显示收尾后继续。旧 Activity 的 detach 不能释放新 Activity 的回执；返回前台不重新武装已经放行的旧目标。
6. 等待不持有 Controller/Runner 控制锁。回执、停止和队列取消唤醒等待者；250ms 有界 park 额外观察其它准备所有者的取消，没有“超时就发请求”的旁路。进程恢复不持久化此显示回执，也不据此重放模型或工具请求。

7. 请求显示完成不等于整个工作流程结束：完成标记仅终结该版叙述/正文的解析与逐字展示，保留工作流程真实 running 状态及用户展开选择。流程展开时，回执另外等待当前精确叙述来源的解析、逐字、ink 与步骤准入；不通过强制收起卡片来释放显示门。真正进入终态后才按原规则自动收起，同一完成阶段不会因新内容尚未解析而重新展开，手动重开仍有效。
8. 输入框“排队消息”只在真实队列非空时出现，运行/暂停本身不显示空入口；与取消编辑一样位于左右等宽槽之间。取消最后一条后入口随队列消失，未确认回执项仍保留原取消限制。

## 暂停和继续

- `pause()` 非阻塞置暂停标志并递增 revision/epoch，使旧投递门失效。未开始的新工具等待；已开始的工具完成并持久化结果。
- 若当前传输不具备已配置的可保留恢复能力，暂停会中断本次传输并让边界重开；具备能力时只断开传输，保留协议检查点。不把任意 HTTP 请求当作可恢复游标。
- `resume()` 清标志、唤醒等待者，由原串行 worker 决定下一步，不直接在 UI 回调中发送新请求。浏览器自动恢复还校验 pause epoch，不能覆盖用户后来的一次暂停。
- 请求已结束、只剩逐字动画时，暂停/继续仅控制展示。此时提交新消息会解除展示暂停，等待该回答最终绘制后接入；运行时追加也沿用已有自动解除暂停规则。
- 用户明确长按结束当前展示时，保留已经绘制的前缀，不把未显示后缀补播。该精确回复仍须完成当前来源解析、可见前缀的排版/ink发布及最后一次原生列表绘制，之后才能放行新用户；普通暂停继续等待完整正文，不使用这一结束路径。
- 等待显示期间仍可取消排队消息；一旦进入原子准入/提交边界，不再授予取消权限。停止与取消不等于撤销已执行的工具。

## Gmail 夹具

正式 `46852382233/1` 的已知失败在 API26 的 `wait-for-broadcast-idle` 30 秒外层超时，不是再次观察到旧作业重启问题。本轮将两次广播排空阶段分别改为有界 180 秒，继续严格要求真实 idle 回执、二次停止、无注册/待执行/活动 Gmail 作业、精确 User 0 stopped=true、禁用及读回。没有额外重试 force-stop，没有忽略失败，也没有降低应用崩溃隔离断言。

总预算契约将两个新上限计入最坏耗时；原正式 9600 秒 instrumentation、255/265 分钟步骤/任务以及双 API 各十片矩阵保持不变。
