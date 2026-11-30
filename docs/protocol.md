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
