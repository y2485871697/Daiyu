# 模型品牌图标来源

十个 SVG 来自 `rikkahub/rikkahub@2b633370f3948eb57b9f907e4fe767b5ff6e4536` 的 `app/src/main/assets/icons/`。逐文件源路径和 SHA-256 见 [sources.json](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/rikkahub/model-icons/sources.json)。RikkaHub 的 AGPL-3.0 原文与代鱼随包的 `AGPL-3.0.txt` 相同。

RikkaHub 的 `AIIconMatcher.kt` 将图标归于 LobeHub Icons；SVG 保留 `lobe-icons` 渐变标识。LobeHub 的 [MIT 许可](LICENSE-LobeHub)来自 `lobehub/lobe-icons@8a1b2821bb768c484fe8da20c5e1838b6bf551a9`，Copyright (c) 2023 LobeHub。品牌商标归各权利人。

2026-10-21，代鱼将 SVG 的路径、填充、渐变和变换转成 Compose `ImageVector`，输出为 `ModelBrandVectors.kt`。OpenAI 与 Grok 图标随主题着色。运行 `generate.py --check` 可核对原件摘要和生成结果。
