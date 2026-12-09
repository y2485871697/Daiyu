# RikkaHub 来源与改动

上游：[rikkahub/rikkahub](https://github.com/rikkahub/rikkahub)。版权归原项目及贡献者，许可见 [AGPL-3.0 原文](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/rikkahub/LICENSE)。修改者：代鱼项目；[对应源码](https://github.com/y2485871697/Daiyu)按构建记录中的提交查阅。品牌图标的来源和许可见[图标说明](model-icons/NOTICE.md)。

## 2026-10-14 · Responses 地址

上游提交 `c94237eaa36c84816ab7e2e6dee9ce82477d4725`。代鱼根据 `ProviderSetting.kt` 和 `ResponseAPI.kt` 改编基础地址、`responsesPath` 与请求地址拼接，并在 `ResponsesEndpoint.kt` 和模型设置中校验 HTTPS、域名和路径。根域名与 `/v1` 使用默认 Responses 路径，完整自定义路径原样使用。

## 2026-10-26 · 文本协议与思考参数

上游提交 `ad2c4430d50ba52392b2941367f98ef59614cb73`。改动位于 `RikkaHubReasoning.kt`、`ReasoningRequestPolicy` 及各协议的请求和流解析器：

- OpenAI Chat Completions：按供应商映射思考参数，适配 SiliconFlow、Mistral 及 OpenRouter。`ChatCompletionsStreamDecoder.kt` 提供思考增量和 `reasoning_details` 的处理参考。
- Anthropic Messages：适配 `ClaudeProvider.kt` 的 adaptive thinking 和 `output_config`。代鱼的 MINIMAL 档仍使用 1,024 的手动预算；收到 `pause_turn` 时按中断处理。
- Google：参考 `GoogleProvider.kt`、`Reasoning.kt` 和 `ModelDsl.kt`，为 Gemini 3/4 匹配 `thinkingLevel` 或 `thinkingBudget`。此处使用 Gemini 原生文本协议，Interactions 和 Vertex 是独立接口。
- OpenAI Responses：参考 `ResponseAPI.kt` 和 `ResponseApiStreamDecoder.kt`，适配 Ark 能力字段、可缺省索引及 `done` 文本。

## 2026-12-02 · 原生搜索与 Messages 缓存

参考提交 `17739023ec1b0785cce58256d09ac0ede3301da8`。代鱼在 `ModelNativeSearchSupport`、`NativeSearchPolicy` 和 `DaiyuPromptCaching` 中实现以下行为：

- `supportsBuiltInSearch` 和 `SearchPicker.kt` 的入口按协议判断：Responses 使用 `web_search`，Google 使用 `googleSearch`，Claude 使用 `web_search_20250305`。搜索由服务商执行。
- Messages 缓存沿用自选时长，按规则在最后工具、system、倒数第二条非tool_result 用户消息等位置设置断点，并处理断点数和 TTL 顺序。
