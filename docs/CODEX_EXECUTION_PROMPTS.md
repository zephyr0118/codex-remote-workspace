# 给 Codex 的分阶段重构与优化执行指令集（可直接复制使用）

> **使用方式**：
> 1. 先将 `CODEX_AUDIT_AND_REBUILD_SPEC.md` 和 `ANDROID_UI_DESIGN_SYSTEM_SPEC.md` 放到你的仓库 `docs/` 目录下（例如 `docs/CODEX_AUDIT_AND_REBUILD_SPEC.md` 和 `docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md`）。
> 2. **严格按 Phase 1 → Phase 5 顺序逐个发给 Codex 执行**。每完成一个 Phase，先跑通该阶段的编译/测试与真机验收，确认无误后再提交一次 Git Commit，再进入下一个 Phase。这样可以避免一次性改动过大导致上下文溢出或回归失控。

---

## Phase 1：局域网中转适配 + 连接稳定性与保活加固

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/CODEX_AUDIT_AND_REBUILD_SPEC.md` 中的“模块 A：局域网中转与安全传输”章节，然后完成以下改造与测试：

### 改造目标
1. **原生支持局域网（LAN）中转服务器**：
   - 修改 `desktop/protocol.mjs` 中的 `serviceUrl()`：除 `wss://` 和本机回环外，允许 RFC1918 私网地址（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`100.64.0.0/10`）和 `.local` 主机名使用 `ws://`（公网地址仍强制 `wss://`）。
   - 修改 `scripts/New-Pairing.ps1`：自动识别上述局域网地址或支持 `-AllowLan` 参数，允许生成 `ws://` / `http://` 局域网配对资料，同时保留原有的高强度随机 token 与 32 字节 AES-256-GCM 密钥。
   - 修改 `android/app/src/main/java/local/codex/remote/ConnectionConfig.java`：同步允许 Release 与 Debug 包连接私网 IP / `.local` 的 `ws://` 中转地址（并解析记录 `isLanEndpoint()` 供 UI 展示），公网地址继续强制 `wss://`。
   - 为 Android 配置 `res/xml/network_security_config.xml`（并在 `AndroidManifest.xml` 中引用），安全放行局域网/自定义端口通信，同时保持默认安全基线。

2. **增强 Go 中转服务器（`relay/cmd/relay/main.go`）稳定性**：
   - 将 `maxQueueEntries` 提升至 `512`，`maxQueueBytes` 提升至 `16 << 20`，并支持通过环境变量 `RELAY_MAX_QUEUE_ENTRIES` 调整。
   - 增加 `SIGINT` / `SIGTERM` 优雅停机：关闭前主动向在线的 desktop 和 phone 发送 `CloseGoingAway` 帧再退出 HTTP 服务。
   - 增加脱敏结构化连接日志（仅输出角色上下线、关闭码、原因与队列压力警告，严禁打印 token 或密文内容）。

3. **增强桌面端与手机端断线自愈**：
   - `desktop/protocol.mjs`：`connectRelay` 增加接收活性看门狗（超过 45 秒未收到任何帧或心跳时主动关闭连接并触发指数退避重连），解决 Windows 休眠唤醒后的 TCP 半开僵尸连接问题。
   - `android/app/src/main/java/local/codex/remote/RemoteLink.java`：提供 `onNetworkAvailable()` 与 `onForegroundResume()` 方法，当处于 `RETRYING` 状态时立即清零退避计数并触发重连；在 `MainActivity` 中注册 `ConnectivityManager.NetworkCallback` 并在 `onResume` 中联动调用。

### 约束与验收
- 严禁破坏现有 AES-256-GCM 密文信封格式与 `docs/protocol.md` 协议兼容性。
- 补充单元测试覆盖：局域网 IP 白名单校验、公网 `ws://` 拒绝、relay 高突发队列与优雅关闭。
- 执行并确保以下全部通过：
  - `go test ./...`（在 `relay/` 目录）
  - `node --test desktop/desktop.test.mjs`
  - `.\android\gradlew.bat -p android :app:assembleDebug`
```

---

## Phase 2：Windows 桌面桥接能力补齐与可观测性增强

> **直接复制以下 Prompt 发给 Codex：**

```text
请阅读 `docs/CODEX_AUDIT_AND_REBUILD_SPEC.md` 中的“模块 B：Windows 桌面桥接增强”，在现有 `desktop/` 与 `scripts/` 上完成以下优化：

### 改造目标
1. **扩充附件支持与大图预览（`desktop/operations.mjs`）**：
   - 扩充 `documentAttachments.extensions`，新增开发者常用文本/代码/图片格式：`py, js, mjs, ts, tsx, jsx, java, kt, go, rs, c, cpp, h, cs, swift, rb, php, sql, sh, ps1, bat, yaml, yml, toml, ini, xml, html, css, scss, diff, patch, svg, png, jpg, jpeg, webp`。
   - 优化 `workspaceImage()`：将单图预览上限从 `420_000` 字节合理放宽（或支持压缩/明确返回可恢复提示），确保常规桌面截图可以在手机端正常查看，同时保留严格的 `realpath` 工作区越界防护。

2. **支持纯手机端浏览白名单工作区并新建项目（`desktop/bridge.mjs`、`desktop/controller.mjs`、`desktop/operations.mjs`）**：
   - 支持在 `desktop-pairing.json` 中配置可选字段 `workspaceRoots`（本地允许的根目录数组）。
   - 新增 RPC 方法 `remote/fs/list`（仅限列出 `workspaceRoots` 内的子目录，带严格 `realpath` 校验防止路径穿越）与 `remote/project/createFromPath`（在白名单内选定或新建目录并调用 `project/create`），并在 `remote/status.methods` 中声明。
   - 同时保留并优化桌面端 `chooseProjectFolder()`：将老旧的 WinForms `FolderBrowserDialog` 升级为现代 Vista 风格文件夹选择器（或提供更清晰的提示与超时处理）。

3. **桌面桥接日志与一键排障（`desktop/bridge.mjs`、`desktop/controller.mjs`、`scripts/`）**：
   - 为桌面桥接增加本地滚动日志 `%LOCALAPPDATA%\CodexRemotePairing\bridge.log`（上限 2 MB，自动截断，仅记录连接事件、RPC 耗时与错误，严禁记录明文与密钥）。
   - 在 `desktop/controller.mjs` 中为重型读取 RPC（`thread/list`、`thread/items/list`、`remote/sidebar/get`）将超时从 12 秒放宽至 25 秒，避免大仓库会话频繁误报超时。
   - 新增 `scripts/Check-Status.ps1`：一键检查中转 `/healthz`、桌面桥接锁文件与进程状态、Codex 路径、配对文件完整性，并输出最近 20 条脱敏桥接日志。

### 约束与验收
- 所有路径操作必须延续 `operations.mjs` 的符号链接与工作区隔离安全标准。
- 为新 RPC 方法与扩展名白名单补充测试到 `desktop/desktop.test.mjs`。
- 执行 `node --test desktop/desktop.test.mjs` 全部通过，并汇报修改清单。
```

---

## Phase 3：Android 架构升级（Kotlin + Jetpack Compose + Material 3 基础设施与状态层抽离）

> **直接复制以下 Prompt 发给 Codex：**

```text
请先完整阅读 `docs/CODEX_AUDIT_AND_REBUILD_SPEC.md`（模块 C）和 `docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md`（第一、二章）。
本阶段只搭建现代化 Android UI 基础设施与状态层，确保项目能正常编译运行，不一次性堆砌所有页面细节。

### 改造目标
1. **升级 Android Gradle 配置（`android/app/build.gradle`）**：
   - 启用 Kotlin Android 插件与 Jetpack Compose（使用与当前 AGP 9.2.1 / compileSdk 37 / targetSdk 35 兼容的稳定版 Kotlin、Compose BOM、Material 3、`material-icons-extended`、`androidx.activity:activity-compose`、`androidx.lifecycle:lifecycle-viewmodel-compose`、`androidx.navigation:navigation-compose`）。
   - 若引入等宽字体，请添加合适的等宽字体资源或配置 `FontFamily.Monospace` 作为兜底，确保无需外网也能稳定编译。

2. **落地完整 Design System（`android/app/src/main/java/local/codex/remote/ui/theme/`）**：
   - 创建 `Color.kt`、`Type.kt`、`Shape.kt`、`Theme.kt`，**严格按照 `docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md` 第二章的精确色板（Obsidian Dark 深色模式 + Warm Alabaster 浅色模式）、字阶、圆角与间距定义 `CodexRemoteTheme` 与扩展 `CodexColors` CompositionLocal**。
   - 支持用户持久化切换主题模式：`SYSTEM`（默认跟随系统）/ `DARK` / `LIGHT`。
   - 启用 `enableEdgeToEdge()`，确保状态栏与导航栏图标颜色随深/浅主题自动适配。

3. **复用既有协议核心，抽离 Kotlin 状态层（Repository + ViewModel）**：
   - **保留并复用**经过验证的底层通信与存储类：`RemoteLink`、`ConnectionConfig`、`EncryptedCache`、`DraftStore`、`DesktopSidebar`、`Timeline`、`AttachmentTransfer`、`CameraCapture`、`Json`（必要时调整可见性为 `public` 或提供轻量 Kotlin 桥接包装）。
   - 创建 `RemoteRepository`（单例/应用级持有 `RemoteLink`、连接状态、同步状态、侧边栏目录、待审批列表、全局事件流 `SharedFlow` 与 `StateFlow`，把回调式 `call()` 封装为 `suspend fun call(...)`）。
   - 创建 `HomeViewModel` 与 `ChatViewModel`，分别管理首页/抽屉/配对状态与当前会话的时间线/流式状态/审批/Diff/附件上传状态，彻底解耦 `MainActivity`。

### 约束与验收
- 严禁修改底层加密、同步序号（`epoch`/`seq`）和缓存格式兼容性。
- 执行 `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` 必须编译通过、零错误。
- 输出清晰的目录结构变化与依赖版本说明。
```

---

## Phase 4：Android 首页、侧边抽屉、配对页、全局搜索页 UI/UX 审美重构

> **直接复制以下 Prompt 发给 Codex：**

```text
请严格依据 `docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md` 的第三章（3.1 首页与侧边抽屉、3.3 配对与连接设置页）完成以下页面的 Jetpack Compose 重构，并接入 Phase 3 的 `HomeViewModel` 与 `RemoteRepository`：

### 改造目标
1. **全新首页（`ui/home/HomeScreen.kt`）**：
   - 精简顶栏：菜单按钮 + 当前视图标题 + 下方**连接状态胶囊**（在线绿点/局域网标识/离线点击重连）+ 右侧全局搜索图标与新建会话主色圆角按钮。
   - **置顶待审批横幅**：当任意会话存在待审批/待回答请求时，顶部自动浮现琥珀色高辨识度卡片，点击直达该会话。
   - **快捷筛选胶囊条**：`全部` / `进行中` / `桌面目录` / `已归档` 横向单行切换。
   - **会话列表卡片（`LazyColumn` + `PullToRefreshBox`）**：
     - 展示标题、相对时间（如 `刚刚`、`5分钟前`）、项目小胶囊、运行中脉冲状态或待审批徽章。
     - 支持**左滑手势**快捷置顶/归档（带柔和背景色与图标）。
     - 精致空状态（未配对/等待电脑上线/无结果）与骨架屏加载态。

2. **现代侧边抽屉（`ui/home/NavigationDrawer.kt`）**：
   - 使用 Material 3 `ModalNavigationDrawer`，支持从屏幕左边缘平滑右滑呼出。
   - 顶部带品牌标与**一键主题切换图标（跟随系统/深色/浅色）**。
   - 中部含快捷搜索、`新建会话` 胶囊按钮、视图入口、电脑项目列表（含会话数角标与 `新增项目` 入口，优先支持 Phase 2 的手机端白名单目录选择，不支持时优雅回退至电脑弹窗模式）。
   - 底部固定**电脑连接状态卡片**（显示中转地址简写、状态指示灯、刷新/重连按钮、点击进入配对页）。

3. **独立配对与连接页（`ui/pairing/PairingScreen.kt`）**：
   - 彻底取代原有的 `AlertDialog` 配对弹窗。
   - 顶部展示可视化三节点连接状态图（`手机 ↔ 中转服务器 ↔ Windows 电脑`），直观标明当前连接卡在哪一步。
   - 大号「扫码连接」主按钮 + 并排「粘贴配对信息」「从文件导入」按钮。
   - 折叠式「手动配置」卡片（自动识别局域网 `ws://` 与公网 `wss://` 并展示安全模式徽章；令牌与密钥支持密码显隐切换）。

4. **独立全局搜索页（`ui/search/GlobalSearchScreen.kt`）**：
   - 彻底取代 `NativeDialogs.java` 中的 `AlertDialog` 搜索框。
   - 顶部自动聚焦搜索栏 + `全部 / 仅已归档` 筛选芯片 + 实时结果列表（高亮匹配片段与所属项目），点击直接进入对应会话。

### 约束与验收
- 彻底废弃旧版 `ProjectNavigation.java`、`HomeIcon.java` 与 `NativeDialogs.java` 中的搜索弹窗。
- 深色模式与浅色模式下逐页检查对比度、圆角、间距与键盘避让。
- 执行 `.\android\gradlew.bat -p android :app:assembleDebug` 编译通过。
```

---

## Phase 5：Android 核心对话页（流式 Markdown、代码块、折叠执行过程、Diff、审批、输入区）深度重构与收尾

> **直接复制以下 Prompt 发给 Codex：**

```text
请严格依据 `docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md` 的第三章（3.2 核心对话页）与第四章（验收检查清单），完成聊天核心界面的 Jetpack Compose 重构，并清理所有遗留旧 UI 代码：

### 改造目标
1. **顶栏与常驻分段切换栏（`ui/chat/ChatScreen.kt`）**：
   - 双层顶栏：第一行包含返回按钮、会话标题、项目/状态/Token 副标题、新建会话与更多操作按钮；第二行常驻平滑滑动的 **Pill Segmented Control**：`对话` | `执行过程`（运行中带蓝色脉冲点） | `文件变更`（带变更文件数角标）。

2. **高质量流式 Markdown 与代码块渲染（`ui/components/MarkdownRenderer.kt`）**：
   - **修复流式期间不渲染 Markdown 的痛点**：支持流式增量解析（80–120ms 节流，自动闭合未完成的围栏代码块），回复末尾带精致脉动光标，结束时无闪烁跳变。
   - 将 Markdown 拆分为块级 Composable：标题、正文、引用块、无序/有序/任务列表、**独立代码块卡片（`CodeBlockCard`：语言标签 + 右上角一键复制按钮 + 轻量语法高亮 + 横向滚动不折行）**、**可横向滚动的真实表格卡片**。

3. **对话流与内联折叠执行卡片（`ui/chat/ChatMessageList.kt`）**：
   - 使用 `LazyColumn` 替代旧版 `ListView`，保证高速流式输出顺滑且用户上滑看历史时不抢焦点；离底时浮现 `↓ 回到最新 / ↓ 有新回复` 悬浮胶囊。
   - 用户气泡右对齐（`accentSoftBg`，含图片缩略图网格点击全屏缩放、文件胶囊）；Codex 回复左对齐无框通栏阅读区，完成后底部淡入轻量化 `复制` / `分支` / `回退` 图标栏。
   - **内联可折叠执行卡片**：在对话流中将同轮的思考摘要、终端命令、工具调用聚合为可展开卡片，支持 `animateContentSize` 平滑展开查看终端命令与退出码徽章，点击可看完整输出或切换至「执行过程」Tab。

4. **沉浸式审批与提问组件（`ui/chat/ApprovalSheet.kt`）**：
   - 有待审批请求时，在输入区正上方常驻高辨识度琥珀色审批卡片（终端命令用代码盒高亮、可横向滚动），底部大按钮「批准」「拒绝」带触觉反馈。
   - `requestUserInput` 提问以 `ModalBottomSheet` 卡片单选组 + 自定义输入框呈现。

5. **GitHub 风格文件变更视图（`ui/chat/DiffScreen.kt`）**：
   - 顶部汇总变更文件数与总 `+N / -M` 统计 + 一键复制全部 Patch。
   - 按文件分组的可折叠 Diff 卡片，等宽字体 + 横向滚动 + 整行语义背景高亮（绿增/红删/蓝灰 hunk 头）。

6. **现代底部输入区与分组操作菜单（`ui/chat/ChatComposer.kt` & `ChatActionsSheet.kt`）**：
   - 悬浮圆角输入框（`imePadding()` 平滑跟随键盘），顶部外显**模型与推理强度胶囊**（点击弹出单页 `ModalBottomSheet` 同时选模型与推理强度）及**队列数量胶囊**。
   - 附件条带缩略图与平滑上传进度条；`+` 号打开现代图标 `ModalBottomSheet`（拍照 / 相册 / 文档）。
   - 任务运行中并排显示红色 `停止` 按钮；运行中输入文字后，发送时提供轻巧的「调整方向 (Steer) / 加入队列」底部操作条，不再弹 `AlertDialog`。
   - 用分组式带图标的 `ModalBottomSheet` 彻底替换原有 18 项 `PopupMenu`（常用 / 组织 / 维护三区）。

7. **旧代码清理与端到端验收**：
   - 删除已完全替代的旧 View 工具类（如旧 `Ui.java`、`ChatScreen.java`、`MarkdownText.java`、`AttachmentPreview.java`、`NativeDialogs.java` 等不再被引用的文件），保持 `MainActivity` 精简为纯 Compose 宿主。
   - 运行完整验证：
     - `.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest`
     - `node --test desktop/desktop.test.mjs`
     - `go test ./...`（在 `relay/` 目录）
   - 确认 `node .\scripts\usb-preview.mjs` 可正常启动并给出真机验收步骤清单。
```
