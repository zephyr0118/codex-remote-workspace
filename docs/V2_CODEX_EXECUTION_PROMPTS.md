# 给 Codex 的 V2 分阶段重构与功能升级执行指令集（Phase 6 → Phase 11）

> **使用指南**：
> 1. 将 `V2_COMPREHENSIVE_AUDIT_AND_UPGRADE_SPEC.md`、`V2_PREMIUM_UI_AND_STREAMING_SPEC.md`、`V2_POWER_FEATURES_AND_DESKTOP_SPEC.md` 三份文档放入仓库的 `docs/` 目录。
> 2. **严格按 Phase 6 → Phase 11 顺序逐个发给 Codex**。每个 Phase 完成后运行对应验收命令并在真机验证，确认通过后 `git commit` 保存节点，再发下一个 Phase。

---

## Phase 6：底层性能、延迟、压缩与连接稳定性攻坚（全栈 P0 修复）

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_COMPREHENSIVE_AUDIT_AND_UPGRADE_SPEC.md` 的“模块 1”和“模块 2（2.1–2.5）”，按以下清单完成全栈性能、延迟与连接稳定性优化：

### 改造目标
1. **Android 网络误重连修复与底层加解密加速（`RemoteLink.java`）**：
   - 修复 `RemoteLink.onNetworkAvailable()`：严禁在 `ONLINE` / `PEER_OFFLINE` 健康连接状态下直接 `forceReconnect()`。改为仅在 `RETRYING` 或超时 `CONNECTING` 时立即重连；已在线时发送 `{"type":"ping"}` 探活，1.5 秒内有 `pong` 响应则保持原连接不断开。
   - 测量并回调平滑 RTT 毫秒数（通过应用层 `ping/pong` 耗时计算），暴露到 `ConnectionState.rttMs`。
   - 缓存 `SecretKeySpec` 并使用 `ThreadLocal<Cipher>` 复用 `AES/GCM/NoPadding` 实例。

2. **消除 Android 流式事件 3 次冗余 JSON 编解码与主线程 Diff 解析（`RemoteRepository.kt`、`ChatViewModel.kt`、`ChatScreen.kt`、`DiffScreen.kt`）**：
   - `RemoteRepository.publishEvent()` 对高频流式 delta 事件（`item/agentMessage/delta`、`item/reasoning/summaryTextDelta`、`item/commandExecution/outputDelta`、`item/fileChange/outputDelta`、`item/plan/delta`）直接构造不可变轻量 Kotlin `data class` 事件对象，彻底消除 `JsonSnapshot.capture()` 的二次序列化与反序列化。
   - 将 `DiffDocument` 解析下沉至 `ChatViewModel` 的 `Dispatchers.Default` 后台协程，仅当 `diff` 或 `fileChange` 行修订号变化时异步更新 `SessionUiState.diffDocument`，移除 `ChatScreen.kt` 顶层在主线程执行的 `changedFileCount(state)` 重复解析。
   - 为 `ChatMessageList.kt` 的 `MessageThumbnail` 增加应用级 `LruCache<String, ImageBitmap>`（约 16MB 上限）防止滑动反复解码闪烁。

3. **桌面桥接高频 Delta 合并 + 协商式 Gzip 压缩 + Codex 路径兼容（`desktop/`）**：
   - 在 `desktop/controller.mjs` 中为同一 `itemId` 的高频流式 delta 增加 32ms 合并窗口（遇到非 delta 事件或 `item/completed` / `turn/completed` 立即按序 flush），大幅降低终端刷屏时的封包数量与中转压力。
   - 在 `desktop/protocol.mjs` 与 `android/.../RemoteLink.java` 中增加协商式 Gzip 压缩：通过 `remote/status.features.compression = ["gzip"]` 协商，超过 4096 字节的明文 JSON 先 gzip 压缩再加密（保持对未启用压缩旧端的 100% 向后兼容）。
   - 优化 `desktop/bridge.mjs` 的 `officialCodex()`：支持 `desktop-pairing.json` 中的 `codexPath`、`CODEX_REMOTE_OFFICIAL_PATH`、Store 版 `OpenAI.Codex*` 及 `where.exe codex.exe` 多级回退。

4. **Go 中转多手机并发查看支持（`relay/cmd/relay/main.go`）**：
   - 新增可选环境变量 `RELAY_ALLOW_MULTI_PHONE=true`（支持最多 4 台手机/平板同时连接，广播事件扇出给所有在线手机端；关闭时保持原单手机互踢行为）。

### 验收要求
- 运行并确保全部通过：
  - `go test -race ./...`（在 `relay/` 目录）
  - `node --test desktop/*.test.mjs`
  - `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest`
- 为新增的 delta 合并、gzip 压缩协商、LAN/网络探活不误杀、多手机扇出补充对应单元测试。
```

---

## Phase 7：丝滑流式渲染引擎与专业级 Markdown / 代码块 / Diff 阅读器重构

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_PREMIUM_UI_AND_STREAMING_SPEC.md` 的第三章、第四章与 5.2 节，对 Android 端的流式渲染、Markdown 代码块与 Diff 视图进行旗舰级重构：

### 改造目标
1. **丝滑流式渲染管线（`ChatViewModel.kt`、`ChatMessageList.kt`、`ReplyMarkdown.kt`）**：
   - `ChatViewModel` 首字到达立即零延迟发布（first-token flush），后续流式节拍调整为 `48ms`。
   - `ChatMessageList` 使用 `conflate()` 消费 `markdownRequests`，彻底消除 `ReplyMarkdownCache` 排队堆积导致的渲染滞后。
   - 实现四阶段流式视觉体验：
     - **等待/思考阶段**：发送后立即展示带柔和呼吸光环与实时计时器（`正在思考 · 4s`）的状态条；若有 `reasoning` 摘要流，实时 3 行滚动预览，结束后平滑折叠为 `已思考 Xs ›`。
     - **生成中阶段**：在最后一个正在生成的文本块或代码块末尾展示精致的**行内跟随流式光标**（替代孤零零另起一行的 7dp 小点）；新块增长平滑过渡。
     - **丝滑跟底不抢焦**：跟底时小步增量用 `animateScrollBy` 平滑推进；用户上滑即解除跟底；点击 `↓ 回到最新 / 有新回复` 使用 `animateScrollToItem` 平滑滚回；上拉加载更早历史（`loadEarlier`）后精确保持原阅读锚点位置不跳动。
     - **完成收尾**：回复完成后底部淡入轻量化操作栏（复制变绿勾、引用、分支、回退 + 耗时/Token 元信息）。

2. **后台异步语法高亮 & 旗舰级代码块组件（`MarkdownDocument.kt`、`MarkdownRenderer.kt`）**：
   - 将 `colorCode` 移出 Composable 主线程，改为在 `Dispatchers.Default` 后台异步计算并实现**按行增量高亮缓存**（已闭合行缓存，仅高亮最后一行）。
   - 扩充语言着色：支持关键字、类型/大驼峰、字符串、注释、数字、注解/装饰器、JSON 键名、HTML/XML 标签、Diff 增删行。
   - 升级 `CodeBlockCard`：
     - 顶栏增加语言色点 + 行数显示 + **自动换行切换按钮** + **全屏代码阅读器按钮** + 一键复制按钮。
     - 左侧增加精致**行号槽**（不污染文本选中）。
     - 超过 28 行的代码块默认折叠至 22 行 + 渐变遮罩「展开全部 N 行」。
   - **修复跨段落选择问题**：普通长度回复在单条回复级别使用统一 `SelectionContainer`，支持跨段选词；同时支持 GitHub 风格 `> [!NOTE]` / `> [!WARNING]` / `> [!TIP]` 提示块渲染与行内文件路径芯片识别。

3. **GitHub Mobile 级 Diff 视图（`DiffScreen.kt`）**：
   - 顶部增加 GitHub 风格绿红比例条 + `全部展开 / 全部收起` 按钮。
   - 单文件卡片头增加文件状态徽章（`A/M/D/R`）与**单文件复制按钮**。
   - Patch 主体增加**双列行号槽（Old | New）**、换行切换、以及**相邻删除/新增行的词级差异高亮（Word-level Diff Highlight）**；超过 400 行的超大文件默认折叠提示。

### 验收要求
- `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` 全部通过。
- 补充单元测试验证：增量行级高亮缓存、词级 Diff 计算、文件路径芯片与 Callout 解析。
```

---

## Phase 8：旗舰级 UI 审美精修、OLED 主题、动效转场与布局重构

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_PREMIUM_UI_AND_STREAMING_SPEC.md` 的第一、二、五章，全面提升 Android 端视觉精致度、交互顺滑度与大屏适配：

### 改造目标
1. **三主题 + 4 套强调色 + 字号调节（`ui/theme/`、`PreferencesStore.kt`）**：
   - 新增 **`MidnightOled`** 纯黑 OLED 主题（`bgCanvas = #000000`, `surfaceBase = #0C0E12`, `surfaceElevated = #141820`, `codeBg = #07090C`）。
   - 新增 4 套精选强调色（Codex 钴蓝 / 终端翡翠 / 星云靛紫 / 暖琥珀）与阅读字号（紧凑/标准/舒适）、代码字号调节，全部持久化并在侧边抽屉或外观设置 Sheet 中即时预览切换。

2. **释放对话页顶部空间 & 修复布局细节（`ChatScreen.kt`、`ChatComposer.kt`）**：
   - 修复 `ChatScreen.kt:201` 与 `ChatComposer.kt:140` 的双重 `navigationBarsPadding().imePadding()` 冲突（统一仅保留在 `ChatScreen` 外层）。
   - 压缩 `ChatTabs` 视觉高度至精致的 `34dp` 悬浮分段胶囊（深色模式下选中滑块使用带微弱立体感的 `surfaceBase` 卡片，不再是笨重的 72dp 粗条）。
   - 修复 `ChatTopBar` 新建会话按钮图标（改为 `Icons.Rounded.EditNote` 或 `Icons.Rounded.AddComment`，正确应用 `tint = colors.textPrimary`），副标题展示项目名 + 在线状态/实时 RTT + 紧凑 Token 用量；支持点击顶栏标题快速滚回最新/顶部。
   - 对话流中插入居中日期/时间分割胶囊；支持长按用户消息弹出快捷菜单（复制 / 重新编辑发送 / 引用）。
   - `ChatComposer` 增加“发送后是否自动收起键盘”偏好控制；运行中输入文字时在输入行直接显示紧凑的「插队 / 排队」双态快捷操作，减少二次点击。

3. **首页精致化 & 页面平滑转场 & 大屏双栏适配（`HomeScreen.kt`、`SessionRows.kt`、`DashboardHost.kt`）**：
   - 首页增加最近项目快捷筛选胶囊；会话卡片新增单行灰色最后消息/活动摘要预览；运行中会话卡片左侧增加 `3dp` 脉冲状态竖条。
   - 在 `DashboardHost.kt` 中为首页 ↔ 对话页、搜索页、配对页接入流畅的 `AnimatedContent` 水平/垂直过渡动画，并支持 Android 14+ 预测性返回手势（`PredictiveBackHandler`）。
   - 当屏幕宽度 `>= 840.dp`（平板 / 折叠屏展开态）时，自动启用 Master-Detail 双栏布局（左侧 340dp 会话导航 + 右侧实时对话区）。
   - 新增“任务运行时保持屏幕常亮（`FLAG_KEEP_SCREEN_ON`）”可选开关。

### 验收要求
- 在深色、浅色、OLED 纯黑三种主题下编译并通过 `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest`。
- 确认软键盘弹出/收起时输入区丝滑紧贴键盘上沿，无底部黑条或跳动。
```

---

## Phase 9：生产力飞跃 — 远程只读代码浏览器、Git 面板、语音与斜杠指令

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_POWER_FEATURES_AND_DESKTOP_SPEC.md` 的第一章（1、2、5 节），完成以下高频生产力功能开发：

### 改造目标
1. **桌面桥接只读文件浏览与 Git 状态 RPC（`desktop/workspace.mjs`、`desktop/controller.mjs`）**：
   - 新增 `remote/project/files`（列举项目 `roots` 内目录树，过滤 `.git`/`node_modules`/`build`/`.gradle`/`dist` 等忽略目录，严格 `realpath` 越界防护）。
   - 新增 `remote/project/file/read`（读取项目内 UTF-8 文本文件，上限 256KB，拒绝二进制文件，支持行号分页）。
   - 新增 `remote/project/git/status`（通过 `execFile("git", ...)` 返回分支、ahead/behind、变更文件列表、最近 10 条 commit，非 Git 仓库优雅返回 `isGitRepo: false`）。
   - 在 `remote/status.methods` 中声明上述 3 个方法。

2. **Android 端代码与 Git 查看器（`ui/workspace/WorkspaceInspectorScreen.kt`）**：
   - 在对话页更多菜单及项目顶栏提供「代码与 Git」入口；同时支持在对话中点击文件路径芯片直接打开对应文件或 Diff。
   - 文件树 Tab 支持面包屑导航、文件名搜索、复用 V2 异步语法高亮代码阅读器，并提供 **「引用此文件提问」** 一键把 `@path/to/file` 带入对话输入框。
   - Git Tab 展示分支胶囊、改动文件列表与最近提交。

3. **语音输入 + `/` 斜杠指令 + 自定义 Prompt 模板（`ui/chat/ChatComposer.kt`、`PreferencesStore.kt`）**：
   - 在输入框集成系统语音转文字入口（`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`，识别结果追加到草稿）。
   - 输入 `/` 时在输入框上方平滑弹出斜杠指令面板（`/review`、`/compact`、`/diff`、`/files`、`/git`、`/queue`、`/model` + 用户自定义常用 Prompt 模板）。
   - 内置 6 条高频开发 Prompt 模板，并提供简洁的模板管理 Sheet（新增/编辑/删除）。

4. **会话导出为 Markdown**：
   - 在对话页「更多」菜单增加「导出为 Markdown」，生成 `.md` 文件（可选是否含命令与 Diff）并通过 `FileProvider` 调起系统分享。

### 验收要求
- `node --test desktop/*.test.mjs` 全部通过（补充路径穿越防护与 Git 状态解析测试）。
- `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` 全部通过。
```

---

## Phase 10：后台高优通知与通知栏一键审批 + 多电脑双路智能切换

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_POWER_FEATURES_AND_DESKTOP_SPEC.md` 的第一章（3、4 节），完成后台通知闭环与多电脑连接升级：

### 改造目标
1. **高优先级审批推送与通知栏一键审批（`BackgroundConnectionService.kt` + `NotificationActionReceiver.kt`）**：
   - 新增 `codex-approvals`（高优）和 `codex-completions`（默认）通知渠道。
   - 当 App 处于后台时：
     - 收到 `requestApproval` / `requestUserInput` 立即推送高优先级通知（展示会话名与待执行命令摘要），并附带通知栏直接可点击的 **「批准」** / **「拒绝」** 快捷操作按钮（经 `BroadcastReceiver` 调用 `RemoteRepository` 完成审批并自动更新/消掉通知）。
     - 收到 `turn/completed`（完成/失败）立即推送任务结果通知，点击直达对应会话。
   - 在设置中增加「锁屏隐藏通知敏感内容」开关。

2. **多电脑档案管理 + 局域网/公网双路智能故障切换（`ConnectionConfig.java`、`RemoteLink.java`、`PairingScreen.kt`）**：
   - 将 `ConnectionConfig` 升级为加密存储多台电脑档案（`paired-desktops-v2`，自动无感迁移旧版单配置），每个档案支持：`name`、`primaryEndpoint`（如局域网 `ws://`）、`fallbackEndpoint`（可选公网 `wss://`）、`token`、`key`、`lanMode`。
   - `RemoteLink` 实现双路智能切换：优先 1.8 秒快速尝试局域网主地址，不通自动无缝回落公网备用地址；Wi-Fi 恢复时后台探活并自动切回局域网低延迟通道。
   - 在配对页与侧边抽屉底部支持一键切换电脑档案，并展示实时拓扑链路、RTT 毫秒数、当前活跃通道（局域网/公网）与可展开的「连接诊断」面板（一键复制脱敏诊断报告）。

### 验收要求
- 保留旧版单配对数据的平滑升级兼容性，补充单元测试覆盖配置迁移与双路回落状态机。
- `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` 全部通过。
```

---

## Phase 11：Windows 桌面托盘状态助手、一键局域网配对优化与全链路回归验收

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/V2_POWER_FEATURES_AND_DESKTOP_SPEC.md` 的第二章，完成 Windows 端运维体验补齐与全栈最终回归验收：

### 改造目标
1. **桌面桥接实时状态输出与 Windows 系统托盘助手（`desktop/bridge.mjs`、`scripts/`）**：
   - `desktop/bridge.mjs` 将脱敏运行状态（中转连通状态、手机在线状态、已连接手机数、Codex 路径、PID、最后心跳时间、最近错误摘要）原子写入 `%LOCALAPPDATA%\CodexRemotePairing\bridge-status.json`。
   - 新增轻量 Windows 系统托盘助手脚本 `scripts/Codex-Remote-Tray.ps1`（及快捷方式生成支持更新到 `scripts/New-Shortcuts.ps1`），根据状态显示绿/黄/红托盘图标，右键提供：查看连接状态、一键弹出扫码配对窗口、打开 `bridge.log`、运行 `Check-Status.ps1`、退出。

2. **局域网双路配对向导优化（`scripts/New-Pairing.ps1`）**：
   - 支持可选 `-FallbackRelayUrl` 参数，一次性生成包含局域网主地址与公网备用地址的双路配对文件与二维码；未传 `-RelayUrl` 时可自动探测并提示本机局域网 IPv4 地址。

3. **全栈最终回归验收**：
   - 运行并确保以下所有测试与构建全部通过：
     - `go test -race ./...`（在 `relay/` 目录）
     - `node --test desktop/*.test.mjs`
     - `python -m unittest discover -s tests -p 'test_*.py'`
     - `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest`
   - 更新 `docs/user-guide.md` 补充新功能使用说明，并输出完整的真机验收清单。
```
