# 语音网络依赖

| 依赖 | 用途 | 许可 |
| --- | --- | --- |
| [OkHttp 4.12.0](https://github.com/square/okhttp/tree/parent-4.12.0) | HTTPS 请求 | Apache-2.0 |
| [Java-WebSocket 1.6.0](https://github.com/TooTallNate/Java-WebSocket/tree/v1.6.0) | 语音识别和双工语音连接，解码时限制入站帧大小 | MIT |
| [SLF4J NOP 2.0.13](https://github.com/qos-ch/slf4j/tree/v_2.0.13) | 关闭 WebSocket 库的日志输出 | MIT |

传输实现位于 `app/src/main/kotlin/app/daiyu/android/voice/network/`。授权文本见[语音网络许可证](P32-voice-network-LICENSES.md)。
