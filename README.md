# 远程工作台

3.7.1 正式版减少上传、下载的重复编码，公网并发上传使用桥接公布的完整分块大小。传输没有固定速率上限。账号可以单独刷新，旧采样有明确标识。恢复草稿时自动核实 Fast，无法核实时保留模型和推理选择。请同时更新电脑端并完全退出后重开 Codex。[实测数据和复测方法](docs/WORKSPACE_3_7_1_QA.md)

3.7.0 正式版支持分块并发上传和下载。账号面板按窗口显示剩余额度、来源与重置时间。跨过重置点后，旧值会标记为待核实。运行中切号后，手机重新核对原会话的权限与轮次结果。详见 [隔离验收与回退说明](docs/WORKSPACE_3_7_QA.md)。

3.6.3 改进了 [Windows 账号切换服务](desktop/README.md#从手机切换-codex-账号) 的自动恢复。手机区分服务离线与账号异常，支持在任务运行时确认切换。Cockpit 切换可能重启桌面端并中断任务。请同时更新手机和桥接。

Android 3.6.2 支持在回复中离线阅读数学公式。使用 `\(x^2\)` 或 `$x^2$` 写行内公式，单独一行的 `\[\frac{a}{b}\]` 和 `$$…$$` 会居中显示。长公式可以左右滑动。复制整条回复仍可得到原始 Markdown，代码示例保持原样。不支持的命令会保留原文。排版使用 [Orcex](https://github.com/wertikolix/Orcex) 和随包附带的 STIX Two Math 字体，无需更新桌面桥接或重新配对。

[3.6.1 更新、性能实测与兼容说明](docs/WORKSPACE_3_6_QA.md)

远程工作台连接 Android 手机与 Windows 上的 Codex。手机打开电脑上的原项目和原会话，可继续发送消息，查看流式回复、命令、文件变更及待处理请求。

## 组件

- [Android 应用](android/) 提供目录增量同步、离线缓存、富文本和照片、文档上传。
- [Windows 桥接](desktop/README.md) 连接本机 Codex App Server，沿用用户当前项目和访问权限。
- [WebSocket 中转](relay/README.md) 传递加密消息，支持 Docker Compose 与现有 HTTPS 代理。

首次部署和配对见[使用手册](docs/user-guide.md)，端到端加密与增量同步见[传输协议](docs/protocol.md)。

正在进行的分阶段重构以 [全栈诊断规格](docs/CODEX_AUDIT_AND_REBUILD_SPEC.md)、[Android 设计规范](docs/ANDROID_UI_DESIGN_SYSTEM_SPEC.md) 和 [逐阶段执行与验收](docs/CODEX_EXECUTION_PROMPTS.md) 为准。

通过 USB 或 Android 模拟器试用独立预览，见 [Android 改造和本机复现](docs/mobile-overhaul.md)。

V3 的逐项状态、实际回归和测试包安装说明见 [V3 整改清单](docs/V3_IMPLEMENTATION_TRACKER.md)、[测试报告](docs/V3_TEST_REPORT.md)和 [V3 变更与测试安装](docs/V3_CHANGELOG_AND_UPGRADE.md)。

## 从源码部署

克隆本仓库，在 Windows 上用 PowerShell 7 进入仓库根目录。准备 Go 1.26、Node.js 22 或更高版本和 Microsoft Store 版 Codex。使用公网中转时准备有效的 HTTPS 地址，将下面的 `remote.example.com` 换成自己的域名。局域网和 Tailscale 部署可使用私网 `ws://` 地址，见 [局域网连接步骤](docs/user-guide.md#1-确认服务地址)。

### 1. 生成配对资料并安装 Windows 桥接

```powershell
$pairing = .\scripts\New-Pairing.ps1 -RelayUrl 'https://remote.example.com'
.\desktop\build.ps1
.\desktop\install.ps1 -ConfigFile (Join-Path $pairing 'pairing-desktop.json')
```

首次配置时会在当前用户的 `%LOCALAPPDATA%\CodexRemotePairing` 生成资料。已有配对时直接沿用原目录。安装后完整退出一次 Codex，再从原来的 Windows 快捷方式打开。

### 2. 生成手机扫码快捷方式

安装带 Tcl/Tk 的 Windows Python，将 `python.exe` 加入 `PATH`，然后执行以下命令。

```powershell
python -m pip install opencv-python-headless Pillow
.\scripts\New-Shortcuts.ps1
```

仓库根目录会生成「手机扫码配对.lnk」。需要放在桌面时，可传入 `-Destination ([Environment]::GetFolderPath('Desktop'))`。有多个 Python 环境时，可以用 `-PythonwPath` 指定已安装上述依赖的环境中的 `pythonw.exe`。移动仓库后重新运行脚本即可更新快捷方式。

### 3. 构建并签名 Android APK

准备 JDK 17 或以上，以及 Android SDK 的 `platforms;android-37.0` 和 `build-tools;37.0.0`。设置 `JAVA_HOME` 与 `ANDROID_HOME`。项目内的 Wrapper 会下载并校验 Gradle 9.4.1。首轮构建需要联网下载依赖。

```powershell
.\android\build-release.ps1 -Online
```

正式发布使用 GitHub Actions 的「构建并发布 Android 正式版 APK」，签名和版本流程见 [发版规范](AGENTS.md)。已配置同一永久签名的 Windows 环境也可运行本地脚本。脚本接受 `-GradleLauncher` 指定的 `gradle.bat`，验签通过后输出 `android/artifacts/codex-remote-android.apk`。

### 4. 启动中转并连接手机

在服务器上检出同一份源码。把第 1 步生成的 `relay.env` 通过可信渠道放到服务器的 `relay/.env.relay`。进入服务器上的 `relay` 目录，创建 `artifacts`，放入签名 APK，文件名保持 `codex-remote-android.apk`。

```sh
chmod 600 .env.relay
cp ../docs/user-guide.md artifacts/user-guide.md
(cd artifacts && sha256sum codex-remote-android.apk > sha256.txt)
docker compose -p codex-remote-relay up -d --build
curl --fail http://127.0.0.1:18765/healthz
```

将 [Nginx 路径示例](relay/nginx-codex-remote.locations.conf) 加到自己的 HTTPS 站点配置中，或在其他代理上转发同样的 WebSocket、健康检查和下载路径。手机可以通过 HTTPS 下载 APK，用配对目录 `download.txt` 里的账号登录下载页面。安装后在手机点「连接 → 扫码连接」，扫描电脑快捷方式显示的配对码。 [中转部署说明](relay/README.md)

安装包和快捷方式可从源码重建。中转配置、配对文件、下载凭据和签名密钥保存在部署主机或配对设备上。

## 开发验证

```powershell
node --test desktop/desktop.test.mjs
python -m unittest discover -s tests -p 'test_*.py'
```

在 `relay` 目录运行 `go test ./...` 验证中转。Windows 端到端测试和临时配对方法见 [Windows 桥接开发验证](desktop/README.md#开发验证)。
