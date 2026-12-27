# Codex 远程工作台传输协议

协议版本 1 使用一个 WebSocket 中转。手机连接 `/v1/phone`，Windows 桥接连接 `/v1/desktop`。公网部署使用 WSS。局域网部署可使用 `ws://` 和私网 IPv4、Tailscale CGNAT 地址或解析到这些地址的 `.local` 主机名。配对文件用 `lanMode: true` 标记局域网模式。

1. WSS 首帧继续使用 UTF-8 JSON 对象 `{"token":"…"}`。局域网客户端先发送 `{"type":"hello"}`，收到中转的 `{"type":"challenge","nonce":"…"}` 后发送 `{"type":"authenticate","proof":"…"}`。`nonce` 是随机 32 字节的无填充 Base64url 编码。`proof` 是以 SHA-256 后的角色令牌字节为键、以 UTF-8 `codex-remote-lan-v1:<role>:<nonce>` 为消息计算的 HMAC-SHA256 小写十六进制，`role` 取 `desktop` 或 `phone`。两个角色使用独立随机令牌。启用 `RELAY_REQUIRE_CHALLENGE=true` 的中转只接受挑战认证。
2. 交换的应用帧为 `{"sealed":"…"}`。sealed 使用标准 Base64 编码，原始字节为随机 12 字节 nonce、AES-256-GCM 密文及 16 字节认证标签。两个端点持有同一 32 字节随机密钥。中转只转发密文，角色令牌和加密密钥分别生成。
3. 手机的明文请求为 `{"id":"UUID","method":"thread/read","params":{"threadId":"…"}}`。桥接的明文回执为 `{"type":"result","id":"UUID","ok":true,"result":{}}`，失败回执中 ok 为 false，并提供 error。通知为 `{"type":"event","method":"item/agentMessage/delta","params":{},"epoch":"…","seq":42}`。
4. 连接恢复可调用 `remote/sync`。参数 `after` 为客户端已处理的最后序号，`epoch` 为上一次桥接进程发布的标识。返回 `epoch`、`latest`、`complete` 和 `events`。回放缺失时重新校验目录版本和当前会话的历史锚点。
5. 请求方法由 Windows 桥接显式支持。App Server 接口可用情况通过 remote/status 返回。审批请求由 remote/pending/list 读取，回应通过 remote/pending/respond 绑定到原 App Server 请求，实际审批结果以原会话事件为准。中转不执行 RPC。

启用额外配对时，服务端根据已验证的角色凭据选择对应配对。地址和首帧格式保持一致。在线状态、转发队列和重连替换只作用于所在配对，每套配对各有一台电脑。

认证完成后，中转发送 `{"type":"ready"}`。带有 `heartbeat: true` 的中转还支持客户端发送 `{"type":"ping"}`，由中转直接回应 `{"type":"pong"}`。对端状态变化时，中转发送 `{"type":"peer","online":true}` 或 `false`。这些控制帧不进入应用层回放。

`remote/sidebar/get` 可传 `revision`。目录一致时返回 `unchanged: true`。桥接仍保留客户端版本时，返回 `baseRevision` 和 `patches`。每项补丁按 `path` 定位父目录，以 `order` 重排子项，并从 `nodes` 应用新增与变更项。客户端无法校验版本或完整应用时，重新请求目录。会话历史可在已知轮次和条目后继续读取，流式事件仍在长连接中实时到达。

#### 大目录分块与兼容

只有桥接声明 `features.sidebar.paged` 后，新客户端才在首个目录请求上附带 `paged: true`。未变化、普通全量、较小补丁保留原格式。若选定响应编码后超过 591,808 字节，桥接固定同一 revision 的完整 UTF-8 快照，再按 384 KiB 切片。分块以 `sidebarPage: 1`、`revision`、`bytes`、`offset`、`data` 返回，偏移和总长都按原始字节计，最后一项为标准 Base64。后续请求带 `paged: true`、`pageRevision` 和下一个 `offset`，不依赖最新目录的排序。传输仍经过原有认证、加密和帧上限检查。

首块必须从零开始。客户端仅在收到完整快照且版本、长度、顺序、UTF-8、目录结构及连接世代均有效时更新目录。单次组装上限为 8 MiB，解析仍限制 20,000 个节点、32 层。快照过期、换线、缺块等情况放弃本次读取，刷新时重新协商。旧端不启用分块。单条回放事件超过同一页预算时，桥接保留序号并用 `remote/reload` 引导重新读取，防止回放游标原地循环。

带有 `updatedAt` 的会话目录项可按 Unix 毫秒排序。缺少该字段时，客户端可沿用目录顺序。

若 `remote/status` 宣布 `remote/project/create`，手机可以给该方法传入 `{name}`。Windows 目录选择器打开后，桥接返回 `{pending:true, requestId}`。通过同一个 `requestId` 关联后续 `remote/project/create/result` 事件，其参数包含 `ok`，并在成功时带回 `project`，取消时包含 `cancelled`，失败时附带 `error`。只有 Windows 用户选择的目录会提交给 App Server。项目列表更新仍走目录修订号和同步流程。

当 Windows 配对文件设置了 `workspaceRoots`，手机还可以使用 `remote/status.methods` 宣布的目录浏览接口。调用 `remote/fs/list` 传入 `{}`，读取 `roots`，每项包含 `id` 和 `name`。传入 `{rootId,relativePath}` 读取当前目录的 `entries`，每项包含 `name` 和 `relativePath`，从根目录开始时 `relativePath` 为空字符串。若响应含有 `nextCursor`，下页请求带上 `cursor`。

使用当前目录可调用 `remote/project/createFromPath`，参数为 `{rootId,relativePath,name}`。若同时新建一个子目录，添加 `folderName`。成功时返回 `{project}`，目录树继续通过侧边栏修订号同步。所有目录在桥接端重新解析并校验是否位于配置的真实工作区根目录内。

支持大附件的桥接会在 `remote/status.features.documentAttachments` 声明 `uploadMaxBytes`、`uploadMaxTotalBytes` 和 `uploadChunkBytes`。旧版的 `maxBytes` 仍用于内联文档。

1. 调用 `remote/attachment/start`，传入 `{threadId,name,bytes}`，获取 `uploadId`。
2. 从偏移量 0 开始，依次调用 `remote/attachment/chunk`，传入 `{uploadId,offset,data}`。每块原始数据最多 256 KiB，`data` 为标准 Base64。用响应中的 `received` 核对进度。
3. 传完后，在原会话的 `turn/start` 或 `turn/steer` 输入里引用 `{type:"file",name,uploadId}`。桥接核对完整大小、会话和工作区，再把文档交给原会话。
4. 放弃发送时调用 `remote/attachment/cancel`。桥接也会清理未完成的暂存文件。

支持分块图片预览时，`remote/status.methods` 声明 `remote/image/info` 和 `remote/image/chunk`。先用 `{threadId,turnId,itemId}` 调用 `remote/image/info`，读取 `name`、`mime`、`bytes`、`revision` 和 `chunkBytes`。再逐块传入同一组 ID、`revision` 和 `offset` 调用 `remote/image/chunk`，按返回的 `offset` 和 Base64 `data` 组装图片。上限为 2 MiB，文件变化后需要重新获取元数据。仍使用 `remote/image/read` 的客户端继续使用原有的单次预览接口。
## V3 操作回执与信任边界补充

桌面账号明确变化时，桥接新建 epoch、清除旧回执窗口和待审批数据。状态返回可选的 `accountChanged` 标志，旧客户端仍遵循 epoch 变化的同步规则。项目文件分页可请求 `includeRevision`，下一页携带同一 `revision`，桌面检测到内容更新后要求刷新。

新版桥接在 `remote/status.methods` 声明 `remote/operation/status`。请求含 `operationId` 和 `operationEpoch`。可能返回 `missing`、`pending`、`accepted`、`rejected`、`unknown` 或 `differentEpoch`。仍在回执缓存中的成功结果可能附带 `receipt`。桥接按同一 epoch、账户和规范化请求指纹保护副作用。同一编号携带不同输入会被拒绝。应用应在传输前持久化操作编号，并在结果未知时核对权威回执。跨 epoch 禁止自动重放。

事件同步的 `complete` 在旧客户端仍表示回放窗口可用。新版可以发送 `through` 固定目标序号，并用返回的 `windowAvailable`、`target`、`nextAfter`、`hasMore` 和 `fullResyncRequired` 判断是否完成。客户端校验序号连续性。窗口过期时，重新取得目录、待处理请求和底部水位，然后按会话补读历史。

用法上的信任边界是已配对的 Windows 和手机。公网使用带证书校验的 WSS。局域网明文仅用于受支持的私网地址且需通过角色质询，业务通道继续使用 AES-GCM。中转只转发密文、限制消息和队列体积，掌握同一配对凭据的多台手机属于同一信任域。撤销或轮换需替换对应配对的中转凭据，同时更新可信端，审查中转和端点的控制权。发现手机丢失时应按部署的配对管理入口撤销。生成新配对时应重新生成共享密钥和角色令牌。

审批保持原生权限边界。通知栏快捷操作需主动开启。高风险的执行命令和授予权限要在请求详情中批准。日志只保存允许的元数据，排查应使用合成主题、假令牌和隔离测试实例。桥接不提供任意 shell RPC，文件读取仍受项目根目录和路径校验限制。

## 3.7.0 兼容扩展

协议仍为 1。手机应按能力协商，不能用 Windows 安装包版本代替正在运行的进程。所有扩展继续使用原有加密消息、配对和审批边界。

### 附件与下载

- 在支持断点续传且明确公布 uploadWindow 时，手机可对同一 uploadId 连续发出最多 4 个 remote/attachment/chunk。3.7.0 公网单块不超过 128 KiB。3.7.1 对支持并发及断点查询的桥接使用其 uploadChunkBytes，公网和局域网均不超过 256 KiB。桌面按接收顺序写入、验证偏移和重复块内容，仅在写入后返回 received。进度只累加连续确认的字节。临时失败先收齐在途响应、读取 remote/attachment/status，再从确认的前缀串行续传。上传完成不表示任务已执行。
- 旧版没有窗口能力时使用串行确认。remote/file/open 可返回 chunkBytes，手机先并发读取最多 4 块，再按首块耗时调整，最多 8 块。旧桥接先探测一块。按 id、offset、长度和 SHA-256 校验，按序写入，校验失败不发布残缺文件。传输沿用 JSON / Base64，带宽统计应区分原文件与线上密文字节。
- 会话变更废弃旧传输。发送、插入、停止、切号与审批的结果不确定时先核对原操作回执，禁止通过重新生成操作 ID 自动重发。

### 账号和额度

remote/account/list 的可选布尔参数 refresh 触发上游强刷，due 只针对到期的 Cockpit 账号及当前原生账号，poll 读取后台结果。并发读取共享任务，列表最多等待额度任务 450 ms，该期限不含原生身份和账号目录查询。单桥接同时最多 4 个 Cockpit 额度任务。返回 bridgeNowMs 和每个账号的 quota。窗口 key 由限额桶和 primary 或 secondary 组成。resetsAt 为 Unix 秒，sampledAtMs 是上游提供的采样时间，readAtMs 是桥接读取时间，手机另记本地接收时间及单调时钟。截止时间到达只标记待核实。syncing、issue、historical 和 source 分别描述同步、失败、历史与来源。ordinaryUsageAllowed 缺失代表未知。available 表示切换路径可用，不代表还有额度。收到 account/rateLimits/updated 后作废原生读取缓存，下一次读取重新核实归属。

### 切号与终态

手机按电脑、账号作用域、桥接 epoch、事件 seq、threadId 和 turnId 核对结果。切换后重置订阅与可见缓存，隔离旧能力令牌。启用切号的电脑默认使用 `currentAccountOnly: true` 核对目录与单条会话。切换期间到达的请求只在同一 app-server 生命周期内保留，重新确认权限后换用新 requestId。进程重启后以新进程实际提供的请求为准。

**个人电脑可选的本机历史共享**

从 3.7.4 起，Windows 正式包的「设置本机会话范围.cmd」可在每台电脑切换该选项。`remote/account/list.localThreadHistory` 是当前生效范围，旧桥接缺失该字段时手机不推断范围。在启用账号切换的 Windows 桥接安装目录中，本机用户可创建普通文件 `local-history.enabled`，内容仅为 `paired-local-history-v1`（UTF-8 无 BOM）。删除此文件可恢复默认隔离。两种操作均在下次正常重启 Codex 后生效。安装包不包含该文件，手机和中转无权更改该配置。授权覆盖这台桥接已配对的手机。关闭后不会追溯删除已交付给手机的历史副本。

核实当前 ChatGPT 身份后，`remote/status.features.localThreadHistory` 为 true。目录、归档、搜索、按 ID 打开和实时事件以本机 Codex 返回的可用主会话为限。`thread/list` 使用 `currentAccountOnly: false` 与 `modelProviders: []`，`thread/search` 只调整前者。临时会话、附属会话与子代理不列入。仅使用 API Key 等提供方凭据时保留原目录范围。退出登录时不开放共享。

旧版 `paired-local-history-v1` 仅授权历史共享。手机可读取和恢复旧会话，并以当前账号发起新一轮。继续沿用原有发送确认、运行中检查、操作去重与账号切换屏障。共享目录不授权回退、修改权限或处理旧账号的审批与提问。新一轮的控制权依据同一 epoch 内实际收到的 `turn/start` 回执和对应 turnId 核对。切号不会迁移草稿、待发消息、审批凭据或旧事件。可运行 `node --test desktop/account-switch.test.mjs` 使用隔离数据回归。

**3.7.5 本机完整操作**

在个人电脑上使用新版「设置本机会话范围」明确授权，标记内容为 `paired-local-control-v2`。旧版仅历史授权不会自动扩大。核实账号后，`remote/status.features` 和 `remote/account/list` 同时返回 `localThreadHistory` 与 `localThreadControl` 为 true。所有已配对手机均可对本机可用主会话使用相同的操作，包括插入、排队、停止、编辑队列、改名、归档、修改权限、审批和回答问题。原生权限检查、完整访问确认和每项审批仍然有效。已运行任务的计费与可用性由 Codex 决定。

切号后重新确认会话，尚未解决的请求换发 requestId。旧 epoch 的发送、审批、在途附件及事件不能用于新连接。不会自动接受审批、重发消息或重启任务。手机在同一配对下共享会话缓存、草稿、未读结果和跟踪状态。没有共享草稿时，仅在打开对应会话后尝试读取当前账号的旧草稿。切号凭证和待核对的发送回执仍按真实账号保存。

turn/interrupt 返回成功仅确认操作收到。turn/completed 的明确状态和对应轮次的历史是终态证据。没有完成时间的 interrupted 历史、非标准 cancelled、监听中断和空快照不能单独证明停止。手机保留待核实线索，同一轮后续流可恢复执行显示。默认按账号隔离待核实任务和未读标记，完整操作模式按电脑配对保存。协议依据见 [Codex app-server 文档](https://developers.openai.com/codex/app-server/) 与本机 0.180.0-alpha.5 导出的 schema。accountSession/list 和 accountSession/switch 属实验能力，不能假定每台电脑支持。

### 3.7.1 双向文件分块

外层仍为原有的加密 JSON 信封，中转无须升级。手机对每个 remote/file/chunk 请求在顶层携带 acceptFile 值 raw-v1。仅成功的文件读取可以使用紧凑回复。电脑在 remote/status 的 features 中标出 compactUpload 值 raw-v1 后，手机才能对 remote/attachment/chunk 使用紧凑请求。断开时清除该能力。未协商时使用原 JSON。无固定每秒速率限制，窗口、单帧大小、内存队列、磁盘确认、失败后的退避及超时仍有效。

认证解密后的明文首三字节依次为 00 46 31（下载）或 00 55 31（上传），随后两字节为无符号大端头长度，UTF-8 JSON 头至多 512 字节，余下为非空分块原始字节。下载头包含 request、id、offset、sha256，分别为请求编号、下载编号、偏移和该块摘要，块长不超过 288 KiB。上传头包含 id、uploadId、offset、epoch，块长不超过 256 KiB。桥接只重建上传分块操作，继续按原会话、归属、偏移及文件限制检查。下载端仍校验编号、偏移、长度与摘要。失败回复沿用普通格式。

remote/account/list 返回 targetedQuota 为 true 时，refresh 为 true 可带 targetId（当前列表中的不透明账号编号）只刷新指定账号。未匹配时不会转为刷新全部。采样超过 10 分钟提示历史。强刷仍收到旧采样提示未核实。重置日期允许上游修正，已有新周期不会被过期窗口覆盖。

### 3.7.2 大文件下载

公网主连接以 `?files=1` 请求能力，仍按 v1 认证。支持该能力的中转在 ready 中附带 fileTicket，取 32 个随机字节的十六进制值，仅在这个角色的主连接存活期间有效。只在 Android 和 Windows 都支持时启用。手机在 remote/file/open 顶层声明 acceptLanes 为 1，桥接对至少 2 MiB 的文件回传 fileLanes 为 1。手机随后的 remote/file/chunk 同时请求 raw-v1 和 acceptLanes。上传、命令、审批、心跳和错误回执保持原连接。旧中转忽略查询参数，不回传票据。局域网质询连接维持旧路径。

每端按需在同一角色路径建立最多四条附属连接。首帧只包含 lane 和 credential，值分别为会话票据和本角色原有凭据。中转须匹配角色、配对、主连接及连接数。成功后回复 fileReady，附属连接不参与在线计数或顶替主连接。禁止打印握手正文，查询串中不放凭据。桥接发送原 raw-v1 的 AES-GCM 二进制信封，去掉外层 Base64 和 JSON。中转按接收端排队字节数选择连接，平局时轮转。同配对另一台未启用附属连接的手机仍接收原加密 JSON 格式。手机解密后仅接受 raw-v1 文件块，按当前主连接、请求、会话、偏移和摘要验证后有序写入。断开主连接时撤销附属连接。空闲 20 秒后客户端释放附属连接。

首批最多等待 1.5 秒建立附属连接，失败走普通分块。未收到的分块在 8 秒后检查，最近 3.5 秒仍有进度则延后，最迟第 18 秒通过主连接补读一次。只允许用相同请求编号和 epoch 补读文件块，迟到副本不会重复写入。仍遵守单次 45 秒超时。手机只有实际收到二进制加密块才显示“并行加密下载”。外部 HTTPS 文件链接使用原网站下载路径。

Windows 桥接在支持 http.setGlobalProxyFromEnv 的 Node 上识别用户环境既有的本机 HTTP 代理（HTTPS_PROXY，字面地址 127.0.0.1 或 [::1]，显式端口，无认证信息）。仅对符合条件的公网 WSS 构造连接时使用，沿用 NO_PROXY，不改变系统设置、证书校验或 Codex 子进程。初始握手失败后 5 分钟内回到原有网络路径。CODEX_REMOTE_DIRECT=1 可关闭这项自动识别。Node 自行启用的代理策略仍由 Node 管理。

### 3.7.3 双向并行传输

支持双向的公网客户端使用 `?files=1&duplex=1`。只有拿到主连接的 fileTicket 和 duplex=8 时，才协商扩展能力。旧手机只使用下载通道，上限仍为 4。旧中转不返回 duplex，手机继续单连接上传。新版手机对大文件打开请求带 wideDownload=true，桥接确认 downloadWidth=8 时首批 8 块，随后按首块耗时和内存动态调整，最多 12 块。6 MiB 以上最多开 8 路，2 至 6 MiB 下载最多 4 路。外部 HTTPS 链接沿用原站路径。

上传保留原先的身份、epoch、uploadId、会话和工作区检查。只有可续传的 remote/attachment/start 同时声明 uploadLanes=true，经支持双向通道的桥接和中转确认后，才对至少 512 KiB 的文件使用附属连接。小于 6 MiB 的附件请求 4 路，其余请求 8 路，同一主连接复用已建立的通道。每次最多 8 块在途。附属连接仅收发 AES-GCM 加密的 F1 下载回执或 U1 上传块，不能传入任意 JSON 命令。所有上传确认继续走原主连接。

桥接最多等待 7 个超前分块。磁盘按连续前缀写入，缺口未填不增长 received，重复块核对原数据。单个块的确认对应该块末尾，remote/attachment/status 返回完整连续前缀。缺口 24 秒超时或取消后释放等待者。手机仅对未确认的文件块进行同一编号的一次主连接补发，给前缀修复预留时间。完成的操作、任务和审批不会因文件通道异常而重放。
