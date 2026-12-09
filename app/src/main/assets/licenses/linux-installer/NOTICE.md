# Linux 安装器来源

Required Notice: Copyright © 2026 蛮吉 (Mangi-11).

安装器、目录和下载适配由维护者编写，位于 `app/src/main/kotlin/app/daiyu/android/terminal/install/`。原始输入对应本地版本 `2a7e7ab92b98da5a3711611017021441e7a8053c`。随原始输入提供的 [PolyForm Noncommercial License 1.0.0 和 Required Notice](https://github.com/y2485871697/Daiyu/blob/main/docs/third-party/virtual-display-owner/LICENSE) 保留原文。

- **Apache Commons Compress 1.28.0**：`org.apache.commons:commons-compress:1.28.0`，Apache License 2.0。仓库保存此版本的 [LICENSE 与 NOTICE](https://github.com/y2485871697/Daiyu/tree/main/THIRD_PARTY/license-bundle/maven/commons-compress-1.28.0)。
- **XZ for Java 1.12**：`org.tukaani:xz:1.12`，来源见 [XZ for Java 项目](https://tukaani.org/xz/java.html)。许可证和告知以对应 Java 制品为准。
- **Rootfs**：Alpine 3.24.1 使用 Alpine 发行归档；Debian 13 使用 Termux `proot-distro` v4.29.0 的发行归档。应用按需下载，归档内各软件包使用各自的许可。随包的原生辅助程序见 [PRoot 说明](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/proot/NOTICE.md)。
