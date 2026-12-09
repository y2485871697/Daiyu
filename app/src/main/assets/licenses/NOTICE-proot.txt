# 随包 PRoot 运行时

| 组件 | 版本 | 许可 |
| --- | --- | --- |
| PRoot | 5.1.107.92 | GPL-2.0-or-later |
| talloc（静态链接） | 2.4.3 | LGPL-3.0-or-later |
| libandroid-shmem（静态链接） | 0.7 | BSD-3-Clause |

组合后的 PRoot 可执行文件按 GPL-3.0-or-later 分发。组件原始署名、许可和源码随附；代鱼的构建封装来自维护者本地版本 `2a7e7ab92b98da5a3711611017021441e7a8053c`。

- [制品清单](https://github.com/y2485871697/Daiyu/blob/main/THIRD_PARTY/proot/artifacts.json)记录 arm64-v8a、x86_64 的可执行文件与加载器，以及对应源码归档的路径、大小和 SHA-256。
- APK 的 `assets/native-sources/` 包含 `proot.tgz`、`talloc.tgz`、`shmem.tgz` 和 `daiyu-native-build.tgz`。构建归档提供版本清单、补丁和 `scripts/build-terminal-native.sh`，在单独的目录解包后可按其中说明构建。
- `assets/licenses/` 包含 `GPL-3.0.txt`、`proot-5.1.107.92.txt`、`talloc-2.4.3.txt`、`libandroid-shmem-0.7.txt` 及本告知。

预编译 PRoot 使用 NDK `29.0.14206865`，支持 Android API 34 及以上的 arm64-v8a 和 x86_64 进程。运行时使用应用安装目录内匹配的可执行文件和加载器，通过 `PROOT_LOADER` 指定加载器，通过 `PROOT_TMP_DIR` 指定应用私有临时目录。
