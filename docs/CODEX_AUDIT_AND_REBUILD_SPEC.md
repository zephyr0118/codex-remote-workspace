# Codex 远程工作台（codex-remote-workspace）全栈诊断与重构规格说明书

> **文档用途**：本规格书面向 Codex 编程助手，作为代码审计依据与重构总纲。所有问题均基于当前仓库源码核实，按优先级（P0 / P1 / P2）列出源码位置、根因、改造方案与验收标准。

---

## 一、项目现状总评

当前仓库已具备扎实的底层安全与协议设计（AES-256-GCM 端到端加密、独立角色令牌、分块附件上传、增量侧边栏补丁、Windows 符号链接校验与幂等命令 ID），但在**局域网可用性、连接健壮性、桌面端运维体验、以及 Android 端架构与 UI/UX 审美**四个维度距离“成熟可用”仍有显著差距：

| 维度 | 当前核心瓶颈 | 严重等级 |
| --- | --- | --- |
| **Android UI/UX 与架构** | 零现代 UI 框架（无 Jetpack Compose / Material 3 / RecyclerView），`ChatScreen.java`（2,662 行）与 `MainActivity.java`（2,066 行）为巨型上帝类；纯 Java 手写 `LinearLayout` + 手绘 `Canvas` 棍子图标 + 20 余处原生 `AlertDialog` / `PopupMenu` 轰炸；无深色模式；流式输出期间不渲染 Markdown | **P0（最紧急）** |
| **局域网中转适配** | 明确以局域网服务器中转为核心场景，但 `desktop/protocol.mjs`、`scripts/New-Pairing.ps1`、`android/ConnectionConfig.java` 及 `AndroidManifest.xml`（Release 模式 `usesCleartextTraffic=false`）强制要求公网 CA 签发的 `WSS/HTTPS`，拒绝局域网 IP（`192.168.x.x` / `10.x.x.x` / `172.16-31.x.x`）与自签名证书 | **P0** |
| **连接与流式传输稳定性** | `desktop/protocol.mjs` 缺少客户端主动心跳保活（Windows TCP 半开连接变僵尸）；`relay/cmd/relay/main.go` 接收队列仅 96 帧，流式输出高峰或弱网下直接 `CloseTryAgainLater` 强踢对端；仅支持单一手机连接 | **P1** |
| **Windows 桌面桥接易用性** | 桥接无状态可见性（无托盘图标/日志界面）；新增项目依赖旧版 WinForms `FolderBrowserDialog` 且必须在电脑前手动点击；`operations.mjs` 仅支持 9 种文档后缀（缺少常见代码文件）且图片预览硬限制 420 KB | **P1** |

---

## 二、分模块问题清单与重构要求

### 模块 A：局域网中转与安全传输（`relay/` + `desktop/protocol.mjs` + `scripts/` + `android/`）

#### A1. [P0] 局域网中转地址受阻（强制公网 WSS/HTTPS）
- **源码定位**：
  - `desktop/protocol.mjs:35-45`：`serviceUrl()` 仅允许 `wss:` 或 `127.0.0.1 / localhost / [::1]` 的 `ws:`。
  - `android/app/src/main/java/local/codex/remote/ConnectionConfig.java:52-54`：仅在 `BuildConfig.DEBUG` 且为回环地址时允许 `ws://`，Release 包完全拒绝局域网 `ws://`。
  - `android/app/build.gradle:33-35` 与 `android/app/src/main/AndroidManifest.xml:10`：Release 构建 `allowLocalDebug=false`，禁用明文流量。
  - `scripts/New-Pairing.ps1:7-10`：硬拒绝 `http://` 和 `ws://`。
- **根因分析**：应用层数据已使用 32 字节预共享密钥做 AES-256-GCM 端到端加密（`{"sealed": "..."}`）。在家庭/办公局域网（RFC1918 私网 IP 或 `.local`）场景下，用户往往没有公网域名和 Let's Encrypt 证书，导致 Release APK 和正式配对脚本直接无法使用。
- **改造方案**：
  1. **允许 RFC1918 私网 / `.local` 使用 `ws://`（显式标记为 LAN 模式）或内置自签名 TLS 证书指纹校验（Cert Pinning）**：
     - 方案首选：**允许私网 IP（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`100.64.0.0/10` Tailscale、`.local`）使用 `ws://`**，同时在配对信息中保留 `lanMode: true` 标记，并在 Android 端使用 `network_security_config.xml` 仅对局域网或通过受控策略放行，公网域名仍强制 `wss://`。
     - 进阶加固：为首个握手帧 `{"token":"..."}` 增加挑战-响应（Challenge-Response）或用 E2EE 密钥派生的 HMAC 认证，避免局域网 `ws://` 下明文传输静态 `token`。
  2. `scripts/New-Pairing.ps1` 增加 `-AllowLan` 参数（或自动识别 RFC1918 地址），支持 `http://192.168.x.x:18765` / `ws://192.168.x.x:18765`。
  3. `android/app/src/main/java/local/codex/remote/ConnectionConfig.java` 同步支持私网 IP 与自定义端口，配对 UI 给出清晰提示（如“局域网端到端加密模式”徽章）。
- **验收标准**：使用 Release APK + Windows 正式桥接，通过 `ws://192.168.x.x:18765` 完成扫码配对、收发消息与附件上传，且公网地址仍强制拒绝非 WSS 连接。

#### A2. [P1] 中转服务器缓冲队列过小与弱网强踢问题
- **源码定位**：`relay/cmd/relay/main.go:30-31`（`maxQueueBytes = 10 << 20`, `maxQueueEntries = 96`）及 `relay/cmd/relay/main.go:192-216`（`forward()` 队列满直接调用 `dest.close(CloseTryAgainLater)`）。
- **问题影响**：Codex 流式输出 `item/agentMessage/delta` 和 `item/commandExecution/outputDelta` 高频爆发时，手机切后台或 Wi-Fi 抖动 1–2 秒即可填满 96 帧队列，触发中转强行断开手机连接，导致频繁“正在重连… / 正在同步…”。
- **改造方案**：
  1. 将 `maxQueueEntries` 提升至 `512`（维持 `maxQueueBytes = 16 << 20` 内存上限），并在 `relay` 启动时支持环境变量覆盖（`RELAY_MAX_QUEUE_ENTRIES`）。
  2. 增加 `/healthz` 之外的 `/metrics` 或结构化连接状态日志（不打印密文与 token，仅记录角色上下线时间、断线原因码、转发帧数与队列峰值），方便局域网排障。
  3. 优化 `CheckOrigin` 与优雅停机（监听 `SIGINT` / `SIGTERM`，发送 `CloseGoingAway` 通知双端后再退出，避免重启中转时客户端卡死在半开连接）。
- **验收标准**：`go test ./...` 全部通过；模拟慢消费端突发 300 条流式事件不触发断线；`SIGTERM` 时双端在 1 秒内感知并进入快速重连。

#### A3. [P1] 桌面端与手机端长连接保活与网络切换恢复
- **源码定位**：
  - `desktop/protocol.mjs:59-92`：Node.js `WebSocket` 无应用层心跳超时检测；TCP 静默断开（如 Windows 休眠唤醒、路由器重启）后，桌面端长时间处于假在线状态。
  - `android/app/src/main/java/local/codex/remote/RemoteLink.java:48-50`：虽有 `pingInterval(20s)`，但未监听 Android `ConnectivityManager.NetworkCallback`（Wi-Fi 切换或休眠唤醒后需等待退避计时器最长 25 秒才重连），且缺少前台服务或生命周期感知（切回前台时立即探测/重连）。
- **改造方案**：
  1. **中转与桌面端双向心跳**：中转侧已有 25s Ping / 75s Pong 超时；桌面端 `connectRelay` 增加接收超时看门狗（任意消息或应用层轻量 `{"type":"ping"}` 超过 45 秒无响应则主动 `ws.close()` 触发指数退避重连）。
  2. **Android 端网络感知与前后台切换**：
     - 注册 `ConnectivityManager.NetworkCallback`，在网络恢复或切换（Wi-Fi ↔ 5G / 局域网重连）时，若当前为 `RETRYING`，立即重置退避计数并触发 `forceReconnect()`。
     - Activity `onResume()` 时，若处于 `RETRYING` 或上次收到帧距今超过 30 秒，立即触发快速重连或 `remote/status` 探活。
     - 提供可选的“后台保持连接”通知（轻量前台 Service，仅在有活跃运行中的 Turn 或待审批请求时开启），避免手机锁屏 1 分钟后丢失流式进度与审批提醒。
- **验收标准**：Windows 休眠唤醒后 10 秒内自动恢复在线；Android 开关飞行模式或切回前台后 3 秒内恢复同步。

---

### 模块 B：Windows 桌面桥接增强（`desktop/`）

#### B1. [P1] 附件类型白名单过窄、图片预览 420 KB 上限过低
- **源码定位**：
  - `desktop/operations.mjs:26`：`extensions` 仅允许 `["pdf", "txt", "md", "csv", "json", "docx", "xlsx", "log", "zip"]`，无法发送常见源码与配置文件。
  - `desktop/operations.mjs:475`：`workspaceImage()` 硬限制 `info.size > 420_000` 报错“预览支持 420 KB 以内的图片”。
- **改造方案**：
  1. 扩充 `documentAttachments.extensions`，增加常用开发文件：`py, js, mjs, ts, tsx, jsx, java, kt, go, rs, c, cpp, h, cs, swift, rb, php, sql, sh, ps1, bat, yaml, yml, toml, ini, xml, html, css, scss, diff, patch, env.example, svg, png, jpg, jpeg, webp`。
  2. `workspaceImage()` 当图片超过 420 KB 时，不再直接报错；改用分块读取接口或使用轻量压缩/缩放（或提高传输上限至 2 MB 并配合 Android 端 `inSampleSize` 解码），确保手机能正常查看桌面生成的 UI 截图与图表。

#### B2. [P1] 远程新建项目强依赖电脑前手动弹窗，且使用老旧 WinForms 对话框
- **源码定位**：`desktop/bridge.mjs:28-76`（`chooseProjectFolder()` 使用 `System.Windows.Forms.FolderBrowserDialog`）。
- **问题影响**：手机远程操作时，如果人不在电脑旁，根本无法点电脑屏幕上的弹窗；即便在电脑旁，WinForms 老式文件夹树形框也极难用。
- **改造方案**：
  1. 在 `desktop-pairing.json` 中支持可选配置 `workspaceRoots: ["D:\\Projects", "C:\\Users\\...\\workspace"]`。
  2. 新增 RPC 方法 `remote/fs/list`（仅限遍历 `workspaceRoots` 白名单内的子目录，严格复用 `realpath` 越界校验）与 `remote/project/createFromPath`，允许手机端直接浏览白名单根目录、选择现有文件夹或新建子文件夹创建项目。
  3. 保留桌面弹窗作为兜底，但升级为现代 `OpenFileDialog` / IFileOpenDialog（Vista 风格目录选择器）而非 XP 风格 `FolderBrowserDialog`。

#### B3. [P2] 桌面桥接可观测性与调试能力缺失
- **源码定位**：`desktop/bridge.mjs:260-291`、`desktop/controller.mjs:146`（12 秒硬超时）。
- **改造方案**：
  1. 增加本地滚动日志文件（写入 `%LOCALAPPDATA%\CodexRemotePairing\bridge.log`，单文件上限 2 MB，自动轮转，严禁记录明文消息与密钥），记录连接状态、重连次数、RPC 耗时与错误码。
  2. 区分读操作与重型操作超时时间（如 `thread/list`、`thread/items/list` 放宽至 25 秒，普通状态查询 10 秒）。
  3. 在 `scripts/` 中增加一个轻量诊断命令 `Check-Status.ps1`（一键检查：中转 `/healthz`、桌面桥接锁文件与进程、Codex 安装路径、最近 20 条桥接日志）。

---

### 模块 C：Android 客户端架构重构（`android/`）

#### C1. [P0] 消除巨型上帝类，引入现代分层架构（MVVM + 单向数据流）
- **源码定位**：
  - `MainActivity.java`（2,066 行）：混合了 Activity 生命周期、WebSocket 同步状态机、侧边栏缓存、配对弹窗、首页 ListView Adapter、项目导航管理。
  - `ChatScreen.java`（2,662 行）：混合了聊天 UI 树搭建、历史游标分页状态机、附件压缩与分块上传、Diff 解析与染色、审批弹窗、队列管理、18 项菜单、ListView Adapter。
  - `Ui.java`（329 行）+ `HomeIcon.java`（133 行）：纯代码拼装 View 与 `Canvas.drawLine` 手绘图标。
- **改造方案（渐进可控，保留已验证的协议与加密核心）**：
  1. **引入 Kotlin + Jetpack Compose + Material 3 + Coroutines + Lifecycle ViewModel**：
     - 保留并复用现有经过验证的底层 Java/Kotlin 数据与通信模块：`RemoteLink`、`ConnectionConfig`、`EncryptedCache`、`DraftStore`、`DesktopSidebar`、`Timeline`、`AttachmentTransfer`、`CameraCapture`（可逐步封装为 Kotlin `StateFlow` 暴露给 UI 层，降低重写协议的风险）。
  2. **清晰的包结构划分**：
     - `data/remote/`：`RemoteLink`, `ConnectionConfig`, `AttachmentTransfer`, `ProtocolClient`（将回调式 `call()` 封装为 `suspend fun`）
     - `data/local/`：`EncryptedCache`, `DraftStore`, `PreferencesStore`（含主题设置：跟随系统 / 深色 / 浅色）
     - `data/model/`：`Timeline`, `DesktopSidebar`, `SessionUiState`, `HomeUiState`
     - `ui/theme/`：`Color.kt`, `Type.kt`, `Shape.kt`, `Theme.kt`（完整 Material 3 双主题设计系统）
     - `ui/components/`：通用组件库（状态胶囊、Markdown 渲染器、代码块卡片、Diff 查看器、折叠执行卡片、审批 BottomSheet、附件预览条）
     - `ui/home/`：`HomeScreen.kt`, `NavigationDrawer.kt`, `HomeViewModel.kt`
     - `ui/chat/`：`ChatScreen.kt`, `ChatComposer.kt`, `ActivityTimeline.kt`, `DiffScreen.kt`, `ChatViewModel.kt`
     - `ui/pairing/`：`PairingScreen.kt`（独立页面或全屏 BottomSheet，替代丑陋的 `AlertDialog`）
     - `ui/search/`：`GlobalSearchScreen.kt`（独立全屏搜索页，替代 `NativeDialogs.java` 中的 `AlertDialog`）

#### C2. [P0] 修复聊天渲染层的核心功能缺陷
- **源码定位与缺陷列表**：
  1. **流式输出期间不渲染 Markdown**（`ChatScreen.java:2593`）：`boolean format = reply && item.settled || item.type.equals("plan");` 导致 Codex 流式回复时屏幕上是满屏原始 `**加粗**`、`### 标题`、```` ```python ````，直到回复结束瞬间整段突然重排跳动。
     - **修复**：实现节流（如每 80–120ms）流式 Markdown 渲染，未闭合代码块自动补齐围栏渲染为代码块卡片，流式过程零跳动。
  2. **代码块与表格体验极差**（`MarkdownText.java:98-110, 231-244`）：代码块仅用 `LineBackgroundSpan` 涂了一层浅灰底色，无法横向滚动（长代码强行换行糊成一团）、无语言标识、无单块一键复制按钮、无语法高亮；表格被拆成纵向堆叠的纯文本键值对。
     - **修复**：将 Markdown 拆分为**块级元素列表（段落 / 标题 / 列表 / 引用 / 独立代码块卡片 / 可横向滚动的真实表格组件）**，每个代码块独立支持横向滚动、语言标签、语法着色和右上角一键复制。
  3. **执行过程在对话流中信息量过低**（`ChatScreen.java:2577-2580`）：对话 Tab 中仅显示一行灰色纯文字 `"命令执行 · 3 项 ›"`，用户看不到 Codex 正在跑什么命令、改了什么文件、有没有思考摘要。
     - **修复**：在对话流中以内联**可折叠执行卡片（Collapsible Activity Group）**展示当前轮次的思考摘要、正在执行的命令/工具名称与动态进度指示器，点击可就地平滑展开详情或跳转完整执行过程。
  4. **审批提醒不够直观且阻断感生硬**（`ChatScreen.java:1438-1479`）：顶部仅出现一个窄按钮 `"Codex 等待审批 ›"`，点开是纯文本 `AlertDialog`，命令与路径混在一起。
     - **修复**：在输入区上方常驻高辨识度的**内联审批卡片**（或自动弹出半屏 `ModalBottomSheet`），命令用等宽终端块展示、风险路径高亮，底部提供大尺寸「批准」「拒绝」触控按钮（带触觉反馈 HapticFeedback）。
  5. **18 项超长 `PopupMenu` 灾难**（`ChatScreen.java:1550-1593`）：所有会话操作堆在一个细长的系统下拉菜单里，毫无层级与图标。
     - **修复**：拆分为**快捷顶栏操作 + 分组式 `ModalBottomSheet`**（常用操作 / 会话管理 / 高级与危险操作分区，带 Material Symbols 图标）。
  6. **模型与推理强度选择隐藏过深**（`ChatScreen.java:1919-1921`）：藏在左下角 `+` 号附件菜单最底部，选完模型还要二次弹窗选推理强度，且选中后输入框上没有任何可见的当前模型标识。
     - **修复**：在输入框上方或底栏直接展示轻量**模型/推理强度胶囊（如 `gpt-5 · 高`）**，点击弹出单页 `ModalBottomSheet` 同时选模型与推理强度。
  7. **缺少原生下拉刷新与手势交互**：首页与聊天页均无下拉刷新，侧边栏是 `FrameLayout` 强行 `addView`（`MainActivity.java:758-783`），不支持手势右滑呼出和左滑关闭，也无平滑过渡动画。
     - **修复**：使用 `ModalNavigationDrawer` 支持原生边缘滑动手势；首页接入 `PullToRefreshBox`；列表项支持左滑快捷操作（置顶/归档）。

---

## 三、全局质量与回归护栏

Codex 在执行任何阶段的重构时，必须遵守以下硬性红线：
1. **协议向后兼容**：不得破坏 `docs/protocol.md` 定义的既有 RPC 方法签名与 AES-256-GCM 密文格式；新增字段与新方法必须通过 `remote/status.features` / `methods` 协商。
2. **零明文泄漏**：日志、缓存与崩溃信息中严禁输出 `token`、`key`、`sealed` 解密后的用户对话明文。
3. **测试必过**：
   - `relay/` 修改后必须运行 `go test ./...` 并补充新增用例。
   - `desktop/` 修改后必须运行 `node --test desktop/desktop.test.mjs` 并补充新增用例。
   - `android/` 修改后必须通过 `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest`（以及最终 Release 构建验证）。
4. **真机可验收**：每完成一个 UI 阶段，必须确保可通过 `scripts/usb-preview.mjs` 在真机上一键预览并验证完整交互链路。
