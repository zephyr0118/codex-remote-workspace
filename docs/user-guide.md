# Codex 远程工作台使用手册

## 开始使用

这套连接由安卓应用、WebSocket 中转和 Windows 桥接组成。Codex 继续在电脑上运行，手机使用电脑上的原项目和原会话。手机与 Windows 桥接持有加密密钥，中转负责传送加密后的消息。

### 1. 确认服务地址

准备自己的 HTTPS 域名，并在该域名上把 WebSocket 和下载请求转到中转服务。使用 `https://你的域名/healthz` 检查服务，安卓连接中填入对应的 `wss://你的域名`。安卓和电脑可以在不同网络上。连接时，电脑需要处于开机状态，Codex 需要已经启动。

在家庭局域网或 Tailscale 内也可使用 `ws://`。从中转所在的 Windows 主机运行 `.\scripts\New-Pairing.ps1` 可自动选择私网 IPv4 和端口 `18765`。使用其他主机作为中转时，传入实际的 `-RelayUrl 'ws://192.168.1.20:18765'`。将生成的 `relay.env` 用于局域网中转。使用 Docker Compose 时，把 `RELAY_BIND_IP` 设为中转主机的私网地址，然后启动对应的 Compose 项目。局域网配对使用挑战认证。

### 2. 安装 Windows 桥接

Windows 桥接需要 Node.js 22 或更新版本，适用于 Microsoft Store 安装的 Codex。已有配对资料时直接使用原文件。自行在其他服务器部署时，可在项目目录生成一套资料，使用自己的地址替换示例。

```powershell
.\scripts\New-Pairing.ps1 -RelayUrl 'https://remote.example.com'
.\desktop\install.ps1 -ConfigFile "$env:LOCALAPPDATA\CodexRemotePairing\pairing-desktop.json"
```

也可以解压 Windows 发行包，在解压目录运行 `install.ps1` 并传入同一份电脑配对文件。安装以后，完整退出一次 Codex，再从原来的 Windows 入口打开。桥接会在后续每次启动时查找 Windows 当前登记的官方安装。需要还原时，运行发行包中的 `uninstall.ps1`，再从原入口重新打开 Codex。

手机令牌、电脑令牌和下载令牌各自独立。手机只需要手机令牌及共享加密密钥。请通过可信方式把手机配对信息送到自己的手机。

### 3. 安装安卓应用

在安卓上打开 `codex-remote-android.apk`。系统可能要求允许当前文件管理器安装应用。已有配对的手机可以直接覆盖安装，保留原连接。首次安装时，在电脑双击「手机扫码配对」，再在安卓「远程工作台」选择「连接 → 扫码连接」并允许相机访问。手机识别配对码后会自动保存资料并尝试连接。

也可以在安卓端通过「从文件导入」选择 `pairing-phone.json`、粘贴文件内容，或分开填写中转地址、手机令牌和共享密钥。连接提示显示电脑在线后，即可同步项目和会话。配对码在 Windows 本机显示，请只让自己的手机扫描。

## 使用原会话

- 首页显示最近会话。「导航」里可以切换项目、打开桌面目录，或查看「已归档会话」。如果一条会话需要处理请求，列表会在对应会话上显示「待你确认」。使用「查内容」搜索电脑上此账号的历史正文，点结果进入原会话。
- 点开原会话后，用「对话」「执行过程」「文件变更」查看消息、流式回复、命令输出和差异。浏览旧消息时，新输出会出现返回最新位置的提示。
- 手机会在本地加密缓存目录和最近打开的会话。离线时可读取已保存的部分，发送和审批需要电脑在线。重新连接会校验目录版本和会话进度，优先补读变化。
- 在会话中输入消息即可继续。当前轮进行时，输入框旁可直接「插队」调整当前轮的方向，或「排队」留到下一轮。点「停止」可中断当前轮。在队列中可编辑文字或调整顺序。
- 打开待处理请求，检查电脑返回的动作内容，再选择批准这一次、拒绝或回答问题。
- 在项目页可以直接新建会话。Windows 桥接配置了可浏览的目录时，在手机点「新增项目」，可选择已有文件夹或新建子文件夹。也可以使用「在电脑选择」打开 Windows 文件夹选择器。会话菜单还提供模型、重命名、归档、项目或分组移动和队列管理。具体选项取决于当前桌面接口。
- 点击输入栏「＋」可拍照或选取照片和文件。发送前可以预览或逐个移除附件。配合支持分块上传的 Windows 桥接，单份文档最高 32 MiB，每条消息的上传文档合计最高 64 MiB，最多 6 个附件。旧桥接仍使用单份 380 KiB、合计 400 KiB 的内联限制。附件支持 PDF、Office 文档、压缩包、常用代码与配置文件，以及 PNG、JPEG、WebP 等类型。发送成功后，文档写入原会话工作区的 `.codex-remote-attachments`。
- 手机换网时会先检测当前连接，恢复后补读状态。提交中的动作若状态不明，先刷新原会话并检查回执。

### 响应速度和阅读设置

点输入框上方的模型按钮。在「响应速度」中选「沿用桌面」「标准」或「Fast」，再点「应用」。Fast 仅对桌面 Codex 返回支持该档位的模型开放。选择适用于从手机开始的新一轮。已运行的轮次和继续追加到该轮的消息沿用当前设置。

从侧边导航打开「外观设置」，可切换浅色、深色或纯黑 OLED，选择强调色、阅读字号和代码字号。这里也可调整发送后是否收起键盘，以及任务运行时是否保持屏幕常亮。长按自己发过的文字可以复制、编辑后再次发送或引用。

### 代码、Git 与常用操作

- 在项目页顶栏或会话菜单打开「代码与 Git」，可筛选项目文件、逐页查看 UTF-8 文本，以及查看 Git 分支、变更和最近 10 条提交。文件页的「引用此文件提问」会把 `@文件路径` 插入草稿。
- 代码块可换行、复制、展开和全屏查看。全屏阅读器支持查找和缩放。会话的「文件变更」可按文件展开补丁、查看旧行和新行编号、复制指定补丁。
- 输入 `/` 可查看当前会话支持的快捷指令，例如 `/files`、`/git`、`/model` 和 `/queue`。输入框上方的「常用模板」可填入内置提示词或管理自定义模板。麦克风按钮会调用设备上的系统语音识别。
- 会话菜单的「导出为 Markdown」可选是否包含命令与文件变更。应用生成 `.md` 文件后打开 Android 分享选择器。分享接收项由系统和已安装的应用提供。

### 多电脑与后台通知

在「连接设置」可新增、编辑和切换电脑档案，侧边导航底部也可直接换电脑。已保存的单电脑配对会迁移到加密档案。每个档案有自己的连接资料，切换电脑后会加载该档案的会话。

两台电脑可同时在线，手机在当前选中的档案中查看、发送和审批。每台电脑分别生成配对资料。同一个地址可以供多台使用，相同的桌面配对文件会使两台轮流顶替连接。中转的额外配对配置见 [多电脑中转设置](../relay/README.md#docker-compose-部署)。

开启「后台保持连接」并授予 Android 通知权限后，待审批、待回答和任务结果会通过独立通知渠道提示。点击通知可打开原会话。支持的审批能从通知栏批准或拒绝，待回答的问题会打开填写界面。默认开启「锁屏隐藏通知敏感内容」，可在连接设置中调整。

可为局域网主地址配置公网备用地址。配对示例使用两个已经规划好地址的中转服务。

```powershell
.\scripts\New-Pairing.ps1 -RelayUrl 'ws://192.168.1.20:18765' -FallbackRelayUrl 'https://remote.example.com' -Destination "$env:LOCALAPPDATA\CodexRemotePairing"
```

用 `relay.env` 部署局域网中转，用 `relay-fallback.env` 部署 TLS 保护的公网中转，再安装对应电脑配对文件并导入手机配对文件。两边使用同一套角色令牌摘要。App 会先尝试局域网，约 1.8 秒后可转到备用地址。Wi-Fi 恢复后，手机探测局域网并在手头请求已确认时尝试切回。连接设置显示当前通道和 RTT，「连接诊断」可复制不含地址与令牌的状态报告。

## 日常更新

Codex 可以继续从原 Windows 安装渠道更新。桥接和配对保存在单独的用户目录。常规更新且 App Server 接口保持兼容时，仍用同一个 WSS 地址和原配对。若界面显示某个操作暂不可用，请查看连接诊断中的能力状态。实验性接口及桌面独占的功能取决于当时安装的版本。

### 从手机选择 Windows 目录

安装桥接前，在电脑配对文件 `pairing-desktop.json` 中加入 `workspaceRoots`。例如可以添加下面这一项，将示例路径换成你希望手机可以访问的目录。

```json
"workspaceRoots": ["D:\\Projects", "C:\\Workspace"]
```

用这份电脑配对文件运行 `desktop/install.ps1`。再次打开电脑 Codex 后，手机的「新增项目」会列出所配置的目录。已安装的用户也可在 `%LOCALAPPDATA%\CodexRemoteBridge\desktop-pairing.json` 添加该字段，再重新打开电脑 Codex。

## 常见情况

在 Windows 项目目录运行 `.\scripts\Check-Status.ps1` 可检查配对资料、中转 `/healthz`、桥接进程、Codex 路径和最近 20 条脱敏日志。默认日志在 `%LOCALAPPDATA%\CodexRemotePairing\bridge.log`，每个文件最大 2 MiB，保留一个轮转文件。日志记录连接事件、请求名称、耗时和错误码。

运行 `.\scripts\New-Shortcuts.ps1` 可生成扫码配对和托盘两个快捷方式。托盘用绿、黄、红区分手机在线、等待连接和离线，可显示配对码、打开日志和运行连接自检。桥接每两秒更新 `%LOCALAPPDATA%\CodexRemotePairing\bridge-status.json`，记录连接、进程、手机数量和心跳状态。

Windows 桥接按电脑配对文件的 `codexPath`、环境变量 `CODEX_REMOTE_OFFICIAL_PATH`、Store 安装位置和 `PATH` 中的 `codex.exe` 顺序查找可执行文件。`Check-Status.ps1` 显示最终检测到的路径和版本。

| 现象 | 处理 |
| --- | --- |
| 中转连不上 | 确认域名证书有效，浏览器打开 `/healthz` 有正常响应，反向代理允许 WebSocket 升级。 |
| 中转通畅，电脑离线 | 确认 Windows 已开启桥接，退出 Codex 后从原入口重开，并检查电脑令牌。 |
| 密钥校验失败 | 重新核对两端使用的共享密钥。手机令牌与共享密钥是不同的配置项。 |
| 操作已提交，状态尚不明确 | 先打开原会话确认当前轮及回执，再决定是否发送新操作。 |
| 手机安装提示签名冲突 | 检查现有版本和新的 APK 是否使用同一发行签名。保留原应用数据可以保留配对。 |

## 服务器维护

把配对目录中的 `relay.env` 作为 `relay/.env.relay` 保存到服务器。该文件包含角色令牌摘要。共享加密密钥由 Windows 和安卓分别保存。

在包含 `compose.yaml` 的部署目录中把 APK、此手册及 SHA-256 校验文件放入 `artifacts`，然后通过独立 Compose 项目启动。

```sh
chmod 600 .env.relay
docker compose -p codex-remote-relay up -d --build
curl --fail http://127.0.0.1:18765/healthz
```

默认可以通过本机回环端口 `18765` 接入 TLS 反向代理。让代理处理此应用专用域名上的根路径及 WebSocket 升级。浏览器可打开该域名的 `/downloads/codex-remote-android.apk`、`/downloads/user-guide.md` 及 `/downloads/sha256.txt`，使用配对目录的 `download.txt` 中提供的下载账号。更新容器时保留配置与制品目录，更新后检查健康接口及一次两端连接。

如果主机使用 Nginx，可在相应 HTTPS 站点的 server 块中包含随部署文件提供的 `nginx-codex-remote.locations.conf`，检查配置后重载。该配置只绑定本应用的 WebSocket、健康检查和下载路径，继续使用现有站点的证书。

```sh
nginx -t
systemctl reload nginx
curl --fail https://remote.example.com/healthz
```

工作台同步配对电脑上的本机 Codex 会话。中转默认支持最多四台安卓设备同时连接。需要单设备连接时，在中转环境中设置 `RELAY_ALLOW_MULTI_PHONE=false`。

## 本机回归验收

- 在安卓模拟器导入测试配对文件，打开原会话。用支持 Fast 的模型各发送一次标准和 Fast 消息，核对本机 App Server 收到的档位。
- 查看长回复、代码折叠、全屏查找、Diff 行号、浅色／深色／OLED、软键盘和宽屏双栏。
- 从项目页或会话打开代码浏览器，检查目录筛选、文件引用、Git 状态、斜杠指令和 Markdown 导出。
- 验证旧档案迁移和电脑切换。开启后台连接，确认完成通知可打开原会话，并检查待回答和审批通知分别走对应操作。
- 在具备局域网与公网两个中转的环境中验证拔掉主线路后的切换，并确认 Wi-Fi 恢复后能切回。观察托盘的手机数量和心跳是否随连接变化。

```powershell
Push-Location relay
go test -race ./...
Pop-Location
node --test desktop/*.test.mjs
python -m unittest discover -s tests -p 'test_*.py'
.\android\gradlew.bat -p android :app:assembleDebug :app:testDebugUnitTest
```
