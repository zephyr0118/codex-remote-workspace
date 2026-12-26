# 远程工作台 3.7.0 隔离验收

## 适用范围

下文的 debug 包和 relay.invalid 仅用于复测。正式发布使用 GitHub Actions 的永久签名与正式中转地址。


- 基线为工作树 Android 3.6.4（75）和 Windows 3.6.3。基线提交为 0776281。
- 目标为 Android 3.7.0（76）、Windows 3.7.0，协议 1。Windows 上的 Codex 应用包为 26.1218.5643.0，随附 CLI 报告 0.180.0-alpha.5。只在隔离 CODEX_HOME 导出普通及实验 schema。没有连接用户运行中的 app-server，不能由安装包推断其进程版本。参考 [官方说明](https://developers.openai.com/codex/app-server/)。
- 参考一加 12 的显示参数。Android 17 / API 37，1440 × 3168、640 dpi、360 × 792 dp、字体 1.0、浅色、手势导航。所有本次手机交互验收都用独立的 Lab370QA（emulator-5592），Android 16 / API 36，覆盖分辨率和密度与手机一致，软件渲染。系统栏、圆角、键盘与 ColorOS、真机刷新率和热管理存在差异。此前其他尺寸的启动探查不计入验收。
- 临时目录、AVD、Gradle 用户目录、Go 编译缓存和交付文件在本工程 D 盘 artifacts 下。隔离验收使用合成账号和独立调试签名。其他进程造成的内存竞争会放大耗时，失败构建、系统无响应期间的录屏不作为性能基准。

## 额度

Cockpit 适配器已有 --refresh，旧列表没有传入强刷选项，可直接采用目录快照。桥接还丢失了采样时间。旧手机按数值显示剩余比例，跨界没有驱动状态变化。现由桥接合并并发读取、识别来源和窗口、限制列表等待时间。手机用桥接时间加自接收起的单调时间估计当前时间，离线值标历史，不会在重置时自行补满。用量百分比保守向上取整再算剩余值。时间只在手机展示时本地化。恢复前台、手动刷新、确认切换、边界及慢任务轮询各有独立入口，停留面板跨界最多触发四次到期核对。没有通过切换账号来查额度。

下表来自 desktop/quota-cycle.test.mjs 的虚拟时间。每台有两个同名、不同工作区的账号，其中一个超时。每个时点每台三次并行列表请求，统计只计 Cockpit quota 调用，含超时账号。百分数为换算后的剩余值，测试日志中的原字段是已用比例。手机列为预期映射，独立界面试验另列。

| 北京时间 | 模拟上游 A / B | 桥接采纳 | 手机应显示 | 每台累计调用 |
|---|---|---|---|---|
| 09:59 | 2 / 2 | 短窗 10:00 到期 | 2%，长窗 61% | 2 |
| 10:00 | 旧周期 | 已过期 | 待核实，长窗 61% | 4 |
| 10:01 | 旧周期 | 仍过期 | 待核实，长窗 61% | 6 |
| 10:02 | 100 / 93 | 新短窗到 15:00 | 100% / 93%，长窗 61% | 8 |
| 10:03 | 返回旧采样 | 保留新短窗 | 100% / 93%，长窗 61% | 10 |

另一个异步用例故意挂起首个响应，450 ms 后列表先返回同步中。身份代次更新后新读取确认剩余 93%，再释放旧请求，轮询仍为 93%。原生读取单独验证。未访问真实供应商，无法判断实地发生时供应商在哪一分钟刷新。

## 执行证据

同一条合成时间线分别调用原始及新 Timeline。第一次错误发生在接收无 completedAt 的 interrupted 历史快照，而非点击切号时。旧代码清掉 activeTurn，后续 delta 不能恢复，甚至会回滚已确认的完成状态。测试证明这条路径足以触发症状。没有取得生产现场日志，不能断言每次现场误报都由该事件引起。

```text
A / 甲 / epoch 1 / thread T / turn alpha
  turn/started                    -> inProgress
  interrupted 缺少完成时间         -> 旧 interrupted     新 unverified
  delta 同一轮                    -> 旧 interrupted     新 inProgress
  turn/completed(completed)       -> completed
  旧快照迟到                       -> 旧 interrupted     新 completed
  切到乙 / epoch 2                 -> 重新核实目录权限，拒绝转发甲的私有内容
  返回甲 / epoch 3                 -> 重新核实原轮次和仍待处理的请求
```

桥接控制器用模拟 app-server 测试三轮并发、登录期间新审批、共享会话成功、私有取消被隔离、忽略第一次切号回执、另一台电脑查询、切回后审批恢复和桌面处理。另测旧 epoch 写入、同邮箱多工作区、看护不可用及重启回执。暂存能力保留在 app-server 的进程生命周期内，跨进程不能凭手机缓存审批。手机结果跟踪按电脑和账号分区，最多保留 64 个线程各一轮，前台就绪后核对最近 8 轮并在 12 秒后再核对。过久的离线积压需进会话读取历史。

## 性能测量口径

以下 P50 / P95 都是耗时毫秒，按最近秩计算。固定 1 MiB 随机二进制内容，使用临时 sample.txt 测分块路径。下载按偏移、整块 SHA-256 和内容校验，上传按连续确认偏移校验。Node 对照在相同 Go WebSocket 中转和新版桌面文件模块上交替运行旧、新手机策略。延迟施加到每个响应，不代表实际公网 RTT，也未限制链路带宽。没有模型调用、没有计算模型生成时间。每个方向的时间都包含一次开始请求，不含结束后清理暂存。

| 脚本模拟回执延迟 | 每组样本 | 旧上传 | 新上传 | 旧下载 | 新下载 |
|---|---:|---:|---:|---:|---:|
| 120 ms | 10 | 2346 / 2363 | 427 / 451 | 424 / 458 | 283 / 317 |
| 900 ms | 3 | 15640 / 15697 | 2805 / 2854 | 2841 / 3069 | 1865 / 1872 |

900 ms 组的中位速度上传 65 → 365 KiB/s，下载 360 → 549 KiB/s。小样本 P95 即最慢值。原公网 64 KiB 一块串行等确认，1 MiB 需要 17 次请求。新方案 4 × 128 KiB 窗口共 9 次请求。新旧加密应用消息合计分别约 1868 / 1872 kB，未计 WebSocket、TCP 和 TLS 开销。下载仍是 5 次请求，主要节省首块探测等待。两层 Base64 仍有开销。高延迟受益最大，物理带宽受限或处理器繁忙时不会等比例提速。图片内联和普通 HTTPS 下载走其他路径。

5000 会话、20 次本地模拟 app-server 目录读取（scripts/bench-catalog.mjs），每轮 36 次本地请求、3 页、序列化目录 1,039,050 字节。同版修订重复请求为 0 次上游请求。旧版首块 17.53 / 28.95，完整 19.74 / 32.97，缓存 0.12 / 0.28。新版首块 16.32 / 24.45，完整 18.67 / 27.91，缓存 0.12 / 0.23。Node 进程每轮结束采样 RSS 的 P95 约 105 / 103 MiB。这里没有测到 Android 首屏和峰值内存。小差距可能来自主机负载，不能据此断言目录算法提速。

### 同一独立模拟器上的 Android 传输

Lab370QA、手动覆盖 1440 × 3168 / 640 dpi、360 × 792 dp、字体 1.0，同一个 Android 16 镜像、同一 debug 签名。先装基线 APK，再原位更新候选 APK。两者都通过同一套 instrumentation 调用各自 APK 内的 RemoteLink、AttachmentTransfer 和 receiveFile，连到 10.0.2.2 的 Go 本机回环中转。桌面用真实分块暂存和下载模块，模拟 thread/read 和能力协商。旧客户端的 64 KiB 串行和新版的 128 KiB × 4 参数由测试工具按版本指定。未经过完整聊天发送、真实账号、东京公网、TLS、运营商或一加实体机。每轮 1 MiB 随机数据，先下载并校验全文件 SHA-256，再将同一份内容上传，桌面逐块比对并检查累计字节数。每组使用新随机文件，旧版测试为模拟器默认时区，新版复拍改成北京时间。时间含握手后的文件请求到最后数据确认，不含状态复核、取消暂存和模型耗时。

| 每次响应附加延迟 | 方向 | 每版本样本 | 3.6.4 P50 / P95 ms | 3.7.0 P50 / P95 ms | 中位 KiB/s | 中位耗时比 |
|---|---|---:|---:|---:|---:|---:|
| 120 ms | 上传 | 5 | 2697 / 2812 | 594 / 759 | 380 → 1724 | 4.54 倍 |
| 120 ms | 下载 | 5 | 597 / 606 | 418 / 710 | 1715 → 2450 | 1.43 倍 |
| 900 ms | 上传 | 3 | 15909 / 15941 | 2889 / 3008 | 64 → 354 | 5.51 倍 |
| 900 ms | 下载 | 3 | 2935 / 2954 | 1955 / 2018 | 349 → 524 | 1.50 倍 |

上表采用 mobile-old 与 mobile-final 的 32 次单向测量。mobile-new 是账号页面排版微调前的同协议候选，另存供复核。120 ms 组下载 P95 从 606 ms 上升至 710 ms，仍有慢尾。小样本的 P95 是最慢值。测试按版本分组，宿主机内存负载随时间波动。高延迟时原串行确认策略足以复现几十 KiB/s。仍需以正式通道另行授权复测，尤其是低带宽、丢包、并行消息及大文件。

## 实测覆盖与边界

- 桥接 Node 测试 129 项通过。Android JVM 199 项通过，0 跳过。Go relay 与 Windows launcher 均以 -count=1 通过。Windows ZIP 通过解压校验，含 x64 和 arm64 启动器、二维码程序、桥接及看护脚本，脚本和模块与工作树核对。Linux amd64 中转已构建，本机回环用 Windows 版中转。调试包摘要见 SHA256SUMS.txt，实验室 debug 证书 SHA-256 为 3be7917202243c5fb9e3faa1f1a298462a1689e42c545ac0fb563aed4589e476。
- Timeline 用固定种子 370 回放 2000 次，每次包括暧昧状态、同轮继续输出、明确终态以及八组迟到快照和重复项目。模型内的错误终态、FINAL-370 遗漏及重复均为 0。跨账号边界由独立控制器用例断言，不能把模型次数当作 2000 次端到端切号。订阅关闭后的同轮恢复、残缺完成事件、错轮停止另有用例。
- Windows 只在合成目录验证，测试包括看护补拉、禁用、重复启动、旧注册参数判定、不可用 worker 与更新包缺失。公网桥接在线不能代表切换服务在线。历史启动参数与部分模块更新是可复现的风险路径，未连接第二台正式电脑，不能确认现场根因。保留原签名及配对边界，没有启用真实服务、安装更新或操作提供商账号。
- 现有测试和新增用例覆盖模拟服务与客户端组件。没有把杀进程、断网、并发原生切换、锁屏通知、所有重连顺序和真实授权组合成一个端到端长跑。未实测正式安卓安装、ColorOS、真实跨国网络、真机功耗、全部升级回退组合、Windows 登录及休眠唤醒、东京发布和数小时持续负载。软件渲染的帧耗时和 PSS 采样不能换算为实体机指标。

### 界面与帧采样

相同的独立模拟器、1440 × 3168、640 dpi、手势导航、字体 1.0 和软件渲染。旧版与最终版分别执行 7 条界面操作，均通过。覆盖运行中草稿的排队和插入、保存到下载、审批与问题列表、缺页恢复、17 条过程、离线公式和账号服务恢复。另有 3 条重点测试分别验证跨过时间边界、切换后核实与补回、运行中切换确认，其中账号服务恢复用例和前组重叠。使用 Android UI 自动化与合成状态，部分截图为独立组件。候选版本第一轮在实验室进程失去响应时中断，最终结果来自重启独立设备后的完整复测。

额度界面在同一面板内从 2% 进入待核实，用户刷新后更新为 93%，长窗口仍为 61%。第一次截图里末字换行、两次采样不易归属。修订后将身份提示放回标题行，按窗口分别给出来源和时间。在模拟器上使用 Asia/Shanghai 和 24 小时制复拍。切号界面用真实 Timeline 驱动 Compose，验证临时中断快照不显示停止，继续输出、重复项目、明确完成及迟到快照后 FINAL-370 只出现一次。这两项界面测试使用合成手机端输入。与 Node 桥接测试分层执行，没有实连用户的 app-server。

scripts/bench-progress.py 每版本独立运行 3 次，测试过程中约每 1.25 秒采样一次 gfxinfo 和 meminfo，选取每次有效帧最多的样本。表中各列为三轮原始值。没有排除启动与场景切换。软件渲染和宿主机换页影响很大，样本很少。

| 版本 | 有效帧 | P50 ms | P95 ms | 系统 jank / 渲染数 | 采样 PSS 峰值 KiB |
|---|---|---|---|---|---|
| 3.6.4 | 11、11、10 | 101.41、104.75、86.60 | 283.28、401.30、367.89 | 10/12、9/12、8/11 | 210117、208928、193457 |
| 3.7.0 | 9、11、11 | 134.68、101.12、85.39 | 445.67、267.77、291.46 | 10/10、11/12、9/12 | 192799、192457、209627 |

展开 17 条过程并跳到结果后，每轮静置两秒 OnDraw 次数均为 0。此场景后接标题、列表和分式，未复现持续刷新，不能证明所有超长文本都不会重组。新旧录屏为系统 screenrecord，按相同比例编码为 720 × 1584。帧统计单独运行，未同时录屏。

## 构建与复测

从根目录的 PowerShell 运行，预先准备 Android SDK、JDK 21、Gradle 的离线依赖、Node 与 Go。以下脚本只适用于隔离测试环境。旧版使用筛选后的源码快照在独立目录重新构建。先装旧版，再用同一隔离 debug 签名覆盖测试版，不要清数据或降级生产安装。

```powershell
$lab = Join-Path (Get-Location) 'artifacts\lab-370'
$env:TEMP = "$lab\temp"
$env:TMP = $env:TEMP
$env:GRADLE_USER_HOME = "$lab\gradle"
$env:ANDROID_USER_HOME = "$lab\user"
$env:ANDROID_EMULATOR_HOME = "$lab\user"
$env:ANDROID_AVD_HOME = "$lab\avds"
$env:GOCACHE = "$lab\gocache"
$env:CODEX_HOME = "$lab\codex"
$env:ANDROID_SERIAL = 'emulator-5592'
New-Item -ItemType Directory -Force $env:TEMP | Out-Null
Push-Location android
.\gradlew.bat --offline --no-daemon --max-workers=1 '-Dorg.gradle.jvmargs=-Xmx780m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:ReservedCodeCacheSize=88m -XX:TieredStopAtLevel=1 -Xss768k -Dfile.encoding=UTF-8' '-Pkotlin.compiler.execution.strategy=in-process' :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
Pop-Location
node --test --test-concurrency=1 desktop/*.test.mjs
go -C desktop test -count=1 launcher.go launcher_test.go
go -C relay test -count=1 ./...
go -C relay build -o "$lab\relay-test.exe" ./cmd/relay
node scripts/bench-transport.mjs "$lab\relay-test.exe" 120 10
node scripts/bench-transport.mjs "$lab\relay-test.exe" 900 3
node scripts/bench-catalog.mjs
.\desktop\Package-Setup.ps1 -RelayOrigin https://relay.invalid -Destination "$lab\windows-qa.zip"
$env:GOOS='linux'
$env:GOARCH='amd64'
$env:CGO_ENABLED='0'
go -C relay build -trimpath -ldflags '-s -w' -o "$lab\relay-linux-amd64" ./cmd/relay
```

仅在隔离 AVD 启动并检查名称后执行。测速脚本使用动态端口、本机回环中转与随机测试凭据，手机连接模拟器专用的 10.0.2.2。仅通过测试 APK 操作，旧版性能对照可先安装 3.6.4 debug APK 与 3.7.0 的测试 APK。实际数据以本轮日志为准。

```powershell
if (([string](adb -s emulator-5592 emu avd name | Select-Object -First 1)).Trim() -ne 'Lab370QA') { throw 'Unexpected AVD' }
adb -s emulator-5592 shell wm size 1440x3168
adb -s emulator-5592 shell wm density 640
adb -s emulator-5592 shell settings put system font_scale 1.0
adb -s emulator-5592 install -r -t android/app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5592 install -r -t android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5592 shell am instrument -w -e class 'local.codex.remote.WorkspaceUiTest#quotaBoundaryIsNotARefill,local.codex.remote.WorkspaceUiTest#switchingDoesNotManufactureAStop,local.codex.remote.WorkspaceUiTest#expandedProgressDoesNotInvalidateTheFollowingReply' local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
node scripts/bench-android.mjs "$lab\relay-test.exe" 120 5
node scripts/bench-android.mjs "$lab\relay-test.exe" 900 3
python scripts/bench-progress.py "$lab\frames" --rounds 3
```

### 大字与首用复测

1.25 倍字体与系统深色组第一次因宿主机资源耗尽中断。退出本次隔离模拟器并等待内存恢复后，保持同一 AVD 和用户数据重新执行，5 项全部通过。启动时系统桌面短暂无响应，选择等待，未将该组耗时用于性能结论。组件场景按测试代码分别强制明暗主题。另跑首用导航、权限确认与桌面回读、历史滞后时继续输出、长会话中断恢复共 4 项，全部通过。首用页单次 am start -W 报告冷启动 4113 ms，没有同条件基线，不作提速判断。配对页启用防截屏，未绕过。没有输入真实配对数据。系统软键盘弹出、长时大文件传输和用户日常网络仍需专门验收。

交付目录内 index.html 可离线查看，证据目录只选取各组对应截图与测量结果，避免把模拟器缓存的上组截图重复当作新验收。大字组在相同尺寸下覆盖以下场景。

```powershell
$ErrorActionPreference = 'Stop'
if ("$(adb -s emulator-5592 emu avd name | Select-Object -First 1)".Trim() -ne 'Lab370QA') { throw 'Unexpected AVD' }
try {
    adb -s emulator-5592 shell settings put system font_scale 1.25
    adb -s emulator-5592 shell cmd uimode night yes
    adb -s emulator-5592 shell am instrument -w -e class 'local.codex.remote.WorkspaceUiTest#quotaBoundaryIsNotARefill,local.codex.remote.WorkspaceUiTest#accountWorkerRecoveryRefreshesWithoutSubmitting,local.codex.remote.WorkspaceUiTest#waitingRequestsVisibleBeforeOpeningThread,local.codex.remote.WorkspaceUiTest#mathFormulasRenderOffline,local.codex.remote.WorkspaceUiTest#runningComposerKeepsStopAndOffersQueueAndSteerOnlyForDrafts' local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
} finally {
    if ("$(adb -s emulator-5592 emu avd name | Select-Object -First 1)".Trim() -eq 'Lab370QA') {
        adb -s emulator-5592 shell settings put system font_scale 1.0
        adb -s emulator-5592 shell cmd uimode night no
    }
}
```

## 升级与回退检查表

- [ ] 获明确发布授权。分别核对 GitHub Release 标签和文件摘要、东京渠道清单及签名、设备已安装版本、Windows 桥接进程上报版本和看护进程版本。不能以公网在线替代切号服务健康检查。
- [ ] 正式 Android 包固定 local.codex.remote、远程工作台，发布前确认 76 仍严格大于已发布版本，使用原 CI 签名并核对证书 d621bdaf4f76692e51ea6eb1588ae7da66bf72a4eb6a6629dcdd1cbf66ad8745。交付 debug 包为独立 local.codex.remote.debug，不能覆盖正式版。保留原配对和历史。新增跟踪标记按电脑和账号隔离，旧版忽略这些字段。
- [ ] Windows 测试包使用保留域名 relay.invalid，不能用于正式配对。正式发布按已核准的中转地址重新打包。更新前备份整套旧程序并检查文件齐全，保留原数据目录、权限与服务启用选择。旧注册仅在路径和参数匹配时认可。禁用状态不得因升级自动开启。
- [ ] 先升级一套隔离桥接，验证新旧手机和桥接、配对、WSS、回执和审批，核实看护单实例及崩溃退避，再分批升级。中转协议未破坏兼容性。不要混用不同包内的脚本和启动器。
- [ ] 异常时暂停渠道、保留配对和数据，用同一签名且更高版本号重建上一个稳定 Android 源码，禁止卸载或清数据。Windows 与中转在维护窗口按整包恢复旧程序，核实启动入口、进程版本、回执和在线状态。切号或发送结果未明时先在原会话核实，不能重放操作。
