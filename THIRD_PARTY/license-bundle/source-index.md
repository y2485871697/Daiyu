# 随包许可与源码索引

[代鱼源码](https://github.com/y2485871697/Daiyu)以 AGPL-3.0 发布。APK 的对应源码提交见构建记录；以下许可路径相对于 APK 的 `assets/licenses/`。

| 组件 | 固定来源与实现 | 随包许可与告知 |
| --- | --- | --- |
| 代鱼 | `app/`、`core-domain/` | `AGPL-3.0.txt` |
| DeepSeek Harness 的用量估算与压缩 | `deepseek-ai/deepseek-harness@ca33fd6843b205e279c7ccb6cb73a472c78f5760`；[改动说明](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/deepseek-harness/NOTICE.md) | `deepseek-harness/LICENSE`、`deepseek-harness/NOTICE.md` |
| RikkaHub 文本协议 | `c94237eaa36c84816ab7e2e6dee9ce82477d4725`、`ad2c4430d50ba52392b2941367f98ef59614cb73`、`17739023ec1b0785cce58256d09ac0ede3301da8`；[改动说明](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/rikkahub/NOTICE.md) | `AGPL-3.0.txt`、`rikkahub/NOTICE.md` |
| 十个模型品牌图标 | `rikkahub/rikkahub@2b633370f3948eb57b9f907e4fe767b5ff6e4536` 的 SVG 转为 Compose 向量；[图标来源](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/rikkahub/model-icons/NOTICE.md) | `AGPL-3.0.txt`、`rikkahub/model-icons/NOTICE.md`、`rikkahub/model-icons/LICENSE-LobeHub` |
| OpenMinis 浏览器 | `OpenMinis/OpenMinis@4ef29002e88db1e20e462ec2ff46916e8a7dcb45`；[构建选用的文件](https://github.com/y2485871697/Daiyu/blob/main/components/openminis-browser/README.md)及 [Android 改动](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/task19/OpenMinis-NOTICE.md) | `GPL-3.0.txt`、`openminis/NOTICE.md` |
| VirtualDisplay owner、Anchor | 维护者原创；[源码位置与授权](https://github.com/y2485871697/Daiyu/blob/main/docs/third-party/virtual-display-owner/NOTICE.md) | `virtual-display-owner/LICENSE`、`virtual-display-owner/NOTICE.md` |
| Linux 安装器 | 维护者原创；[安装器与 rootfs 来源](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/linux-installer/NOTICE.md) | `linux-installer/NOTICE.md`，原始随附许可见 `virtual-display-owner/LICENSE` |
| PRoot、talloc、libandroid-shmem | PRoot `5.1.107.92`、talloc `2.4.3`、shmem `0.7`；[运行时说明](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/proot/NOTICE.md)与[源码归档摘要](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/proot/artifacts.json) | `NOTICE-proot.txt`、`GPL-3.0.txt`、`proot-5.1.107.92.txt`、`talloc-2.4.3.txt`、`libandroid-shmem-0.7.txt` |
| 离线语音与识别模型 | sherpa-ncnn `v2.1.15`；[引擎、原生依赖与模型版本](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/sherpa-ncnn/NOTICE.md)。模型权重由应用按需下载 | `sherpa-ncnn/` 内的许可证、告知和模型卡 |
| 搜索结果 HTML 解析 | [org.jsoup:jsoup:1.24.1](https://github.com/jhy/jsoup/tree/jsoup-1.24.1)，原始 JAR 内 `META-INF/jsoup/LICENSE` | `maven/jsoup-1.24.1/LICENSE` |
| Android NIO 兼容库 | [com.android.tools:desugar_jdk_libs_nio:2.1.5](https://github.com/google/desugar_jdk_libs)，按该版本 POM 指向的 [LICENSE](https://github.com/google/desugar_jdk_libs/blob/master/LICENSE) 收录 | `maven/desugar_jdk_libs_nio-2.1.5/LICENSE` |
| 语音网络 | OkHttp `4.12.0`（HTTPS）、Java-WebSocket `1.6.0`（WSS）、SLF4J NOP `2.0.13`（关闭日志输出）；[依赖说明](https://github.com/y2485871697/Daiyu/blob/main/docs/P32-voice-network.md) | `P32-voice-network-LICENSES.md`，含 Okio 归属和完整许可 |
| 鲸鱼桌宠的六张图片 | 随附告知列出 `AcidGr/dsh-web-whale-maid`（MIT）。`bundle.sha256.json` 记录本地图片摘要；原始导入提交尚未确定 | `whale-maid/LICENSE`、`whale-maid/NOTICE` |
| 赞助二维码与社区图标 | [二维码来源](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/sponsor-assets/sources.json)；Telegram、QQ、GitHub 图标来自 Simple Icons `11.0.0`（CC0-1.0），[逐文件来源](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/community-icons/sources.json) | `sponsor-assets/sources.json`、`community-icons/LICENSE.md`、`community-icons/sources.json`；商标归各权利人 |
| 视频进度条 | `NextPlayerCloud/NeoPlayer@4151a45f862550a91b7a8efe35a6b19841242d48` 的 `Seekbar.kt` 波形绘制；[改动说明](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/neoplayer/NOTICE.md) | `neoplayer/LICENSE`、`neoplayer/NOTICE.md` |

Required Notice: Copyright © 2026 蛮吉 (Mangi-11).

## Gradle 依赖

声明版本见 [app/build.gradle.kts](https://github.com/y2485871697/Daiyu/blob/main/app/build.gradle.kts)。实际选用的变体和传递依赖以对应构建的 `releaseRuntimeClasspath` 或 `debugRuntimeClasspath` 为准。更新依赖时，同步对应制品的许可证和通知。

| 依赖 | 声明版本与来源 |
| --- | --- |
| BetterText Markdown | [`v0.1.6`](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/bettertext/SOURCE.md) |
| Apache Commons Compress | `1.28.0`，Apache Commons；[Maven 制品和原始告知摘要](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/license-bundle/maven/origins.json) |
| XZ for Java | `1.12`，[XZ for Java](https://tukaani.org/xz/java.html) |
| Shizuku API 与 Provider | `13.1.5`，[RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) |
| Miuix UI、Navigation、Blur、Preference | `0.9.4-rc01`，[Miuix](https://github.com/compose-miuix-ui/miuix) |
| AndroidX | `concurrent-futures:1.2.0`、`material3:1.4.0`、`material-icons-extended:1.7.8`、`lifecycle-runtime-compose:2.11.0`、`navigationevent-compose:1.1.2`、`activity-compose:1.13.0`；[AndroidX 源码](https://android.googlesource.com/platform/frameworks/support/) |
| Kotlin coroutines core 与 Android | `1.11.0`，[kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |

`assets/licenses/maven/` 收录 Commons Compress `1.28.0`、Commons Codec `1.19.0`、Commons IO `2.20.0`、Commons Lang `3.18.0` 的原始 `LICENSE.txt` 和 `NOTICE.txt`。四个 JAR 及原始条目的摘要见 [origins.json](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/license-bundle/maven/origins.json)。

## 核对文件

```sh
python3 scripts/verify_license_bundle.py
python3 scripts/verify_license_bundle.py --apk /path/to/daiyu.apk
```

第一条核对源码原件、随包副本和 `bundle.sha256.json`；第二条同时核对指定 APK 中的路径、大小和摘要。修改仓库内的告知后，运行 `python3 scripts/verify_license_bundle.py --stage` 同步副本和摘要，再审阅差异。
