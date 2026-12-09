# 离线识别：sherpa-ncnn

Kotlin JNI 绑定来自 [sherpa-ncnn v2.1.15](https://github.com/k2-fsa/sherpa-ncnn/tree/v2.1.15) 的 `android/SherpaNcnn/app/src/main/java/com/k2fsa/sherpa/ncnn/SherpaNcnn.kt`。代鱼保留 JNI 接口，适配句柄管理、录音和草稿编辑。实现位于 `app.daiyu.android.voice.offline`。

| 组件 | 版本或提交 | 随附许可 |
| --- | --- | --- |
| sherpa-ncnn | `c794e1439fce79932e989220aa1c2848ecbdcdcf` | Apache-2.0，[LICENSE](LICENSE) |
| ncnn | `c4193aadbbb56582aa87b1850dd3d98fb8fd936d` | BSD-3-Clause，[LICENSE-ncnn](LICENSE-ncnn) |
| kaldi-native-fbank | `v1.21.5` | Apache-2.0，[LICENSE-kaldi-native-fbank](LICENSE-kaldi-native-fbank) |
| KISS FFT | `febd4caeed32e33ad8b2e0bb5ea77542c40f18ec` | BSD-3-Clause，[COPYING](KISSFFT-COPYING) 与 [LICENSE](KISSFFT-LICENSE) |

[Android 发行归档](https://github.com/k2-fsa/sherpa-ncnn/releases/download/v2.1.15/sherpa-ncnn-v2.1.15-android.tar.bz2)的 SHA-256 为 `7fbdb6f8bb1f8ec092467ed61d9ec85c01f060d125ccf632ef9d7ec5816d4a65`。`scripts/prepare-speech-runtime.py` 校验归档，并为 arm64-v8a、armeabi-v7a、x86_64、x86 提取 `libncnn.so` 和 `libsherpa-ncnn-jni.so`。

## 中英文识别模型

[Streaming Zipformer 模型卡](https://huggingface.co/csukuangfj/sherpa-ncnn-streaming-zipformer-bilingual-zh-en-2023-02-13/blob/05945efc40afe4b572542f01104ca5c413a9f6e1/README.md)标注 Apache-2.0，固定版本 `05945efc40afe4b572542f01104ca5c413a9f6e1`。模型卡 SHA-256 为 `d4be344e4c6481e17ea43302ba0bdb999eea93cd0dd4356be83ddcbcdf1cc3ca`，许可证标注见提交 `9d685d73e5066a5410204f1947684449cc2e3270`。应用按需下载权重，`SpeechModelManifest.kt` 记录七个文件的大小和摘要。识别在设备上完成，最终文本填入草稿。
