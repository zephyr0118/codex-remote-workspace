# V3 变更与测试安装

本轮从 `cbfbbc3dcdce747424bd68b9ee9f3f9dbd8233d2` 开始。在 `codex/mobile-workspace-overhaul` 上保留 V2 会话、项目、审批、队列、Git、附件和模型速度能力。

## 操作变化

- **发消息。** 输入区保留附件、正文和一个主发送键。运行中可以选择排队或插队，停止键在输入区上方。掉线仍可写草稿。发送回执丢失时，支持回执查询的桥接可核对原操作。待确认提示出现时，应在原桌面会话核对。
- **读会话。** 对话、执行过程和文件变更保留各自的阅读位置。退出跟底后可点「回到最新」。代码阅读器保留行号、换行、查找和复制，表格可在全屏复制 TSV。
- **切电脑。** 导航底部的电脑名称打开档案选择。首页和全局搜索会标明当前电脑。历史、编辑器和待确认操作按档案关联。
- **选模型。** 输入区的模型按钮打开「模型、推理与速度」。桌面支持时可选标准或 Fast，速度应用于新一轮。找不到 Fast 时先确认当前模型支持速度选项。
- **附件。** 桥接协商分块能力后，每个文档上限维持 32 MiB，每条消息合计上限维持 64 MiB。已有旧桥接按协商限制处理，照片预览可查看将发送的压缩尺寸。保留既有断点续传。

## 本地测试包

Debug 应用 ID 为 `local.codex.remote.debug`，版本名 1.3.2，versionCode 12。适用于测试模拟器及匹配同一调试签名的旧 Debug 构建。独立包可在 Android 上与正式应用共存。需要在隔离测试桥接上配置测试档案。

在保留同一调试签名的情况下，可对明确选中的测试模拟器运行下列命令。不同签名的 APK 由 Android 拒绝覆盖。

```powershell
adb -s emulator-5566 install -r <debug-apk>
```

正式应用的覆盖升级和正式签名兼容仍待发布验收。构建生成的 unsigned Release 仅证明构建过程。

## 重跑验收

Windows 上安装 Java、Android SDK 37、Node.js 22 或以上、Go 1.26 和 Python。保留项目固定的 AGP 9.2.1、Gradle 9.4.1 及 Compose BOM。离线选项要求本机依赖已缓存。

```powershell
./scripts/verify-v3.ps1 -Offline
adb -s emulator-5566 install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5566 shell 'am instrument -w -e fixtureProfile "V3 测试电脑" -e fixtureChat "检查 USB 预览连接" local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner'
```

UI 矩阵使用单独的合成 Codex App Server 和隔离中转。在已选择的测试模拟器上运行 `node scripts/usb-preview.mjs --emulator-lan --chat-showcase`，从生成的合成配对档案连接。测试脚本只在档案名和合成会话名均匹配时写入未发送的测试草稿。

`scripts/emulator-v3-benchmark.py --help` 提供性能重测参数。保持两次运行的设备、档案、字体、系统主题和主机负载一致，记录每轮原始帧样本。若测试会话已滚出首页，可用 `--fixture-chat` 和 `--search-query` 指定仍然可访问的同一合成会话。用 `--stream-samples 0` 或 `--cold-samples 0` 分开补测。脚本保留无耗时的启动日志，并在 `summary.json` 单列该轮。发布门槛及待验证项目见 [整改清单](V3_IMPLEMENTATION_TRACKER.md) 和 [测试报告](V3_TEST_REPORT.md)。
