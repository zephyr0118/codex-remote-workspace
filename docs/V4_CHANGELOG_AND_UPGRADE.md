# Codex 远程工作台 V4（1.4.0）升级变更日志

基线：`main@62b6cf0`（1.3.3 / versionCode 13）→ **1.4.0 / versionCode 14**。

## 1. Windows 桌面端「客户端升级防断」与体验增强

- **Go 启动器极速分流与 Fail-Open（`desktop/launcher.go`）**：非 `app-server` 子命令（如 `ChatGPT.exe` 启动的 `exec-server`、`--version`、`mcp` 等）若本地已缓存官方 `codex.exe` 路径，直接原生透传执行，不再拉起 56 MB 的 Node.js 包装进程；当 Node 运行时缺失或异常时自动 Fail-Open 回退官方客户端，绝不阻塞桌面端启动。
- **多家族自适应发现与缓存（`desktop/bridge.mjs`）**：兼容 `OpenAI.Codex`、`OpenAI.ChatGPT*`、`OpenAI.Codex*` 多 Appx 家族与多候选子路径（`app\resources\codex.exe`、`resources\codex.exe`、`resources\bin\codex.exe`、`bin\codex.exe`、`codex.exe`）及本地非商店安装路径，并缓存 `resolved-codex.json`。
- **独立 Sidecar 兜底与协议元数据（`desktop/bridge.mjs`、`desktop/controller.mjs`）**：支持 `--sidecar` 独立运行模式；`remote/status` 返回 `codexVersion`、`bridgeMode` 与 `wakeNotifications` 能力；审批支持协商 `acceptForSession`。
- **侧边栏 SQLite 降级解耦（`desktop/sidebar.mjs`）**：新增 `degradedReason` 诊断字段，私有 SQLite 结构变更时安全降级为官方 JSON-RPC 目录。
- **防休眠与升级自检（`scripts/Codex-Remote-Tray.ps1`、`scripts/Test-CodexUpgradeCompat.ps1`）**：托盘新增「远程期间防止电脑休眠」（Win32 `SetThreadExecutionState`）与「运行 Codex 升级兼容性自检」。

## 2. Tokyo 中转服务器稳定性与可观测性

- **零明文离线唤醒通道（`relay/cmd/relay/main.go`、`desktop/protocol.mjs`、`desktop/controller.mjs`）**：手机离线且桌面产生待审批或任务完成/失败时，桌面发送无敏感内容的 `wake` 控制信令；中转通过可选 `RELAY_WAKE_WEBHOOK_URL`（支持 ntfy/Gotify/Webhook，带 10s 冷却防抖）推送通用唤醒通知，全程不暴露任何明文。
- **本机指标端点（`GET /metrics`）**：仅允许 loopback 访问，输出在线配对数、建连/断连统计（按 WebSocket close code 分类）、唤醒计数与运行时长。
- **Nginx 传输调优（`relay/nginx-codex-remote.locations.conf`）**：启用 `proxy_socket_keepalive on;` 与 `tcp_nodelay on;`。

## 3. Android 客户端（1.4.0 / code 14）对标原生与性能优化

- **消除 `code 1006` 断连风暴（`RemoteLink.java`、`MainActivity.kt`、`WorkspaceConnection.java`）**：新增前后台自适应心跳（退至后台暂停激进应用层轮询，依赖 OkHttp 25s Ping + 回前台即时探测），公网探测宽限放宽至 8s，断连前发送优雅 Close 帧 `1000`。
- **R8 混淆与资源压缩（`android/app/build.gradle`、`android/app/proguard-rules.pro`）**：Release 构建开启 `minifyEnabled true` 与 `shrinkResources true`，大幅缩减 APK 体积与冷启动类加载开销。
- **流式渲染优化（`ChatMessageList.kt`）**：将异步 `conversationEntries`/`conversationListItems` 后台计算阈值降至 64 条，跟底滚动增加 66ms 帧步调节流。
- **对标原生 ChatGPT 移动端核心交互**：
  - 首页多电脑场景顶部新增横向 **主机快捷切换胶囊条**（`HomeScreen.kt`、`DashboardHost.kt`）。
  - 对话流底部新增 **内联文件变更摘要卡**（显示变更文件数与 `+add / -del`，点击文件直跳 Diff 视图）。
  - 审批面板升级（`ApprovalSheet.kt`）：新增语义化 **风险分级标签**、协商式 **「本会话始终批准」** 及 **「告诉 Codex 怎么做（拒绝并填入新指示）」**。
  - 支持 Android `ACTION_SEND` 系统分享文本直接带入当前或最近会话草稿（`AndroidManifest.xml`）。
