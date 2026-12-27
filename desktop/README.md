# Codex Remote Windows 桥接器

桥接器与 Windows 上的官方 Codex 共用当前 App Server。手机操作会落到原项目和原会话，回复增量、命令输出、任务状态、文件差异及支持的审批通过同一个连接推送。运行期间发生短时断线，可从电脑端补收近期事件。

## 安装与启用

需要 Windows 版官方 Codex 和 Node.js 22 或更新版本。解压 Windows 发行包，将单独提供的桌面配对文件放在 Windows 用户目录中。从解压目录执行以下命令，将 `desktop-pairing.json` 改成其完整路径。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\install.ps1 -ConfigFile "C:\Users\你的用户名\desktop-pairing.json"
```

安装后把当前 Codex 完整退出，再从原来的 Windows 快捷方式打开。Windows 端配置留在 `%LOCALAPPDATA%\CodexRemoteBridge`。如有旧的启动扩展，安装会记录其设置，便于恢复。需要同时运行且已验证旧扩展能正常工作时，可用 `-ChainPrevious` 链接原扩展。

公网配对使用 `wss://` 中转地址。局域网部署可使用 [私网中转配置](../docs/user-guide.md#1-确认服务地址)。电脑配对文件含 `relayUrl`、`token` 和 `key`，局域网配对还带有 `lanMode: true`。配对文件保存在自己的设备上。

## 下载会话文件

安卓 3.4.7 和 Windows 桥接 3.2.6 起，点会话中的文件名，再点「下载到手机」。Android 10 及以上默认保存在「下载 / 远程工作台」，旧系统由用户选择保存位置。手机会验证电脑文件的每个分块。预览图片可另存为 PNG。常见 HTTPS 文件链接由手机直接下载，登录受限的链接可改用浏览器。

电脑端支持会话工作目录内的普通文件、原回复明确引用的本机交付文件及可以从原消息读取的附件。工作区外的文件需要核对原消息。目录、网络共享、链接文件、受保护的配置和密钥不提供下载。文件移走或传输中发生改动时，请重新生成或重新下载。

## 使用与更新

手机通过中转服务连接电脑后可打开原会话、在电脑的现有项目中新建会话、发消息、改方向、排队、停止当前轮和处理受支持的审批。开始或改变当前轮方向时，可以混合发送最多 6 张图片和文档，附件合计最多 400 KiB，单份文档最多 380 KiB。电脑把文档副本放入原会话工作区的 `.codex-remote-attachments` 目录。打开界面里的截图需要 Codex 产生可读的工作区截图项目，单图预览上限为 420 KB。对话内容由手机和电脑加密，中转服务仅传递密文。审批遵守 Codex 原有权限要求，单次审批授权限当前轮。安卓 3.4.6 和桥接 3.2.5 起，可在会话右上角或输入工具中打开「会话权限」，按会话选择请求批准、只读或完全访问。更改从下一轮开始，作用于电脑和手机。完全访问需额外确认，允许访问工作区外文件及网络。升级桥接后请完全退出并重新打开 Codex。

每次启动桥接器时，Windows 会查询最新版已登记的 `OpenAI.Codex`。Codex 可按原方式更新，更新时沿用配对文件。其公开 App Server 接口可能按版本逐步提供，手机可查询当前连接支持的操作。若未来版本改变 Windows 启动覆盖方式或发生不兼容的接口变化，相关功能仍需要重新适配。

手机目录读取当前账号能访问的本机 Codex 会话，并使用桌面端保存的项目、分组、置顶、排序和展开状态。桌面端合并的 ChatGPT 云端项目和混合分组超出本机 App Server 的读取范围。遇到此类合并目录或桌面存储格式暂不兼容时，手机显示可核对的本机目录并提示原布局读取范围。

已置顶的项目按桌面顺序出现在置顶区，其他项目在会话区。手机保留最近一次成功的目录版本。电脑端检测到原会话或本机布局变化后发送通知，手机再请求变化的节点。已有版本未变化时，桥接器只回送版本确认。已过期的版本可以通过完整目录恢复。

连接状态、断线补收和待处理查询可以在桌面长历史仍在读取时返回。桥接会共享正在读取的相同历史页。桌面有新事件或操作后，后续请求按最新状态重新读取。

桥接器也可读取同一 Windows 用户目录里的 `renderer-sidebar.json`，将最近一次从桌面读取的自定义项目分组叠加到实时本机会话。它只匹配当前可读取的原项目和原会话。更改该分组文件后手机会刷新。此文件保存在用户目录，更新 Windows 包时继续保留。

## 从手机切换 Codex 账号

在每台要启用切号的电脑上更新桥接，在原 Windows 用户下从安装包目录运行以下命令。等当前任务结束后，从原 Codex 入口重新打开。手机仍使用先前配对的电脑档案。

```powershell
powershell.exe -NoProfile -File .\Set-CockpitAccountSwitch.ps1 -Action Enable
```

手机的账号选择器显示所选电脑的账号。Codex 已保存并可核实身份的登录可由 Codex 原生切换。要使用 Cockpit 的账号列表，请指定官方 `cockpit-cli.exe` 或安装目录中的 `cockpit-cli-bundled.exe`。例如 `./Set-CockpitAccountSwitch.ps1 -Action Enable -CockpitCliPath 'D:\Program Files\Cockpit Tools\cockpit-cli-bundled.exe'`。启用时可用 `-CockpitCliPath` 指定本机路径，切号组件随后随当前 Windows 用户登录启动。Cockpit 的桌面账号自动化须处于可用状态。只有能核实目标身份的账号可用于远程切换。用 `-Action Status` 查看组件就绪状态。用 `-Action Disable` 取消后续远程切号授权，下次打开 Codex 时生效。

旧版自动更新仅替换 JavaScript 模块。需要更新启动器时，完全退出 Codex，在新版 Windows 安装包解压目录运行 `./install.ps1 -UpdateOnly`，然后重新登录 Windows 以加载新版切号组件。

启用组件只管理自己的登录启动项，不改动 Codex 快捷方式。正常情况下使用桌面内置桥接。若 Cockpit 重开桌面后直接启动官方 App Server，组件会等待 10 秒并在没有桥接占用时启动独立连接。桌面进程结束后，该连接也会退出。独立连接能读取持久化会话，但无法保证看到桌面进程内尚未保存的任务和审批。独立连接显示的运行中会话数可能少于实际数量。

Cockpit Tools 1.7 在 Windows 上重开默认桌面时会清除继承的 CODEX_CLI_PATH。3.7.6 起，已启用切号、已注册本机启动器且没有其他自定义设置的电脑会补齐用户级 COCKPIT_CODEX_DESKTOP_CLI_PATH。首次修复后请完整退出托盘中的 Cockpit Tools 并重开，等任务结束后再重开 Codex。检查「查看连接状态」中的「会话接入」，主桥接显示「桌面主桥接」。单独的「备用链路」是网络路径，与会话接入方式无关。已启动的进程不会被强制重启。关闭切号或卸载时，仅清理指向本桥接的专用注册。

Windows 如果没有所需的 CLI 构建，可以从 Cockpit 的相应发布标签用 Rust MSVC 工具链和 Visual Studio C++ Build Tools 编译，例如在 Cockpit v1.5.5 源码根目录执行 `cargo build --locked --release --package cockpit-cli`。在每台电脑上启用时，用 `-CockpitCliPath` 指向与该电脑架构兼容的 `target\release\cockpit-cli.exe`。安装脚本按当前 Windows 用户定位桥接和启动目录，电脑继续使用自己的配对。 [Cockpit Tools v1.5.5](https://github.com/jlcodes99/cockpit-tools/tree/v1.5.5)

3.6.3 起，手机和桥接都更新后，允许在有任务运行时确认切换。Cockpit 可能重启桌面端，运行中的任务可能中断，不会自动转到新账号。待审批、待输入、未确认的写入、无法核实身份或活动状态时仍会拦截。旧客户端默认要求任务结束。

已启用的独立切换组件异常退出后，看护脚本在 2 秒后重试，连续失败时逐步延长到 60 秒。主桥接每 15 秒检查一次心跳，若看护和组件都已退出，尝试通过已有登录启动项恢复。不会自动开启未授权的切换功能。遗留的排队请求会被拒绝，执行结果不明的请求先核对，不会重新提交。旧版桥接的自动更新只会替换主目录的 JavaScript 文件。首次升级请使用新版安装包的 `install.ps1 -UpdateOnly` 更新独立组件。

手机在重连后会查回同一次切换结果，由 Codex 核实已生效的账号和工作区。能访问原会话时，可返回该会话继续发送，否则可在同一项目新建会话。切换后需确认再发送草稿。账号凭据始终由本机的 Codex 或 Cockpit 管理。

## 还原设置

从当前 Windows 用户运行以下命令。确认下次从原来的 Windows 快捷方式完整重启 Codex。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$env:LOCALAPPDATA\CodexRemoteBridge\uninstall.ps1"
```

## 开发验证

`build.ps1` 编译 Windows 启动器并运行协议测试。`official-smoke.mjs` 接收本机编译的中转服务可执行文件路径。它用临时 Codex 目录和本地模型事件数据验证真实 App Server 连接、流式增量、重连补收、文档上传及会话操作。测试预发布 WSS 中转时，在 PowerShell 中把 `CODEX_REMOTE_SMOKE_PAIRING_DIR` 指向测试用配对目录，再运行 `node .\official-smoke.mjs`。请使用独立测试令牌，连接会占用相应的两个角色。
