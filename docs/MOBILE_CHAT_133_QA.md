# Android 1.3.3 对话回归

基线为 `22c44ab` 的 1.3.2（12）。改动在 `codex/mobile-workspace-overhaul` 本地分支。Android 1.3.3（13）使用既有独立调试应用 ID `local.codex.remote.debug`。测试设备为 `emulator-5566`（API 36）。

## 复现和修复

| 问题 | 修复与回归 |
| --- | --- |
| 普通换行导致正文断行，显式换行中残留空格或斜线 | 软换行合并，保留两空格及反斜线表达的硬换行，也保留内部空格与中英文原文 |
| 流式代码块末尾临时多一行，围栏缩进不一致 | 移除拆行产生的末尾空元素，按围栏缩进处理正文，保留真正的空行和相对缩进 |
| 缺单元格让表格剩余内容退回纯文本 | 表格按表头补空单元格或截去超出的单元格，支持单列表，表格后续段落可正常显示 |
| 列表续行掉出列表，部分标题显示为原始标记 | 保留列表项续行和嵌套缩进，支持下划线样式标题 |
| 表格预览右侧留白，复制结果带原始格式标记 | 窄表填充可用宽度，宽表横向滚动。TSV 复制可见单元格文本并保留缺列和转义竖线 |
| 空回复操作区和空历史条目额外撑开聊天 | 无内容的条目不占列表空间。实时和重开后的回复使用同一渲染路径 |
| 回复后的自动历史同步让转圈遮住首条消息 | 下拉进度仅在手动下拉时覆盖展示。首次同步和更早消息仍保留各自的提示 |
| 粘贴后发送时丢失首尾空白，长引用可能切断 emoji | 发送正文保留原文，引用保留缩进和段落，截断标记可见且不拆代理对 |
| 快速键盘输入时编辑值依赖外部状态重绘 | 内联输入和全屏编辑共用即时文本、光标和输入法组合状态。草稿刷新读取 ViewModel 的最新值，发送仍从同一草稿取值 |
| 桌面已执行，手机仍提示待确认 | 同一电脑、账户代次和 epoch 的有效写回执在短暂同步时也可结算。不同范围的回执继续拒绝 |
| 公网一次探测延迟就重建连接 | 公网允许一次复探。探测期间已经收到新数据时继续使用现有连接 |
| 停止或失败后，对话没有明确的本轮结果 | 对话尾部显示本轮停止或失败状态 |

软硬换行与表格单元格采用相应 Markdown 规则。 [CommonMark 行结束规则](https://spec.commonmark.org/0.31.2/#hard-line-breaks) · [GFM 表格规则](https://github.github.com/gfm/#tables-extension-)

## 验证记录

### 源码回归

- 1.3.2 上新增的四项排版用例全部失败，分别覆盖普通与显式换行、流式代码尾行、缺列的表格、标题与列表续行。
- 最终调试包构建成功，Android JVM 单测 80/80 通过。lint 0 个错误，并记录既有的 24 个警告和 5 个提示。
- Node.js 25.7.0 桌面单测 75/75 通过，Python 2/2，Go 中转回归通过。首次使用 PATH 中的 Node.js 20.15.0 遇到三个 MockTimers 清理失败，改用项目支持的已安装 Node 后通过。
- 最终 APK 源码为 `68810aa`。验签、SHA-256 和版本信息见 `%LOCALAPPDATA%/CodexRemoteBuild/live-chat-qa/delivery-manifest.json`。

### 本机正式 Codex

使用现有公网配对。基线从模拟器创建并重命名专用测试会话，发送一条测试消息，桌面线程记录确认执行和回复。升级后通过原配对重开该会话，看到历史回复，并核对关闭旧版本遗留的待确认记录。

从正式桌面给同一测试会话追加固定要求后，对照桌面原始回复及 1.3.3 模拟器显示。Android 实际读取并截图的内容包括嵌套任务、保留一处真实空行的三行 Kotlin 代码、第二行缺单元格的两列表格及行内代码。证据为 `live-chat-qa/real-desktop-rich-reply.png`，截图采集时使用的构建为 `cf4adc5`。

真实会话续问的自动化过程中遇到模拟器 ADB 间歇断开。冷启动 `CodexRemoteV2_API36` 并保留其数据后，自动化再次重开该会话，核对格式和引用控件，停在替换旧测试草稿的精确文字断言，因此该轮未发出续问。异常和断言见 `real-targeted-final.log`、`exact-apk-real.log` 及 `real-after-cold-boot.log`。

最终 `68810aa` APK 改用新的空白真实会话完成两轮实测。两次均先在模拟器核对完整的输入框文字，再点击发送。手机显示完整回复、清空输入区且没有待确认横幅。桌面 App Server 的同一会话中恰有两轮已完成，第一轮收到 `Reply QA133` 并答 `QA133`，第二轮从「引用回复」进入，收到 `> QA133\n\nNow QA134` 并答 `QA134`。截图为 `real-new-send.png` 和 `real-new-quoted.png`。

### 确定性会话和 Android UI

`dfebe08` 模拟器用例连接本机的独立测试工作区，测试项目为「USB 示例项目」。每组排版用例建立新的桌面会话。以下五项实际通过。

| 用例 | 结果 |
| --- | --- |
| 启动工作台 | 导航入口和全局搜索可访问 |
| 原合成会话的草稿 | 实际键入后切换三标签、返回列表、重新进入均保留 |
| 中英文及特殊空白 | 连续 ASCII 空格、全角空格、NBSP、软硬换行、emoji 的可访问性内容符合预期 |
| 缺列表格与代码阅读器 | 实际点击打开表格，TSV 剪贴板文本与预期逐字符匹配，包含缺值、转义竖线与内嵌换行，代码全文可展开 |
| 22 行长表 | 实际进入全屏并读取第 22 行。后续 `ede36d2` 复跑通过，实拍表格已铺满对话框宽度 |

初次长度样例实际到桌面的是截断的 `preview-format`，现场证据保留。改用即时编辑状态和输入全文断言后，桌面测试记录收到 `preview-format-table`，返回长表结束标记。首次停止用例点击了停止入口，脚本遗漏确认弹窗中的「停止」，其失败记录保留在 `instrumented-final.log`。

针对性补跑时，实际点击停止并确认，隔离桌面记录 `turn/interrupt` 成功，Android 捕获「本轮已停止」截图。随后模拟器的 Android `HardwareRenderer` 销毁图形上下文触发 watchdog，Runner 对该轮报错。操作截图及 `targeted-final.log` 均已保留。

截图目录为 `%LOCALAPPDATA%/CodexRemoteBuild/live-chat-qa`，其中 `whitespace-reply.png`、`quote-draft.png`、`rich-table.png`、`rich-code.png`、`table-last-row.png` 和 `stopped-stream.png` 对应实际 UI 检查。

最终 `68810aa` APK 通过 `adb install -r`，桌面配对保留。恢复 1080×2400 与 420dpi 后，精确交付包启动 UI 用例 1/1 通过，日志为 `exact-apk-smoke.log`。合成会话中的动作测试使用 720×1600 与 280dpi，对应相同的约 411dp 窗口宽度。

本轮未覆盖其他 Android 版本、实体手机、完整 LaTeX 排版及长时间弱网压力。验收范围为上表及正式桌面的专用测试会话。

## 复测入口

在 Windows 使用 Node.js 25.7.0、JDK 20 和 SDK 37。使用当前安装的正式 Windows Codex 桥接做真实链路测试时，先确认公网中转在线且无手机占用，测试仅发送到专用新会话。确定性测试在独立 Codex home 和本机中转运行，模型回复由 `tests/mobile-chat-fixtures.mjs` 提供。

```powershell
$env:JAVA_TOOL_OPTIONS = '-Djdk.net.unixdomain.tmpdir=C:\Windows\Temp'
.\scripts\verify-v3.ps1 -Offline -NodeExecutable '<Node-25.7.0-path>'
$env:CODEX_PREVIEW_ADB = '<Android-SDK>/platform-tools/adb.exe'
$env:ANDROID_SERIAL = 'emulator-5566'
& '<Node-25.7.0-path>' scripts/usb-preview.mjs --emulator-lan --no-qr --chat-showcase
```

在模拟器导入脚本给出的配对文件，档案名设为「Mobile QA 合成」。构建并安装同一版本的 Debug 和 Instrumentation APK 后运行以下命令。用例会创建自己的会话。

```powershell
adb -s emulator-5566 shell 'am instrument -w -e fixtureProfile "Mobile QA 合成" -e fixtureChat "检查 USB 预览连接" -e formatFixtures true local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner'
```
