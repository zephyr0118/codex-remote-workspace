# 远程工作台 Android 改造

## 真机复盘

在连接本机的 Android 手机上分别查看了 ChatGPT 的 Codex 区域和远程工作台 1.1.2。ChatGPT 把连接目标、搜索和开始对话放在顶部或输入区。会话顶部同时显示标题和连接环境，命令详情可以展开，回复正文占用主要空间。旧版远程工作台把连接、项目目录、会话状态筛选和新建入口集中在一张列表中。桌面目录规模增大时，要展开多个层级才能找到会话。断线时列表仍可显示缓存，连接操作却很难发现。

## 改造计划

| 优先级 | 用户流程 | 实现与验收 |
| --- | --- | --- |
| 1 | 打开应用、找到项目和原会话 | 把最近会话、项目及连接入口放进明确的导航。保留桌面原有的项目身份和会话归属。检查搜索、空状态和断线缓存。 |
| 2 | 从手机添加项目和开启会话 | 手机提交显示名称，Windows 上选择或新建项目文件夹。成功后回到项目并开启会话。覆盖取消、断线和旧桥接版本。 |
| 3 | 阅读和继续原会话 | 压缩会话顶部和状态信息，突出回复及输入。保留附件、停止、审批和历史分页。检查流式回复、滚动、键盘及返回操作。 |
| 4 | 降低目录同步和大消息开销 | 复用桌面目录数据，减少重复查询。把发送加密移出主线程，中转就地校验常见密文帧。为草稿使用按配对隔离的加密存储。 |
| 5 | 在这台 Windows 电脑上复现 | 固定 Android 构建入口，用独立预览 APK 和 USB 回环测试本机 Codex App Server。分别记录组件测试和真机操作结果。 |

根据真机使用反馈，首页去掉独立的「运行中」「待处理」「归档」标签。运行与审批提示放到对应会话，已归档会话由导航单独进入。新版 Windows 桥接启用分块上传后，单份文档上限从 380 KiB 提升到 32 MiB，每条消息的文档合计上限为 64 MiB。

## Windows 真机预览

在项目根目录的 PowerShell 中运行以下命令。准备 Windows 上的 Microsoft Store 版 Codex、Go、Node.js 22 或以上、ADB、JDK 17 或以上，以及 Android SDK 平台 37.0。运行 `node --version` 确认 PowerShell 选择了新版本，本机真机验收使用已安装的 Node.js 25.7.0。首次构建由 Gradle Wrapper 下载固定版本并校验 SHA-256。若要用窗口显示配对码，Python 需带 Tk，并安装 `opencv-python-headless` 和 `Pillow`。

```powershell
.\android\gradlew.bat -p android --console=plain :app:assembleDebug
adb devices
adb install -r -t .\android\app\build\outputs\apk\debug\app-debug.apk
node .\scripts\usb-preview.mjs
```

本机如果 `node --version` 仍显示 v20，可在运行最后一行时直接使用已安装的 Node.js 25.7.0。

```powershell
$node25 = Join-Path $env:LOCALAPPDATA 'Microsoft\WinGet\Packages\OpenJS.NodeJS_Microsoft.Winget.Source_8wekyb3d8bbwe\node-v25.7.0-win-x64\node.exe'
& $node25 .\scripts\usb-preview.mjs
```

1. 手机打开「Codex 远程工作台」并扫描电脑显示的配对码。也可使用「连接电脑 → 从文件导入」选择终端打印的测试配对文件。
2. 顶部显示电脑在线后，打开「USB 示例项目」的样例会话，发送一条测试消息。隔离环境使用固定的本地流式回复。
3. 从首页的导航点「新增项目」。在手机打开 `Workspaces`，选 `SecondProject`，或者点「新建子文件夹」。项目同步后打开项目并点「新建会话」。要验证 Windows 选择器，可以点「在电脑选择」，再到 Windows 选中终端打印的目录。从现有会话发起的新增项目流程会保留原会话位置，可从导航进入新项目。
4. 输入几句话，返回列表，再进入原会话，检查草稿。结束预览时，在终端输入 `q` 或按 Ctrl+C。

USB 预览使用包名为 `local.codex.remote.debug` 的 Android 应用，转发指向本机回环的临时中转。App Server 使用临时的 Codex 工作目录和本地测试模型。导入预览会切换当前 Android 安装实例的配对。已经在手机上使用正式连接时，可以在模拟器单独导入预览配对。生产发布及正式配对步骤见 [使用手册](user-guide.md)。

### Android Emulator 局域网预览

先启动 Android Emulator，使用 `adb devices` 找到它的序列号。`--emulator-lan` 使用模拟器的 Windows 网关 `10.0.2.2` 连接临时中转，适用于 Debug APK 和已签名的 Release APK。

```powershell
$env:ANDROID_SERIAL = 'emulator-5554'
node .\scripts\usb-preview.mjs --emulator-lan --no-qr
```

在另一个 PowerShell 窗口用 `adb -s emulator-5554 push <终端打印的测试配对文件> /sdcard/Download/pairing-phone.json` 把测试配对文件放到模拟器。用应用的「从文件导入」选择文件，接着按上面步骤读原会话、发送消息和上传附件。验证网络切换时先关掉模拟器的可用网络，再恢复网络并回到应用。

要测试分块图片预览，启动脚本前把 `CODEX_REMOTE_PREVIEW_IMAGE` 设为一个本地 PNG 的绝对路径，建议用 420 KB 到 2 MiB 的测试图片。进入脚本创建的样例会话，发送 `preview-image`。本机 App Server 会读取工作区中的测试图片，在安卓的「执行过程」中点「查看截图」。

## 本机验收

- 一加手机成功通过配对文件连接 USB 预览，打开原会话，发送消息并接收分段回复。
- 在手机发起新增项目，Windows 确认目录，项目出现在手机导航。打开新项目并新建会话后，手机可发送首条消息并收到回复。
- 通过安卓系统文件选择器选取 5 MiB 的测试文档，再由手机发送。同一会话所在的 Windows 工作区收到 5,242,880 字节，SHA-256 与源文件一致。
- 真机通过独立入口查看归档，并完成对测试会话的归档和恢复。
- 输入草稿后结束 Android 进程，重新打开同一会话，可读回原草稿。
- 本机中转对约 700 KB 的标准密文消息做校验，单次 CPU 时间由约 4.7 ms 降到约 0.3 ms，校验本身的额外内存分配降为 0。该测试的测量范围是中转的单帧校验。

## Phase 1 连接与中转验收

- Android Emulator 使用 Pixel 8、Android API 36 和已签名的非调试 Release 包。通过 `ws://10.0.2.2` 中转连接隔离的本机 Codex App Server，ADB 无反向端口映射。手动导入和模拟器相机识别的配对流程均连通。日常模拟器回归通过手动输入或从文件导入配对资料。
- 从 Android 发送测试消息并收到分段回复。上传的 1,412,829 字节压缩包送达隔离 Windows 工作区，SHA-256 与原文件一致。
- 模拟器进入飞行模式并停用网络后显示「正在重连」。恢复网络操作开始后 1.58 秒，界面恢复显示「电脑在线」。
- Go 验证真实 WebSocket 慢读端接收 300 帧，并验证生产关闭路径能在 1 秒内向双方发出关闭帧。桌面 33 项测试通过，包含模拟 Windows 从休眠恢复。真实 Windows 启动器到本机 App Server 的集成测试通过了原有认证和局域网挑战认证两个路径。
- Android Debug 构建、Release 构建和 5 项局域网单元测试通过。

## Phase 2 Windows 工作区与附件验收

- 从 Android 模拟器导入测试配对。依次选择已有的 `SecondProject` 和新建子文件夹，两个项目都通过本机 App Server 创建并在安卓端打开。新建目录同步出现在 Windows 工作区。
- 在模拟器打开 Windows 工作区中 1,172,893 字节的 PNG。桥接记录一次元数据请求和三次读取分片，Android 正确绘出图片。随后通过「上传文件」发送 Kotlin 源码，送达原会话工作区的 SHA-256 与原文件一致。
- `Check-Status.ps1` 在隔离环境识别出配对、健康中转、运行中的桥接和本机 Codex。日志记录项目和图片相关 RPC 的方法名、耗时及结果。已对照本次测试的项目名、文件名和消息内容验证脱敏。
- Windows 启动器构建与 45 项桌面测试通过。Android 7 项单元测试、Debug 与 Release 构建通过。

## Phase 3 Android 状态层与设计系统

- `data/remote` 持有应用级 `RemoteRepository` 和协程 RPC 适配器。连接、同步游标、目录、审批和已接受的事件通过 `StateFlow`、`SharedFlow` 提供给页面。Android Activity 重建时从同一仓库恢复连接状态。
- `data/local` 保存主题偏好，默认 `SYSTEM`，另有 `DARK` 和 `LIGHT`。`data/model` 定义首页、对话和分页状态，并复用 `DesktopSidebar` 和 `Timeline` 的解析及归并。
- `ui/home`、`ui/chat`、`ui/search` 的 ViewModel 持有页面状态。全局搜索分别使用桌面的普通及归档筛选，汇总后按更新时间显示。
- `ui/theme` 定义文档指定的两套颜色、字体层级、间距与圆角。代码字体随应用打包 JetBrains Mono 和 OFL 许可证。

Android Gradle Plugin 9.2.1 使用内置 Kotlin 2.2.10，并配套 Kotlin Compose 编译插件 2.2.10。Compose BOM 固定为 2026.06.00，Activity Compose 为 1.10.0，Lifecycle Compose 为 2.9.4，Navigation Compose 为 2.8.4，Coroutines 为 1.9.0。

Debug、Release 和 21 项 Android 单元测试均通过，原有 `TimelineSmoke`、`DesktopSidebarSmoke` 通过。模拟器调整系统主题触发 Activity 重建时，安卓进程与中转连接继续运行。在重建后的页面继续发送测试消息，原 Codex 会话记录了消息并返回流式回复。

## Phase 4 Android 首页、配对、搜索与项目

- Compose 首页、手势抽屉、配对页、搜索页和项目选择面板已接入真实桌面桥接。已移除原来的首页列表、导航、配对弹窗和全局搜索弹窗。会话页沿用原有的交互和缓存，等待第五阶段迁移。
- 在 Pixel 8 模拟器的首次启动流程中，从剪贴板导入配对资料并保存，连接隔离的本机 Codex App Server。切换并检查深浅主题，确认进行中、桌面目录和已归档入口正常打开。
- 全局搜索自动聚焦并弹出软键盘。匹配历史正文后打开对应会话，搜索结果和会话页标题与手机目录中的桌面标题一致。新增单元测试覆盖桌面返回空标题的情况。
- 左滑真实测试会话显示操作按钮。在「全部」中归档，随后从「已归档」恢复并确认回到「全部」。
- 从手机端的文件夹面板进入 Windows 授权目录，直接新建项目，确认实际目录与项目创建成功。
- Debug、Release 构建通过，24 项 Android 单元测试通过。模拟器验收使用手动输入或导入，真机扫码保留为独立验收项。

## Phase 5 Android 对话与附件

- 安卓对话页现在通过 Compose 显示对话、执行过程和文件变更，并继续读取原会话、加密缓存和草稿。引用回复进入同一个桌面会话。Codex 提问的选项和自定义答案按原问题编号提交。
- 长文使用流式 Markdown、可横向滚动的高亮代码和真实表格。执行活动按轮折叠。文件变更显示逐文件统计和行级差异。
- 在模拟器从系统文件选择器发送一个 5,242,880 字节的文档。Windows 会话工作区收到的原始文件与源文件 SHA-256 一致。新对话页也通过桥接打开了 1,172,893 字节的桌面图片。
- 模拟器验证了软件键盘、引用回复、模型选择面板，以及在 Activity 重建后恢复同一会话。引用回复已写入隔离的本机 Codex App Server 会话记录。
- 非调试 Release 验收包通过真实 Go 中转连接隔离交互端。验证了含增删行的两文件 Diff、内联提问的原条目和索引回执，以及待处理提问的请求编号与答案。
- 在配对设置中开启「后台保持连接」后，执行期间 Android 显示前台服务通知。模拟器切出应用后服务继续运行，桌面完成该轮后自动退出。[Android 前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types#remote-messaging)
- 有待处理提问时，模拟器息屏 61 秒后，后台服务仍在运行，唤醒后成功提交答案。
- Debug、Release 和 39 项 Android 单元测试通过，另通过独立 `TimelineSmoke`、`DesktopSidebarSmoke`、45 项桌面测试、Go 测试和 `go vet`。原 Java 业务弹窗与 `ListView` 已退出应用，系统文件选择器与相机继续使用 Android 提供的界面。
- 长回复以 Markdown 块为单位进入可滚动列表。代码块独立高亮，可以横向滚动。全文复制和引用以完整回复为单位，拖选限于当前块。Pixel 8 软件渲染模拟器同样例、同手势前后对比中，超出帧期限的比例从 17.58% 降至 11.81%，第 95 百分位均为 65 毫秒。两次向上翻阅时均保留了滚动位置。
- 同一窗口的硬件渲染 Release 验收中，263 帧里有 17 帧超出期限，第 95 百分位为 26 毫秒，Android 记录的慢 UI 线程事件为 0。滚动位置保持正常，仍有帧超期，尚未达到零掉帧。

### 在 Windows 复现长回复

安装 Debug APK 到 Android 模拟器，使用已经安装的 Node.js 22 或以上版本运行预览脚本。将下方设备序列号替换为 `adb devices` 显示的模拟器序列号。

```powershell
$env:ANDROID_SERIAL = 'emulator-5562'
node .\scripts\usb-preview.mjs --emulator-lan --no-qr --chat-showcase
```

在安卓的连接页通过剪贴板或文件导入脚本生成的测试配对资料。打开「检查 USB 预览连接」，发送 `preview-markdown`。预览脚本生成 2,371 个字符的样例，经本机 Codex App Server 流式传输，其中包括 8 个代码块和 8 张表格。流式输出时可以向上浏览，点「回到最新」继续读。项目、会话和配对资料均属于该独立预览实例。
