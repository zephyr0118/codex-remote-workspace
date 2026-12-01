# V3 实施和测试报告

阶段提交为 S0 `c416d92`、S1 `d9eb492`、S2 `f6e9a2a`、S3 `ac146f7`、S4 `6d92ded`、S5 `d323827`。后续复核和修正仍留在同一开发分支。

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

上述模拟器截图和边界坐标保存在 `CodexRemoteBuild/v3-s2`。S0 的 `ime.png` 只捕获到输入焦点，S2 软键盘截图用系统状态额外确认了键盘实际显示。大字体全矩阵、多种中文输入法、六附件与审批叠加、互动无障碍及重负载滚动需继续验证。

追加模拟器结果。360dp、393dp、411dp 均采集了输入法交界和触控实际坐标，发送和附件均为 126×126px。发送合成长回复后可阅读终止文本，从中段切换执行过程和文件变更再返回，显示回到最新按钮。录制样例在 `stream-complete.png` 和 `restored-reading-position.png`。飞行模式下可继续输入，自动化对禁用按钮的层级断言需要补充实际点击验证。

最终调试包复核「引用回复」。通过真实点击打开回复下方的引用操作，原会话输入区出现引用并获得焦点，键盘事件写入测试后续问题。引用可移除，未发出该草稿。截图为 `v3-delivery/quote-inline-input.png`。普通续问可直接在原会话输入区发送。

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

另用 `scripts/TimelineReplayBenchmark.java` 在同一 Windows JVM 中采样时间线归并。每轮含 5,000 条稳定历史和 1,000 次增量后发布快照。4 轮预热并计时 9 轮后，中位数由 45.68ms 降至 17.79ms，减少 61.1%。该测量仅覆盖 JVM 时间线计算。原始样本为 `v3-perf/timeline-before.txt` 和 `v3-perf/timeline-after.txt`。

## S4 目录、多电脑、后台与隐私

首页独立保存筛选和搜索位置，显示电脑名称及部分目录提示。搜索分开管理归档与未归档的分页和失败。Diff 增加路径过滤，活动可直接打开失败条目，项目文件在修订号变化时阻止跨版本拼页。桌面账号切换更新 epoch 并作废旧读写，手机清除旧目录和界面上下文。同一会话的并行发送由桥接保护。

备链路回切需二次探测，后台服务仅在开关开启后使用系统恢复，完成通知保存有上限的指纹。配对档案可区分空档案、损坏及密钥问题，并保护配对界面。过期的私有上传和分享副本在启动时检查。标准和 Fast 仍由模型设置和桌面能力协商。

`node --test desktop/*.test.mjs` 74/74 通过，含文件修订变化和并行发送。Android 同一构建、单测和 lint 命令通过。待完成真实手机、锁屏/OEM 后台、主备链路长期切换、实时上传压力和超大文件阅读矩阵。

S4 模拟器在两个隔离桌面档案之间切换，两个原会话同名。电脑 B 未出现电脑 A 的回执消息或草稿，切回 A 后文字草稿仍在。飞行模式下提示离线、草稿仍可见，点击发送后草稿保留，恢复网络后回到原会话。另实测全局搜索、文件树、读取 `src/Demo.kt` 和 Git 未暂存变更。截图见 `CodexRemoteBuild/v3-s4`。

连续两轮在同一合成会话从手机将速度设为标准，再选择 GPT-6.2-Sol 的 Fast。两轮收到隔离 App Server 实际返回的对应模式结果。截图为 `v3-delivery/standard-speed.png` 和 `v3-delivery/fast-speed.png`。

840dp 宽窗口、字体倍率 2.0 的初次截图发现首页状态文字被固定高度裁切。`c6391a5` 让顶栏按文字决定高度，状态文案优先显示。最终包以 1260×1050px、密度 240dpi 复拍。左侧标题以及「正在同步」「局域网」的状态词完整可读，长补充信息可省略。在左侧点开合成会话，右侧可见完整的会话名称、三标签、长回复末尾、附件和输入栏。折叠屏、横竖屏切换与 TalkBack 仍待测。

## S5 构建与验收包

`scripts/verify-v3.ps1 -Offline` 在 Windows 本地跑通。Android 70/70 单测，Node 75/75，Python 2/2，Go 回归通过，lint 0 错误、24 警告、5 提示。已有 GitHub Actions 工作流，远端工作流未触发。共享 JSON 回放合约在 Android 和桌面均通过。

使用 SDK 37、Java 20.0.1、Gradle 9.4.1、Node 25.7.0、Go 1.26.0、Python 3.13.5。构建了 Debug、Instrumentation 和 unsigned Release。Debug APK 的 v2 调试签名、版本 1.3.2（12）、应用 ID `local.codex.remote.debug` 已校验。测试 Debug APK 用 `adb install -r` 覆盖了原测试包。

API 36 的 AndroidJUnitRunner 实际运行 2/2 通过，宽屏顶栏修正后的最终 APK 同样通过 2/2。覆盖启动进入工作台，以及在合成会话用触控和键盘写入草稿、切换三标签、返回会话列表后重新进入。前两次驱动分别在 Compose 可编辑节点查找和直接 SetText 阶段失败，尝试日志均保留，最终使用实际输入事件的结果为 `instrumented-ui-final.log`。

交付 Debug APK 的源码提交为 `c6391a5`，SHA-256 为 `2b4ae9c3e0df01e9fbbd92b3d010fe0a4edf88cc5b02a4b6a2d53590b31b9fc7`。详细输出保存在 `CodexRemoteBuild/v3-delivery` 的 `verify-v3.log`、`final-android.log`、`apk-badging.txt`、`apk-sha256.txt` 和 `apk-signature.txt`。最终 Go 常规回归通过，复跑 race 时基线阶段使用的临时 Windows C 编译器路径已不存在。S0 的 race 通过结果单独保留。

S3 补充实现限制了超大代码的高亮成本，5001 行和 20,000 字符单行保留全文。附件上传显示桌面已确认字节的平均速度。吞吐压测和冷启动回归仍保留在清单。

在 API 36 模拟器通过系统文件选择器选取 32 MiB 合成文档，点击发送到隔离桌面落盘用时 74.26 秒，双方 33,554,432 字节，SHA-256 均为 `957498f32689222dccddf4f2d35f77dc2b67a0d53881293271a5f9c1e564eb9c`。桌面通过真正的本地 App Server 执行合成任务后，手机显示完成回复。本次为本机中转单样本，公网、混合多附件及断线续传组合未测。截图与 JSON 位于 `v3-delivery`。

### T01–T24 验收范围

| 用例 | 结果 | 实际证据与剩余范围 |
| --- | --- | --- |
| T01 | 部分通过 | 模拟器安装、导入合成档案、进入已有会话。扫码未执行 |
| T02 | 部分通过 | Node 公网 TLS 地址规则及密钥完整性。证书、二维码和路由错误 UI 矩阵未执行 |
| T03 | 通过 | 真实模拟器发送，注入一次成功回执丢失，仅一轮执行，重新查询回执成功 |
| T04 | NOT_RUN | 插队、排队、停止、归档四类断线矩阵 |
| T05 | 部分通过 | 发送流式长回复，手动阅读与三标签切换。千次增量和加载旧历史叠加待测 |
| T06 | 部分通过 | AOSP 软键盘及全屏草稿。中文输入法、语音、emoji 与超限粘贴矩阵待测 |
| T07 | 部分通过 | 加密草稿附件引用有单测。多附件切会话、旋转、后台和进程恢复矩阵未执行 |
| T08 | 部分通过 | 32 MiB 模拟器分块上传与文件哈希一致，现有缺回执和边界回归通过。多附件与切网联动待确认 |
| T09 | NOT_RUN | 锁屏通知、过期和审批并发矩阵 |
| T10 | 部分通过 | 两个并发开始只到桌面一次的 Node 回归。两手机同时审批与调队列待测 |
| T11 | 部分通过 | 同名会话双档案真 UI 与桌面迟到读取回归。快速切换压力未做 |
| T12 | 部分通过 | 501 条回放窗口及局部缺口单测。重启、事件溢出长时压测待做 |
| T13 | 部分通过 | 模拟器实际搜索和独立游标/失败重试单测。双侧故障注入待做 |
| T14 | 部分通过 | 模拟器长 Markdown/代码/表格显示。大表、末行、Diff、图片完整矩阵待做 |
| T15 | 部分通过 | 实际文件树和 Git，Node 授权路径/修订号。257 KiB 文件仍有显式限制 |
| T16 | 通过文字用例 | 返回与进程重启保留，飞行模式和恢复后仍可读写草稿，离线点击不清除 |
| T17 | NOT_RUN | 锁屏、后台回收、通知拒绝及补偿 |
| T18 | NOT_RUN | 低磁盘、损坏密文及 Keystore 实际故障注入 |
| T19 | 部分通过 | 导出缺失标注和过期私有文件清理单测。Android 分享与超长历史待做 |
| T20 | 部分通过 | 320/360/393/411dp 的软键盘及实际点击边界，840dp 的两倍字体首页和双栏会话已截图。完整旋转、分屏、深色及 TalkBack 矩阵待做 |
| T21 | NOT_RUN | 一小时压力、100 次切换、100 张图、低内存 |
| T22 | 部分通过 | 同签名 Debug 覆盖成功，配对与草稿来自旧测试包。正式签名与新旧桥接双向矩阵待做 |
| T23 | 部分通过 | 认证、路径授权、关闭过大/压缩数据等现有自动回归。完整设备安全矩阵待做 |
| T24 | NOT_RUN | 生产公网与正式桌面 Codex 会话未纳入本次隔离验证 |

### 截图和实测日志索引

根目录为本机 `%LOCALAPPDATA%/CodexRemoteBuild`。对话、文件、配对与上传均使用测试数据。

| 场景 | 文件 |
| --- | --- |
| 基线工作台及长回复 | `v3-baseline/home.png`、`v3-baseline/stream-complete.png` |
| 发送回执对账及进程重启后的草稿 | `v3-s1/receipt-reconciled.png`、`v3-s1/draft-restored.png` |
| 320dp 软键盘、全屏编辑、三标签阅读位置 | `v3-s2/320dp-font150-ime.png`、`v3-s2/expanded-editor.png`、`v3-s2/restored-reading-position.png` |
| 双电脑草稿隔离及断网恢复 | `v3-s4/peer-b-chat.png`、`v3-s4/peer-a-retained-draft.png`、`v3-s4/offline-draft.png`、`v3-s4/reconnected-draft.png` |
| 全局搜索、文件和 Git | `v3-s4/global-search.png`、`v3-s4/source-preview.png`、`v3-s4/git-status.png` |
| 两轮速度设置 | `v3-delivery/standard-speed.png`、`v3-delivery/fast-speed.png` |
| 32 MiB 上传及完整性 | `v3-delivery/attachment-32m-prepared.png`、`v3-delivery/attachment-32m-sent.png`、`v3-delivery/attachment-32m.json` |
| 最终 APK 普通屏、UI 自动化 | `v3-delivery/chat-light.png`、`v3-delivery/instrumented-ui-final.log` |
| 840dp 首页顶栏修正、连接完成和会话双栏 | `v3-delivery/840dp-before-header-fix.png`、`v3-delivery/840dp-font200-home.png`、`v3-delivery/840dp-font200-home-connected.png`、`v3-delivery/840dp-font200-dual-pane.png` |
| 在原会话引用回复并输入 | `v3-delivery/quote-inline-input.png` |

### 最终交付包复测

基线 `cbfbbc3` 与交付包 `c6391a5` 由同一个 API 36 模拟器、同一合成桌面档案和调试签名运行。两版各取得 20 个有效冷启动样本。每次先用 `am force-stop` 结束应用，再用 `am start -W` 取首个窗口绘制的 `TotalTime`，百分位按最近秩计算。交付包第 11 次尝试由 Android 返回 `Status: timeout` 和 `LaunchState: UNKNOWN`，没有有效耗时。该日志保留并单列，补采后共 21 次尝试、20 个有效样本。

| 指标 | 基线 `cbfbbc3` | 交付包 `c6391a5` |
| --- | ---: | ---: |
| 冷启动 TotalTime p50 | 14,004 ms | 13,727 ms |
| 冷启动 TotalTime p95 | 14,998 ms | 14,846 ms |
| 冷启动 TotalTime p99 | 16,472 ms | 15,152 ms |
| Android 启动超时 | 0 / 20 | 1 / 21 |
| 流式帧时 p50 / p95 / p99 | 580.45 / 1,633.09 / 1,661.00 ms | 335.61 / 1,623.20 / 1,737.41 ms |
| gfxinfo 卡顿帧 | 124 / 127 | 120 / 120 |
| 流式后 PSS 中位数 | 136,466 KiB | 137,523 KiB |
| Debug APK 大小 | 20,897,268 bytes | 21,555,579 bytes |

旧版最近会话不再列出原 USB 测试条目，第一轮流式采样未取得结果。复测从两版可打开的合成 `preview-speed` 会话进入新会话，发送相同的 `preview-markdown` 工作负载，每版 3 轮。点击发送前复位 `gfxinfo`，8 秒后读取帧和内存，随后检查渲染的回复末尾。帧百分位取每轮计算结果的中位数，卡顿分子和分母为三轮 `gfxinfo` 汇总。

最终复测中，流式帧 p50 降约 42%，p95 基本持平，p99 上升约 5%，卡顿比例仍很高。两版首绘 p95 均接近 15 秒，交付包还有一次超时。复测缺少中档真机、发布构建、首屏可交互时点与受控宿主机负载条件，冷启动和流式帧率门槛仍未通过。包体增加 658,311 字节，约 3.2%。

原始启动文件在 `v3-perf/delivery-baseline`、`v3-perf/delivery-candidate` 和 `v3-perf/delivery-candidate-retry`。逐轮帧和内存文件在 `v3-perf/delivery-baseline-stream` 和 `v3-perf/delivery-candidate-retry`。汇总为 `v3-perf/delivery-comparison.json`。

另采集一轮交付包的 26 秒冷启动 Perfetto 轨迹 `v3-perf/delivery-cold-start.pftrace`（1,132,544 字节），用于后续定位。该轮的 Android 启动等待超时，详见 `delivery-cold-trace-startup.txt`，未计入上表。Android 拒绝清理该次采集在系统轨迹目录中的副本，主机侧原始轨迹保留。


## 3.2.17 长会话流式对比

使用同一台 1440 × 3168、510 dpi 的 API 36 模拟器和隔离的官方 Codex App Server。历史列表基准预载 5,000 条历史，70 次追加中交替调用旧版完整生成与新版复用，每次断言两套输出完全相同。去掉各 10 次预热后，列表计算 p50 从 39.19 ms 降至 0.84 ms，p95 从 43.78 ms 降至 1.11 ms。

端到端压测从新会话发出 `preview-format-stream-budget`。以 120 ms 间隔发送 5,000 个分片、62,780 字符。会话收到结束标记后，重新打开并通过「复制全文」校验 SHA-256。复制内容与合成模型输出一致。

| 十分钟 Debug 对照 | 3.2.16 | 3.2.17 |
| --- | ---: | ---: |
| `gfxinfo` 卡顿帧 | 4,118 / 7,129（57.76%） | 4,390 / 7,657（57.33%） |
| 界面线程从处理输入到提交渲染任务 p95 | 18.31 ms | 14.17 ms |
| 分钟采样帧从预期 VSync 到完成 p95 | 304.49 ms | 290.67 ms |
| 第十分钟 App PSS | 152.71 MiB | 147.55 MiB |
| 末段 270 秒 Perfetto 后台 GC | 132 次 | 102 次 |

帧阶段百分位基于每分钟记录中的有效帧去重样本，基线 1,190 帧和候选 1,187 帧。基线阶段同时发生了本地候选编译，两组端到端各跑一轮。模拟器卡顿率仍高于目标。20–60 分片/秒、每秒持续编辑草稿、并行工具事件与一小时混合压力属于后续独立验收。

启动本地独立测试桥接并导入生成的测试配对文件。在新会话发送上述验收用语，发送前用 `adb shell dumpsys gfxinfo local.codex.remote.debug reset` 清零，每分钟采集 `adb shell dumpsys gfxinfo local.codex.remote.debug framestats` 和 `adb shell dumpsys meminfo local.codex.remote.debug`。

```powershell
$env:ANDROID_SERIAL = "emulator-5564"
node scripts/usb-preview.mjs --emulator-lan --chat-showcase --no-qr
adb -s emulator-5564 shell am instrument -w -e class local.codex.remote.ConversationProjectionBenchmark -e conversationProjectionBenchmark true local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5564 logcat -d -s ConversationBench:I *:S
```

窄屏回归使用 1080 × 2376、480 dpi、1.15 倍字体。断网后原草稿可编辑并保留，恢复网络后发送成功。含连续空格、非断行空格、全角空格和强制换行的回复可正常引用。执行中的输入框同时显示「排队」与「插队」，队列和同一回合插队均成功。三个 UI 用例均通过。


## 3.2.18 高频流式、编辑草稿与加密历史

两版使用同一台 1440 × 3168、510 dpi 模拟器和本机隔离 Codex App Server。分别完成一个种子轮并确认加密历史存在，随后发送 `preview-format-stream-budget-fast`。每轮模型按 40 ms 间隔发出 15,000 个分片，持续十分钟。同时每秒在输入框追加字符，合计 582 个。通过 Android 文件事件统计最终 `.bin` 改名事件，分别计数历史与草稿，无须读取文件内容。

| 十分钟采样 | 3.2.17 | 3.2.18 |
| --- | ---: | ---: |
| 600 秒时间窗历史文件替换 | 487 | 188 |
| 600 秒时间窗编辑器草稿文件替换 | 575 | 580 |
| 界面线程处理到提交渲染任务 p95 | 16.17 ms | 13.63 ms |
| 抽样帧从预期 VSync 到完成 p95 | 315.22 ms | 242.07 ms |
| 第十分钟累计卡顿率 | 88.43% | 89.66% |
| 第十分钟 App PSS | 174.67 MiB | 167.03 MiB |

两版达到回复末尾，保留期间输入的全部草稿。帧阶段百分位基于每分钟 `gfxinfo framestats` 有效样本去重，源为 1,189 和 1,188 帧。端到端各跑一组，基线期间发生过本地候选编译。整页卡顿率仍高于 V3 目标，仍需做并行工具输出和一小时混合负载。Android 增加了流式保存限频、结束轮优先、生命周期连排快照和旧回执隔离测试。

候选版重新打开长会话后保留 582 个草稿字符，复制全文与 62,780 字符合成源的 SHA-256 一致。另实测软键盘打开和收起时均维持在末尾，以及短回复完成后退到系统桌面、断网、结束安卓测试进程并重开，回复和未发送草稿均可读取。

窄屏使用 1080 × 2376、480 dpi、1.15 倍字体和深色主题。排队和插队入口、插队后的消息定位均通过。普通发送回执延迟 4 秒后仍可看到长回复末尾。阅读位置用例先按截图修正固定章节的依赖，再等待惯性滚动停止后记录同一标题。复测的 READ-BOOKMARK-25 切换面板前后顶部为 1868 和 1894 px，相差 26 px。
