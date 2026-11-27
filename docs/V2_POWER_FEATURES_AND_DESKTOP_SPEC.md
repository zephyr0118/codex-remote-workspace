# V2 高级生产力功能扩展与桌面运维增强规格书

> **文档定位**：在底层性能与 UI 审美达标的基础上，围绕“**手机远程掌控 Windows 上的 Codex**”这一核心场景，补齐高频生产力功能、后台通知闭环、多设备兼容与桌面端可观测性，让工具真正达到日常主力级成熟度。

---

## 一、手机端高频生产力功能矩阵

### 1. 远程项目只读代码浏览器 & Git 状态面板（口袋里的轻量 IDE）
- **痛点**：目前手机上只能看本轮 Diff，如果想确认项目里某个配置文件、查某个函数定义、或看看电脑当前 Git 分支与未提交改动，只能再发一条消息让 Codex 去读，既慢又浪费 Token。
- **桌面桥接新增 RPC（`desktop/workspace.mjs` & `desktop/controller.mjs`）**：
  1. `remote/project/files`：传入 `{ projectId, relativePath }`，严格校验 `realpath` 位于该项目 `roots` 内（自动过滤 `.git`、`node_modules`、`build`、`.gradle`、`dist`、`__pycache__` 等目录），返回目录树项列表（名称、类型、大小、修改时间）。
  2. `remote/project/file/read`：传入 `{ projectId, relativePath, startLine, lineCount }`，仅允许读取项目 `roots` 内的 UTF-8 文本文件（上限 256 KB/次，自动检测二进制文件并拒绝），返回行号范围与文本内容。
  3. `remote/project/git/status`：传入 `{ projectId }`，在项目根目录通过 `execFile("git", ["status", "--porcelain=v2", "--branch"])` 和 `git log -n 10 --oneline` 返回当前分支、领先/落后提交数、已暂存/未暂存/未跟踪文件列表与最近 10 条提交。
  4. 以上全部在 `remote/status.methods` 中声明，旧版桥接自动隐藏入口。
- **Android 端 UI**：
  - 在对话页更多菜单及项目视图顶栏增加 **「代码与 Git」** 入口（打开全屏 `WorkspaceInspectorScreen`），含两个 Tab：
    - **文件树 Tab**：面包屑路径导航 + 搜索过滤 + 点击代码文件直接复用 V2 异步语法高亮阅读器（带行号、换行切换、复制、以及 **「引用此文件提问」** 一键带入输入框！）。
    - **Git 状态 Tab**：当前分支胶囊 + 改动文件清单（点击直接看单文件 Diff）+ 最近提交记录。

### 2. 语音输入 + `/` 斜杠快捷指令 + 自定义 Prompt 模板库
- **痛点**：手机打长段技术需求非常累，很多常用指令（跑测试、审查代码、解释改动、修编译报错）每天反复手打。
- **改造规格**：
  1. **一键语音输入（`ChatComposer`）**：
     - 当输入框为空时，右侧主按钮左侧（或替代空态发送按钮）显示精致的**麦克风图标按钮**，点击调起 Android 系统语音识别（`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`，支持中文/中英混合），识别结果自动追加到当前草稿并聚焦光标，无需任何第三方收费 API。
  2. **`/` 斜杠快捷指令浮层**：
     - 在输入框输入 `/` 开头时，输入框正上方平滑浮现指令选择列表：
       - `/review`：触发代码审查面板
       - `/compact`：压缩当前会话上下文
       - `/diff`：跳转到文件变更 Tab
       - `/files`：打开项目代码浏览器
       - `/git`：查看项目 Git 状态
       - `/queue`：管理待发送队列
       - `/model`：切换模型与推理强度
  3. **常用 Prompt 快捷模板（`PreferencesStore` 持久化）**：
     - 内置 6 条高频开发模板（如“运行测试并修复所有失败用例”“梳理刚才修改的核心逻辑与风险”“检查边界条件与性能瓶颈”“生成规范的 Git Commit Message”），并支持用户自由新增/编辑/排序/删除自己的常用指令，点击输入框快捷闪电图标或 `/` 即可一键填入。

### 3. 高优先级推送通知 + 通知栏一键审批（后台闭环）
- **源码定位**：当前 `BackgroundConnectionService.kt` 只有一条静默常驻通知 `"桌面任务正在运行或等你处理"`，锁屏或切到微信后，Codex 跑完了或卡在审批时手机**毫无感知**！
- **改造规格**：
  1. 新增两个独立 Android 通知渠道（NotificationChannel）：
     - `codex-approvals`（`IMPORTANCE_HIGH`，响铃/震动提醒）：收到 `requestApproval` / `requestUserInput` 且 App 不在前台时立刻弹出通知，展示会话标题与待执行命令摘要，并在通知栏直接提供 **`批准`** 与 **`拒绝`** 两个 `BroadcastReceiver` 快捷按钮（不解锁进 App 也能一键放行！）。
     - `codex-completions`（`IMPORTANCE_DEFAULT`）：App 在后台时收到 `turn/completed`（完成或失败），弹出通知展示会话标题 + 回复前 80 字摘要（或错误提示），点击直接打开对应会话。
  2. 隐私保护：在设置中提供「锁屏通知隐藏敏感内容」开关（开启后锁屏仅显示“Codex 有新的审批请求 / 任务已完成”，解锁后显示摘要）。

### 4. 多电脑配置管理 & 局域网/公网智能故障切换
- **改造规格**：
  1. `ConnectionConfig` 支持多档案加密存储（`paired-desktops-v2`，保留对旧版单档案 `paired-desktop` 的自动无感迁移），每个档案包含：`id`、`name`（默认取主机名或用户命名）、`primaryUrl`（局域网 `ws://`）、`fallbackUrl`（可选公网 `wss://`）、`token`、`key`、`lanMode`。
  2. **智能链路切换**：连接时先以 1.8 秒超时探测 `primaryUrl`（局域网），不通则立刻切 `fallbackUrl`（公网）；当 Android 切回 Wi-Fi 且当前走公网链路时，后台静默探测局域网中转 `/healthz`，通了则平滑切回局域网低延迟直连。
  3. **实时 RTT 延迟显示与连接诊断页**：
     - `RemoteLink` 利用应用层 `ping/pong` 测量并维护平滑 RTT（毫秒），在连接状态胶囊与配对页三节点拓扑图中实时展示（如 `局域网 · 7ms` / `公网 · 38ms`）。
     - 配对页底部增加「连接诊断」折叠卡：展示当前协商的协议特性（压缩、分块上传、文件浏览、Git 状态）、最近 10 条连接状态变更时间戳，支持一键复制脱敏诊断摘要。

### 5. 会话 Markdown 导出 & 实用细节补齐
- **导出/分享会话**：在对话页「更多」菜单中增加 **「导出为 Markdown」**，通过 `FileProvider` + 系统 `ACTION_SEND` 分享 `.md` 文件（可选是否包含命令执行过程与 Diff），方便归档到 Obsidian / Notion / 微信。
- **用户消息长按菜单**：支持对已发送的用户消息长按弹出快捷菜单：**复制原文 / 重新编辑发送 / 引用**。
- **平板与折叠屏大屏双栏布局（Adaptive Layout）**：当 `LocalConfiguration.current.screenWidthDp >= 840` 时，自动启用 **Master-Detail 双栏布局**（左侧固定 `340dp` 项目与会话列表 + 右侧实时对话区），不再把手机单栏强行拉伸成超宽页面。

---

## 二、Windows 桌面端运维体验升级（`desktop/` & `scripts/`）

### 1. Windows 系统托盘状态助手（轻量可见性）
- **痛点**：目前桌面桥接作为无窗口子进程隐身运行，手机连不上时用户完全不知道是 Codex 没开、桥接没起、还是中转断了。
- **改造规格**：
  - 在 `desktop/bridge.mjs` 中将实时运行状态（中转连接状态、手机在线状态、当前会话/桥接 PID、最近错误、最后心跳时间）每 2 秒原子写入轻量状态文件 `%LOCALAPPDATA%\CodexRemotePairing\bridge-status.json`（仅状态元数据，零明文）。
  - 在 `scripts/` 中提供轻量 Windows 托盘小程序（如 `scripts/Codex-Remote-Tray.ps1` 或轻量 Go 托盘程序），读取 `bridge-status.json` 显示绿/黄/红托盘状态图标，右键菜单提供：
    - 查看连接状态（中转在线 / 手机在线）
    - **一键弹出手机扫码配对窗口**（调用 `Show-PairingQr.pyw`）
    - 打开桥接日志（`bridge.log`）
    - 运行环境自检（`Check-Status.ps1`）
    - 退出托盘

### 2. 一键局域网部署向导优化
- 优化 `scripts/New-Pairing.ps1` 与 `relay/init-local.sh`：自动检测本机局域网 IPv4 地址并打印可直接扫码/复制的局域网配置指令，同时支持 `-FallbackRelayUrl` 参数一次性生成“局域网主地址 + 公网备用地址”双路配对二维码。
