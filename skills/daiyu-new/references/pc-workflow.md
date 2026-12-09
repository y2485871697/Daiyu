# 电脑与云端检查

GitHub Actions 构建 APK 并运行模拟器回归。电脑可分担领域单测和 Lint；连接中断时，协调器保留已收回的报告，把缺项交给云端检查。

在仓库根目录运行：

```sh
uv run --locked --script scripts/cooperation/cooperate.py run --state <仓库外状态目录> --known-hosts <已核验的主机密钥文件>
python3 -B scripts/cooperation/cooperate.py cloud --state <仓库外状态目录>
python3 -B scripts/cooperation/cooperate.py offline --state <仓库外状态目录>
```

`run` 启动协作，`cloud` 补跑云端检查，`offline` 重新核对本地报告。凭据、状态和报告放在仓库外。报告按完整源码 SHA 和运行编号匹配；连接恢复后先读原状态，再决定是否重跑。
