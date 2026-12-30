# WaveFlow Android

WaveFlow 的原生 Android 客户端，使用 Kotlin、Jetpack Compose 和 libmpv。最低支持 Android 10（API 29），提供 arm64-v8a 和 x86_64 两种架构。

[正式版使用说明](../../README.md#android) · [本机增量调试](#本机增量调试) · [设备测试](#设备测试) · [持续集成](#持续集成)

## 安装和更新

从 [GitHub Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载 `WaveFlow_版本_android.apk`。安装后可在「我的 → 检查更新」中下载新版本。安装前会核对文件大小、SHA-256、包名、签名和版本号，最后由系统提示确认安装。

**从 Preview #301 或更早版本升级**：旧版无法发现正式版，请手动下载 APK 并覆盖安装。正式版沿用 `dev.waveflow.android.preview` 包名和原签名。不要先卸载，否则会清除已下载的影片。

## 使用说明

以下内容对应 `main` 分支。拼音搜索、字幕预览和对白校时等功能不包含在 v0.3.0 中。

### 资料库

从首页「＋」添加飞牛影视、Emby、Jellyfin、WebDAV、视频直链或本机文件。选择「保持登录」后，首页先显示上次保存的片库，再在后台刷新。移除服务器账号不会删除已下载的影片。

- **继续观看**：电影和分集按上次观看时间排列。点分集卡片直接续播，不用重新选季、选集。关闭进度同步后，本机仍会记住播放位置。
- **首页栏目**：在「我的 → 首页栏目」按住右侧三条横线直接拖动排序，用开关选择要显示的栏目。
- **搜索**：从底部导航栏上滑，或点资料库右上角的放大镜。支持片名、原名、演员、全拼和首字母，多个关键词用空格分隔。搜索范围包括本机影片和已建立索引的服务器影片。
- **筛选**：按年份、类型和来源组合筛选，双指缩放调整海报列数。长按海报标记已看或未看，只影响本机分类。
- **电影**：同一作品有多个来源或版本时，在详情页切换。各版本分别保存进度、音轨和字幕选择。
- **剧集**：点剧照直接播放，点集名查看分集简介。再次打开剧集时，默认定位到上次播放的季。
- **片名字标**：详情页和首页横幅优先显示媒体服务器提供的片名艺术字，没有时显示片名文字。

### 播放与字幕

轻点画面显示控件，双击画面任意位置暂停或继续，不改变进度和画幅，横滑预览进度，松手后跳转。点「更多」可以选集、跳转章节或调整音频延迟。

点底栏的倍速数字，在按钮上方选择 0.5× 至 2× 之间的六档速度。点空白处或按返回键取消。长按画面可以临时加速，松手恢复原来的倍速。

在「我的 → 播放手势」中，快进和后退可分别设置为 5、10、15 或 30 秒，默认都是 10 秒。点播放按钮两旁的箭头按设置的步长跳转，画中画沿用快进和后退秒数，有下一集时优先显示换集而非后退。长按速度可选 1.5、2、2.5 或 3 倍，默认 2 倍。当前倍速更高时，长按不会减速。

- **耳机和媒体键**：播放器和画中画支持播放、暂停、快进和后退。快进和后退沿用手势设置。只有下一集已下载时才提供换集；退出播放器或退到后台后不再响应媒体键。
- **自动连播**：开启后，本集播完会在底部显示下一集。点卡片立即播放，点「不连播」只取消这一次。切到后台、进入小窗或打开面板都会取消倒计时。
- **定时暂停**：在「更多 → 播放选项」中选择时长或「本片结束」。定时期间可以查看剩余时间或加 10 分钟。换集不重置计时，暂停后屏幕按系统设置休眠。

有章节的影片会在进度条上标出分界，拖动时显示目标章节名。选集或章节列表达到 8 项时，点放大镜可按集号、章号、名称或章节时间（如 `12:30`）查找。滚动到看不见当前项时，点橙色箭头即可回到当前项，不改变播放进度。

点「CC」选择音轨和字幕，长按「CC」可同时隐藏或恢复主、副字幕。文字字幕支持分别调整字号和位置，位图字幕只支持调整时间。

- **字幕偏好**：在「我的 → 字幕偏好」中选择首选语言和文字大小。海报上的示例文字会随字号变化，离线也能预览。影片或整季单独调过的字号优先于全局设置。首选语言选「关闭」后，未手动选轨的影片默认隐藏字幕，自动查找暂停，仍可通过 CC 手动打开。
- **服务器字幕**：在线播放时，CC 列出当前版本的外挂字幕。带下载图标的轨道点选后才获取，已保存的轨道可以直接切换。补下载时按字幕内容识别格式，空文件或没有对白的字幕不会替换原字幕。
- **搜索与导入**：按片名搜索迅雷字幕，点结果即可使用，不需要先预览。预览和使用新字幕都会下载完整文件，需要连接不计流量的 Wi-Fi。已保存的字幕可离线使用，也可导入不超过 4 MiB 的 SRT、ASS、SSA 或 WebVTT 文件。加载失败时保留原字幕。
- **损坏字幕**：在不计流量的 Wi-Fi 下，搜索时会抽查缺少时长的字幕文件头。预览或使用时再校验正文，确认损坏的版本会从本次播放的搜索结果中移除。同名的其他版本仍可选择，网络失败可重试。
- **自动查找**：在「我的 → 字幕偏好」中开启。仅当在线播放缺少首选语言字幕时才会搜索。本机文件和下载副本不会自动联网查找字幕。
- **时间校准**：可按 0.1 秒微调。外挂文字字幕还可以选择一句对白对齐；如果偏差随播放时间增加，再选间隔至少 10 秒的第二句校准。

「更多 → 媒体信息」分别显示片源编码和播放器输出声道。Dolby Vision 标识来自片源，不能据此判断屏幕已进入杜比视界模式。Dolby Digital、Dolby Digital Plus 和 TrueHD 如果输出为 PCM，表示播放器已解码，不代表全景声直通。

### 下载与离线播放

在详情页选择电影版本或分集。下载只包含手动选择的内容，不会自动补集或删除已看剧集。查原片大小、下载影片和补下载外挂字幕只使用不计流量的 Wi-Fi。切换网络或 Wi-Fi 变为计费网络时，任务暂停，重新连接后手动继续。在线播放可以单独确认使用蜂窝流量。

| 操作 | 位置 |
| :--- | :--- |
| 暂停、继续或删除下载 | 我的 → 下载管理 |
| 查看已下载影片 | 资料库 → 已下载，或在下载管理中点「已下载」 |
| 补下载外挂字幕 | 连接原服务器后，打开已下载影片详情 |
| 清理图片缓存与更新包 | 我的 → 存储管理 |
| 手动同步播放进度 | 媒体源根目录 → 同步观看进度 |
| 开启自动同步 | 我的 → 自动同步观看进度 |

离线连播只播放同季相邻的已下载分集。例如，已下载第 1、2、4 集时，第 2 集播完即停止。下一集的文件丢失或大小不符时，播放器会留在当前集，不跳集，也不改用在线播放。

删除下载会移除手机上的视频、配套字幕和封面，保留播放进度和完播状态，不影响服务器原片。开启自动同步后，如果在外面连不上服务器，回到 Wi-Fi 时会重试。其他设备已更新进度时，手机不会把旧断点写回服务器。如果服务器上的某集已删除或换了版本，该集保留本机进度，不影响其他集同步。

## 工程结构

| 模块 | 职责 |
| :--- | :--- |
| [app](app) | Compose 界面、播放会话、片库缓存、下载调度和系统通知 |
| [core:offline](core/offline) | Kotlin/JVM 模块，判断播放来源、网络条件和续传响应，不发起网络请求 |
| [native](native) | Rust 媒体源适配与 UniFFI 绑定，复用桌面端的[来源协议](../../crates/waveflow-core/src/sources.rs) |

Android 使用独立的 Gradle 工程，不依赖桌面端构建。工具链版本见 [版本目录](gradle/libs.versions.toml)、[Gradle Wrapper](gradle/wrapper/gradle-wrapper.properties) 和 [应用配置](app/build.gradle.kts)。跨端接力目前仅有[协议和接收校验](HANDOFF.md)，尚未提供设备配对或传输功能。

<details>
<summary>片库缓存与账号隔离</summary>

登录会话使用 Android Keystore 中的密钥加密，不保存密码。临时账号不持久化首页数据和在线封面。移除已保存账号时清除对应缓存。

首页快照保存在 SQLite 中，有效期为 2 分钟。网络恢复或切换时立即刷新。请求失败时保留已有内容，登录失效时清除该账号的首页数据。

完整索引独立存储，在非蜂窝网络下分页更新，15 分钟内复用。单个来源每次最多请求 1,500 页、读取 50,000 条。断网、重复页、超限或请求失败时保留上次完整索引。在线封面的磁盘缓存上限为 64 MiB。

</details>

<details>
<summary>局域网访问与原片读取</summary>

Android 17 访问内网需要本地网络权限。设备发现依赖局域网广播，跨路由或访客网络可能无法发现服务。支持手动输入 `IP:端口/路径`。飞牛影视兼容服务默认使用 `8005`，Emby 和 Jellyfin 默认使用 `8096`。

仅可信内网的私有 IPv4 和 IPv6 ULA 地址允许 HTTP。域名和公网地址必须使用 HTTPS。地址不能包含内嵌凭据、查询串或片段。

在线播放通过只读文件描述符按需读取原片，要求服务器支持 HTTP Range 并返回有效的 206 响应。播放器根据平均码率分配 12–64 MiB 内存用于预读，不把原片写入磁盘。

在线拖动超过 430 毫秒后，仅在原非蜂窝网络上请求预览帧。每段最多读取 512 KiB，每次拖动最多读取 6 MiB。文件版本或大小不符时只显示时间。

</details>

<details>
<summary>下载、续传与进度冲突</summary>

Android 14 及以上使用用户发起的数据传输任务，旧版使用 WorkManager 前台 Worker。后台任务仅持有随机标识，不保存认证头。进程退出后，需重新连接原账号并手动继续。

- **续传**：未完成文件保存在应用私有目录，扩展名为 `.part`。只有 206 响应的区间起点、总长度和强 ETag 均匹配时才追加数据。版本变化或服务器返回整片时，需确认后重新下载。
- **容量**：服务器未提供大小时，通过单字节区间请求读取总长度。下载前和开始写入时均检查空间，文件校验完成后才更名并登记到片库。
- **字幕**：默认尝试保存前 8 条 SRT、ASS 或 VTT 外挂字幕，每条最多 4 MiB，合计最多 8 MiB。字幕下载失败不影响视频，补下载失败时保留已有字幕。
- **进度**：仅向同一账号、同一版本的原片写回。有播放会话、时长相符且远端进度未变化时才提交，回读确认后清除待同步记录。无法确认或发生冲突时保留本机进度。服务器不支持原子写入时，其他设备仍可能在核对后同时提交。

</details>

## 本机增量调试

在 `apps/android` 目录打开 PowerShell，复用 `WaveFlow_API37`（`emulator-5572`）。脚本先核对设备名、Android 17、x86_64 和开机状态，只覆盖 Debug，不清空数据，也不操作实体手机或 Preview。

```powershell
.\scripts\watch-android.ps1 -Once
.\scripts\watch-android.ps1 -Once -Smoke
```

第一条只增量编译、安装和启动模拟器版 Debug。第二条按需构建设备测试包，运行 28 项片库、播放目录、手势设置、媒体键、顶栏、断网提示、下载入口、选轨与字幕用例。需提前放好一分钟的 `/sdcard/Download/WaveFlow-fixture.mp4` 样片；不切换网络、不检查更新、不使用真实账号。

默认工具目录是 `E:\Android`，可用 `-AndroidRoot` 指定其他目录。需有 `Sdk`（含 NDK 28.2.13676358）、`User`、`Avd`、`Gradle` 和 `NativeBuild\bin`，并已安装 JDK、Rust、x86_64 Android target 和 cargo-ndk。脚本使用已缓存的依赖离线构建；Gradle 用户缓存复用 `Gradle`，项目缓存、Kotlin、Rust target、构建临时目录和 APK 均写入 `WaveFlow\debug`。环境变量仅在脚本运行期间生效。

为避免 Kotlin 跨盘写入增量缓存失败，脚本把 Android 构建输入和共享的 `sources.rs` 增量同步到 `WaveFlow\debug\workspace`，不复制桌面工程。只在原仓库编辑，副本里的源码会被覆盖或清理。

### 持续检查

在 `apps/android` 运行 `.\scripts\watch-android.ps1`。启动时先增量编译一次，此后监听 Android 源码、构建定义、回归脚本和共享来源代码，连续保存会合并。编译失败不会安装，同一监听进程会跳过未变化的 APK。加 `-Smoke` 才运行交互测试，不执行会切换网络的完整回归。

在另一个终端执行 `.\scripts\watch-android.ps1 -Status` 查看阶段。失败摘要位于 `E:\Android\WaveFlow\debug\local-check\failure.txt`，下一次通过即清除。用 `.\scripts\watch-android.ps1 -Stop` 停止监听；已开始的设备回归会先执行完毕。本脚本不注册系统服务或开机任务。

## 设备测试

日常交互回归使用 Android 17（API 37）专用模拟器。硬件解码、HDR、蓝牙音频、功耗和锁屏下载需在 ARM64 手机上单独验证。

<details>
<summary>用同一套片库素材对照原型和原生界面</summary>

在没有保存服务器的专用模拟器上安装同一次构建的 Debug 和 androidTest 包。使用默认三列、未筛选的资料库，开启「继续观看」和「最新电影」。测试通过回环地址提供 Emby 兼容目录，打开正式的 Compose 页面，不播放影片、不连接 NAS。截图包含系统栏和浮层，不能据此判断播放性能。

外部素材包 `waveflow-gallery.zip` 不随应用分发。包根目录放图片和 UTF-8 的 `catalog.json`：

- `Movie`、`Series`、`Resume` 分别是带 `Items` 数组的目录响应。首屏至少提供九张海报、两张续播横图，最新电影需有背景、透明字标及三部同类型推荐。
- `details` 按作品 ID 保存详情响应。首部电影需包含带视频和音轨的 `MediaSources`，供媒体信息弹层检查。
- `images` 把接口路径映射到包内文件名，如 `"/Items/film0/Images/Logo": "mark.png"`。未配置的请求不会转发到外部网络。

以下命令使用当前应用语言。只有测试输出 `OK (1 test)` 后才拉取本轮截图，避免沿用上次的结果。

```powershell
adb -s emulator-5572 push waveflow-gallery.zip /data/local/tmp/waveflow-gallery.zip
adb -s emulator-5572 shell am instrument -w -e gallery true -e class dev.waveflow.android.CatalogVisualTest dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5572 pull /sdcard/Android/data/dev.waveflow.android.debug/files/gallery/. .\gallery
```

</details>

<details>
<summary>手动离线检查</summary>

以下 ADB 命令需将 SDK 的 platform-tools 加入当前终端 PATH。

如需启动已创建的模拟器，在执行安装命令前使用 `emulator -list-avds` 确认名称，再用 `emulator -avd WaveFlow_API37 -port 5572 -no-window -no-snapshot -gpu host -memory 4096 -cores 4` 启动，等设备开机。优先用宿主机显卡，显卡不可用时再用 `-gpu swiftshader` 做功能验证，不能用软件渲染的帧耗时判断真机性能。设备回归只对专用英文模拟器执行，不操作实体手机。

1. 准备一分钟的 H.264 文件 `WaveFlow-fixture.mp4`，通过 `adb -s emulator-5572 push WaveFlow-fixture.mp4 /sdcard/Download/` 发送到模拟器。首次用系统选片器打开它，在中段暂停并返回首页。
2. 在模拟器上开启飞行模式并关闭 Wi-Fi。执行 `.\scripts\check-offline.ps1 -Device emulator-5572`。脚本检查最近文件名、暂停跳转、主动回退、强停冷启动与续播后时钟前进。脚本不修改网络状态，结束后手动恢复网络。该检查不涉及 NAS。
联调使用 Maven Central 上的 `dev.jdtech.mpv:libmpv:1.1.0`（AAR SHA-256：`20fd972e70d8e73bf8900d911f3ae0eeae354606baeb0fe58caa1a6380e196aa`）。发布前单独核对原生构建来源、依赖许可和源码交付。

</details>

<details>
<summary>模拟器下载回归</summary>

专用 API 37 模拟器连接 Wi-Fi 后执行。测试通过 Compose 操作登录、目录、原片选择和暂停。进程内 MockWebServer 只监听模拟器回环地址，覆盖服务端返回整片而非续传、明确重下、页面重建、换账号拦截、同账号续传和逐字节核对。无需真实账号，测试结束关闭回环桩。

```powershell
.\scripts\watch-android.ps1 -Once -Smoke
adb -s emulator-5572 shell pm grant dev.waveflow.android.debug android.permission.ACCESS_LOCAL_NETWORK
adb -s emulator-5572 shell pm grant dev.waveflow.android.debug android.permission.POST_NOTIFICATIONS
adb -s emulator-5572 shell am instrument -w -e fixture true -e class dev.waveflow.android.FnDownloadTest dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

省略 `-e fixture true` 使用内存测试数据并删除测试副本。加上该参数会读取上述一分钟样片并保留下载副本。打开飞行模式、关闭 Wi-Fi 后运行 `.\scripts\check-offline.ps1 -Device emulator-5572 -Downloaded`，从资料库的「已下载」筛选打开 `Offline sample 数字`，再强停后从首页断点续播。结束后恢复网络，可从影片详情删除测试副本。

</details>

<details>
<summary>在线字幕回归</summary>

默认的字幕测试使用本地数据。要单独检查公网服务，在专用模拟器上准备好一分钟样片并连接 Wi-Fi，执行：

```powershell
adb -s emulator-5572 shell am instrument -w -e fixture true -e publicCaption true -e class 'dev.waveflow.android.SubtitleSearchTest#selectRealCaption' dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

用例先在同一暂停帧上核对字幕显示、关闭和恢复，再以固定关键词 `Metropolis 1927` 搜索，直接使用第一项，核对内核选轨和本地文件。测试结束删除临时字幕，不读取片库标题。公网服务不可用或没有候选时该检查会失败。

</details>

<details>
<summary>多声道音轨回归</summary>

在临时目录用 FFmpeg 生成 12 秒灰色视频和三条静音音轨。只在专用模拟器执行，需先安装 Debug 和设备测试包。

```powershell
ffmpeg -n -f lavfi -i color=gray:size=640x360:rate=24 -f lavfi -i anullsrc=r=48000:cl=5.1 -t 12 -map 0:v -map 1:a -map 1:a -map 1:a -c:v libx264 -c:a:0 ac3 -c:a:1 eac3 -c:a:2 truehd -strict:a:2 experimental wf-codec-isolated-37.mkv
adb -s emulator-5572 push wf-codec-isolated-37.mkv /sdcard/Download/
adb -s emulator-5572 shell am instrument -w -e surround true -e class dev.waveflow.android.AudioDecodeTest dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

测试逐轨核对解码格式、PCM 输出和播放时钟，不验证扬声器、杜比视界或全景声效果。

</details>

<details>
<summary>界面帧采样</summary>

在 Android 17 设备上打开 Preview，然后从安卓工程目录运行 `.\scripts\measure-frames.ps1 -Serial $Device -Seconds 20`，在采样期间手动切换栏目、进出详情或打开字幕面板。其他构建用 `-Package` 指定应用包名。脚本只读该应用的窗口帧统计，不操作屏幕、不重置系统计数。输出为 JSON，标明是否模拟器、有效帧数、超过各帧截止时间的比例和 P50/P95/P99 毫秒数。请在同一设备按相同步骤比较，不代表视频解码丢帧或点击到显示的总延迟。

</details>

<details>
<summary>CC 开合采样</summary>

在 Android 17 专用模拟器放置含 32 条内嵌字幕的测试文件 `/sdcard/Download/WaveFlow-ManyTracks.mkv`，安装 Debug 和 AndroidTest 包后执行：

```powershell
adb -s $Device shell am instrument -w -e playerLayout true -e frameSample true -e class dev.waveflow.android.PlayerLayoutTest#rotateAndReturn dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

前两轮预热，随后统计十轮 CC 同步回调耗时和开合期间收到的窗口帧耗时（微秒）。同步回调不含触摸分发和下一帧绘制，窗口帧不包含解码输出。仅用于同一环境下的相对比较，不作为真机帧率或端到端延迟。

</details>

<details>
<summary>下载与离线播放回归</summary>

`check-journey.ps1` 包含更新用例，且会改变设备的网络和屏幕状态。日常调试使用 `-Smoke`，不要在个人设备上运行完整脚本。安装应用和设备测试包，准备一分钟样片，模拟器使用英文界面、无锁屏密码、Wi-Fi 和模拟蜂窝网络。脚本结束时会恢复 Wi-Fi、关闭飞行模式并唤醒屏幕。

在 `apps/android` 执行 `.\scripts\check-journey.ps1 -Device emulator-5572`。脚本只接受端口 5572 的 `WaveFlow_API37` 或端口 5574 的 `WaveFlow_Series_37`。宿主显卡异常时，可在后一台模拟器上使用 SwiftShader 独立检查功能，不需要重启原模拟器。

- 中断阶段在下载写入部分数据后直接强停，第二个进程重新连接相同来源，校验 Range、If-Range、实际偏移与完整内容。额外验证更名前强停只能恢复有写盘完成标记的临时文件。加 `-RecoveryOnly` 可单独执行。
- 计费检查要求模拟器的 `AndroidWifi` 使用默认计费策略。下载中临时标为计费，检查任务暂停、重试和查容量不请求原片；恢复默认设置后，只有手动继续才从实际落盘位置续传。加 `-MeteredOnly` 可单独执行。
- 进度检查先让回环服务在蜂窝网络下拒绝访问，验证切回 Wi-Fi 后自动同步一次。再开启飞行模式，分别修改本机和远端进度，验证重连和重新下载同一版本后，手机保留本机断点，服务器没有收到覆盖进度的播放事件。
- 连播检查在播放期间截断下一集的本地测试文件，确认手动切集不会退出当前播放器，播完也不会跳到更后的分集。
- 在线阶段先验证 Emby、Jellyfin、WebDAV、HTTP 直链的目录和文件下载，在无已保存账号的隔离环境检查字幕偏好和进度自动写回，再检查飞牛海报和目录筛选、锁屏持续写入、通知、切到蜂窝后重试不发原片请求、恢复 Wi-Fi 后手动继续、版本变更、超大原片、下载中暂停后断开连接、重新登录及文件一致性。再选取同季第 1、2、4 集，指定第 2 集的另一版本，验证单独补字幕不增加视频请求、字幕失败保留旧文件、缺集停止、远端冲突拦截和完播写回。
- 强停后开启飞行模式。新进程不启动接口桩，检查是否自动显示本机片库。从首页续播第 1 集，核对系统媒体控件首次收到的播放位置与断点一致。切换到第 2 集，核对补下的 WebVTT 已选中、关闭后能恢复，播完后确认没有跳到第 4 集。最后用管理页按季删除本次测试副本，核对播放断点和其他片库条目没有被删除。
- 如果模拟器有 `/sdcard/Download/WaveFlow-Tracks.mkv`，还会在飞行模式下重建播放器，检查音轨和字幕的独立记忆。该一分钟样片包含英语、日语两条音轨和标题为 English、Chinese 的两条内嵌文字字幕。测试使用应用内临时副本，不修改原样片。
- 片库用例覆盖海报往返、组合筛选、最近搜索和首页栏目。在线预览用例核对独立取帧、请求上限和取消拖动后的断点。若有 `/sdcard/Download/WaveFlow-Letterbox.mkv`，还会验证跳片头、主副字幕、智能裁切、双指缩放和画中画。该样片需有对称上下黑边、English 和 Chinese 字幕，以及 0 秒 Opening、12 秒 Feature 章节。样片达到 8 章时，还会核对按时间搜索和暂停跳转。

</details>

<details>
<summary>真实飞牛原片测试</summary>

只在用户明确授权后手动运行。Windows 上需有且只有一个已授权的 WaveFlow 飞牛来源，Android 17 专用模拟器已安装当前调试包和测试包，具备本地网络权限、未标记为按流量计费的 Wi-Fi 和至少 2 GiB 可用空间。测试期间不要同时运行设备回归。默认目标为端口 5572 的 `WaveFlow_API37`；独立回归环境可指定 `$env:WAVEFLOW_ANDROID_AVD = 'WaveFlow_Series_37'`，仅匹配端口 5574 同名模拟器。以下命令从仓库根目录执行：

```powershell
$env:WAVEFLOW_ANDROID_LIVE = '1'
try {
    cargo test --manifest-path apps/android/scripts/live/Cargo.toml --test android_fn android_original -- --ignored --exact --nocapture
} finally {
    Remove-Item Env:WAVEFLOW_ANDROID_LIVE -ErrorAction SilentlyContinue
}
```

测试从首个目录的有限候选中选择一份不超过 2 GiB 的原片。Windows 使用现有来源读取片库并通过仅绑定本机的单片转发器传输，不向模拟器提供账号或 NAS 令牌。Android 通过直链来源解析文件，查询大小、完整下载、核对长度并入库，在模拟器飞行模式且 Wi-Fi 已关闭时重建页面，打开本地副本并验证播放进度。最后清理本次临时副本并恢复网络。该测试不验证 Android 直接登录，不上报观看进度，也不随源码监听自动执行。

飞牛兼容接口的影片详情可能没有文件大小，HEAD 请求也可能返回网页的大小。容量查询只接受明确匹配 `bytes 0-0/总长` 的单字节媒体响应，其他情况保持未知。支持 Range 不等于能安全续传；缺少强 ETag 时，暂停后的残片不能直接追加。

</details>

## 持续集成

[Android 工作流](../../.github/workflows/android.yml) 检查 Gradle Wrapper，执行 Kotlin 和 Rust 单测、Lint，并编译设备测试代码。Android 工程和共享来源协议、飞牛客户端的变动都会触发检查。设备测试在本机执行，CI 不启动模拟器。发版时另行构建 Debug、设备测试包和 Preview，检查双架构原生库及 16 KB ZIP 对齐。

Debug 保留调试信息。Preview 和正式版启用 R8、资源裁剪和 Rust release 构建。用于还原崩溃堆栈的 `android-mapping-版本码` 仅保存在 Actions 构件中。

PR、main 分支推送和手动运行只做验证，不生成或签名 APK。正式发版前同步桌面端 `tauri.conf.json` 版本、`CHANGELOG.md` 对应章节和 Android 三语 `preview-notes.json`。推送新的 `v主.次.补丁` 标签后，[统一发布工作流](../../.github/workflows/windows.yml) 调用 Android 工作流，双端通过后才创建同一个正式 Release，包含两个安装包、桌面签名、两份更新清单和 SHA256SUMS。每段为 0 到 999，不能有多余前导零；安卓正式版 versionCode = 1000000 + 主 × 1000000 + 次 × 1000 + 补丁。

签名沿用 Actions Secret `ANDROID_PREVIEW_SIGNING`。Windows 上的签名文件和受 DPAPI 保护的密码保存在仓库外的 `%LOCALAPPDATA%\WaveFlow\android-preview`，不要重新初始化或改用调试签名。

## 参考资料

- [Android 构建工具兼容表](https://developer.android.com/build/releases/agp-9-4-0-release-notes)、[Compose BOM](https://developer.android.com/develop/ui/compose/bom)
- [后台大文件传输](https://developer.android.com/develop/background-work/background-tasks/uidt)、[网络状态](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)、[局域网权限](https://developer.android.com/privacy-and-security/local-network-permission)
- [UniFFI](https://mozilla.github.io/uniffi-rs/latest/)、[mpv-android 原生构建说明](https://github.com/mpv-android/mpv-android/blob/master/buildscripts/README.md)、[16 KB 兼容](https://developer.android.com/guide/practices/page-sizes)、[模拟器加速](https://developer.android.com/studio/run/emulator-acceleration)
