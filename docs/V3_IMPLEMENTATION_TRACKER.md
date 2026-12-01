# V3 整改跟踪清单

工作基准为 `cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2`，Android 1.3.2（12）。原规范及完整验收标准见 [V3 审查规范](../CODEX_REMOTE_MOBILE_AUDIT_V3.md)。

C 为源码行为，R 为待复现风险，E 为体验或工程目标。状态采用 OPEN、REPRODUCED、FIXED、VERIFIED、NOT_REPRODUCED、BLOCKED、NOT_RUN。FIXED 表示描述中的源码改动已完成，通过范围以「验收」列为准。任务仍有明确的实现缺口时保留 OPEN 或 REPRODUCED。阶段提交、测试环境和截图索引见 [实施和测试报告](V3_TEST_REPORT.md)。

| 阶段 | ID | 优先级 / 证据 | 状态 | 整改任务 | 当前源码入口 | 验收用例 | 实际证据 / 变更 | 验收 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| S1 | REL-01 | P0 / C | FIXED | 普通文本消息回执丢失后可被误判为发送失败，并产生重复操作 | `ChatViewModel.kt`、`RemoteLink.java`、`controller.mjs` | T03 | 同一 ID 和载荷可查回执，变更载荷拒绝。Android 丢成功回执后又查回执，桌面仅执行一轮。仍需覆盖插队及桥接重启。 | T03 普通发送通过 |
| S1 | REL-02 | P0 / C | FIXED | 排队、归档、项目创建、审批等非幂等动作缺少统一结果确认策略 | `ChatViewModel.kt`、`ChatScreen.kt`、`RemoteLink.java` | T04/T10 | 队列、审批、归档和项目等走持久发送记录。仍需覆盖各类非幂等操作的退出与断线。 | NOT_RUN |
| S1 | REL-03 | P0 / C | FIXED | 重放达到页数/条数上限时可能未完整补齐就进入 ready | `WorkspaceConnection.java`、`controller.mjs` | T12 | 冻结目标水位、检测序号间隙和窗口耗尽，未补齐则重建快照后开放操作。Node 501 事件与 JVM 3 个回放用例通过。 | T12 单测通过，断线矩阵 NOT_RUN |
| S1 | REL-04 | P0 / R | FIXED | SharedFlow 丢旧事件与缓存加载期间事件截断可能导致控制事件遗漏 | `RemoteRepository.kt`、`ChatViewModel.kt`、`HomeViewModel.kt` | T05/T12/T17 | 消费者积压时触发缺口刷新，会话用权威历史恢复，完成通知使用独立状态。1000 条合成控制帧压力及重放哈希仍待测。 | NOT_RUN |
| S1 | REL-05 | P0 / C | FIXED | 离开当前会话会清理 ViewModel、取消附件工作并删除已准备文件 | `DashboardHost.kt`、`ChatViewModel.kt`、`DraftStore.java` | T07/T08/T16/T22 | 按电脑与会话保留 ViewModel，加密保存编辑器及附件引用。3.2.15 修复打开已缓存会话时，初次同步尚未返回的空 epoch 清除草稿和历史的问题。 | 1440×3168 与 1080×2376 模拟器均通过 A → B → A → B 历史和文字草稿恢复。附件多设备矩阵待测 |
| S1 | REL-06 | P0 / C | FIXED | 搜索、文件预览和会话缓存等异步结果必须绑定电脑与 epoch | `GlobalSearchViewModel.kt`、`WorkspaceInspectorScreen.kt`、`ChatViewModel.kt`、`RemoteRepository.kt` | T11 | 读写、搜索、文件检查器绑定电脑和 epoch。3.2.15 修复旧会话退出时使用新连接作为内存缓存写入来源。 | 相同会话 ID 的双电脑切换、桌面账户变化和双电脑 UI 往返通过。跨设备延迟压力待测 |
| S1 | REL-07 | P0 / R | FIXED | 取消、超时和远程 RPC 的资源生命周期不一致 | `RemoteRepository.kt`、`RemoteLink.java`、`ProtocolClient.kt` | T11/T13/T15 | 只读本地等待可取消并释放 pending，高优先级控制预留请求槽位，写请求保留结果核对。仍需连续 100 次搜索及控制压力。 | NOT_RUN |
| S1 | REL-08 | P0 / R | FIXED | 审批风险提示、操作目标和确认结果需要端到端收口 | `ApprovalSheet.kt`、`WorkspaceAlerts.kt`、`controller.mjs` | T09/T10/T23 | 默认关闭通知快捷审批，高风险操作需打开详情查看目标、时间和内容。现有审批单测保留，锁屏与多端竞争仍待测。 | T09/T10/T23 完整矩阵, NOT_RUN |
| S1 | REL-09 | P0 / C | FIXED | 会话导出可能把截断文本作为完整内容输出 | `Timeline.java`、`ChatViewModel.kt`、`ChatExport.kt` | T19 | 区分快速导出与加载更多，逐项标明截断及未加载内容，附件仅导出元数据。导出纯文本回归通过。 | T19 渲染单测通过，80 页流程 NOT_RUN |
| S1 | SEC-01 | P0 / R | FIXED | 对认证与远程控制建立明确威胁模型，不弱化现有加密 | `protocol.md`、`ConnectionConfig.java`、`EncryptedCache.java` | T02/T23 | 协议补充现有端到端加密、旧桥接兼容、授权及身份隔离边界。已有加密、TLS 地址筛选、路径限制回归通过。 | T02/T23 完整安全矩阵 NOT_RUN |
| S2 | UI-01 | P1 / R | FIXED | 窄屏与键盘弹起时，输入栏被多种横排控件挤占 | `ChatComposer.kt`、`ChatScreen.kt` | T06/T20 | 同屏附件、文本与主发送，运行方式独立，停止迁到工具区。API 36 实测 320dp、1.5 倍字体与软键盘。 | T06 窄屏通过，运行中六附件与审批叠加仍待测 |
| S2 | UI-02 | P1 / E | FIXED | 消息发送状态、禁用原因与离线写草稿 | `ChatComposer.kt`、`ChatScreen.kt` | T03/T16 | 离线和同步可编辑，发送控件说明禁用原因，回执等待及准备阶段有状态。 | T03 回执、T16 飞行模式文字草稿通过 |
| S2 | UI-03 | P1 / R | FIXED | 键盘、输入法和发送行为需完善 | `ChatScreen.kt`、`ChatComposer.kt` | T06 | 共享全屏编辑、超限拒绝、收到回执后遵循原键盘偏好。AOSP 拉起软键盘并打开全屏编辑，原草稿可见。 | T06 AOSP 子例通过，多输入法 NOT_RUN |
| S2 | UI-04 | P1 / C | FIXED | 对话、活动、Diff 切换可能销毁滚动位置/阅读状态 | `ChatScreen.kt`、`ChatMessageList.kt`、`DiffScreen.kt` | T05/T14 | 为每个标签和最近八个会话保存滚动与展开状态，Diff 按文件路径保留展开状态。 | 模拟器三标签与对话阅读位置恢复通过，T05/T14 完整矩阵待测 |
| S2 | UI-05 | P1 / R | FIXED | 流式跟底、历史加载与手动阅读可能发生跳动 | `ChatMessageList.kt` | T05 | 按输入来源暂停自动跟随，尾部信号随布局变化。3.2.16 保留普通发送前已有的跟随状态。3.2.18 基于最后一项的布局和真实可滚动范围触发自动跟随。 | 窄屏延迟回执复测、1440 × 3168 软键盘打开和收起以及 15,000 分片末尾验收均有设备证据 |
| S2 | UI-06 | P1 / C | FIXED | Markdown 首次解析期间显示空白，占位缺少内容反馈 | `ChatMessageList.kt`、`ReplyMarkdown.kt` | T05/T14 | 异步排版初始显示纯文本预览或接收提示，并保持消息锚点。 | T05/T14 大文本与异常语法矩阵 NOT_RUN |
| S2 | UI-07 | P1 / E | FIXED | 富文本阅读能力：代码、数学、表格、可复制内容 | `MarkdownDocument.kt`、`MarkdownRenderer.kt`、`CodeReader.kt` | T14 | 全屏表格可复制已加载内容的 TSV，保留既有代码阅读器与源码回退。 | T14 大表和长代码矩阵 NOT_RUN |
| S2 | UI-08 | P1 / R | FIXED | 图片、截图、附件预览与压缩质量反馈 | `SessionAttachments.kt`、`ChatMessageList.kt`、`DesktopImageDownload.java` | T07/T08/T14 | 发送前图片详情展示压缩后尺寸和大小，预览加载显示阶段。原附件限制沿用 V2。 | T07/T08/T14 NOT_RUN |
| S2 | UI-13 | P1 / E | FIXED | 配对首次使用流程过于技术化的风险 | `PairingScreen.kt` | T01/T02 | 首次配对引导扫码或导入文件，手动配置以后才显示保存入口。 | T01/T02 更新后全流程 NOT_RUN |
| S2 | UI-14 | P1 / E | FIXED | 连接状态和诊断分层 | `RemoteRepository.kt`、`RemoteLink.java`、`PairingScreen.kt` | T02/T12/T16 | 连接主卡显示当前环节和下一步，底层网络信息留在脱敏诊断。 | T02/T12/T16 完整矩阵 NOT_RUN |
| S2 | UI-18 | P1 / E | FIXED | 错误信息统一与空态、加载态、成功态设计 | `HomeScreen.kt`、`ChatScreen.kt`、`WorkspaceInspectorScreen.kt` | T02/T04/T13/T16 | 错误可贴近输入区阅读，保留 Snackbar；预览加载有文字与进度。 | T02/T04/T13/T16 完整矩阵 NOT_RUN |
| S2 | UI-19 | P1 / R | FIXED | 字体、对比度、触控、颜色及无障碍 | `Type.kt`、`ChatComposer.kt`、`ApprovalSheet.kt` | T20 | 发送、工具、模式、标签具备 48dp 目标和文字状态。320dp 测得附件和发送完整点击高度均为 126px。 | T20 窄屏触控子例通过 |
| S3 | PERF-01 | P1 / C | FIXED | 流式更新仍有整列表构建和多次线性扫描 | `Timeline.java`、`ChatMessageList.kt`、`ReplyMarkdown.kt` | T05/T21 | 3.2.17 在活动回复尾部追加时复用与渲染数据一致的历史列表，日期、Markdown 操作行和历史定位键保持稳定。历史分页、旧文档重排和回合结束时重新生成。 | 一加 12 尺寸 5000 条历史，列表生成 p95 43.78→1.11 ms。3.2.18 双版本 25 分片/秒、十分钟并持续编辑草稿通过，帧阶段 p95 有下降。并行工具事件及一小时 T21 待测，卡顿率仍高于目标。 |
| S3 | PERF-02 | P1 / C | FIXED | Home 目录和待审批变化触发重复 JSON 转换/全量 normalize | `HomeViewModel.kt`、`RemoteRepository.kt` | T21 | 目录和审批分别收集，审批变化只更新计数，目录解析/归一化移到后台。 | 800 会话分配量和时间 NOT_RUN |
| S3 | PERF-03 | P1 / C | FIXED | 少量 Markdown 路径和 inline spans 仍在 Compose 主线程计算 | `MarkdownRenderer.kt`、`ChatMessageList.kt` | T05/T14 | 通用 Markdown 块解析与长行内词法移至后台，首次渲染保留纯文本。 | T14 主线程 trace 待测 |
| S3 | PERF-04 | P1 / R | FIXED | Markdown 缓存单 Mutex、单条超大内容及 eviction thrash | `ReplyMarkdown.kt`、`ChatMessageList.kt` | T05/T14 | 回复排版使用每条回复独立锁，后台并行上限两条，缓存仍有大小与数量上限。 | 滚动 30 条长回复压测 NOT_RUN |
| S3 | PERF-05 | P1 / R | FIXED | 大代码块、高亮与 Diff 展开可能造成高布局成本 | `CodeReader.kt`、`DiffScreen.kt`、`CodeSyntax.kt` | T14/T21 | 超大代码保留全部文本，限制语法高亮成本并加末行定位与查找防抖。 | 5001 行和超长行单测通过，20k/100 文件 UI NOT_RUN |
| S3 | PERF-06 | P1 / R | FIXED | 网络帧处理主线程积压与过高的消息大小边界 | `RemoteLink.java`、`protocol.mjs`、`main.go` | T08/T12/T23 | 手机接收按本身加密负载上限约束，后台解码，主线程有界批处理；积压后重连重放。 | 合法上限和拥塞 Android 压测 NOT_RUN |
| S3 | PERF-07 | P1 / C | FIXED | 磁盘缓存写入失败不可见，内存 dirty 已清除 | `EncryptedCache.java`、`ChatViewModel.kt`、`DraftStore.java` | T18 | 写入失败保留 dirty，显示离线历史缓存失败提示，有限退避。旧写回执按会话 generation 丢弃。 | 磁盘满和 Keystore 故障矩阵 NOT_RUN |
| S3 | PERF-08 | P1 / R | OPEN | 长会话缓存的主线程耗时、增量写入和长时流式表现 | `ChatViewModel.kt`、`Timeline.java`、`EncryptedCache.java` | T21 | 3.2.16 使用不可变最近消息快照作为内存缓存，去掉整段 JSON 往返。旧磁盘记录在后台解析。3.2.18 按流式、普通、回合结束合并加密历史，生命周期先排入最新草稿再排入历史，保留原子替换和重试。 | 一加 12 尺寸 5000 行模拟基准 p50，保存 9.88→1.21 ms，恢复 13.03→5.11 ms。3.2.11 缓存断网升级读取通过。3.2.17 已采集双版本 10 分钟流式帧统计与 Perfetto，后段 270 秒后台 GC 从 132 次降至 102 次。3.2.18 在每秒 25 分片并持续输入的 600 秒内，历史原子替换 487→188 次，编辑器草稿替换 575→580 次。增量持久化和队列深度仍待验证 |
| S3 | PERF-09 | P1 / C | OPEN | 草稿容量与保存策略会无提示淘汰旧草稿 | `DraftStore.java`、`ChatViewModel.kt` | T07/T16/T18 | 持久化每会话加密草稿已在 S1 落地，追加或粘贴超限不静默截断。总配额清理入口仍待实现。 | T16 重启文字通过，21+ 草稿 NOT_RUN |
| S3 | PERF-10 | P1 / R | FIXED | 缩略图与附件内存、缓存生命周期 | `ChatMessageList.kt`、`SessionAttachments.kt`、`Timeline.java` | T14/T21 | 缩略图限定当前电脑和会话，后台去重串行解码，缓存预算计入源文本与位图。 | 100 张图片和低内存 NOT_RUN |
| S3 | PERF-11 | P1 / E | FIXED | 分块附件传输效率与进度反馈 | `AttachmentUpload.java`、`ChatViewModel.kt`、`operations.mjs` | T08 | 保留断点续传和已有分块上限，上传显示基于确认字节的平均速度。32 MiB 模拟器至本机桥接文件已逐字节哈希对齐。 | T08 32 MiB 基础传输通过，弱网/公网吞吐 NOT_RUN |
| S3 | PERF-12 | P1 / R | FIXED | 前后台、轮询、心跳和电量消耗 | `HomeScreen.kt`、`ChatMessageList.kt`、`MainActivity.kt` | T17/T21 | 思考和执行计时只按可见秒级显示刷新，前后台长时耗电策略尚未测量。 | 耗电/Doze NOT_RUN |
| S3 | PERF-13 | P2 / E | REPRODUCED | 冷启动、包体与启动优化 | `MainActivity.kt`、`WorkspaceConnection.java`、`ConnectionConfig.java` | T01/T22 | S3 冷启动中位数回归。交付包复测及基线各取 20 个有效首绘样本，交付包另有 1 次超时。仍需首屏可交互、暖启动及中档真机剖析。 | 交付包复测 p95 14,998→14,846 ms，门槛未达 |
| S4 | UI-09 | P1 / E | FIXED | 会话首页信息密度和列表筛选 | `HomeScreen.kt`、`SessionRows.kt`、`HomeViewModel.kt` | T01/T16 | 首页显示当前电脑和连接状态，并在截断时提供搜索全部入口。 | 800 会话/空态完整矩阵 NOT_RUN |
| S4 | UI-10 | P1 / R | FIXED | 目录折叠和首页列表恢复需要按电脑/过滤器保存 | `HomeScreen.kt`、`DashboardHost.kt` | T11/T20 | 按档案内的筛选和项目保留最近 12 个首页列表状态，临时搜索走独立列表。 | 目录重排、旋转矩阵 NOT_RUN |
| S4 | UI-11 | P1 / E | FIXED | 全局搜索体验：结果数量、搜索范围与定位 | `GlobalSearchViewModel.kt`、`GlobalSearchScreen.kt`、`NavigationDrawer.kt` | T13 | 搜索显示目标电脑、命中数与 160 条上限，保留原片段高亮。模拟器在 B 电脑搜索 USB 命中原会话。 | 全局搜索基础流程通过，T13 压力 NOT_RUN |
| S4 | UI-12 | P1 / C | FIXED | 全局搜索一侧失败导致另一侧有效结果一起丢失 | `GlobalSearchViewModel.kt` | T13 | 未归档和归档分别保存游标和报错，重试只查失败范围。循环游标测试通过。 | 双向超时 UI 故障注入 NOT_RUN |
| S4 | UI-15 | P1 / E | FIXED | 会话活动、任务进度与错误定位 | `ActivityTimeline.kt`、`ChatMessageList.kt`、`ChatScreen.kt` | T09/T14 | 执行过程有可读失败标记，主对话可直接跳到活动中的失败条目。 | 十工具、失败与中断矩阵 NOT_RUN |
| S4 | UI-16 | P1 / R | FIXED | Diff 页面大文件/长行及变更摘要的可读性 | `DiffScreen.kt`、`SessionDiff.kt`、`ChatViewModel.kt` | T14 | 本轮 Diff 摘要与路径过滤，保留单文件查看与原 Patch 复制。 | 100 文件、大行及 5000 行验证 NOT_RUN |
| S4 | UI-17 | P1 / C | OPEN | 工作区浏览存在显式尺寸限制与分页导航缺口待核对 | `workspace.mjs`、`WorkspaceInspectorScreen.kt` | T15 | 文件翻页校验修订号，目录阻止循环游标。模拟器验证文件树、文本和 Git 未暂存状态。256 KiB 限制仍在。 | T15 基础通过，257 KiB 扩容未做 |
| S4 | UI-20 | P1 / E | FIXED | 大屏、横屏、折叠屏与单手体验 | `DashboardHost.kt`、`HomeScreen.kt`、`ChatScreen.kt`、`PairingScreen.kt` | T20 | 宽屏双栏的左栏根据可用宽度重新分配。840dp、字体倍率 2.0 的截图复现首页状态裁切，`c6391a5` 修复后复拍。窄屏编辑骨架沿用 S2。 | 840dp 首页与打开会话通过，折叠屏、分屏及 TalkBack 完整矩阵 NOT_RUN |
| S4 | UI-21 | P2 / E | FIXED | 组织模型、推理强度、速度、队列、模板等高级功能 | `ChatComposer.kt`、`ChatPickerSheets.kt`、`ChatQueueSheet.kt` | T04/T06/T09 | 模型、推理和速度统一，模板先预览再加入草稿。模拟器在同一合成桌面会话选择标准与 Fast，两轮均到达本地原生 App Server。 | 标准/Fast 合成链路通过，真实公网 T24 NOT_RUN |
| S4 | CON-01 | P1 / R | FIXED | 心跳、网络切换和主备切换需覆盖实际掉线时序 | `RemoteLink.java`、`WorkspaceConnection.java` | T08/T16 | 健康备用链路回切需再次探测，待处理 RPC 时保持当前链路。模拟器飞行模式恢复后原草稿保持。 | T16 本机链路通过，公网主备矩阵 NOT_RUN |
| S4 | CON-02 | P1 / E | FIXED | 同步完成度、目录/历史分页与缓存一致性 | `WorkspaceConnection.java`、`SessionHistory.kt`、`HomeViewModel.kt` | T12/T16 | 目录遇上限或循环游标注明只加载部分，缓存可注明最近验证时间。 | 200+ 轮和 800+ 会话矩阵 NOT_RUN |
| S4 | CON-03 | P1 / R | FIXED | 桥接版本、Codex 原生能力和旧客户端的兼容性 | `controller.mjs`、`operations.mjs`、`RemoteRepository.kt` | T02/T22 | 原生方法明确不支持时当前手机隐藏该能力，同一语义保留旧桥接兼容。 | 旧版双向组合矩阵 NOT_RUN |
| S4 | CON-04 | P1 / C | FIXED | 后台服务被系统杀死后不是自动恢复策略 | `BackgroundConnectionService.kt`、`MainActivity.kt` | T17 | 只有后台开关已启用才允许系统正常恢复前台服务，通知说明后台连接语义。 | 不同 Android 版本和 Doze NOT_RUN |
| S4 | CON-05 | P1 / R | OPEN | 任务完成通知依赖实时流，重连/切账号需去重与补偿 | `WorkspaceAlerts.kt` | T09/T17 | 按电脑/epoch/会话/轮次持久记录有界的通知摘要指纹。窗口外补偿仍未覆盖。 | T17 锁屏、杀进程和回放矩阵 NOT_RUN |
| S4 | CON-06 | P1 / E | FIXED | 多设备同时操作的一致性与误操作防护 | `main.go`、`controller.mjs`、`ChatViewModel.kt` | T10 | 同一会话有发送正在确认时拒绝第二项并行写入，避免两请求同时通过桌面前置检查。 | Node 并发开始通过，两手机并行操作 NOT_RUN |
| S4 | CON-07 | P1 / C | FIXED | 档案读取/解密失败被表现为没有档案 | `ConnectionConfig.java` | T18/T22 | 档案读取区分空、迁移待提交、密钥不可访问及损坏。原加密记录保留。 | Keystore 和密文故障注入 NOT_RUN |
| S4 | SEC-02 | P1 / C | FIXED | 临时上传文件与导出 Markdown 以明文缓存，清理主要在后续使用时触发 | `SessionAttachments.kt`、`ChatExport.kt`、`EncryptedCache.java` | T07/T18/T19 | 启动后台清理私有缓存中过期阶段文件及分享副本，仍保留活跃引用保护和 FileProvider。 | 合成文件清理单测通过，进程中途退出矩阵 NOT_RUN |
| S4 | SEC-03 | P1 / R | FIXED | 诊断日志、通知、屏幕及剪贴板隐私 | `WorkspaceAlerts.kt`、`bridge-logger.mjs`、`PairingScreen.kt` | T09/T19/T23 | 配对页阻止截图和最近任务预览，保留普通会话截图及脱敏诊断。 | 带假 secret 的设备端全面扫描 NOT_RUN |
| S5 | ENG-01 | P1 / C | OPEN | Android 缺少真实 UI instrumentation、benchmark 和 CI 门禁 | `build.gradle` | T01–T24 | AndroidJUnitRunner 实际 UI 测试、遥测脚本和 CI 入口已入库。AndroidX Macrobenchmark 模块仍缺。 | 本地 Android UI 2/2，GitHub CI、真机矩阵 NOT_RUN |
| S5 | ENG-02 | P1 / E | FIXED | 统一操作状态、错误与异步生命周期架构 | `DashboardHost.kt`、`ChatViewModel.kt`、`Timeline.java` | T03/T07/T11/T12 | 可靠发送记录、回放验证与连接作用域可独立追踪，保留原页面及桌面接口。 | Android 70 项单测，持续生命周期矩阵 NOT_RUN |
| S5 | ENG-03 | P1 / E | OPEN | 数据协议契约、版本及类型安全 | `protocol.md`、`controller.mjs`、`operations.mjs` | T02/T12/T22/T23 | Android 和桌面共享第一版回放 JSON 合约，保留旧同步字段和未知字段兼容。 | Android 与 Node 共用 fixture 通过，其余消息类型与 Go 合约未扩齐 |
| S5 | ENG-04 | P1 / E | FIXED | 构建可复现、签名和发布流程 | `build.gradle`、`README.md` | T01/T22 | 保留固定 SDK/Gradle，Debug 调试签名已校验，Unsigned Release 构建通过。升级说明已交付。 | Debug 覆盖安装成功，正式签名与真实迁移 NOT_RUN |
| S5 | ENG-05 | P1 / E | FIXED | 故障观测与性能埋点需可复现、可脱敏 | `bridge-logger.mjs`、`bridge-status.mjs`、`RemoteLink.java` | T03/T12/T18/T21 | 采集 typed RPC 回执、真机模拟器帧统计、内存、冷启动和 Perfetto，提供脚本。 | T21 长时及跨端哈希关联未完成 |
| S5 | ENG-06 | P2 / E | FIXED | 用户文档、可发现性与回归防止 | `user-guide.md`、`protocol.md` | T01/T16/T22 | 提供操作说明、测试安装与重跑、阶段报告及 59 项状态。 | 测试包和文档已产出，用户使用回访 NOT_RUN |
