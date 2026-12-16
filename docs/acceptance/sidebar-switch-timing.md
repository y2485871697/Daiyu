# 侧边栏切换耗时取样

本页记录诊断方法，不代表已经取得真机数据或更改性能验收门槛。使用包含这些诊断的编译包，在真机上打开聊天侧边栏并点击会话；不要用内部 `select()` 或历史搜索跳转代替侧边栏点击。

```sh
adb logcat -T 1 -v brief -s DaiyuChatSwitch:I > sidebar-switch.log
```

按相同数据和设备条件分别取样：重启应用后的冷切换、固定 A↔B 的热切换、最近窗口含长 Markdown／多工具卡／多图片或视频的会话、目标会话正在生成。各组选同样的操作顺序和样本数（建议每组 30 次），侧栏保持打开，等目标页显示后再点下一项。快速连续点击另作一组检查取消及最后一次点击生效，不与正常切换耗时混算。若要测连续 100 次的内存增长，也单独跑，不把内部直调 `select()` 的内存场景当成侧栏计时。

日志中的 `ms` 是从点击起算的累计毫秒。同一段采集按 `mount` 和 `switch` 配对，跨进程重启的日志分开。取同一 `attempt` 的相邻阶段相减：

| 区间 | 测量内容 |
| --- | --- |
| `read → recent_read_begin → recent_read` | IO 调度等待；目标会话和最近窗口读取 |
| `timeline_begin → markdown_begin → tool_presentation_begin → tool_receipts_begin → model_selection_begin → snapshot_finalize_begin → recent_prepared` | 逐段对应时间线、Markdown、工具卡展示、工具回执、模型选择、快照收尾 |
| `thumbnails_begin → thumbnails_ready` | 发布前的最近窗口媒体缩略图准备。没有日志表示该段未记录，不补零 |
| `publish_begin → published → first_draw` | 主线程提交（含选择和草稿相关工作）；目标页布局、滚动落点及首绘 |
| `click → visible_projection_ready` | 目标页首次报告列表已提交、落点已就绪、当前布局项没有待完成的助手展示投影。它可能早于或晚于 `first_draw`，不等同于实际像素已显示或所有媒体已加载 |

每组分别汇报到 `first_draw`、`visible_projection_ready` 的 p50/p95、有效样本数和未观测数，以及各段耗时。不要将未观测的展示就绪当作零或用首绘代替。`revision_retry` 单独统计（`reason=pane` 或 `timeline`）；端到端耗时保留重试，但分段不拼接不同 `attempt`。分段日志最多记录前两次尝试；超出时仍可用首绘终点，但不能拼出完整分段。`cancelled`、`not_published`、`no_first_draw` 单列，不能从成功样本里剔除后不报。

只有实测表明某一段拖慢首屏时才试改：媒体段高就优先评估推迟缩略图；展示准备段高再评估延后可选投影。保留旧页到目标页可交接、最后一次点击生效、首屏工具状态不靠猜测这三项行为。

## 云端合成回放（不替代真机验收）

复用同一源码 SHA 的增量 Release 和配套测试包。用 `smoke-diagnostic.yml` 在同一 API **分两次**选择 `app.daiyu.android.SidebarSwitchReplayTest` 的 `testShortHistory`、`testDeferredHistory`，一次一个方法。两组末轮相同。短组只有 2 行；补载组共 50 行，倒数第二轮含 4 条合成工具结果，要求最近窗口 2 行、暂缓 48 行。这是对照两种窗口形状，不是只测某一种工具或还原某条聊天。

每次用隔离的 `RunControlFixture` 启动完整 Activity，等 A 恢复后，仅在计时前用页面的 `openSidebar` 打开侧栏。逐次在宿主窗口重新定位未选中的行，向该行派发真实的按下和抬起事件，不调用内部选中方法。B、A 各预热 1 次，然后 B、A 交替 30 次。使用系统时钟，不用 Compose 测试时钟推进动画；下一次输入在首绘、选择任务结束、选中行和实际绘制归属都确认以后。等待期不计入上次首绘。缺少端点或点错页时保留已发起样本并失败，不补点。

`visual-diagnostics/sidebar-switch/<方法>/visits.json` 仅含序号、匿名切换编号、时间和计数/标志。以 `accepted` 到 `recent`、`recent` 到 `list_draw` 对齐帧备份；`first_draw` 是页宿主确认，`owner_draw` 核实目标归属。`placed`、`ready` 是页面首次布局和就绪检查，不是 Markdown 展示就绪。`frames.tsv` 为同一单调时钟下的主窗口帧，按预期 VSYNC 对齐，不以回调抵达时间匹配；缺失帧、回调丢失和首帧标记单列。云端只比较同 API、相同输入及渲染设置，不能拿软件渲染帧率和真机作加速比。读取既有 `DaiyuChatSwitch` 时，注意工具准备与时间线、缩略图等可能并行，不能把重叠区间相加。

下载并核对单用例诊断工件的归属和摘要后，直接运行 `python3 scripts/acceptance/sidebar_switch_replay.py <诊断工件.zip>`。按方法各自输出 JSON：预热与正式样本分开，中位数取中间两项均值，p95 取上取整秩；`ms` 各栏各有有效/缺失数。`not_attempted` 不计为已失败的点击。`counts` 中重试、取消只统计可见日志，结合 `log_pairs` 看覆盖率。`frames` 以 `accepted` 至 `list_draw` 的预期 VSYNC 归组，首帧标记单列，丢回调数按整次采集报告。`complete` 只核对测试、32 次切换和有无常规帧样本，不保证所有日志段都可见，不是性能合格线。

## 同窗历史补载时序实验（单独的定向诊断）

`SidebarSwitchReplayTest#testDeferredDrawOrder` 仍用 2 + 48 行的合成会话。同一模拟器、Activity、两条会话和侧栏保持不变，每个区组内三种条件各点 B、A 一次，轮换起始条件。首个区组为预热，后 15 个区组每种条件各 30 次。仅在测试包包装已有后台读取函数，绝不阻塞主线程，不改变页面就绪判断或触发额外绘制。

- `NATURAL`：只记时，保留原有索引和历史读取顺序。
- `LATE_WINDOW`：索引自然读取，仅将扩展窗口读取留到目标页首绘确认后。
- `LATE_INDEX`：将索引读取留到目标页首绘确认后，后续扩展仍由原逻辑触发。

仅当本次列表已绘制、侧栏仍打开、目标页已确认并实际绘制时才放行。记录请求、实际开始与发布时刻；未能确认目标、超时、未按顺序读取或未补回全部 50 行均不能算成功。无论成败，均释放等待并还原后台读取函数。`requested_before_owner_draw` 表示有多少次受控读取确实在首绘前到达，而非原本就晚到。

同一汇总命令按 `arms` 分组，`paired_ms` 按同区组、同目标相减（负数表示前一组耗时较短）。分别报告列表首绘、首绘时顶部空隙大于 1 px 的次数和可见已结束回复投影未完成次数。`filled_draw` 仅指扩展发布后观察到列表绘制，活跃条目超过 2，顶部空隙至多 1 px，且没有待投影的已结束回复；不是实际像素全部上屏。选择任务完成后额外被动观察 300 ms，未观察到就报缺失。受控等待不计为读取耗时；不要混入自然基线，也不能据此承诺同等真机收益。

新回放也核对选择结束后是否已装入扩展行，分开记录首个露出条目是否来自索引、扩展后第一次观测到的列表几何与 `filled_draw`。`first_indexed` 不是“正文已经绘好”；列表几何未改变时已有观察器会去重。即便 `installed_expansion` 为 30，也不能把没有后续样本当作耗时为零或永远空白。旧工件没有这些字段时不补样本。

## 运行中回复与长帧

`SidebarSwitchReplayTest#testRunningSidebarSwitch` 用隔离的本地假会话一次性发出固定合成文字、保持运行，不请求真实服务。先恢复 A，再启动 B，侧栏内交替切换。2 次预热后，按首绘核实的运行中 B 和已结束 A 分开报告（各 15 次）。状态、文字量和方向不同，不能按两者的差值归因。它没有模拟持续到包、复杂工具链或真机的内存压力。

同一汇总脚本输出 `by_target`、`peaks_ms`。以受理到列表首绘之间的预定垂直同步时间匹配常规帧，按次分别取总时长、未知延迟、动画、测量布局、绘制及 GPU 的最大值，再计算分位数。各项峰值可能不在同一帧，不能相加；缺帧或不支持的指标列为缺失。`ge50ms` 是时长统计，不是真机超期或丢帧率。
