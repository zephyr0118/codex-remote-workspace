# Codex 远程工作台 V3：移动端深度审查与整改执行规范

> 交付对象：Codex（开发执行代理）。本文既是审查报告，也是可按任务编号实施、测试与验收的工程规范。
>
> 审查日期：2026-11-30；仓库：[zephyr0118/codex-remote-workspace](https://github.com/zephyr0118/codex-remote-workspace)；分支 `main`；基准提交 [`cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2`](https://github.com/zephyr0118/codex-remote-workspace/commit/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2)（`Resume mixed attachment uploads after missing acknowledgements`）；Android 版本 1.3.2 / versionCode 12。

## 0. 先读：审查结论、可信边界与执行纪律

### 0.1 结论

本项目已经从简单远程客户端发展为 Android 原生 Compose 工作台：支持 Windows 原 Codex 项目和会话、增量目录、流式回复、活动、Diff、审批、附件、队列、文件浏览、搜索、多电脑档案、局域网与公网路由。**不建议推倒重写。** 当前最大的问题不再是缺少功能，而是复杂功能叠加后缺少统一的操作生命周期、可靠的交付状态、移动端信息层级和可量化的性能/稳定性护栏。

优先修复消息是否真正送达、断线恢复是否完整、导航是否丢失附件，以及多电脑之间的状态隔离，再做显示与交互重构，最后基于性能实测调整。目标是让它像成熟的移动端 Codex 客户端，而不是把桌面功能压缩进一块手机屏幕。保持原桌面权限、原项目、原会话和现有协议兼容；不引入另一个会话系统，不修改 Codex 原生数据，不把敏感信息上传给外部监控服务。

### 0.2 已实际完成的检查

- 通过 GitHub 获取主分支 SHA 和完整非截断目录树；在 Windows 授权设备的独立临时目录 clone，核对 SHA 一致，工作树初始干净；没有改动用户的原仓库、正在运行的桥接或中转服务。
- 全树盘点：165 个 Git 跟踪文件，67 个 Android `main` Java/Kotlin 源文件、10 个 Android 单元测试源文件，文本扫描约 26,195 非空行（PowerShell 统计，非精确 LOC 指标）。对核心路径做源码定位与交叉检查；这不是逐行人工审核所有 165 文件的证明。
- 实际运行以下测试；未使用真实 Codex 会话作为破坏性测试对象。

| 检查 | 实际结果 |
|---|---|
| `node --test desktop/*.test.mjs` | 70 tests / 70 pass / 0 fail，退出码 0；Node 测试报告约 4.18 s |
| `python -m unittest discover -s tests -p 'test_*.py'` | 2 tests / OK，退出码 0 |
| `cd relay; go test ./...` | `ok codex-remote-workspace/relay/cmd/relay`，退出码 0 |
| Android 单元测试 / lint / APK build | 未运行：检查的 Windows 设备未发现配置好的 Android SDK、ADB 或对应 Gradle wrapper 缓存 |
| 真机/模拟器 UI、帧率、功耗、弱网、通知、触屏交互 | 未运行：未检测到可用 Android 设备或模拟器。以下性能数字均为**拟定验收目标**，不是现有 APP 的测量结果 |
| CI / `androidTest` / macrobenchmark / Baseline Profile | 在该提交的跟踪文件树未发现；`build.gradle` 未见对应测试依赖/runner/资源压缩配置 |

审查期间只读取源码和执行已有自动化测试；无 APK 部署、无真实审批、无代码提交、无服务器变更。报告不能保证已发现所有运行时缺陷；真机验证清单是本次工作不可省略的后续环节。Android 代码及实际安装 APK 版本是否相同尚未确认，后续先做版本核对。

### 0.3 标记规则

- **C（代码已确认）**：当前提交中存在明确代码行为/限制；不等同于已在真机复现其用户可见后果。
- **R（风险待复现）**：源码显示可能出现的异常路径，需要按用例验证；若未复现，记录证据后降低优先级或关闭，不盲改。
- **E（体验/工程改进）**：产品体验目标或缺少能力/测量护栏，不宣称是现有 bug。
- P0：错误执行、丢失输入/回执、跨电脑状态错误、安全、阻断核心使用；P1：高频体验、性能或可靠性明显受损；P2：增强和精修。P0 并非均已在真机复现。

**定位约定**：后文 `A/` = `android/app/src/main/java/local/codex/remote/`；`D/` = `desktop/`；`R/` = `relay/`。行号指基准提交，修改后以函数名为准。链接模板：`https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/<path>#L<line>`。未标精确行号的条目是模块级目标，禁止声称已定位到不存在的函数。

### 0.4 与过去 V2 规范的关系：禁止重复重构

仓库已含 `docs/CODEX_AUDIT_AND_REBUILD_SPEC.md`、`ANDROID_UI_DESIGN_SYSTEM_SPEC.md`、`V2_COMPREHENSIVE_AUDIT_AND_UPGRADE_SPEC.md`、`V2_POWER_FEATURES_AND_DESKTOP_SPEC.md`、`V2_PREMIUM_UI_AND_STREAMING_SPEC.md` 等历史要求。新任务必须先核实现状，保留有效优化：

| 已见实现 | 不允许重复做无意义改造 |
|---|---|
| `ChatScreen.kt:304–307` 统一处理顶/横向安全区、导航栏与 IME，`ChatComposer` 未见重复 imePadding | 不再把历史“重复 imePadding”当当前已确认 bug；仅验证实际设备/insets |
| `ChatViewModel.kt:525–541` Diff 解析切到 Default，旧结果检查 source | 保留异步解析；再优化构建成本、文件列表、巨型 Diff |
| `ReplyMarkdown.kt:32–46` 后台 Markdown 增量解析；`CodeReader.kt:53–56` 后台高亮 | 不把代码高亮笼统描述为全部主线程；仅对尚存主线程路径、缓存与大块布局整改 |
| `RemoteLink.java:127–188` 网络切换策略和心跳探测；有备用路由 | 不再要求每次网络变化都强制重连 |
| `RemoteLink.java:62–72` Cipher ThreadLocal、后台出站加密；`controller.mjs:211–226` 32ms delta 合并；协议 gzip | 保留已实现节流和安全上限，基于测量做队列治理 |
| `ChatMessageList.kt:515–536` 16MiB 缩略图 LRU；`EncryptedCache.java` 加密磁盘缓存 | 不重复建设相同缓存；修补生命周期、失败可见性和清理策略 |
| `ConnectionConfig.java` 多档案，`relay/main.go` 最大 4 手机/配对的可选支持，现有审批与项目边界校验 | 不删除功能或弱化权限/防重放保障 |
| `AttachmentUpload.java` 分块 ACK、幂等预留和弱网恢复；最近提交补齐混合附件回执 | 扩展通用操作可靠性，不回退附件修复 |

---

## 1. P0：核心功能可靠性与安全边界

### REL-01 [P0/C] 普通文本消息回执丢失后可被误判为发送失败，并产生重复操作

**定位**：[ChatViewModel.kt:774–847](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/ui/chat/ChatViewModel.kt#L774)，`A/RemoteLink.java:397–428`，`D/controller.mjs:426–469`。发送创建 clientId；仅在包含附件且非队列时自动用原 ID 重试。文本在 ACK 超时后保留输入，但用户再点发送会生成新 UUID。桥接已用 ID 去重，不同 ID 不能防止重复执行。

- 影响：Windows 已接收或开始编程任务，手机却提示超时，用户重复发送，引发重复修改、重复耗时任务；无法区分未发送和已执行未确认。
- 修改：引入持久化 `OutboundOperation`（profileId、epoch、threadId、clientOperationId、method、expectedTurnId、payloadDigest、创建时间、状态）；在传输前记账；明确 `DRAFT / SENDING / ACCEPTED / UNKNOWN / FAILED / RECONCILED`。回执丢失后先用原 ID/原 epoch 查询或安全重发，不能生成新 ID。跨 epoch 不自动执行有副作用动作，要求核对。失败前确认 RPC 是否真正未发送；UI 在消息旁显示发送中/等待确认/确认失败/重试同一次操作。
- 验收：用测试代理丢弃首次 `turn/start`、`turn/steer` result 但保留桌面执行；重复点击、重连、APP 重启后原任务只执行一次；未真正送达时可重试；测试覆盖同 ID 不同 payload 拒绝。不要为真实用户启动测试任务。

### REL-02 [P0/C] 排队、归档、项目创建、审批等非幂等动作缺少统一结果确认策略

**定位**：`A/ui/chat/ChatViewModel.kt:743–748, 793–817, 669–685`；`A/ui/chat/ChatScreen.kt:348–388`；`A/RemoteLink.java:397–402`；`D/controller.mjs:430–468`。普通方法随机 RPC ID，队列分支没有持久 client ID，并被现有自动重试排除；桥接有 mutation ID 账本，但客户端缺乏跨重连复用/查询的一致机制。

- 修改：按操作分类：只读可重试；声明式状态修改先核对目标状态；审批/创建/发送等带 operationId 幂等及结果查询；队列按返回的 submission ID 核对。停止动作必须绑定预期 turn，审批绑定 request/epoch。不可在新电脑或新 epoch 自动重试。增加 `remote/operation/status` 或通过现有权威查询实现能力协商；旧桥接降级为「结果未知，请核对」，不可盲重发。
- 验收：丢 ACK、双手机同时点、同电脑重复点击、切换会话/电脑、桥接重启各一组；每次副作用至多一次；按钮直到结论明确不得表现成普通可重试错误。

### REL-03 [P0/C] 重放达到页数/条数上限时可能未完整补齐就进入 ready

**定位**：`A/WorkspaceConnection.java:317–342`；`D/controller.mjs:323–335`。桥接 `complete` 表示起始序号仍在回放窗口内，未表示该页包含所有事件；客户端在 `next < latest` 且未达 MAX_PAGES/500 条时才续页，超过上限走后续分支直接 `ready=true`。`syncError` 未显式分流；实时缓冲溢出也可能进入恢复逻辑。

- 修改：明确 `windowAvailable / hasMore / nextAfter / latest / fullResyncRequired`；核对 epoch、序号连续性；只在捕获目标水位并衔接实时缓冲后 ready。超过时间/页数/字节预算、窗口过期、next 不推进、sync RPC 错误一律进入明确的全量重建阶段，刷新目录、当前会话、待审批、队列并建立新水位；保留可阅读的过时缓存但禁止写操作。防止新事件持续涌入导致无终止同步；记录恢复原因和丢弃计数。
- 验收：1/500/501/3000+ 事件，多个大回放页，实时并发事件，epoch 变化，丢一页和重复页，断网中恢复失败。最终 transcript 与桌面一致；不存在「已连接」但历史缺项的状态。

### REL-04 [P0/R] SharedFlow 丢旧事件与缓存加载期间事件截断可能导致控制事件遗漏

**定位**：`A/data/remote/RemoteRepository.kt:114–116,223–232` 使用 `DROP_OLDEST` 的 512 事件流；`A/ui/chat/ChatViewModel.kt:415–429` 缓存期间最多 600 条，之后不再加入；有序号跳变触发 refresh，但如果最后一批恰为丢失的事件，未必立即观察到后继序号；`A/ui/home/HomeViewModel.kt:90–123`、`A/WorkspaceAlerts.kt:105–139` 也消费事件。

- 修改：权威 reducer 不依赖有损广播，按连接序号集中持久/串行归并；将 delta 文本可合并与 turn completed、approval、状态等不可丢控制帧拆开；发布给 UI 的是可重建的快照；每个 consumer 有明确 gap signal 与定时权威校验；完成通知基于 reconciled turn 状态并去重。
- 验收：人为阻塞 consumer，注入 1000+ delta+终止+审批事件，缓存读超时；无丢终止、无重复文本、无卡死运行中。断线回放后的状态 hash 与桌面一致。

### REL-05 [P0/C] 离开当前会话会清理 ViewModel、取消附件工作并删除已准备文件

**定位**：`A/DashboardHost.kt:802–824` 每次 `openChat` 先 `closeChat` / `ViewModelStore.clear()`；`A/ui/chat/ChatViewModel.kt:1022–1029` 在 onCleared 取消上传并清理 prepared；`A/DraftStore.java:62–96` 仅保存文本。

- 影响：切到另一会话、返回列表再进来时附件/引用/选定发送上下文可能丢失；上传途中导航可导致部分成功、状态未知；手机正常的多任务操作被打断。
- 修改：建立按 `(profileId, threadId)` 隔离的会话草稿与 outbox 状态仓；上传/发送由独立应用级任务协调器承载，不随单个 Compose 页面销毁；保存引用、模型/推理设置、附件元数据与安全的文件引用（不能持久化原始 URI 而不检查权限）；明确「继续后台上传 / 取消并保留草稿」。不跨电脑搬运隐私内容。未完成工作退出/移除前明确提示。
- 验收：选择 3 附件、输入、切会话、切屏、旋转、后台、杀进程再开；有可恢复状态或明确重选说明；没有静默丢输入；旧电脑任务不能误送到新电脑。

### REL-06 [P0/R] 搜索、文件预览等异步结果必须绑定电脑与 epoch

**定位**：`A/ui/search/GlobalSearchViewModel.kt:71–123` 请求生命周期未显式捕获 profile/epoch；`A/ui/workspace/WorkspaceInspectorScreen.kt:73–155` LaunchedEffect key 中没有 profileId/epoch/ready，状态由局部 remember 管理。现有 Dashboard 有部分档案校验（如 `DashboardHost.kt:306–327,594–595`），须复核全路径实际行为，不能假定所有切换都泄漏。

- 修改：统一 `PeerScope(profileId, epoch, generation)`；每个查询、文件/图片/命令预览、队列 mutation、搜索分页和审批在发出与应用时校验 scope；切档案立刻清旧数据、取消作业、拒收迟到结果。仅同档案离线缓存可显示「上次同步」；账号切换不同于网络重连。
- 验收：双电脑同名项目、相同 thread ID fixture、A 迟到响应、A→B→A 快速切换及重启；不得出现 B 页面展示 A 内容、文件或审批；UI 立即切换档案名。

### REL-07 [P0/R] 取消、超时和远程 RPC 的资源生命周期不一致

**定位**：`A/data/remote/RemoteRepository.kt:235–238` 通过 `awaitRemoteReply` 接入 `RemoteLink.call`；`A/RemoteLink.java:393–428` pending 上限 64、默认 18s/重读32s。检查 `A/data/remote/ProtocolClient.kt` 的 cancellation 与 pending 移除；区分取消本地等待与取消桌面执行。`D/controller.mjs:439` 桥接并发上限 24。

- 修改：为只读请求增加可取消句柄，取消后及时移出 pending、丢弃过期加密任务；对有副作用的请求只停止等待，不宣称已取消执行。操作优先级：审批/停止/心跳 > 发送 ACK > 当前会话 > 搜索/预取；设置合理并发上限、每类超时、统一 typed error。
- 验收：快速连续搜索、返回、切换文件 100 次，再发送/停止；pending 无长时间占满，关键控制请求不被低优先任务饿死；没有迟到 UI 更新。

### REL-08 [P0/R] 审批风险提示、操作目标和确认结果需要端到端收口

**定位**：`A/ui/chat/ApprovalSheet.kt:76–112,138–204`（折叠摘要/按钮），`A/WorkspaceAlerts.kt:79–139`，`D/controller.mjs:300–321`（允许决策、scope、原请求校验）。已有安全检查，保留。

- 修改：高风险审批明确电脑、项目/目录、请求时间、完整命令/权限范围、拒绝与批准区别、已过期/已被另一设备处理；通知默认只打开详情，直接批准必须按用户显式开启且经过风险评估、保持现有原请求 ticket/epoch 核验；无权限/未知审批类型不可兜底为允许。列表超过 20 时显示计数及完整待处理入口。
- 验收：桌面/手机同时审批、陈旧通知、锁屏、权限变更、未知 kind、断线重连。重复批准不执行新命令；原权限策略无绕过。

### REL-09 [P0/C] 会话导出可能把截断文本作为完整内容输出

**定位**：`A/Timeline.java:17,76–79` 单条文本 MAX_TEXT=131072，记录 `clipped`；`A/ui/chat/ChatViewModel.kt:165–179` 最多追溯 80 页；`A/ui/chat/ChatExport.kt:30–54` 导出按 `row.text()` 输出，无逐条 clipped/outputDeferred 注释，partial 只表达部分历史。文件变更/命令/附件亦有内容边界。

- 修改：导出显示数据范围、未加载历史、每条截断/延迟输出、附件元数据（不默认包含敏感附件正文）、当前电脑/会话时间；在线完整导出需分页/分段，明确取消和上限。可采用「快速导出可见内容」「完整导出」两模式，不将截断称为完整。
- 验收：超过 131072 字符回复、长命令输出、超过 80 页历史、离线、带附件；每一处缺失有清晰标记，导出不会触发新任务。

### SEC-01 [P0/R] 对认证与远程控制建立明确威胁模型，不弱化现有加密

**定位**：`docs/protocol.md`；`A/ConnectionConfig.java:188–268` Keystore 加密档案；`A/EncryptedCache.java:59–67` 按 key+endpoint+token 隔离缓存；`A/RemoteLink.java:264–282` 解密失败拒绝；`D/protocol.mjs` AES-GCM/gzip 上限；`R/cmd/relay/main.go:38–43,344–379` 队列/连接边界。已存在多重防护，未观察到真实凭据外泄。

- 修改/验证：公网只允许 WSS，有效证书，不添加 trust-all；LAN 私网限制、挑战认证与降级规则；二维码/剪贴板 token 默认隐藏、不写日志、不发送到分析服务；协议版本/能力不匹配提示；撤销配对后旧手机无法使用；密码/密钥轮换；同配对多手机是共享信任域，明确提示而非宣称每手机隔离。对端输入限制、压缩炸弹、帧重放、恶意路径、超大 JSON、Unicode 与命令参数做 fuzz；不把任意 shell RPC 暴露为通用远程执行。
- 验收：安全回归（错误证书、非私网明文、错误 token/密钥、过期请求、跨档案请求、重放、文件链接/目录穿越等）均拒绝；正常配对与原 Codex 权限照常工作；只使用合成数据。

---

## 2. P1：移动端显示、UI/UX 与操作友好度

总原则：保留现有 Compose / CodexTheme；同一交互使用相同组件与状态，不额外造大量卡片。设计更接近 ChatGPT/Codex 移动端的信息密度：正常阅读优先、操作随手可达、风险操作明确、技术信息按需展开。不要只改配色或复制桌面布局。以下多数视觉条目尚未真机复现，必须先截图建立 baseline。

### UI-01 [P1/R] 窄屏与键盘弹起时，输入栏被多种横排控件挤占

定位：`A/ui/chat/ChatComposer.kt:145–249,253–259,278–310`；`A/ui/chat/ChatScreen.kt:304–345`。一行中可能同时出现附件、文字输入、停止、插队、排队；上方还有模型/队列/模板、引用、附件、上传进度，再叠加审批卡和 IME。42dp 快捷操作和 36dp 模板图标的视觉尺寸较小，实际有效触控区需通过语义/截图验证。

实施：默认只保留附件、文本、主发送；运行中使用清晰的主操作+发送方式选择（文字标签或上拉菜单），停止在工具栏或独立紧凑按钮，避免挤压文本。模型/推理/速度作为可点击紧凑状态条；附件和引用可折叠，上传进度明确。320/360dp、fontScale 1.3/1.5 需自动换行/分行。键盘打开时保留至少可读消息区域，不固定叠加多层 sheet。

验收：320/360/393/411dp，中文长模型名，6 附件、引用、审批、正在运行及键盘同时出现；文字输入区可操作；控件不重叠、不被系统栏遮挡、无横向裁切；最低 48dp 触控目标，实际布局与 accessibility bounds 一起检验。

### UI-02 [P1/E] 消息发送状态、禁用原因与离线写草稿

定位：`ChatComposer.kt:121–125,221–245`，`ChatScreen.kt:327–345`。当前 canSend 根据 ready、能力、运行状态变化，运行时可用按钮随条件出现。对用户显示「为什么不能发」而不是消失或只变灰。

实施：输入区一直可编辑；离线草稿保留，发送按钮明确提示「电脑离线」「正在同步」「附件准备中」「当前会话不支持排队」。错误贴近发送位置，消息本地乐观占位显示发送/待确认/已送达。区分对方在运行、正在生成回复、等待审批、暂停、失败。不要把未同步缓存当最新。

验收：所有状态均有文字+图标，屏幕阅读器读出原因；点击被禁用的功能有可理解说明（必要时用旁边的帮助动作）；不误报发送成功。

### UI-03 [P1/R] 键盘、输入法和发送行为需完善

定位：`ChatScreen.kt:119,306–307`，`ChatComposer.kt:139–143,196–218`。已只见一处主 IME padding，已有按配置隐藏键盘逻辑，不重复实施 V2。验证拼音组合、候选、语音、长按编辑、光标、中英文切换和系统返回。

实施：明确可配置「发送后保留键盘」；默认保留连续对话场景的键盘或沿用户既有设置；发送失败/验证不通过不强制隐藏。多行编辑允许换行，提供展开为全屏编辑、字数提示与超限拒绝提示，不静默 `.take()`。支持复制粘贴大文本、代码和 emoji，避免在 UTF-16 surrogate/组合字符中截断。焦点回到输入栏时不跳消息位置。

验收：Gboard/系统输入法/中文输入法，长按选区、IME 动画、连续发5条、旋转、表情、粘贴超限、软硬键盘；输入不丢、不跳光标。

### UI-04 [P1/C] 对话、活动、Diff 切换可能销毁滚动位置/阅读状态

定位：`ChatScreen.kt:313–324` 按 tab 条件组合；`ChatMessageList.kt:165,195–209` 使用局部 lazy list state 与部分 rememberSaveable；`DiffScreen.kt:53–55` 以 latestTurn 控制展开；`DashboardHost.kt:817–824` 关闭会话清 VM。不能把「已有 rememberSaveable」视为所有切换都能恢复。

实施：按电脑+thread+tab 保存稳定锚点（rowKey、offset）、用户展开状态、代码查看位置，适配分页和历史重排。Tab 切换保留状态而非强制保活所有重型 Composable。会话重进恢复上次阅读位置，并提供跳到最新按钮；用户主动跳历史不抢回底部。

验收：长对话在中间、活动展开、Diff 文件内，互切三次后锚点偏差不超过一行；跨会话和旋转恢复一致；新消息不打断阅读。

### UI-05 [P1/R] 流式跟底、历史加载与手动阅读可能发生跳动

定位：`ChatMessageList.kt:227–299,366–398`。已有 drag 停止自动跟随、anchor 恢复和跳最新，不建议推倒重写；当前 tailRevision 包含 listItems，`moveToEnd` 仍反复触发布局/滚动，跟底状态主要依赖拖拽和阈值。

实施：用明确 `FOLLOWING/READING/JUMPING/RESTORING` 状态机，任何手动阅读（无障碍、鼠标滚轮、键盘、长按选择等）暂停跟随；仅新内容/高度变化且仍 nearEnd 时滚动；节流至帧边界，避免动画堆叠。历史加载使用 row key+offset，loading/footer 高度变化不跳。顶部标题点击避免意外从底部跳到开头；提供明确操作。

验收：流式长段落+表格+代码，在底部/中间/拖拽/加载历史/键盘弹出/转屏，连续 1000 delta 无抢滚动、无明显抖动；用屏幕录像及 frame trace 验证。

### UI-06 [P1/C] Markdown 首次解析期间显示空白，占位缺少内容反馈

定位：`ChatMessageList.kt:324–329` AwaitingReply 只放 minHeight 24dp 空 Box；`ReplyMarkdown.kt:110–128` 解析前使用该条目。

实施：优先显示安全的纯文本渐进预览，或有文字的「正在排版」占位；异步解析完成平滑替换且保留选区/锚点。异常回退为纯文本，有重试，禁止永久空白。Markdown 支持矩阵明确（标题、段落、链接、引用、嵌套列表、任务框、表格、代码、数学、图片等按实际能力）；未支持语法可读回退，不吞内容。保留流式显示，不等整段结束才显示。

验收：50KB/130KB 文本、不闭合 fenced code、表格中断、多语言/emoji、网络中断；首字可见且无空白闪烁，不输出乱码。

### UI-07 [P1/E] 富文本阅读能力：代码、数学、表格、可复制内容

定位：`A/ui/components/MarkdownDocument.kt` 自定义解析；`MarkdownRenderer.kt:231–286` 表格预览13行与全屏；`A/ui/components/CodeReader.kt:49–85,118–152` 已有折叠、全屏、查找、复制。不要重复造已有功能。

实施：对照真实 Codex 回复建立 golden fixtures（嵌套列表、转义竖线、表格宽列、CJK、链接、行内/块 LaTeX、HTML、图片、混合代码）。数学显示为可读公式或明确源码回退，禁止加载执行任意 HTML/JS。表格支持横向滚动、全屏、复制 TSV/Markdown；长代码默认折叠并展示真实行数、语言、文件名/路径、复制全部/复制选区、换行、行号；全文可选择时保留操作；超大内容提供分页。

验收：与 golden 文本逐字符比较，未支持语法也不丢；表格 100×15，代码 5,000 行，能够查看末尾并复制实际已加载内容；不会把未加载部分标为全部。

### UI-08 [P1/R] 图片、截图、附件预览与压缩质量反馈

定位：`SessionAttachments.kt:159–197` 原图采样至约1400px、多个 JPEG 质量阶梯与继续缩小；EXIF 仅处理 6/3/8 旋转；`ChatMessageList.kt:501–536` 方形裁切和缩略图缓存；`DesktopImageDownload.java`、协议截图上限 2MiB。

实施：为图片/文档区分原始与压缩尺寸/大小、显示压缩后预览及明确的限制；优先文档/代码截图清晰度，若协议暂不支持原图，可选以受支持的文件方式发送或说明；正确处理 EXIF 1–8（镜像含组合变换），透明 PNG 保真或提示转 JPEG 的影响。支持双指放大/拖动、适屏/原尺寸、错误重试、下载/分享前确认；无缩略图不能直接永久禁用查看原图。

验收：高分辨率代码截图、小字、透明图、方向1–8、超限/损坏图、HEIC 等不支持格式；图像不倒置、不静默降质/丢内容；查看大图内存符合性能目标。

### UI-09 [P1/E] 会话首页信息密度和列表筛选

定位：`HomeScreen.kt:115–206`，`SessionRows.kt:211–251`，`HomeViewModel.kt:143–158`。当前已有目录/运行/归档、最近项目与侧滑操作。不要将所有项目重复堆到首页。

实施：顶部固定当前电脑、连接状态和快速切换；默认优先最近/运行中/待审批，根据原桌面目录保持项目归属。列表显示会话标题、简洁预览、最后更新、运行状态，长标题可展开或二级详情。过滤和搜索入口可发现，区分桌面目录与本地筛选，不将无匹配误判为无会话。空态给出连接、创建、清筛选的正确动作。支持侧滑和长按等替代入口，禁用不可用操作附原因。

验收：0/1/100/800+ 会话、同名会话、多项目/归档、无网，用户最多两步进入常用会话或待审批会话；切筛选保持对应滚动位置。

### UI-10 [P1/R] 目录折叠和首页列表恢复需要按电脑/过滤器保存

定位：`HomeScreen.kt:120–125,158–160` folderExpansion 为 rememberSaveable，列表 state 按 filter/project/query key 构建；`DashboardHost.kt:594–595` 有 profile 专用 homeScope。验证恢复边界，不宣称已观察到混淆。

实施：存储 profileId+目录稳定节点 ID+筛选条件的折叠和 anchor；项目改名、增量树变化、移除节点时修复无效键；目录真实排序优先，不擅自将桌面手动排序改为字母序。搜索输入时保留原列表位置，清除后恢复。

验收：桌面调整目录排序、重命名、删节点、切电脑、旋转、进出聊天；原目录语义保留。

### UI-11 [P1/E] 全局搜索体验：结果数量、搜索范围与定位

定位：`GlobalSearchViewModel.kt:18,53,71–123`（全部/仅归档、270ms debounce、活跃/归档并发、最多160结果）；`GlobalSearchScreen.kt:102–105,120,146–151`；`NavigationDrawer.kt:149–156` 本地匹配最多8条。

实施：明确区分「当前会话内容」「当前电脑所有会话」「项目/标题快速过滤」，显示搜索范围与命中片段高亮；优先相关性/时间排序可选；项目、运行状态、时间、是否归档过滤，打开结果后定位匹配条目（服务端有定位字段才使用，不伪造精确定位）。无网时本地已缓存内容搜索明确标「离线范围」。支持取消/重试/无结果解释和继续分页。

验收：中文、英文、代码、特殊字符、慢网、切设备、重复 query、超过160结果；不显示错误电脑旧结果，命中位置正确或明确仅能打开会话。

### UI-12 [P1/C] 全局搜索一侧失败导致另一侧有效结果一起丢失

定位：`GlobalSearchViewModel.kt:89–111` 普通 `coroutineScope` 下活跃、归档并行，一侧抛错使整体失败，且硬截断 160。

实施：按范围独立分页状态/错误；`supervisorScope` 或分别捕获错误，保留成功结果，支持对失败来源重试；缓存 query 与 scope、分页 cursor 循环保护；达到产品上限时显式提示并提供进一步过滤，不虚称全部。取消过时 RPC，确保结果不闪空。

验收：活跃查询成功、归档超时及反向；可看成功项和部分失败标记；重试只补失败部分，结果不重复、不超界。

### UI-13 [P1/E] 配对首次使用流程过于技术化的风险

定位：`PairingScreen.kt:143–153,165–241,257–321` 已有扫码、剪贴板、配对文件、手动地址/Token/密钥、诊断。

实施：首屏主按钮「扫描电脑上的二维码」，其次「导入配对文件」，手动配置放高级设置；在同屏给出电脑端打开扫码入口的简短说明。扫码后先校验格式、检测路由/认证/桌面在线、版本能力，分步可视化；失败解释是中转、认证、密钥、桌面 offline、同步还是不兼容，而不是单一「连接失败」。支持取消、修改、重试和复制脱敏诊断，不展示凭据。换电脑保留原档案，不要求重新输入。

验收：首次用户不读 README 能连接测试电脑；错误二维码、错密钥、WSS 证书失败、LAN 地址不通、备用路由各有明确指导；成功后三步内进入最近会话。

### UI-14 [P1/E] 连接状态和诊断分层

定位：`A/data/remote/RemoteRepository.kt:155–189`，`RemoteLink.java:127–188`，`PairingScreen.kt:320`，`HomeScreen.kt:240–269`。

实施：全局统一状态语义：未配对/连接中/认证/中转在线电脑离线/同步中/可用/断线重连/被拒绝；显示主机名、最近成功时间、LAN/WSS、延迟，避免在主界面展示技术错误堆栈。缓存展示需带上次同步时间；高级页提供近10次连接转移、状态原因、脱敏版本信息和复制诊断。手动重连需节制，不与自动恢复互相打断。

验收：状态顺序与底层一致，RTT 标为「中转 RTT」而非消息响应时间；能根据故障采取下一步行动；拒绝状态不无限转圈。

### UI-15 [P1/E] 会话活动、任务进度与错误定位

定位：`A/ui/chat/ActivityTimeline.kt`，`ChatMessageList.kt:339–359`，`ChatScreen.kt:313–323`。现有 conversation/activity/diff 三视图。

实施：主对话默认仅展示必要的执行阶段、进度、关键文件/错误；活动区展开详细命令、工具参数、输出、耗时、退出状态、可复制错误；区分推理摘要（仅显示服务端提供的合法摘要）、工具运行、等待用户、完成、失败、取消。未知总进度不用伪百分比。失败从对话一键跳对应活动/文件；当前 turn 与历史 turn 分离；不遗漏真正需要人工决定的请求。

验收：一轮10+工具、多个命令、失败退出、等待审批、用户中断、桌面继续工作；用户能看出进行到哪里以及失败原因，不需要来回切三个 tab 才能判断。

### UI-16 [P1/R] Diff 页面大文件/长行及变更摘要的可读性

定位：`DiffScreen.kt:53–89,102–143,176–180`（横向滚动、宽度估算最多1400字符、按文件展开）；`SessionDiff.kt`；`ChatViewModel.kt:525–541`。

实施：文件增删/重命名、二进制、无补丁、截断、生成文件、当前轮/累积变更明确；按路径搜索与筛选、折叠全部、文件级统计；hunk 级懒加载、长行水平滚动或可选换行、双列仅大屏；增加行号、复制选区和跳转源文件。避免同时 composition 所有行。无写入能力时显示只读，不提供假「撤销某行」。

验收：100文件、5000行、超过1400字符单行、中文路径、rename、二进制、补丁过大；能查看任意支持范围内的行，截断有提示，不卡主线程。

### UI-17 [P1/C] 工作区浏览存在显式尺寸限制与分页导航缺口待核对

定位：`D/workspace.mjs:151–153,192,234,372` 256KiB 文件上限、120条目录页、回复预算190000字节；`A/ui/workspace/WorkspaceInspectorScreen.kt:105–155` 200行读文件。不是「已发现大文件漏洞」，而是现有功能限制。

实施：服务器分页保留路径安全；大文本可按范围流式读取（新增协商能力、限额及文件 revision，旧协议明确上限），二进制只显示元信息；目录分页去重与 cursor 重复保护，返回时恢复滚动；文件名/路径可复制；全文查找与按行定位、长行显示。Git 状态区分暂存/未暂存、ahead/behind、未跟踪、历史只读，显示 truncated。取消和网络变化后保留已有列表并重新校验。

验收：大目录、200+行、257KiB 文件、文件变更中分页、两个根同名、中文和空格路径、断线；无越权，错误明确、位置不跳。

### UI-18 [P1/E] 错误信息统一与空态、加载态、成功态设计

定位：`HomeScreen.kt:127–151,181–196`，`ChatScreen.kt:217,325`，`WorkspaceInspectorScreen.kt:153–155`，`GlobalSearchViewModel.kt:110–111`，`ChatViewModel.kt:1019–1020`。

实施：用 typed `UiError`（范围、代码、是否可重试、用户文案、诊断ID）而非不同原始 exception message。区分初次加载 skeleton、刷新保留旧内容、分页底部状态、离线 stale、权限不支持、服务不兼容、操作未知。重要错误常驻/可关闭，不只短暂 Snackbar；不重复弹窗。成功状态和错误状态可访问，不靠颜色。

验收：模拟所有 RPC 错误、空结果、协议错误、限流、超时、服务拒绝；同类错误在首页/聊天/搜索/文件表现一致，用户知道下一步。

### UI-19 [P1/R] 字体、对比度、触控、颜色及无障碍

定位：`A/ui/theme/Type.kt:16–47` 正文15.5sp/行高24，普通正文14.5sp，元信息12sp，代码12.5sp，阅读缩放只作用部分样式；`ChatComposer.kt:253–259,278–309`；`ApprovalSheet.kt:197–204`。

实施：设计 token 固定语义（背景/层级/文字/状态/Diff），浅色、深色跟随系统；正文可调 15–19sp、代码单独可调，保留 Android fontScale；元信息可读、控件实际触摸区 >=48dp；图标有 label，选中/禁用状态可读，TalkBack 焦点顺序合理，错误/状态适度 liveRegion；正常正文/图标对比 WCAG AA 目标（正文 4.5:1、大字3:1、必要图形3:1）。避免颜色单独表达审批风险或 Diff。

验收：fontScale 1.0/1.3/1.5/2.0，系统显示缩放、深浅主题、高对比、TalkBack/键盘；关键操作不裁切且可访问。以实际语义树和截图为准。

### UI-20 [P1/E] 大屏、横屏、折叠屏与单手体验

定位：`DashboardHost.kt:670–674` >=840dp 的双栏及固定340dp 首页；`ChatScreen.kt`、`PairingScreen.kt`、`WorkspaceInspectorScreen.kt`。

实施：适配 compact (<600dp)、medium (600–839dp)、expanded (>=840dp)，根据可用宽度而非仅物理设备。双栏分配弹性宽度并防止 IME 缩窄右栏；横屏不让审批/输入/工具层耗尽高度；折叠屏不跨铰链放关键操作；返回遵循 sheet→详情→会话→首页→退出。高频按钮单手底部可达，支持预测返回，禁止因旋转重复发 RPC。

验收：320dp、393dp、600dp、840dp、平板、横屏、分屏、旋转；视觉和操作一致、滚动/草稿保留。

### UI-21 [P2/E] 组织模型、推理强度、速度、队列、模板等高级功能

定位：`ChatComposer.kt:271–310`，`ChatPickerSheets.kt`、`ChatQueueSheet.kt`、`ChatProductivity.kt`、`ChatActionsSheet.kt`。当前功能较完整，目标是降低认知负荷。

实施：高频「发消息/停止/审批/附件」直达；模型、推理强度、速度归为一个易懂设置面板，展示当前生效项和桌面继承；队列具备顺序、进度、编辑/删除/移首、失败提示；文档队列限制有原因和替代路径；低频功能（审查、分支、整理上下文、移动、归档）在更多菜单按类别组织。模板使用前预览、不自动发送；清空/覆盖已有草稿前提示。危险操作二次确认，普通操作不滥用确认弹窗。

验收：新用户不查说明即可找到发消息/停止/查看变更/待审批；常用操作不超过2步，低频不超过3步；旧功能无回归。

---

## 3. P1：性能、长对话、内存与资源消耗

### PERF-01 [P1/C] 流式更新仍有整列表构建和多次线性扫描

定位：`A/Timeline.java:90–141` render 缓存存在但每次 `view()` 新建全部 rows；`ChatViewModel.kt:501–520` 48ms 发布；`ChatMessageList.kt:166–203` 每次 rows 变动重新分组、过滤、map、搜索；`ReplyMarkdown.kt:90–130` 根据完整 entries 重建 listItems。

实施：先 profile：trace reducer、timeline.view、conversationEntries、listItems、layout；以稳定不可变条目 ID/revision 为单位更新；按 turn/item 增量索引和分页窗口，已完成行保持引用不变，streaming tail 独立 state；将可安全后台计算的派生映射移出主线程。避免对整个 list `equals`、频繁新建 Set/Triple/列表触发全屏重组。保证 delta 归并顺序、完整性和 UI 合成正确；不要只把 48ms 改为更长来掩盖卡顿。

验收：1k/5k历史项、20–60次delta/s、并行工具事件、10分钟，非尾部稳定项不持续重组，记录 p95 reducer/frame cost 与 dropped frames；达到第6节目标。

### PERF-02 [P1/C] Home 目录和待审批变化触发重复 JSON 转换/全量 normalize

定位：`HomeViewModel.kt:63–87` `combine(catalog,pending)` 后即重新解析 threads/archived/projects 并 normalize；`RemoteRepository.kt:203–219,241–242` snapshot JSON 字符串；`HomeViewModel.kt:45–50,116–118` 对全列表 map 更新单条预览/状态。

实施：保留传输层 JSON 边界，但在数据层解析成 typed immutable models；目录 revision 与 thread revision 分离，pending 变化仅更新对应项；用索引更新和持久集合；昂贵排序/过滤/normalize 在后台，不在主线程每次审批时重建全树。首页只订阅自己所需字段。

验收：800会话、每秒10状态变化、审批出现/消失，测量分配量、重组次数、主线程耗时；无排序抖动、数据一致。

### PERF-03 [P1/C] 少量 Markdown 路径和 inline spans 仍在 Compose 主线程计算

定位：`MarkdownRenderer.kt:83–85,174` 的 `remember { document.update(source) }` 与 `spanMarkdown`；`ChatMessageList.kt:345–347` Original 路径调用 MarkdownRenderer。短历史回复目前可能走这条路径；不能笼统说所有 Markdown 都在主线程。

实施：统一预解析/render model，缓存 key 基于稳定 rowId/revision/theme（尽量结构与主题分离），解析/词法在 Default，UI 仅进行必要 AnnotatedString 构造/布局；对短文本直接文本渲染或测量后设阈值。长流式缓存保留 settled blocks，解析尾部有界；加 cancellation/yield；无 Markdown 块时纯文本回退。

验收：对比短历史滚动、长 CJK/代码/公式、连续流式变化，主线程没有超过帧预算的解析尖峰；内容 golden tests 通过。

### PERF-04 [P1/R] Markdown 缓存单 Mutex、单条超大内容及 eviction thrash

定位：`ReplyMarkdown.kt:14–16,24–47` 16 replies / 768000 字符，所有 prepare 通过一个 mutex 串行且在锁内切 Default；超过预算时如果只剩当前项可 break，保留可见项也存在被迫淘汰。`ChatMessageList.kt:227–230,326` 批量与可见项准备并存。

实施：按 row revision 去重请求、可见/流式优先；避免旧任务阻挡当前首字；限制任务数和单条大小，过大以流式分块/占位回退；缓存大小按真实字节/对象或可测近似，eviction 不使可见内容闪白。取消任务必须安全，不提交陈旧 revision。

验收：屏幕上下快速滚动30条长回复，同时末尾流式；没有连续 cache miss 闪白、没有 OOM、没有旧结果覆盖新回复；记录 hit ratio 和延迟。

### PERF-05 [P1/R] 大代码块、高亮与 Diff 展开可能造成高布局成本

定位：`CodeReader.kt:53–85` 已后台 `syntax.update`、折叠22行；`DiffScreen.kt:176–180` 长行布局；`CodeSyntax.kt`、`SessionDiff.kt`。检查取消重启时同一个语法状态实例是否并发访问（待验证）。

实施：后台解析产出稳定行 tokens，按可视范围惰性渲染，超长行切片与最大布局宽度；大文档语法高亮降级可配置，不影响全文复制。Diff 文件、hunk、行均按需加载；全文搜索后台+防抖；大输出禁止放进单一巨大 Text。

验收：5k/20k 行 fixture 和 100文件 diff；展开/收起、换行、搜索、缩放时无 ANR，支持末行访问，内存有上限。

### PERF-06 [P1/R] 网络帧处理主线程积压与过高的消息大小边界

定位：`RemoteLink.java:55,264–282,389–445` 接收在 WebSocket callback 解包后每帧 `main.post`，出站单线程 executor；`desktop/protocol.mjs:7` plainLimit 680000；`relay/main.go:38–43` wire 上限8MiB、队列16MiB。Android 外层字符串上限16MiB 与其他层不同，需按真实协议和字节单位核对，不直接放宽。

实施：显式有界 inbound/outbound 队列和背压，合并相邻 delta 而不乱序，关键控制优先；接收验证、解压和解码在后台串行；只在主线程提交合并后的不可变状态。出站加密队列允许取消过期只读 RPC；传输上限统一并在版本协商下校验字节与 base64 扩张，不破坏 AES-GCM。记录 queue size、decode time、drop reason；测试最大合法帧。

验收：高频消息+多个文件传输+网络抖动，关键控制响应不饥饿；合法上限通过，畸形/超大帧拒绝且不进入大内存循环。

### PERF-07 [P1/C] 磁盘缓存写入失败不可见，内存 dirty 已清除

定位：`EncryptedCache.java:91–100,153–169` `write` 无回执，超限/异常返回 false 或吞异常；`ChatViewModel.kt:247–265` flush 前清 dirty；`DraftStore.java:76–95` 相同模式。缓存阈值2MB/record，12 chats/10MB（`EncryptedCache.java:37–39`）。

实施：缓存写 API 返回 typed success/failure/tooLarge（不泄漏内容），合并最新待写版本；失败保留 dirty、有限退避重试，必要时精简缓存/分页；区分可丢读缓存和不可静默丢草稿；缓存变更/禁用时取消旧写并清理。不要无限扩大磁盘占用。以真实 byte size 而非 UTF-16 字符数估算。

验收：磁盘满、Keystore 失败、记录超限、进程被杀、切换档案、重复写；旧版本不会覆盖新版本，保存失败有提示或可恢复机制。

### PERF-08 [P1/R] 缓存构建仍可能占用主线程与大量对象

定位：`ChatViewModel.kt:253–256` 先在主线程 `timeline.snapshot()`/history checkpoint；`Timeline.java:195–216` 截取 rows/文本；`EncryptedCache.java:43–48,91–100` 单 I/O executor。加密和序列化已经后台，但 snapshot 创建、复制、重放和 IO 队列需量化。

实施：使用不可变 reducer checkpoint，分离高频实时变化与低频持久化，按已完成 turn/变化增量写；对 cache write 合并/限速，草稿优先；通过 trace 观察 cache load/restore 和 GC；不得把可变 Timeline 直接交给多线程导致竞争。

验收：长对话连续流式10分钟且每秒用户输入；无周期性卡顿，保存耗时/队列深度可测，后台回前台无明显冻结。

### PERF-09 [P1/C] 草稿容量与保存策略会无提示淘汰旧草稿

定位：`DraftStore.java:18,62–99` MAX_DRAFTS=20，400ms debounce，快照总字符预算，超预算条目跳过；`ChatViewModel.kt:182–195` 文本保存。

实施：草稿与历史缓存不同等级，逐会话加密存储、记录持久化状态和附件引用、最近编辑索引，使用合理总配额与显式清理入口。超过上限禁止无提示丢未发送内容；重要状态变化立即排队持久化，取消/退出时 flush，异常可感知；避免对每个字同步磁盘写入。

验收：21+草稿、大文本、低磁盘、快速后台、进程恢复；未明确删除的有效草稿保留或明确提示，不跨电脑读取。

### PERF-10 [P1/R] 缩略图与附件内存、缓存生命周期

定位：`ChatMessageList.kt:515–536` 全局16MiB LRU，key 每次 SHA-256(data.toByteArray)，缓存缺失时 Base64 解码；`SessionAttachments.kt:165–197` 采样、反复 JPEG 编码；`Timeline.java:122–125,691–692` data URI 保留限制。

实施：按 mediaId/revision/digest 索引，避免每次重建完整 Base64；合并并发相同解码，后台做采样，清空配对关联的媒体缓存（全局缓存可按 scope/生命周期分区，避免误读和长期驻留）；针对低内存通知修剪，取消预览回收 bitmap；附件准备限制并行和临时空间。

验收：连续查看100张图、来回切换、低内存、切电脑/移除配对；heap 稳定，无大 GC 峰/OOM，重复打开明显更快，隐私清理有效。

### PERF-11 [P1/E] 分块附件传输效率与进度反馈

定位：`AttachmentUpload.java:13–14,45–86` 重试/自适应 chunk；`ChatViewModel.kt:778–779,864–873` LAN 使用协商 chunk，公网最多64KiB；`desktop/operations.mjs:35–46` 32MiB单文件/64MiB合计，`uploadIdleMs=10min`。目前已有续传；公网 stop-and-wait 的潜在 RTT 开销须量测（例如每个 chunk 必须 ACK 的情况下，吞吐受 chunk/RTT 限制）。

实施：先记录 RTT、吞吐、每块耗时/重传次数，再根据实际协议能力做自适应块、有限滑动窗口（需新增有序/去重协议并兼容旧版）、resume offset/hash 校验、后台/前台统一状态、进度分阶段「读取/压缩/上传/桌面确认」。取消立即停止本地任务和服务端预留清理。不要靠任意增加并发而挤占实时聊天/审批。

验收：1/8/32MiB，LAN/公网/延迟200ms/丢包3%/切网，重连继续同 uploadId，文件 hash 一致，内存有界。UI 进度不会静默归零或卡住，失败原因可理解。

### PERF-12 [P1/R] 前后台、轮询、心跳和电量消耗

定位：`HomeScreen.kt:130–135` 30s时钟；`ChatMessageList.kt:402–409` thinking 每250ms刷新秒数；`MainActivity.kt:31–48` 背景连接启动；`BackgroundConnectionService.kt:27–63`；`RemoteLink.java:151–185` 心跳。

实施：UI 时钟按实际显示粒度（秒/分钟）更新且只在可见时运行；后台无 Compose 绘制；按前台/活跃任务/空闲/省电模式定义连接策略，不能为了省电漏审批。显式生命周期与「后台保持连接」设置：仅必要时持久服务/网络；Doze 下恢复并验证。测量电流、数据用量、CPU、wakeups，不凭经验固定间隔。

验收：前台对话30min、后台任务30min、空闲1h、锁屏/Doze、通知关闭；与 baseline 比较电量、流量、CPU。正常连接/审批/完成事件不丢，后台策略可见。

### PERF-13 [P2/E] 冷启动、包体与启动优化

定位：`MainActivity.kt:22–49`，`WorkspaceConnection.java:85–125`，`ConnectionConfig.java:199–268` 同步 Keystore/SharedPreferences，`android/app/build.gradle` 当前未见 release minify/shrink 配置；项目已有 debug 与签名构建脚本。

实施：用 StartupTimingMetric 区分进程启动、首次绘制、缓存可见、网络可用；将非必要 Keystore 解密/目录 IO 移到安全后台，先渲染骨架或缓存，不阻塞首屏，所有档案操作串行化；慎用 Baseline Profile 和 R8/资源压缩，建立 keep rules 与 release 回归，替换过重的 icon 依赖只在测量有效时。签名兼容原 APK，不卸载原 APP 清数据来规避迁移。

验收：冷/暖启动至少20次，报告 p50/p95、APK 大小、内存；发布版扫码/序列化/通知/文件 Provider 等无回归。

---

## 4. P1：连接、同步、后台通知、兼容性和隐私

### CON-01 [P1/R] 心跳、网络切换和主备切换需覆盖实际掉线时序

定位：`RemoteLink.java:127–188,203–212,455–476`；`WorkspaceConnection.java:94–125` onLost 仅更新网络引用，onAvailable/Capabilities 触发探测；主备切换已有实现。

实施：测试 Wi-Fi→移动网络→Wi-Fi、VPN/Tailscale、局域网无公网、网络仅可用但不可达、DNS/TLS 失败、桌面休眠；区分路由在线与桌面在线、同步 ready；回切健康主路由避免中断进行中的上传/发送 ACK，增加滞后阈值和防抖。必要时保留已有健康连接，不频繁强制重连。观测真实路由、切换原因、恢复时间。

验收：每场景10轮；没有重连风暴，无重复副作用，回网后完整恢复；没有将对端离线误报为身份拒绝。

### CON-02 [P1/E] 同步完成度、目录/历史分页与缓存一致性

定位：`WorkspaceConnection.java:28–30,657–707` MAX_THREADS=800、MAX_PAGES=16，目录 fallback 逐页加载；`SessionHistory.kt:137–225` 分页、自适应 limit、gap checkpoint；`HomeViewModel.kt:187–208` 归档分页。

实施：明确区分本地已缓存和远端总量/是否还有更多；当目录超过上限显示「只加载部分」及继续加载/搜索入口；避免查询范围隐式截断；cursor 停滞/重复、数据插入/删除时稳定分页与去重。增量失败后 full snapshot 对比 revision；从前台、重连、切换会话验证历史新旧锚点。

验收：大于800会话/16页、200+轮历史、归档、目录重排、重复/失效 cursor；不假称全部同步、不错误清空列表。桌面与手机对齐。

### CON-03 [P1/R] 桥接版本、Codex 原生能力和旧客户端的兼容性

定位：`D/controller.mjs:397–405` `protocol:1`、methods/features；`D/operations.mjs`；`A/data/remote/RemoteRepository.kt:191–200`；`README.md` Windows Codex/Node22+/Go1.26 要求。

实施：维护 capability matrix，UI 不展示无法使用的动作或给出说明；原生方法拒绝/未实现时更新能力、禁用相应功能，而不是重复报错。版本状态显示 Android/bridge/relay/协议及最低可用版；不直接升级正在运行的真实 bridge；支持当前和前一正式版本（明确最低组合），新增字段向后兼容。验证 Microsoft Store 及用户实际使用的桌面发行形态，按官方支持接口接入，不能依赖未经确认的 UI 内部实现作为唯一数据源。

验收：旧 bridge+新 APP、旧 APP+新 bridge、功能协商缺失、Codex 版本变化、官方 app 重启；核心聊天与审批不降级出错。

### CON-04 [P1/C] 后台服务被系统杀死后不是自动恢复策略

定位：`BackgroundConnectionService.kt:27–54` `START_NOT_STICKY`；`MainActivity.kt:31–48` 只在 RESUMED 内尝试启动；Android 13+通知权限等边界。不能保证后台常驻或所有 OEM 都不杀进程。

实施：定义可保证的行为和限制：后台开关、服务已运行/被系统限制、通知许可、最近在线；合规使用 FGS，用户主动停止/系统杀死/force stop 不绕过系统。必要时使用允许的生命周期恢复方案并在重开时对账；提供 OEM 省电设置说明而非强制要求关闭所有保护。后台开关关闭是否应主动断开闲置 socket 需产品决定并实测。

验收：Android 26/29/33/34/35+、不同 OEM、锁屏、切任务、系统回收、通知权限拒绝；不产生崩溃或误导性的「始终在线」承诺。

### CON-05 [P1/R] 任务完成通知依赖实时流，重连/切账号需去重与补偿

定位：`WorkspaceAlerts.kt:74–76,84–139` 事件流收集，摘要 map 以 thread+turn，待审批 take20；完成通知在 visible 时跳过，依赖事件 epoch 检查。

实施：按 profile/epoch/thread/turn 键记录已通知状态；重连后用权威 turn 状态补偿未处理的完成/失败，避免恢复时给用户爆发旧通知；账号切换清理旧摘要，锁屏隐私默认打开、公开版本无正文。通知点击跳精确会话；权限关闭时首页徽标仍完整可用。取消/中断不误报完成。

验收：锁屏任务完成、断线期间完成、两台电脑相同 ID、任务失败/中断、重复回放、撤销配对、通知已过期；通知正确、不泄漏、不重复。

### CON-06 [P1/E] 多设备同时操作的一致性与误操作防护

定位：`relay/cmd/relay/main.go:38–43,297–304,344–379` 可选多手机转发；`D/controller.mjs:426–469` ID 去重；`ChatViewModel.kt:727–791` turn 检查。保留现有上限和配对信任域。

实施：在手机/平板/桌面同时编辑任务时展示真实当前状态；发送/插队必须带预期 turn 或状态版本，stale 请求明确提示；审批原请求只消费一次；队列顺序冲突重新获取，不按旧快照覆盖其他设备新项。桌面原生操作是权威；不要求所有手机长期保持同一 UI 状态。

验收：两个手机+Windows 并行开始、停止、插队、审批、归档、队列调整；不同 ID 的真实冲突按明确规则处理，无误送到另一轮。

### CON-07 [P1/C] 档案读取/解密失败被表现为没有档案

定位：`ConnectionConfig.java:261–268` `list` 捕获任意 Exception 返回空列表，`load` 返回 null；`199–207` 同步 commit。

实施：typed load result：从未配对、迁移失败、Keystore 不可用、记录损坏、用户撤销、读取成功分开；保留加密旧记录以供安全恢复，提示修复/重新配对，不自动擦除。档案 CRUD 串行后台，完成后原子更新 UI，失败不让 UI 切到不存在的档案。不能把错误内容/密钥打印出来。

验收：损坏密文、Keystore reset、旧档案迁移中断、写入失败、16台上限、重命名、删除非当前档案；错误清楚，旧数据保留且不错误解密。

### SEC-02 [P1/C] 临时上传文件与导出 Markdown 以明文缓存，清理主要在后续使用时触发

定位：`SessionAttachments.kt:143–155,217–220` 原文档 `.part` 存 app cache，超过24h 的清理仅在 `prepare` 相关路径；`ChatExport.kt:63–76` 明文导出及48h清理仅在再次导出；`EncryptedCache.java` 正式缓存已加密。Android 私有目录本身具有访问控制，不能把这一行为称为公网泄漏。

实施：明确临时文件/导出的隐私边界，尽可能加密 staging 或按需读取并安全恢复（不要将加密文件误传给桌面）；分享使用最小 FileProvider 授权；启动/后台维护/取消/删除档案时清理过期孤儿文件，考虑进程退出和活跃任务引用；导出完成后由用户管理，短期缓存可清理，不擅自删除用户选择保存的文件。设置页提供按档案清理本地缓存与所有敏感临时文件入口。保留 `allowBackup=false`。

验收：杀进程、取消、重启、不再使用导出、移除档案后验证私有目录生命周期；没有泄漏到日志/外部共享，用户选择导出的文件不误删。

### SEC-03 [P1/R] 诊断日志、通知、屏幕及剪贴板隐私

定位：`A/WorkspaceAlerts.kt:142–155` 已有锁屏隐私选项；`D/bridge-logger.mjs` 有 typed metadata 和脱敏测试；`PairingScreen.kt:291–292` SecretField；`A/ui/chat/ChatExport.kt`。

实施：保持默认不记录完整命令、路径、消息正文、配对码、token/key；复制诊断时只显示脱敏信息/稳定错误码；应用切后台时敏感配对界面避免出现在最近任务缩略图（可按页面安全策略，不能全局破坏用户需要的正常截图）；剪贴板提示并按系统支持使用敏感标记，用户主动分享前展示范围；审批通知不默认暴露命令和项目信息。对调试版也执行脱敏。

验收：测试夹具包含可识别假 secret，扫描日志/通知/导出/最近任务预览（用户显式导出的内容例外）；不在无授权渠道出现。检查实际 APK 与服务日志而不是只看设计文档。

---

## 5. P1/P2：工程结构、质量护栏、测试与可维护性

### ENG-01 [P1/C] Android 缺少真实 UI instrumentation、benchmark 和 CI 门禁

定位：`android/app/build.gradle`；`android/app/src/test` 10个单测文件；跟踪树未见 `androidTest`、benchmark、`.github/workflows`、Baseline Profile。当前桌面/relay 单测通过，不代表 APP 运行正常。

实施：引入 Compose UI test / AndroidJUnitRunner、可控 fake server/bridge、确定性时钟和测试数据；核心流程 instrumentation（配对、发送、返回、键盘、滚动、搜索、队列、审批、附件、Diff、通知）；screenshot golden（浅/深、320/393/840、字体倍率）；macrobenchmark（启动、滚动、长文本、输入）。CI 至少运行 Android 单测/lint/debug build、Node/Go/Python tests；可选 emulator job + release smoke。Gradle 版本与 SDK 锁定，禁止跳过失败用例。

验收：CI 中跑出实际 pass/fail 与 artifact；有回归测试捕获 REL-01/03/05、UI-01/04/05；发布前必须有人或设备跑完第7节真机矩阵。

### ENG-02 [P1/E] 统一操作状态、错误与异步生命周期架构

定位：`DashboardHost.kt` 839行、`ChatViewModel.kt` 1046行、`Timeline.java` 901行、`WorkspaceConnection.java` 784行、`ChatMessageList.kt` 681行（连接器读取的逻辑行数近似）；不同层同时负责状态、导航、缓存、协议、发送/附件。

实施：不要按行数盲拆。先抽离 `ConnectionCoordinator`、`SessionReducer`、`OutboxCoordinator`、`AttachmentManager`、`HistoryPager`、`SessionCache`、`OperationErrorMapper`；保持现有对外接口，通过 adapter 迁移。ViewModel 只负责 state/actions，Compose 只消费状态。单一写入权威、明确线程模型、scope 所有权；不要求全 Java→Kotlin 重写，避免无谓 diff。

验收：每个模块可独立 JVM/测试 dispatcher 验证；关键状态转移有单测；无相互递归 refresh、重复 ownership、泄漏 coroutine、Handler callback；旧功能和数据格式迁移保留。

### ENG-03 [P1/E] 数据协议契约、版本及类型安全

定位：`docs/protocol.md`、`D/controller.mjs`、`D/operations.mjs`、`A/data/remote/RemoteRepository.kt`、`A/Json.java`；Android/JS/Go 各有校验和消息上限。

实施：建立版本化 golden JSON fixture 与跨语言 contract tests：status、sync、delta、turn、pending、attachment start/status/chunk、sidebar patch、file pages、errors；校验 epoch/seq/request ID/UTF-8/最大载荷；未知字段前向兼容，未知重要状态 fail closed。能力字段与文档实际一致；测试 server 老版响应和新版缺字段，不盲调用能力未声明方法。

验收：同一 fixture Java/Kotlin、Node、Go 相关层验证；错误或未知消息有明确处理；历史协议可兼容，安全校验不降低。

### ENG-04 [P1/E] 构建可复现、签名和发布流程

定位：`android/app/build.gradle`（versionName1.3.2, minSdk26, targetSdk35, compileSdk37）、`android/build-release.ps1`、`android/gradle/wrapper/gradle-wrapper.properties`、`README.md`。未验证 SDK 37 / Gradle9.4.1 在当前机器的构建可用性，不能称依赖不存在。

实施：固定工具版本与依赖锁、明确 JDK/SDK/Gradle/Node/Go 环境、检查签名升级兼容；Gradle wrapper 校验保持；构建 debug + release，lint，测试，验证 APK 版本/包名/签名、SHA256、安装覆盖升级与数据迁移；不得将发行私钥或配对资料提交 repo；不得为通过构建任意降 SDK/移除安全控制。建立升级、回滚（Android 降级签名/版本约束需考虑）和兼容表。

验收：新机器或 CI 可复现构建、APK 校验通过、原安装覆盖升级成功且草稿/配对保留；提供变更日志与实际测试报告。发布部署需用户另外明确授权。

### ENG-05 [P1/E] 故障观测与性能埋点需可复现、可脱敏

定位：`D/bridge-logger.mjs`、`bridge-status.mjs`、`A/RemoteLink.java` RTT、现有连接诊断。

实施：建立本地可导出的结构化事件（operation ID 哈希、profile hash、epoch hash、type、duration、status、queue depth、sync gap、cache failure、reconnect reason、frame time）；端到端相关 ID；禁止内容正文/凭据/完整路径/原命令。用户显式开启调试，默认不上传，环形日志有上限。性能计数区分客户端排队、网络 RTT、桥接 RPC 和 Codex 生成时间。

验收：一次发送失败可由诊断定位层级；报告不包含敏感夹具；连续1h日志占用有界，开启关闭不影响核心功能。

### ENG-06 [P2/E] 用户文档、可发现性与回归防止

定位：`docs/user-guide.md`、`docs/protocol.md`、V2 系列规格及 README。

实施：保留已有规范，不再新增互相矛盾的同名要求；本 V3 作为后续任务索引，完成后更新用户手册（配对、连接状态、草稿、弱网、附件、审批、文件浏览、FAQ、隐私、诊断）；版本升级提示不要多页弹窗。建立 known limitations、issue tracker、功能测试覆盖图。

验收：文档与真实 APK 按同版本核对；不存在文档承诺未实现功能，所有已知限制有清晰说明。

---

## 6. 可量化验收标准（建议目标，不是已测数据）

先在同一设备、同一版本、同一网络和确定性假数据下建立 baseline，再评估 V3。不能只用旗舰手机结果或仅用 debug 构建。以 release/profileable、稳定温度、电量、刷新率、无后台干扰为准，至少报告 p50/p95/p99（涉及用户操作延迟以 p95 为主）。对于外部 Codex 生成耗时，必须剥离模型/服务器计算时间，不能要求模型固定秒数输出。

| 指标 | 建议门槛/方法 |
|---|---|
| 冷启动至首屏可交互 | 中档测试机 p95 <= 1.5s（离线或模拟链路）；暖启动 <= 500ms；真实网络同步另计 |
| 缓存会话首屏 | p95 <= 500ms；空缓存真实加载显示即时 skeleton，不白屏 |
| 本地点击/输入响应 | p95 <=100ms；输入光标、菜单/导航反馈即时，不等待远端 RPC 才响应 |
| 客户端流式首字 | 从客户端收到首个合法 delta 至可见文字 p95 <=150ms（非模型 TTFT） |
| 流式帧率/卡顿 | 60Hz基准：主要场景 frame p95 <=16.7ms 或在设备/刷新率条件下达到合理帧预算；janky frame 比例目标 <5%，同时报告120Hz；无 frozen frame/ANR |
| 滚动与标签切换 | 长会话/大目录无明显丢帧、锚点恢复偏差 <=一行；无全量重组导致卡顿 |
| 同步与弱网恢复 | 测试 LAN 正常网络 p95 <=3s；公网正常网络 p95 <=6s；弱网恢复按场景 <=15s 或明确显示重建/进度，不能虚报 ready |
| 消息可靠性 | 丢ACK/重复/乱序/断线场景，单一操作副作用不重复；已确认消息不丢，结果未知必须可核对 |
| 大文件传输 | 1/8/32MiB完整 hash 匹配；断线可恢复或明确重试；不挤占停止/审批/流式显示 |
| 内存 | 中档机长会话目标 PSS <=200MiB（需先测后调整）；100张图片、20轮切换后 heap 不持续线性增长；无 OOM |
| 后台空闲资源 | 测空闲1小时的CPU/网络/电量/唤醒，目标相对 baseline 下降 >=20% 或证明无回归，不能为节能丢通知 |
| 包体与稳定性 | 不新增无必要重型依赖；发布版无崩溃/ANR（测试矩阵内）；包体记录升级前后差异 |
| 易用性 | 新用户扫码→选择会话→发送→看回复→处理待审批，流程可完成；常用功能 <=2步；任务状态、错误原因、当前电脑可见 |
| 无障碍 | 48dp触摸、4.5:1正文对比目标，字体2.0、TalkBack、深浅色；不重叠、不截断关键按钮 |

如果某个门槛不合理（设备性能、真实网络、协议兼容），先给出 baseline、trace、理由和调整后的目标，由维护者决定；不能自行改低阈值来宣称达标。

## 7. 真机与模拟器复现矩阵（发布前强制）

### 7.1 环境与数据

- Android API26（最低版本）、29、33（通知权限）、34/35、当前可用目标版本；实际设备优先至少两台（中档低内存与常用高刷新机），至少一台国内 OEM（有条件时一加/OPPO/小米等），模拟器覆盖其余 API；不要冒称已测未连接设备。
- 屏幕：320×可用高度紧凑窗口、360、393、411、600、840dp，横屏/分屏；fontScale 1.0/1.3/1.5/2.0，light/dark，中文输入法/英文输入法，TalkBack。
- Fake bridge：构造 0/100/800/1500会话，20/200/5000消息项，50KB/130KB回复，5k/20k行代码，100文件Diff，1/8/32MiB附件，多根目录/多档案、中文和特殊字符路径、审批/问题/队列/完成/失败事件。内容使用合成数据，不读真实私人会话。
- 网络：正常LAN；WSS 正常；RTT 100/200/500ms；丢包1/3/10%；断网5/30/120s；连接拒绝、错误密钥、桥接重启、旧协议、Wi-Fi⇄移动网、锁屏/Doze；用测试代理/fake relay 注入 ACK drop、dup、reorder、large payload、slow callback，不篡改用户生产服务。

### 7.2 核心端到端用例（每项记录结果、截图/录屏或日志）

| ID | 流程 | 必须验证 |
|---|---|---|
| T01 | 安装、首次扫码、进入首页、打开原会话 | 配对引导、正确电脑、无白屏、原会话一致 |
| T02 | 错二维码/令牌/密钥/地址/版本 | 区分故障与重试方案、不泄露凭据 |
| T03 | 发送文本，桌面已执行但 ACK 丢失 | 待确认与原 ID，对账后只执行一次（REL-01） |
| T04 | 插队、排队、停止、归档时断线 | 预期 turn、结果核对、幂等（REL-02/06） |
| T05 | 长流式对话同时上下滚动与加载历史 | 不抢滚动、不丢文本、可恢复锚点 |
| T06 | 中文输入法、复制粘贴、语音、长文本、emoji | 光标/草稿、限额提示、键盘与按钮可见 |
| T07 | 选择附件后返回、切会话/屏幕/后台再进 | 保存/恢复、明确取消、原 scope |
| T08 | 混合附件、32MiB、ACK 丢失、切网续传 | hash一致、正确上传阶段、无重复文件 |
| T09 | 审批通知→详细信息→接受/拒绝/取消 | 原请求范围、过期处理、单次执行、锁屏隐私 |
| T10 | 两手机+电脑同时控制队列/审批/turn | 状态一致、冲突清晰、没有误操作 |
| T11 | A/B电脑快速切换，A的响应延迟到达 | 不串数据、不同档案草稿与缓存隔离 |
| T12 | 500+重放、实时事件溢出、缺页/bridge重启 | 不提前 ready，最终一致 |
| T13 | 搜索大量活跃/归档，单侧 RPC 失败 | 部分结果、正确分页/定位、错误可重试 |
| T14 | 表格/Markdown/代码/长Diff/图片 | 可读、复制、查看末尾，真实截断提示 |
| T15 | 文件浏览/多根目录/权限边界/大文件 | 安全根目录、分页、路径校验、不越权 |
| T16 | 离线→缓存阅读→重新联网 | stale标记、保存草稿、无空白/误写操作 |
| T17 | 后台、锁屏、系统回收、拒绝通知权限 | 限制有说明，任务结束后正确对账 |
| T18 | 低磁盘、缓存损坏、KeyStore 失效 | 保存失败可感知，不擦除旧档案、不崩溃 |
| T19 | 导出完整/部分/截断会话，分享与清理 | 缺失标记、FileProvider、敏感文件生命周期 |
| T20 | 深浅主题、大小屏、旋转、字体2.0、TalkBack | 核心界面无重叠、可读可操作 |
| T21 | 1h长时间运行、100次切换、100张图 | 内存/CPU/连接/队列无持续增长、无ANR |
| T22 | 旧APK覆盖升级、新旧桥接组合 | 签名正确、草稿/配对/缓存迁移、兼容提示 |
| T23 | 伪造请求、越权路径、过大帧、回放/压缩 | fail closed，不破坏安全边界 |
| T24 | APP→桌面完整自然操作（真实 smoke，需明确授权） | 用户发起的测试会话，不修改生产项目；手机/电脑状态一致 |

### 7.3 推荐测试命令（根据实际工具路径调整）

```powershell
# Windows / repo 根目录，先记录 git status 和 SHA
node --test desktop/*.test.mjs
python -m unittest discover -s tests -p 'test_*.py'
Push-Location relay; go test ./...; Pop-Location
Push-Location android
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
# 配置 SDK、JDK 和设备后；新增 runner/UI tests 后执行
.\gradlew.bat :app:connectedDebugAndroidTest
Pop-Location
adb devices -l
# 通过授权测试设备采集，先确认包名（debug 为 local.codex.remote.debug）
adb shell dumpsys meminfo local.codex.remote.debug
adb shell dumpsys gfxinfo local.codex.remote.debug framestats
# 建议 Macrobenchmark/Perfetto 采集启动、重组、CPU、帧时间与内存
```

不自动清理原应用数据、不自动安装覆盖正式 APK、不自动发布；测试使用独立包名/仿真环境。新增 benchmark 模块后运行其实际 Gradle task 并记录命令。不要伪造 Android 测试结果；工具不存在或环境不具备时写明 `NOT RUN`。

---

## 8. 推荐实施顺序与验收门禁（Codex 必须遵守）

| 阶段 | 任务 | 交付/退出条件 |
|---|---|---|
| S0 基线 | ENG-01/05 起步，所有代码点复核，真机环境，版本核对 | 保存 baseline screenshots/trace、实际测试日志、任务状态表，不修改产品功能 |
| S1 正确性 | REL-01～09、SEC-01 | 幂等发送、同步水位、导航草稿、设备隔离，故障注入测试全部通过；关键风险未修复不得进入发布 |
| S2 移动核心交互 | UI-01～08、UI-13/14/18/19 | 输入/键盘/流式/阅读、配对/错误/无障碍的 UI golden 和核心流程通过 |
| S3 高负载性能 | PERF-01～13（按 profile 证据优先） | benchmark 前后对比，不改变语义/权限，达成指标或明确未达理由 |
| S4 功能细节 | UI-09～12、15～17、20～21、CON-01～07、SEC-02/03 | 目录/搜索/Git/多设备/后台通知/临时文件，兼容与压力测试通过 |
| S5 工程和发布准备 | ENG-01～06 完成，T01～24 | Android unit/lint/build、Node/Go/Python、UI和benchmark实际日志，签名/升级报告；未获授权不发布 |

每阶段只做可审查的最小变更，按 task ID 切分 commit/PR；先补失败用例，后修复，跑相关测试再跑回归。若某项风险实测不存在，不强行重构：记录复现条件、证据、原因与结论。若发现本文漏项，新增 `NEW-xx`（定位、复现、优先级、修改、测试），不能用本报告固定编号作为发现 bug 的上限。

## 9. 给 Codex 的直接执行指令（可整段复制）

```text
请以当前 codex-remote-workspace 仓库为对象，严格执行 CODEX_REMOTE_MOBILE_AUDIT_V3.md。不要直接重写 APP，不要仅修改主题颜色，不要仅给建议。

1. 先 git status / git rev-parse HEAD，核对基准提交 cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2。若 HEAD 更新，逐项重新定位，保留已完成的 V2 / 后续修复。不要覆盖用户未提交的改动，也不要擅自切换/重置主分支。
2. 读取实际源码、既有规范、测试、协议、构建脚本；创建 docs/V3_IMPLEMENTATION_TRACKER.md，逐任务记录 ID、状态、风险分类、当前证据、实际复现、代码位置、目标测试与完成条件。状态仅 OPEN / REPRODUCED / FIXED / VERIFIED / NOT_REPRODUCED / BLOCKED / NOT_RUN。不得把推测标为已复现。
3. 首先搭建隔离测试环境与 baseline，检查 Android SDK/ADB/Gradle；如具备设备，运行真实 UI、录屏、截图、Perfetto/Macrobenchmark。若没有，报告阻塞并在 fake bridge + unit test 范围尽可能完成。不可把 desktop/relay 测试通过当作 Android 体验合格。
4. 按 S1 到 S5 阶段实施：可靠发送与状态对账 > 同步完整性与草稿 > 移动端核心体验 > 性能 > 连接/高级功能 > 发布门禁。不要为实现「看起来流畅」丢弃 delta/control event，不要为减少错误提示吞掉异常，不要为了降低内存删除未发送草稿。
5. 对每个修改，先写能复现原问题的回归测试（无法自动化的提供明确手测脚本），再修改，运行对应测试及相关全量回归。每批改动说明影响范围和向后兼容策略。任何改动不得削弱配对加密、授权根目录、审批、epoch、幂等和原 Codex 权限。
6. 主 UI 使用现有 Compose 技术栈与设计 token，保留原桌面项目/会话和功能语义；按 320/393/840dp、字体倍率1/1.3/2.0、浅深主题、键盘、长会话、弱网验证。真正优化的是操作路径、显示密度、状态反馈和性能，不是换一套皮肤。
7. 只在独立开发分支和测试工作区修改。未经用户另行明确授权，不修改真实部署、生产中转、配对文件、签名密钥、原 Codex 会话、真实项目或发布渠道；不得自动覆盖安装正式 APK。允许生成供用户测试的独立 debug APK，明确其包名与构建来源。
8. 每阶段最终给出实际 diff、测试命令与输出、截图（若可用）、性能前后数据、仍存在的阻塞和下一步；最终交付可测试 APK、升级说明、变更日志、完整任务 tracker 和回归报告。无法验证的保留 NOT_RUN，不伪造数据或截图。不提交只有 TODO 而无可执行修复的占位实现。

最终目标：用户拿起手机就能可靠地接管原电脑 Codex 会话，发送/停止/审批不会误执行，长对话和代码阅读流畅，断线不丢草稿和已确认状态，连接与错误解释清楚，跨电脑不串数据；所有成果由实际测试证明。
```

### 9.1 Tracker 模板

```markdown
| ID | 证据类型 | 状态 | 当前源码定位 | 实际复现/阻塞 | 修改提交 | 自动测试/手测 | 验收结果 |
|---|---|---|---|---|---|---|---|
| REL-01 | C | OPEN | ChatViewModel.dispatch / RemoteLink.call / controller.receive | 待注入 ACK drop | — | T03 | NOT_RUN |
```

### 9.2 每个阶段的报告模板

- 基准/改后 SHA、分支、实际修改文件及摘要；任务 ID 与状态迁移。
- 复现环境、真机型号/API/刷新率、网络参数、是否 debug/release。
- 实际测试命令、pass/fail/skip/not-run 数量；失败/阻塞不得省略。
- 截图/录屏及性能对照（首屏、流式首字、frame p95/jank、PSS、网络恢复、耗电），标注样本数与方法。
- 数据一致性、安全与兼容回归；已知限制和未完成任务，具体下一步。

## 10. 审查来源与证据索引

所有代码判断均以基准提交为准。优先使用下列真实路径和函数定位（链接可在有权限的 GitHub 中打开）：

- [Android 构建配置](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/build.gradle)；[Manifest](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/AndroidManifest.xml)
- [ChatViewModel](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/ui/chat/ChatViewModel.kt)；[ChatMessageList](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/ui/chat/ChatMessageList.kt)；[ChatComposer](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/ui/chat/ChatComposer.kt)
- [WorkspaceConnection](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/WorkspaceConnection.java)；[RemoteLink](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/RemoteLink.java)；[RemoteRepository](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/android/app/src/main/java/local/codex/remote/data/remote/RemoteRepository.kt)
- [桌面 Controller](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/desktop/controller.mjs)；[桌面 Operations](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/desktop/operations.mjs)；[Workspace](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/desktop/workspace.mjs)；[Relay](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/relay/cmd/relay/main.go)；[传输协议](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/docs/protocol.md)
- [既有 V2 规范](https://github.com/zephyr0118/codex-remote-workspace/blob/cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2/docs/V2_COMPREHENSIVE_AUDIT_AND_UPGRADE_SPEC.md)。

本文不将体验建议、代码风险或目标性能当作已测缺陷；所有具体修改须以当前 HEAD、复现和回归结果为最终依据。
