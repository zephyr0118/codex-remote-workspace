# 远程工作台 3.7.1 回归验收

基线为 f936900，Android 3.7.0（76）与 Windows 3.7.0。本轮 Android 3.7.1（77）和 Windows 3.7.1。

## 问题和修正

- 老桥接收到刷新也可能仅查缓存。手机对未提供时间信息的旧连接提示更新并重启。3.7.0 合并时错误地将预测的重置日期作为版本，能复现新采样已满额却被旧的七天 70% 拦下。现在同一窗口以实际采样顺序和过期边界核对。服务器未给出可信新值时保留历史，不根据倒计时推算满额。列表支持逐账号刷新，点击单行不发起切号。用模拟提供方重放，未访问真实账号或断言其额度。
- 草稿恢复早于模型目录时，原先手机会在发送前拒绝整条消息。Fast 缺少能力信息时先请求原连接的模型目录，等待至多四秒。支持时使用公布的标识。没有明确支持时保留模型与推理选择，支持速度设置的连接使用标准速度，否则不覆盖速度。收到回执后说明回退。没有自动重发。只验证请求参数，不代表上游允许每个模型或套餐。
- 对已经压缩的附件，原先文件和密文分别进行一次 Base64 编码。现在协商后把二进制分块放在同一加密信封内。手机在桥接支持并发时使用完整的 256 KiB 上传块。防止内存积压的窗口、大小限制、重试退避与完整性校验继续生效。生产代码没有固定每秒速率配额。东京站点 Nginx 的 WebSocket 路径未发现速率限制，代理缓冲关闭。未核实运营商、云主机和系统网络整形，未改动服务器网络设置。

## 传输实测

固定 emulator-5592 的 Lab370QA，Android 16，按一加 12 配置 1440 × 3168、640 dpi、字体 1.0。3.7.0 与 3.7.1 均为调试应用，使用真实 RemoteLink、AttachmentTransfer、receiveFile，通过本机 Go 中转及合成配对，桌面侧为调用实际文件模块的测试程序。固定大小随机数据，下载校验完整摘要，上传核对每块内容和确认偏移。8 MiB 测内存下载和临时文件上传，26 与 48 MiB 为 .apk 扩展名的不可压缩合成文件，流式写入模拟器临时文件。未使用实际 APK 内容。每组先测旧后测新，受主机负载影响。无真实公网吞吐结论。

| 不设速率及延迟模拟 | 每版本次数 | 3.7.0 耗时 ms | 3.7.1 耗时 ms | 中位速度 MiB/s |
|---|---:|---|---|---|
| 8 MiB 上传 | 5 | 676, 656, 598, 661, 675 | 380, 315, 383, 318, 319 | 12.10 → 25.08 |
| 8 MiB 下载 | 5 | 869, 579, 513, 518, 542 | 417, 379, 372, 429, 368 | 14.76 → 21.11 |
| 48 MiB 下载 | 2 | 3288, 3294 | 2397, 2511 | 14.59 → 19.56 |
| 26 MiB 下载 | 2 | 未测 | 1439, 1443 | 18.04 |

8 MiB 五轮上传分块密文共 74665240 → 55959740 字节。下载方向包含少量上传回执的应答共 74680805 → 56002805 字节。统计未含 WebSocket 头和 TCP 开销。新手机关闭紧凑格式模拟旧桥接，8 MiB 下载 591 ms，上传 745 ms，逐块验证通过。仅加入每个响应 120 ms 延迟、无带宽模拟的 8 MiB 新版三次，上传 1313、1297、1309 ms，下载 869、831、924 ms。

另以实验夹具模拟低带宽，1 MiB 文件下行按每秒 182 KiB 密文、附加 120 ms 延迟，两版各两次，下载 10291/10287 → 7799/7795 ms。26/48 MiB 按每秒 4096 KiB 密文，26 MiB 下载 11897/11878 → 8972/8959 ms，48 MiB 下载 21698/21649 → 16329/16456 ms。模拟限速组在加入紧凑上传前测得，正式应用不包含该限速器。

## 复测

在隔离环境从工程根目录执行。为基线和新版分别装入对应调试应用，均配合同一新版测试 APK，确保脚本检查到正确的 AVD 名称和显示参数。日志不得包含临时配对材料。

~~~powershell
node --test desktop/file-block.test.mjs desktop/quota-freshness.test.mjs desktop/quota-cycle.test.mjs
./android/gradlew.bat -p android :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
go -C relay build -o ../artifacts/relay-test.exe ./cmd/relay
node scripts/bench-android.mjs artifacts/relay-test.exe 0 5 8 0
node scripts/bench-android.mjs artifacts/relay-test.exe 0 2 48 0
node scripts/bench-android.mjs artifacts/relay-test.exe 0 1 8 0 legacy
adb -s emulator-5592 shell am instrument -w -e class 'local.codex.remote.WorkspaceUiTest#refreshOnlyTheLastAccount,local.codex.remote.WorkspaceUiTest#quotaBoundaryIsNotARefill' local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
~~~

本地 Android 单测 202 项，Node 134 项，两个账号界面用例均通过。升级时按 3.7.0 的检查表核对主进程实际版本。回退保留配对和应用数据，恢复 Windows 整包，Android 使用相同签名和更高版本码重建。
