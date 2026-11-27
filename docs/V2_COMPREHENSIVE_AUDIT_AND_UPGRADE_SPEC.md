# Codex 远程工作台 V2 全栈深度审查与进阶升级总纲

> **文档定位**：本规格书基于改造后的 `codex-remote-workspace` V2 源码（Kotlin + Jetpack Compose + Material 3、LAN 质询握手、桌面白名单目录浏览）进行二次深度审计，全面梳理**现存 Bug、性能与延迟瓶颈、流式体验短板、UI/UX 高端化打磨点、稳定性与兼容性隐患、以及生产力功能扩展**，作为后续 Phase 6–11 迭代的唯一权威技术依据。

---

## 一、V2 现状客观评估

上一轮重构已经成功建立了现代工程骨架（Compose + Material 3 双主题、LAN 安全认证、ViewModel 状态分层、增量 Markdown 解析、Diff 分文件卡片、桌面工作区浏览）。但逐行审计新版源码后，距离“**旗舰级、零卡顿、极度顺手、功能强大**”仍有 **6 大类、28 项具体可修复与可跃升空间**：

| 维度 | V2 现存核心问题（均已源码定位） | 优先级 |
| --- | --- | --- |
| **1. 流式响应与渲染性能** | `RemoteRepository` 对每个流式 token 重复 JSON 序列化/反序列化 3 次；`MarkdownRenderer` 在主线程同步对整个代码块跑全量正则高亮；`ChatScreen` 每次重组都在主线程全量解析 Diff；`ChatMessageList` 无防抖排队解析 + `scrollToItem` 硬跳动；`desktop/controller.mjs` 未合并高频小 delta 帧 | **P0** |
| **2. 高端视觉与微交互** | 顶栏 + `ChatTabs` 合计吃掉 ~130dp 高度；`ChatScreen` 与 `ChatComposer` 双重 `imePadding()` 冲突；顶栏 `+` 与底栏 `+` 撞图标且漏设 tint；页面切换无转场动画；每个 Markdown 块独立 `SelectionContainer` 无法跨段选中；缺少 OLED 纯黑主题与强调色定制 | **P0** |
| **3. 连接稳定性与兼容性** | `RemoteLink.onNetworkAvailable()` 在已健康在线时也无差别 `forceReconnect()` 打断流式任务；`BackgroundConnectionService` 仅有静态常驻通知，无任务完成/审批高优推送；仅支持单台电脑配置（无法局域网/公网自动切换）；`desktop/bridge.mjs` 仅识别 Store 版 Codex；`relay` 单手机互踢无法平板+手机同看 | **P1** |
| **4. 协议与传输延迟优化** | 历史记录与大 Diff 未压缩（每次 600KB 明文直接加密传输）；每帧加解密重复 `Cipher.getInstance` 与 `SecretKeySpec`；无实时 RTT 延迟显示与诊断面板 | **P1** |
| **5. 高级生产力功能** | 缺少远程项目代码只读浏览器与 Git 状态面板；缺少语音输入、`/` 斜杠快捷指令与自定义 Prompt 模板；缺少通知栏直接「批准/拒绝」；缺少会话导出 Markdown；缺少折叠屏/平板双栏布局 | **P1–P2** |
| **6. 桌面端运维体验** | Windows 桥接在后台静默运行，用户看不到在线状态与手机连接状态；缺少轻量系统托盘图标与一键弹出二维码/查看日志入口 | **P2** |

---

## 二、逐项问题清单与技术改造规格

### 模块 1：性能、延迟与流式管线深度优化（P0）

#### 1.1 [P0] 消除流式事件 3 次冗余 JSON 编解码（Android `RemoteRepository`）
- **源码定位**：`android/app/src/main/java/local/codex/remote/data/remote/RemoteRepository.kt:40-55, 178`
- **问题根因**：每收到一个 10 字节的 `item/agentMessage/delta`，`RemoteLink` 先 `new JSONObject(new String(body))`，`RemoteRepository.publishEvent()` 再调用 `JsonSnapshot.capture(frame)` 执行 `frame.toString()` 重新序列化成字符串，`ChatViewModel.accept()` 调用 `event.params()` 又执行 `JSONObject(encoded)` 反序列化。高频流式输出时每 token 产生大量短命 String/JSONObject 垃圾对象，触发 GC 抖动。
- **改造方案**：
  - 将高频流式事件（`item/agentMessage/delta`、`item/reasoning/summaryTextDelta`、`item/commandExecution/outputDelta`、`item/fileChange/outputDelta`、`item/plan/delta`）在 `RemoteRepository.publishEvent` 直接解析为不可变轻量 Kotlin `data class`（如 `DeltaEvent(method, epoch, sequence, threadId, turnId, itemId, delta, summaryIndex)`），零二次 `toString()` / `JSONObject()` 拷贝。
  - 其余低频控制事件继续复用 `JsonSnapshot`。
- **验收标准**：流式输出 2,000 字符期间，事件分发链路零冗余 JSON 序列化，单元测试覆盖所有 delta 事件字段完整性。

#### 1.2 [P0] 消除代码块主线程同步全量正则高亮（Android `MarkdownRenderer.kt`）
- **源码定位**：`android/app/src/main/java/local/codex/remote/ui/components/MarkdownRenderer.kt:189, 256-269`
- **问题根因**：`val styled = remember(code, language, colors) { colorCode(code, language.orEmpty(), colors) }` 在 Composable 主线程同步运行 `Regex.findAll(code)`。当 Codex 流式输出一个 150 行代码块时，每收到一批 token 就在 UI 主线程对整块代码重跑正则，导致明显掉帧与滑动卡顿。
- **改造方案**：
  1. 将 `colorCode` 移至后台 `Dispatchers.Default` 计算（或直接整合到 `ReplyMarkdownCache` 的后台解析阶段，使 `MarkdownBlock.Code` 携带预计算好的 `highlightedLines: List<HighlightedLine>` 或轻量 Span 令牌列表）。
  2. 实现**按行增量高亮缓存**：已完整闭合的行（以 `\n` 结尾）缓存高亮结果，流式追加时只高亮最后一行未闭合代码。
  3. 扩充语言高亮规则：支持 JSON key/value、HTML/XML 标签、CSS 属性、Diff（`+`/`-`/`@@`）、注解/装饰器（`@Annotation`）、类型名（大驼峰标识符）。

#### 1.3 [P0] 消除 `ChatScreen` 重组时主线程全量 Diff 解析
- **源码定位**：`android/app/src/main/java/local/codex/remote/ui/chat/ChatScreen.kt:108` 与 `DiffScreen.kt:72-81`
- **问题根因**：`ChatScreen` 顶层每次重组都会执行 `changedFileCount(state)` → `rememberDiffDocument(state)`。只要 `state.rows` 每次流式更新（每 96ms），若 `state.diff` 为空，`state.rows.filter { ... }` 会生成新 List 实例，导致 `remember(state.diff, rows)` 缓存失效，在主线程反复全量执行 `parseDiff()`！
- **改造方案**：
  - 将 `DiffDocument`（含 `fileCount`、`added`、`removed`、`files`）的计算移入 `ChatViewModel`，仅当 `timeline.diff` 或 `fileChange` 类 item 的 `revision` 真正变化时，在 `Dispatchers.Default` 异步解析并发布到 `SessionUiState.diffDocument`。
  - `ChatScreen` 与 `DiffScreen` 直接读取 `state.diffDocument`，零主线程解析。

#### 1.4 [P0] 重构流式更新节流、Markdown 后台队列与丝滑跟底滚动
- **源码定位**：`ChatViewModel.kt:418-424`、`ChatMessageList.kt:184-188, 206-212`、`ReplyMarkdown.kt:32-47`
- **问题根因**：
  1. `ChatViewModel` 固定 `delay(96)`，而 `ChatMessageList` 的 `snapshotFlow { markdownRequests }.collect` 未做 `conflate()` / `collectLatest`，导致多个中间快照在 `ReplyMarkdownCache.mutex` 后排队，解析延迟雪球式累积。
  2. `LaunchedEffect(listItems)` 每次触发都用 `scrollToItem` 硬跳，用户肉眼可见画面一顿一顿地蹦。
- **改造方案**：
  1. `ChatViewModel` 缩短流式刷新周期至 `48ms`（约 20fps 稳定节奏，首字到达立刻零延迟发布 `first-token immediate flush`），大幅降低首字延迟体感。
  2. `ChatMessageList` 使用 `conflate()` 消费 `markdownRequests`，始终只解析最新快照，丢弃过时的中间文本。
  3. 自动跟底滚动改用轻量增量平滑追踪（当剩余溢出距离 `remaining <= 160px` 时用 `animateScrollBy` 丝滑跟进，超长跳变时再 `scrollBy`），点击「回到最新」胶囊时使用 `animateScrollToItem` 平滑滚回底部。
  4. 用户上拉加载更早历史（`loadEarlier`）时，记录当前顶部可见 item 的 `key` 与 `scrollOffset`，合并历史后精确恢复视觉锚点，彻底消除历史插入时的画面跳动。

#### 1.5 [P1] 图片缩略图内存 LRU 缓存 & 加解密实例复用
- **源码定位**：`ChatMessageList.kt:365-389`、`RemoteLink.java:389-412`
- **改造方案**：
  - 为 `MessageThumbnail` 增加应用级 `LruCache<String, ImageBitmap>`（上限约 16MB，按内容哈希或 `mediaId` 索引），避免 `LazyColumn` 复用滑动时反复 Base64 + Bitmap 解码闪烁。
  - `RemoteLink` 缓存 `SecretKeySpec`（随 `ConnectionConfig` 持有）并使用 `ThreadLocal<Cipher>` 复用 `AES/GCM/NoPadding` 实例，减少单帧加解密分配开销。

#### 1.6 [P1] 桌面桥接高频 Delta 帧合并（Coalescing）与大载荷 Gzip 压缩
- **源码定位**：`desktop/controller.mjs:157-171`、`desktop/protocol.mjs:14-33`
- **问题根因**：终端执行测试/编译时，App Server 每秒可吐出上百条极短 `outputDelta` / `agentMessage/delta`，每条单独封装加密发往中转，造成无谓的协议头开销与中转队列压力；同时大段历史记录和 Diff 以纯文本 JSON 加密传输，体积大、加载慢。
- **改造方案**：
  1. **Delta 合并窗口**：在 `desktop/controller.mjs` 中为 `item/agentMessage/delta`、`item/commandExecution/outputDelta`、`item/reasoning/summaryTextDelta`、`item/fileChange/outputDelta` 增加 32ms 合并缓冲器——同一 `itemId` 在 32ms 内的连续 delta 拼接为一个事件帧发出（遇到非 delta 事件或 `item/completed` / `turn/completed` 时立即 flush 保证严格顺序）。
  2. **协商式 Gzip 压缩**：在 `remote/status.features` 增加 `compression: ["gzip"]` 声明；当明文 JSON 超过 `4096` 字节且对端支持压缩时，在 AES-GCM 加密前执行 Gzip 压缩（使用 1 字节魔数头 `0x00`=未压缩 JSON、`0x01`=Gzip JSON，或保留向后兼容的外层字段），长会话历史与大 Diff 传输耗时可缩短 60%–80%。

---

### 模块 2：连接稳定性、兼容性与边界 Bug 修复（P0–P1）

#### 2.1 [P0] 修复 `RemoteLink.onNetworkAvailable()` 误杀健康连接
- **源码定位**：`android/app/src/main/java/local/codex/remote/RemoteLink.java:107-109`
- **问题根因**：`if (state != State.UNPAIRED && state != State.REJECTED) forceReconnect();` —— Android 系统在连接 Wi-Fi、双网切换、或监听注册初次回调时都会触发 `onAvailable()`，此时即便当前 WebSocket 完全健康（`ONLINE`），也会被强行 `detach` 重连，直接中断正在进行的附件上传或流式同步！
- **改造方案**：
  - 仅在 `state == State.RETRYING` 或 `state == State.CONNECTING`（且距上次尝试 > 2 秒）时立刻 `forceReconnect()`。
  - 若当前为 `ONLINE` 或 `PEER_OFFLINE`，不直接断开，而是发送一次应用层 `{"type":"ping"}` 探活（1.5 秒内收到 `pong` 则保持原连接不断开；超时无响应才触发重连）。

#### 2.2 [P0] 修复 `ChatScreen` 与 `ChatComposer` 双重 `imePadding()` 布局冲突
- **源码定位**：`ChatScreen.kt:201` 与 `ChatComposer.kt:140`
- **改造方案**：统一由 `ChatScreen` 外层容器负责 `navigationBarsPadding().imePadding()`，移除 `ChatComposer` 内部重复的 `.navigationBarsPadding().imePadding()`，避免软键盘动画期间出现底部跳动或额外留白。

#### 2.3 [P1] 修复键盘强制收起与发送体验打断
- **源码定位**：`ChatComposer.kt:134`
- **问题根因**：每次点击发送（包括排队/调整方向）都强行 `keyboard?.hide()`。
- **改造方案**：提供设置项“发送后自动收起键盘”（默认普通发送收起，排队/连续对话模式下可选保持键盘开启）；当运行中存在已输入文本时，在输入框右下角直接展示紧凑的「插队 (Steer)」与「排队」双态快捷按钮（不再需要点一次发送按钮再展开二级行）。

#### 2.4 [P1] 桌面端 Codex 路径多形态兼容（不局限于 Microsoft Store 版）
- **源码定位**：`desktop/bridge.mjs:12-26`
- **问题根因**：`officialCodex()` 硬编码仅通过 `Get-AppxPackage -Name OpenAI.Codex` 查找，若用户安装了独立版、CLI 版或包名变更，桥接直接报错退出。
- **改造方案**：按优先级解析 Codex 可执行文件：① `desktop-pairing.json` 中的显式 `codexPath` 配置 → ② 环境变量 `CODEX_REMOTE_OFFICIAL_PATH` → ③ `Get-AppxPackage -Name OpenAI.Codex*` → ④ `where.exe codex.exe`。同时在 `Check-Status.ps1` 中明确显示检测到的 Codex 路径与版本。

#### 2.5 [P1] 多终端并发查看支持（手机 + 平板同时在线）
- **源码定位**：`relay/cmd/relay/main.go:69, 248-260`
- **问题根因**：中转硬编码 `peer [2]*socket`，第二台手机/平板连上来时直接把第一台踢下线（`"connection replaced"`）。
- **改造方案**：
  - 在 `relay` 中增加可选开关 `RELAY_ALLOW_MULTI_PHONE=true`（默认可开启，最多 4 个手机端并发连接）。
  - 桌面端发出的广播事件（`event`）扇出给所有在线手机端；RPC 回执（`result`）按请求来源或广播分发（前端已有 `pending.get(id)` 过滤，天然兼容）；仅在桌面端判断手机在线时统计 `len(phones) > 0`。
  - 如需维持单设备独占，仍可通过环境变量关闭。

#### 2.6 [P1] 多电脑配置管理 + 局域网/公网智能故障切换（Dual-Endpoint Failover）
- **源码定位**：`ConnectionConfig.java`、`PairingScreen.kt`
- **问题根因**：当前只能保存单一连接配置；用户在家用局域网 `ws://192.168.x.x:18765` 极速连接，出门后想切公网 `wss://remote.example.com` 必须手动重填或重扫码。
- **改造方案**：
  1. `ConnectionConfig` 升级为支持**多配置档案列表**（如“家里主力机”“办公室电脑”），每个档案支持配置：
     - `name`（设备别名）
     - `primaryEndpoint`（例如局域网 `ws://192.168.1.10:18765`）
     - `fallbackEndpoint`（可选公网 `wss://remote.example.com`）
  2. `RemoteLink` 实现**智能双路探测**：连接时优先尝试局域网主地址（1.8 秒快速超时），若局域网不可达则自动无缝回落到公网备用地址；回到 Wi-Fi 时自动探活切回局域网低延迟链路。
  3. 侧边抽屉底部与配对页支持一键切换设备档案，实时显示当前走的是「局域网直连 · 6ms」还是「公网中转 · 42ms」。

---

## 三、V2 质量与回归护栏

1. **性能基准**：流式输出 2,000 字 + 3 个代码块期间，Android 端主线程无 >16ms 掉帧卡顿；首字渲染延迟 < 80ms（局域网 RTT 除外）。
2. **协议兼容**：所有新增 RPC（文件读取、Git 状态、压缩协商）均通过 `remote/status.features` 与 `methods` 动态探测，旧版桥接或旧版中转自动优雅降级。
3. **测试必过**：
   - `relay/`：`go test -race ./...` 全绿
   - `desktop/`：`node --test desktop/*.test.mjs` 全绿
   - `android/`：`.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest` 全绿
