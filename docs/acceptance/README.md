# 验收工具

应用构建和设备回归由 GitHub Actions 运行，入口见[开发指南](../开发指南.md)。本目录保存用例规格和性能阈值；`scripts/acceptance/` 下的工具读取配置和已有报告。

| 工具 | 用途 |
| --- | --- |
| `template.py`、`evidence.py` | 生成记录模板，核对记录结构和附件摘要 |
| `cloud_report.py`、`final_delivery.py` | 汇总云端回归报告，检查产物与构建记录是否匹配 |
| `recovery_suite.py` | 转换和核对恢复场景报告 |
| `performance.py` | 按性能策略比较真机测量结果 |

运行 `python3 scripts/acceptance/<脚本> --help` 查看参数。准备报告时，记录 APK 对应的完整提交 SHA、运行 ID 和实际测试结果。
