# OpenMinis 来源与改动

上游：[OpenMinis/OpenMinis](https://github.com/OpenMinis/OpenMinis)，提交 `4ef29002e88db1e20e462ec2ff46916e8a7dcb45`。保留源文件版权与许可头；[GPL 原文](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/task19/upstream-licenses/openminis-4ef2900-LICENSE)随包提供。

[源码清单](https://github.com/y2485871697/Daiyu/blob/main/components/openminis-browser/source-manifest.json)记录 20 个原包名 Kotlin 文件和三份字符串资源。资源来自默认、简体与繁体 `strings.xml` 的对应节点。Android 构建选用[组件说明](https://github.com/y2485871697/Daiyu/blob/main/components/openminis-browser/README.md)列出的六个核心文件。

## 代鱼的 Android 适配

`browser/ported/` 的 Compose 页面和主题来自 OpenMinis 的本地适配快照 `3196270e361c82cc1f399218d914ec49de0d83cc`，保留 GPL-3.0-only 文件头和署名。代鱼调整了包名、资源与交互，将浏览器接入任务会话和手动会话；下载使用 Android DownloadManager。适配改动与固定上游快照分别记录；原始 UI 与资源摘要见 `tests/fixtures/browser_original_ui.json`。

2026-10-23，浏览器历史页改用 Compose 的 `LocalLocale` 读取地区设置，保留 `HH:mm` 显示格式。
