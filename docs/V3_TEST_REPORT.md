# V3 实施和测试报告

## S0 基线

开发工作区 `codex/mobile-workspace-overhaul` 快进到 `cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2`，与规范一致。基准源码和模拟器安装包的 Android 版本均为 1.3.2，versionCode 12，测试包名 `local.codex.remote.debug`。跟踪清单有 59 个审查任务，按 S1 到 S5 排序。

| 检查 | 基线结果 |
| --- | --- |
| `node --test desktop/*.test.mjs` | 70/70 通过 |
| `python -m unittest discover -s tests -p 'test_*.py'` | 2/2 通过 |
| `go test -race -count=1 ./...`（relay） | 通过 |
| `gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` | APK 构建成功，58/58 单测通过 |
| `gradlew.bat -p android :app:lintDebug` | 2 个错误，21 个警告，4 个提示。错误为 API 26 基础导航栏主题引用 API 27 属性，以及 `WorkspaceFolderSheet` 在组合内直接读取 `StateFlow.value` |
| Android 模拟器 UI | API 36，1080×2400，420 dpi，字体倍率 1.0。通过指定的隔离测试中转导入配对文件、进入已有合成会话、发送长回复用例、弹出输入法 |

### 初次性能采样

设备为 `CodexRemoteV2_API36`，同一台 Windows 主机上的隔离中转和合成模型。用 `dumpsys gfxinfo ... reset` 在点击发送前复位，8 秒后读取 `framestats` 和 `meminfo`。以下是第一组 Debug 运行的单次进程汇总，包含发送和键盘过渡帧，无独立模型耗时分解。采集期间存在明显调度波动，需重新做等条件重复采样才可用于阶段 S3 判定。

| 采样 | 基线 | 改后 |
| --- | --- | --- |
| 首次 `am start -W` TotalTime，n=1 | 19,871 ms | NOT_RUN |
| 主进程帧耗时 p50 / p95 / p99，n=28 | 150 / 2,300 / 2,950 ms | NOT_RUN |
| 主进程卡顿帧 | 28/28 | NOT_RUN |
| 采样点 PSS | 137,774 KiB | NOT_RUN |

原始数据与截图存于本机 `CodexRemoteBuild/v3-baseline`，文件为 `home.png`、`stream-complete.png`、`ime.png`、`stream-gfxinfo.txt`、`stream-meminfo.txt`。本阶段未做发布签名、真机和性能发布门槛验收。
