# Codex Remote Workspace 开发与发版规范（面向所有 AI 助手与开发者）

> **重要**：修改本项目并构建 Android 正式包时，**必须**严格遵守以下规则，确保任意一次新版本 APK 都能直接覆盖安装用户手机上已有的「远程工作台」App，且不丢失本地配对与缓存。

## 1. Android 签名与覆盖安装铁律（严禁破坏）
- **应用包名（`applicationId`）**：固定为 `local.codex.remote`，应用名称固定为 `远程工作台`，**严禁修改**。
- **唯一正式签名证书**：
  - 必须使用本机既有正式签名目录：`%LOCALAPPDATA%\CodexRemote\signing\`（由 `android/build-release.ps1` 自动读取并签名）。
  - **严禁**新建或替换 keystore，**严禁**使用 Android debug keystore 打包正式版，**严禁**将 keystore 或密码提交到 Git 仓库。
  - 打包完成后必须核对 `apksigner verify --print-certs` 输出的证书 SHA-256 指纹必须严格等于：
    `6cb8c99d867e2b4e08448d397534deadf21523104c5b896c307dd4e030126759`
  - 若指纹不一致，**禁止发布**（否则手机无法覆盖安装且应用内自更新验签会主动拒绝）。
- **版本号递增**：每次发版必须严格递增 `android/app/build.gradle` 中的 `versionCode`（整数 +1）与 `versionName`（语义化版本号）。

## 2. 本机离线编译与单元测试命令（Windows）
在 `android/` 目录下执行（复用本地离线缓存，无需外网拉依赖）：
```powershell
$tools = "$env:USERPROFILE\.t3\android-sidebar-build"
$env:T3_ANDROID_BUILD_CACHE = $tools
$env:GRADLE_USER_HOME = 'C:\tg'
$env:ANDROID_HOME = "$tools\sdk"
$env:JAVA_HOME = "$tools\jdk-23"
$gradle = "$tools\gradle-dist\gradle-9.4.1\bin\gradle.bat"
$mirror = "$tools\maven-mirrors.init.gradle"

# 1. 运行全部单元测试（必须 100% 通过）
& $gradle --no-daemon --offline --init-script $mirror :app:testDebugUnitTest

# 2. 使用正式签名脚本构建并校验 Release APK（务必显式传入 -GradleLauncher $gradle）
& ".\build-release.ps1" -GradleLauncher $gradle
```

## 3. 提交、Release 与 APK 命名规范
- **全中文规范**：所有 Git Commit 提交信息、GitHub Release 标题与更新日志**必须使用简体中文**；在 Windows PowerShell 中提交时请使用 UTF-8 临时文件配合 `git commit -F`，避免 GBK 乱码。
- **APK 必须带版本号**：上传到 GitHub Release 的安装包文件名**必须**采用 `codex-remote-android-v<版本号>.apk`（例如 `codex-remote-android-v3.1.1.apk`），避免下载同名文件被系统自动重命名。
- **东京中继服务器同步**：发版后需同步更新东京服务器 `/var/lib/dc-remote/codex-remote/artifacts/` 下的 `codex-remote-android.apk`、`sha256.txt` 与 `latest.json`（均须 `chmod 644`），以保证手机端直连中继秒检更新与一键验签安装。

## 4. 桌面桥接与敏感文件保护
- 若修改了 `desktop/` 下的桥接脚本（如 `bridge.mjs`、`protocol.mjs`、`bridge-status.mjs`），需同步复制到 Windows Store 虚拟化桥接目录：
  `C:\Users\Administrator\AppData\Local\Packages\OpenAI.Codex_2p2nqsd0c76g0\LocalCache\Local\CodexRemoteBridge`
- 严禁读取、打印、提交或覆盖任何配对文件（`desktop-pairing.json`）、加密密钥、Token 或签名私钥。
