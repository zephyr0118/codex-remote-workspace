# Codex Remote 中转服务

Windows 与 Android 分别通过 WebSocket 主动连接，服务按原样转发端到端加密消息。每套配对对应一台在线电脑，同套凭据的桌面连接会彼此顶替。使用不同配对的电脑可以共用中转地址，同时保持在线。手机重连后可向对应电脑请求最新会话状态。服务以 JSON 记录角色上下线、关闭码、转发帧数与队列峰值，日志只含连接元数据。

## Docker Compose 部署

在新的服务目录内执行。默认只监听主机的 `127.0.0.1:18765`。用独立的 Compose 项目名启动，停用时只操作该项目。

```sh
sh ./init-local.sh
docker compose -p codex-remote-relay config --quiet
docker compose -p codex-remote-relay up -d --build
curl --fail --silent --show-error http://127.0.0.1:18765/healthz
```

已有 HTTPS 代理可把专用域名上的 `/v1/`、`/healthz` 和 `/downloads/` 转给该回环端口。WebSocket 路径需透传 HTTP 1.1 Upgrade，并允许超过 75 秒的连接空闲时间。Windows 和安卓均填同一个 HTTPS 域名对应的 `wss://` 地址。更换本机端口时设置 `RELAY_PORT`。部署前可以用 `ss -ltn` 检查端口占用。

`init-local.sh` 会创建只向当前管理员开放的 `.env.relay`。也可以用下列变量填入由独立高熵角色令牌计算出的 64 位小写十六进制 SHA-256 摘要。Windows 和手机仍使用原令牌，端到端加密密钥留在两台设备。

| 配置 | 作用 |
| --- | --- |
| `DESKTOP_TOKEN_SHA256` 或 `RELAY_DESKTOP_TOKEN` | Windows 连接令牌 |
| `PHONE_TOKEN_SHA256` 或 `RELAY_PHONE_TOKEN` | 安卓连接令牌 |
| `DOWNLOAD_TOKEN_SHA256` 或 `RELAY_DOWNLOAD_TOKEN` | 独立的下载口令，可选 |
| `RELAY_LISTEN` | 进程监听地址，原生启动默认 `127.0.0.1:8080` |
| `RELAY_ARTIFACT_DIR` | 安装包和手册目录，可选 |
| `RELAY_MAX_QUEUE_ENTRIES` | 每个连接的待转发帧数上限，默认 512，可配置 1–4096。待发送数据和正在写入的帧共用 16 MiB 上限 |
| `RELAY_REQUIRE_CHALLENGE` | 设为 `true` 后两种角色都必须采用挑战认证。适用于专用局域网服务 |
| `RELAY_ADDITIONAL_PAIRS` | 同一中转上最多 15 套额外配对，由角色令牌摘要组成的 JSON 数组 |

裸令牌也可通过对应的 `_FILE` 变量读取。每个角色只需一种配置，三种令牌必须各不相同。启用容器后可执行 `docker compose -p codex-remote-relay ps` 查看健康状态。

给新电脑生成一套新的配对，保留首台电脑现有的角色令牌配置。将新配对 `relay.env` 里的 `DESKTOP_TOKEN_SHA256` 和 `PHONE_TOKEN_SHA256` 加到服务端 `RELAY_ADDITIONAL_PAIRS`。例如将下面两个占位符替换成各自的 64 位小写十六进制摘要。

```dotenv
RELAY_ADDITIONAL_PAIRS='[{"desktopTokenSha256":"<新电脑的 DESKTOP_TOKEN_SHA256>","phoneTokenSha256":"<新电脑的 PHONE_TOKEN_SHA256>"}]'
```

每套配对的角色凭据须与其他配对及下载凭据不同。配置生效后，两台电脑可以使用相同 WSS 地址。手机分别导入两份手机配对资料，通过连接设置切换。新增电脑沿用服务原有的安装包下载账号。

局域网部署可将 `RELAY_BIND_IP` 设为中转主机的私网地址，并把配对脚本生成的 `relay.env` 作为 `RELAY_ENV_FILE` 传给 Compose。使用该地址和映射端口生成手机与桌面配对信息。启用挑战认证后，角色令牌摘要也是认证凭据，应按密钥保管。通过公网代理部署时继续使用 `wss://`。

## Android 安装包和说明书

将签名安装包保存为 `artifacts/codex-remote-android.apk`，手册保存为 `artifacts/user-guide.md`，校验值可保存为 `artifacts/sha256.txt`。使用下载令牌作为密码和用户名 `download`，在浏览器经 HTTPS 访问 `/downloads/codex-remote-android.apk` 或 `/downloads/user-guide.md`。下载支持 Range 请求，可继续中断的下载。服务容器仅以只读方式挂载该目录。

使用 Nginx 示例时，客户端通过 HTTPS 的 `/downloads/latest.json` 读取公开更新清单。将已核对的 `artifacts/latest.json` 放到独立的静态目录，确保 Nginx 能访问该文件。首次应用站点片段时运行 `nginx -t` 并平滑重载，后续替换清单即可。

```sh
sudo install -d -m 0755 /var/www/codex-remote-releases
sudo install -m 0644 artifacts/latest.json /var/www/codex-remote-releases/.latest.json.next
sudo mv -T /var/www/codex-remote-releases/.latest.json.next /var/www/codex-remote-releases/latest.json
```

## 自助添加电脑

为管理页单独生成一个随机 32 字节以上的口令。将小写十六进制 SHA-256 摘要设置为 `RELAY_SETUP_ADMIN_SHA256`，或通过 `RELAY_SETUP_ADMIN_TOKEN_FILE` 提供口令文件。同时设置独立可写的 `RELAY_SETUP_REGISTRY`。Docker 部署可叠加 `compose.setup.yaml`，预先创建 `RELAY_SETUP_STATE_DIR` 并授予容器用户 65532 写入权限。将该目录加入私有备份。自助注册成功后新档案即时可用，已有静态配对保留，总共最多 16 台电脑。

在 Windows 运行 `desktop/Package-Setup.ps1 -RelayOrigin https://你的域名`，把生成的 `codex-remote-windows.zip` 放入 `artifacts` 目录。启用自助接入后这个安装包可直接通过 HTTPS 下载，包里只有通用程序和中转地址。管理页面在 `/v1/setup`，用户名 `setup`，密码是单独生成的管理口令。只通过有效证书的 HTTPS 暴露页面和注册接口。Nginx 示例文件已包含所需路由。

中转盘上只保存角色令牌摘要和设备名称。桌面令牌、手机令牌及端到端密钥在电脑上生成。管理页生成的一次性邀请只能注册一台电脑，撤销后该电脑和手机档案将断开。

## Linux ARM64 本机检查

用 Go 1.26 构建独立二进制，在 Oracle ARM64 主机用普通用户验证回环服务。测试复用上节的密钥配置，在测试完成后退出进程。

```sh
go test ./...
GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags='-s -w' -o codex-remote-relay-linux-arm64 ./cmd/relay
set -a
. ./.env.relay
set +a
RELAY_LISTEN=127.0.0.1:18765 RELAY_ARTIFACT_DIR="$PWD/artifacts" ./codex-remote-relay-linux-arm64
```

在另一终端运行 `./codex-remote-relay-linux-arm64 -healthcheck http://127.0.0.1:18765/healthz`。服务测试包含真实 WebSocket 双向转发、重连、离线通知、凭据隔离、尺寸限制和安装包断点下载。

## WebSocket 协议

桌面连接 `/v1/desktop`，手机连接 `/v1/phone`。已有 WSS 客户端继续通过 `{"token":"…"}` 认证。局域网客户端发送 `{"type":"hello"}` 后，服务返回 `{"type":"challenge","nonce":"…"}`。客户端在同一连接发送 `{"type":"authenticate","proof":"…"}`。证明是以角色令牌的 SHA-256 原始 32 字节为密钥，对 UTF-8 字符串 `codex-remote-lan-v1:<role>:<nonce>` 计算的 HMAC-SHA256 小写十六进制。随机挑战每条连接重新生成。角色为 `desktop` 或 `phone`。

认证成功后返回 `{"type":"ready","heartbeat":true}`。支持此能力的客户端可发送 `{"type":"ping"}`，服务在同一连接返回 `{"type":"pong"}`。已有客户端可以继续处理 `ready` 类型与 WebSocket 控制帧。另一端在线状态变更时会收到 `{"type":"peer","online":true}` 或 `false`。服务收到 `SIGINT` 或 `SIGTERM` 时通知在线设备离开，客户端随后重连。

应用消息是 `{"sealed":"…"}`，Base64 顺序为 12 字节随机 nonce、AES-GCM 密文和 16 字节认证标签。服务按原字节顺序转发，单消息上限为 8 MiB。离线时发件侧会收到 `peer_offline`，收件队列拥塞时发件侧会收到 `peer_busy`，收件侧重连后重新同步。服务不会缓存在两端断线期间发送的消息。
