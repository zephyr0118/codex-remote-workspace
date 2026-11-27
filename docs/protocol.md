# Codex 远程工作台传输协议

协议版本 1 使用一个 WebSocket 中转。手机连接 /v1/phone，Windows 桥接连接 /v1/desktop。部署使用 WSS，开发测试可使用本机环回地址。

1. 首帧为 UTF-8 JSON 对象 `{"token":"…"}`。两个角色使用独立随机令牌。中转认证后发 `{"type":"ready"}`，对端状态变化时发 `{"type":"peer","online":true}` 或 `false`。
2. 交换的应用帧为 `{"sealed":"…"}`。sealed 使用标准 Base64 编码，原始字节为随机 12 字节 nonce、AES-256-GCM 密文及 16 字节认证标签。两个端点持有同一 32 字节随机密钥。中转只转发密文，角色令牌和加密密钥分别生成。
3. 手机的明文请求为 `{"id":"UUID","method":"thread/read","params":{"threadId":"…"}}`。桥接的明文回执为 `{"type":"result","id":"UUID","ok":true,"result":{}}`，失败回执中 ok 为 false，并提供 error。通知为 `{"type":"event","method":"item/agentMessage/delta","params":{},"epoch":"…","seq":42}`。
4. 连接恢复可调用 `remote/sync`。参数 `after` 为客户端已处理的最后序号，`epoch` 为上一次桥接进程发布的标识。返回 `epoch`、`latest`、`complete` 和 `events`。回放缺失时重新校验目录版本和当前会话的历史锚点。
5. 请求方法由 Windows 桥接显式支持。App Server 接口可用情况通过 remote/status 返回。审批请求由 remote/pending/list 读取，回应通过 remote/pending/respond 绑定到原 App Server 请求，实际审批结果以原会话事件为准。中转不执行 RPC。

`remote/sidebar/get` 可传 `revision`。目录一致时返回 `unchanged: true`。桥接仍保留客户端版本时，返回 `baseRevision` 和 `patches`。每项补丁按 `path` 定位父目录，以 `order` 重排子项，并从 `nodes` 应用新增与变更项。客户端无法校验版本或完整应用时，重新请求目录。会话历史可在已知轮次和条目后继续读取，流式事件仍在长连接中实时到达。
