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
 | Android 模拟器 UI | API 36，1080×2400，420 dpi，字体倍率 1.0。通过隔离中转导入配对文件、进入合成会话、发送长回复、聚焦输入框 |

### 初次性能采样

设备为 `CodexRemoteV2_API36`，同一台 Windows 主机上的隔离中转和合成模型。用 `dumpsys gfxinfo ... reset` 在点击发送前复位，8 秒后读取 `framestats` 和 `meminfo`。以下是第一组 Debug 运行的单次进程汇总，包含发送和键盘过渡帧，无独立模型耗时分解。采集期间存在明显调度波动，需重新做等条件重复采样才可用于阶段 S3 判定。

| 采样 | 基线 | 改后 |
| --- | --- | --- |
| 首次 `am start -W` TotalTime，n=1 | 19,871 ms | NOT_RUN |
| 主进程帧耗时 p50 / p95 / p99，n=28 | 150 / 2,300 / 2,950 ms | NOT_RUN |
| 主进程卡顿帧 | 28/28 | NOT_RUN |
| 采样点 PSS | 137,774 KiB | NOT_RUN |

原始数据与截图存于本机 `CodexRemoteBuild/v3-baseline`，文件为 `home.png`、`stream-complete.png`、`ime.png`、`stream-gfxinfo.txt`、`stream-meminfo.txt`。本阶段未做发布签名、真机和性能发布门槛验收。

## S1 可靠性与安全

仍在 `codex/mobile-workspace-overhaul`。`RemoteLink`、`RemoteRepository`、`OutboundJournal` 和桌面控制器实现持久的待确认发送、同 ID 核对及安全重试。旧桥接仍可连接，无法查回执时手机保留待确认状态。加密、配对和权限规则沿用原有边界。

`ReplayWindow` 和 `WorkspaceConnection` 校验重放目标水位，重放不足时刷新目录和待处理请求，会话历史通过校验后才开放写操作。`DashboardHost` 和 `ComposerDraft` 保留导航和重启后的草稿作用域。审批详情显示目标和请求时间，通知快捷操作需要用户主动开启。导出逐项标记内容缺失。

| 命令或场景 | 实际结果 |
| --- | --- |
| `node --test desktop/*.test.mjs` | 73/73 通过，新增回执丢失、501 个事件的冻结水位和桌面账号切换拒收迟到读取 |
| `gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest :app:lintDebug --offline --no-daemon --no-watch-fs` | APK 构建成功，64/64 Android 单测通过 |
| API 36 UI 丢回执 | 通过文件导入隔离连接，普通文本发送后注入一次成功回执丢失。桥接记录 1 次成功 `turn/start`，超时后记录成功 `remote/operation/status`，手机显示合成回复 |
| API 36 UI 草稿恢复 | 输入后返回列表、重开会话、切后台、强制停止进程和重启。原草稿恢复 |

截图 `receipt-reconciled.png` 和 `draft-restored.png` 位于 `CodexRemoteBuild/v3-s1`。测试使用独立桌面 Codex home、预览桌面进程和本机测试中转。仍待验证完整弱网与双电脑矩阵、锁屏和并行审批、重启后的多附件、事件洪峰及跨版本回执。S1 发布门槛仍未满足。

### NEW-01 基线 lint 错误

针对 API 26 将 API 27 导航栏属性移至版本限定资源，并让目录选择器在 Compose 中用生命周期感知的 Flow 收集。构建和 lint 可用于后续阶段回归。

## S2 移动核心交互

`ChatComposer` 用一个主发送按钮，运行中的排队或插队可切换，停止放在工具区。新增共享草稿的全屏编辑，超限粘贴保留原文并提示，发送成功后沿用键盘偏好。离线和同步期间保留编辑，输入区展示状态和错误。对话、执行过程、文件变更分别保存状态，手动滚动退出跟底，正在排版时先显示纯文本。表格新增 TSV 复制，图片预览标明将发送的尺寸和大小。首次配对直接展示扫码和文件导入，手动配置按需打开。

| 命令或场景 | 实际结果 |
| --- | --- |
| `gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest :app:lintDebug --offline --no-daemon --no-watch-fs` | 成功，64/64 单测，lint 0 错误、23 警告、5 提示 |
| API 36，320dp，字体 1.5，AOSP 软键盘 | `dumpsys input_method` 确认键盘显示。发送与附件按钮的可点击边界各为 126×126px，输入区宽 502px。截图 `320dp-font150-ime.png` |
| 全屏编辑器 | 通过输入工具进入，原文字草稿可见，点击完成返回会话。截图 `expanded-editor.png` |

上述模拟器截图和边界坐标保存在 `CodexRemoteBuild/v3-s2`。S0 的 `ime.png` 只捕获到输入焦点，基线软键盘截图在性能重测时重采。大字体全矩阵、多种中文输入法、六附件与审批叠加、互动无障碍及重负载滚动需继续验证。

追加模拟器结果。360dp、393dp、411dp 均采集了输入法交界和触控实际坐标，发送和附件均为 126×126px。发送合成长回复后可阅读终止文本，从中段切换执行过程和文件变更再返回，显示回到最新按钮。录制样例在 `stream-complete.png` 和 `restored-reading-position.png`。飞行模式下可继续输入，自动化对禁用按钮的层级断言需要补充实际点击验证。

## S3 长对话性能

`Timeline` 共享没有变化的历史行分段，只更新受影响的不可变分段。大对话的分组和布局项派生移至后台，目录解析与审批计数拆分。Markdown 按条并行且限制上限，通用解析与长行内词法移至后台。缩略图以当前电脑和会话为生命周期，计入相应内存预算。网络接收批处理设帧数和体积上限，积压达到上限后重连并走重放。缓存等待成功写入后才清除 dirty，失败会保留更改和提示。秒表按显示粒度更新。

`gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest :app:lintDebug --offline --no-daemon --no-watch-fs` 成功。Android 66/66 单测通过，lint 0 错误、23 警告、5 提示。新增 5000 行不可变分段及推理条目按原位置变得可见的回归。32MiB 上限、弱网吞吐、低内存、20 次启动矩阵、Doze 和真机效能仍待测。性能采样另见本报告的前后对照。

### 同设备前后性能对照

在 API 36 模拟器使用同一个合成桌面、中转和以 24ms 间隔分块的 `preview-markdown`。每次流式采样新建独立会话，发出消息前复位 `gfxinfo`，点击 8 秒后读 `framestats` 和 `meminfo`，确认终止文本已显示。每个版本 3 次流式样本及 5 次 `am force-stop` 后的 `am start -W` 样本。流式帧百分位先按单轮计算，再取 3 轮中位数。两个 APK 都是 Debug，按基线、S3 顺序运行，未在真机或发布构建采样。

| 指标 | 基线 `cbfbbc3` | S3 `ac146f7` |
| --- | ---: | ---: |
| 冷启动 TotalTime p50 / p95 | 7,458 / 10,087 ms | 10,242 / 11,841 ms |
| 流式帧时 p50 / p95 / p99 | 225.08 / 870.12 / 1,091.90 ms | 306.84 / 707.11 / 796.47 ms |
| gfxinfo 卡顿帧 | 143 / 145 | 214 / 218 |
| 流式后 PSS 中位数 | 137,225 KiB | 138,057 KiB |
| 测试 APK | 20,897,268 bytes | 21,549,217 bytes |

此次流式 p95 下降约 18.7%，p50、冷启动和 PSS 上升。模拟器卡顿仍接近全部帧，样本间波动较大，S3 性能门槛未达到。没有把该次数据外推为真机结果。原始 `summary.json`、`frames-*.txt`、`startup-*.txt` 和 `memory-*.txt` 位于 `CodexRemoteBuild/v3-perf/before` 与 `after`。

另外采集了 12 秒 S3 流式 Perfetto，包含调度、CPU 频率和 Android 视图/图形轨迹。`after/stream.pftrace` 为 5,055,998 字节。原路径无法直接 `adb pull`，使用模拟器 shell 将同一文件复制到临时可读目录后取出。

## S4 目录、多电脑、后台与隐私

首页独立保存筛选和搜索位置，显示电脑名称及部分目录提示。搜索分开管理归档与未归档的分页和失败。Diff 增加路径过滤，活动可直接打开失败条目，项目文件在修订号变化时阻止跨版本拼页。桌面账号切换更新 epoch 并作废旧读写，手机清除旧目录和界面上下文。同一会话的并行发送由桥接保护。

备链路回切需二次探测，后台服务仅在开关开启后使用系统恢复，完成通知保存有上限的指纹。配对档案可区分空档案、损坏及密钥问题，并保护配对界面。过期的私有上传和分享副本在启动时检查。标准和 Fast 仍由模型设置和桌面能力协商。

`node --test desktop/*.test.mjs` 74/74 通过，含文件修订变化和并行发送。Android 同一构建、单测和 lint 命令通过。待完成真实手机、锁屏/OEM 后台、主备链路长期切换、实时上传压力和超大文件阅读矩阵。
