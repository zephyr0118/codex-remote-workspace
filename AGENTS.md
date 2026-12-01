# Codex Remote Workspace 开发与发版规范（面向所有 AI 助手与开发者）

> **重要**：修改本项目并发布 Android 正式版时，**必须**严格遵守以下规则，确保任意一台电脑、任意一个 AI 助手改完代码打出的 APK 都能直接覆盖安装用户手机上已有的「远程工作台」App。

## 1. Android 统一永久签名与覆盖安装铁律（严禁破坏）
- **应用包名（`applicationId`）**：固定为 `local.codex.remote`，应用名称固定为 `远程工作台`，**严禁修改**。
- **云端统一永久签名（推荐首选，跨任意电脑通用）**：
  - 正式签名证书已加密托管在 GitHub Repository Secrets（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_CERT_SHA256`）并私有备份于东京服务器 `/var/lib/dc-remote/codex-remote/signing/`。
  - **永久正式签名证书 SHA-256 指纹**：
    `d621bdaf4f76692e51ea6eb1588ae7da66bf72a4eb6a6629dcdd1cbf66ad8745`
  - **严禁**在新电脑本地随手生成新的 `release.p12` 并发布正式包，**严禁**使用 debug keystore 发布正式版，**严禁**将任何私钥或密码提交到 Git 仓库。
- **版本号递增**：每次发版必须严格递增 `android/app/build.gradle` 中的 `versionCode`（整数 +1）与 `versionName`（语义化版本号）。

## 2. 标准发版流程（任意电脑零配置出包）
1. 在任意电脑上修改代码并确认单元测试通过，递增 `android/app/build.gradle` 的 `versionCode` 与 `versionName`。
2. 使用简体中文编写 Git Commit 信息并推送到 `main`。
3. 推送对应版本标签（例如 `git tag v3.2.1 && git push origin v3.2.1`）或在 GitHub Actions 手动运行 **「构建并发布 Android 正式版 APK」**。
4. GitHub Actions 会自动运行全部单元测试、使用永久正式签名打包并校验指纹、自动上传带版本号的 **`codex-remote-android-v<版本号>.apk`** 到 GitHub Release。
5. 发版后同步更新东京服务器 `/var/lib/dc-remote/codex-remote/artifacts/` 下的 `codex-remote-android.apk`、`sha256.txt` 与 `latest.json`（均须 `chmod 644`），手机端即可在侧边栏「检查更新」一键验签直装。
   - 同步公开清单 `/var/www/codex-remote-releases/latest.json`，并通过 HTTPS 请求 `/downloads/latest.json` 核对版本和 SHA-256。Nginx 示例使用该独立目录。

## 3. 提交、Release 与命名规范
- **全中文规范**：所有 Git Commit 提交信息、GitHub Release 标题与更新日志**必须使用简体中文**。
- **产物必须带版本号**：Android APK 统一命名为 `codex-remote-android-v<版本号>.apk`，Windows 桥接包统一命名为 `codex-remote-windows-v<版本号>.zip`。
- **敏感文件保护**：严禁读取、打印、提交或覆盖任何配对文件（`desktop-pairing.json`）、加密密钥、Token 或签名私钥。
