# 离线语音源码

离线识别使用 sherpa-ncnn v2.1.15。Android 绑定、原生库、模型和许可见 [sherpa-ncnn 说明](../THIRD_PARTY/sherpa-ncnn/NOTICE.md)。

构建任务 `:app:prepareOfflineSpeechRuntime` 校验原生归档的 SHA-256，并提取所需的 JNI 库。已有归档可通过 `DAIYU_SPEECH_RUNTIME_ARCHIVE` 指定。模型由应用单独下载。
