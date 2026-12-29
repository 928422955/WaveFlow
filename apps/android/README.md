# WaveFlow Android 技术方案

首期按一个出行场景验收：在家从飞牛选几集，锁屏下载；出门开飞行模式，重启应用，从首页续播、选集、切字幕。只下载了前三集时，第三集结束后停止，不连 NAS 找第四集。回家后再合并观看记录。

Android 与 PC 端使用相同的来源分组：媒体服务器（飞牛影视、Emby、Jellyfin）和文件与网络（本机文件、WebDAV、HTTP 直链）。本机文件通过系统选择器导入。网络来源复用 Rust 核心，首页聚合多个媒体账号，目录浏览和下载一次使用一个账号。支持直接播放原片，也可以先下载再离线观看；WebDAV 和直链没有服务器进度同步。

首页横滑切换续播影片，长按海报可以收藏或从续播栏移除当前记录，不删除断点。到「我的 → 首页栏目」调整栏目顺序和显隐。点击海报进入详情，返回时过渡到原来的片架。

- **资料库与搜索**：电影和剧集可按年份、类型和来源组合筛选，保留筛选条件和浏览位置。点放大镜或在底栏上滑，可按片名、原名、人物、合集、全拼或首字母查找本机与已索引的服务器影片。双指缩放调整海报列数，可按入库、名称、评分、年份和时长排序。长按海报标记已看或未看，只改本机分类。空格分隔多个关键词；提交搜索或点选结果后在本机保留最近 8 个关键词，可清空。
- **选集**：重新打开剧集时优先定位上次播放的季。主按钮播放或续播当前季的一集。点横向片架中的剧照直接播放，点集名查看分集详情。多季剧集可在「选集」旁切换季。

- **电影详情**：在线、本机和下载影片使用同一布局。上滑时片名进入顶栏，点长简介可展开或收起。服务器提供片名字标时优先展示，缺失时显示文字标题。相似影片只从同账号现有电影片架按类型和评分挑选，返回原片不重新请求详情。
- **原片与音轨**：多版本电影从播放按钮上方切换版本。当前版本的续播进度、画质、字幕和音轨随选择更新。演职人员和媒体信息位于简介下方，缺少的字段不显示。本机导入或下载时会在生成缩略图的同时记录分辨率和大小。
- **全部分集**：点集号先预览，再点播放。关掉预览不会改变续播位置。
- **下载选集**：剧名下方的下载按钮打开独立的多选面板，支持「接下来 3 集」和「全选未下载」。已下载和队列中的集不会重复加入。
- **剧集资料**：展示媒体库提供的背景、简介、演职人员和原片信息。点「字幕与音轨」查看媒体库提供的轨道列表，播放后可在 CC 面板选择实际解码的轨道。

## 服务器与在线原片

- 在「＋」中添加飞牛影视、Emby 或 Jellyfin，连接后直接回到首页。各账号分别加载续播、电影和剧集；飞牛先取资料库目录，再按目录读取内容。同一电影或剧集按公开作品编号合并，搜索可匹配片架内的影片。点续播大图上的播放按钮直接观看，点海报查看详情。已下载的同编号电影优先在本机播放，不根据片名或剧名猜测跨库版本。详情可切换来源、记住所选版本、看同账号的本地预告或浏览演员作品。
- 首页只展示影片，服务器从「我的」或「＋」管理。保持登录后，联网启动先从 SQLite 恢复各账号的续播、电影和剧集。快照在两分钟内有效，到期后后台刷新；网络恢复或切换时立即刷新。网络请求失败保留已有内容，登录失效则清除对应片架。断网时展示本机影片。
- 已保存账号在非蜂窝网络后台按页读取电影和剧集。索引与首页快照分开存放，15 分钟内复用；单源每次最多 1,500 次分页请求、50,000 条。遇到断网、重复页、超限或请求失败时放弃本次索引，保留上次完整结果。临时账号只有本次会话的片架。
- 临时账号不保存片架和在线封面。已保存账号的首页图片按账号和图片版本缓存，磁盘上限 64 MiB。移除账号会清除对应片架和图片，不影响下载。
- 保持登录使用 Android Keystore 中的密钥加密服务器会话，不保存密码。WebDAV 和 HTTP 直链不保存登录状态。断开连接只结束当前会话；在「我的服务器」中移除记录不会删除已下载影片。
- 详情页默认优先播放同账号、同条目下的已下载版本，可切换版本。在线和本地共用本机断点。首次在线播放可读取服务器提供的同版本续播位置；自动同步需在「我的」开启。在线可切换内嵌音轨和字幕，外挂字幕随下载保存。
- 在线播放通过只读文件描述符按需读取原片。服务器需支持 HTTP Range 并返回有效的 206 区间。网络中断后返回重试，不自动切换网络或下载整片。在线播放和下载分别确认蜂窝流量，Wi-Fi 和热点不弹窗。

## 播放操作

- 轻点画面显示或隐藏控件。双击中央暂停或继续，双击左右两侧后退或前进 10 秒。连续同向跳转会显示累计时间。
- 播放时点顶部锁形按钮防误触，轻点画面或返回手势可唤出解锁按钮。耳机断开即将切换外放、音频焦点被其他应用抢占时暂停，由用户手动继续。
- 横滑画面或拖动进度条，松手才跳转。持续拖动会显示附近的关键帧和时间差，无法取帧时只显示时间。系统取消手势不会改变断点。在线拖动持续 430 毫秒后才尝试独立取帧，只走原非蜂窝网络，每段最多 512 KiB，每次拖动最多 6 MiB；原片大小或已有版本标记不符时不使用预览。
- 播放中长按临时切到 2 倍速，松手恢复。点底部倍速在原位选择 0.5 至 2 倍速，选完恢复播放工具栏。
- 在画面左侧上下滑调窗口亮度，右侧调当前影片音量。不会修改系统亮度或音量。退出播放恢复窗口设置。
- 轻点 CC 选择字幕或音轨。有字幕时可用开关隐藏字幕，也可以长按 CC 隐藏或恢复上次选中的字幕，不改变音轨。没有字幕时不显示开关。两条及以上字幕可在「副字幕」里再选一条，主副轨不能重复。关闭字幕会同时隐藏两条，再次开启时恢复。
- 字幕开启时点开关旁的调整图标。主副文字字幕可分别调整字号和位置。主字幕样式按电影或季保存，同步按原片与字幕轨保存。支持微调 0.1 秒，外挂文本可按当前对白对齐，再选相隔至少 10 秒的另一句校正渐进漂移。位图字幕只调同步。
- 点「搜索字幕」按当前片名查询，点铅笔可先改片名。默认仅在主动搜索时向迅雷字幕服务提交关键词。结果可按语言筛选，点选直接使用，也可以先预览前 10 句。预览失败可就地重试；应用时直接使用已预览的文件，返回列表保留筛选和滚动位置。支持从系统文件选择器导入不超过 4 MiB 的 SRT、ASS 或 VTT。取消编辑会保留原来的结果和筛选。同一次播放中可从 CC 返回上次结果，关闭面板会取消未完成的请求。
- 「我的 → 字幕偏好」可选跟随系统、简体、繁体或英语。优先恢复本片手动选轨或关闭状态，再匹配同一账号同一季手选的语种，最后按全局偏好匹配。「自动查找字幕」默认关闭。开启后，在线播放缺少首选语言时才向迅雷提交片名；只有片名、语种、季集匹配且时长误差不超过两秒才自动使用。打开 CC 后由手动操作接管。本机文件与下载副本不会自动联网找字幕。
- 左上角返回详情或片库。顶部画幅按钮可选适应、填满或智能裁切。智能模式只在连续画面检测到一致的对称黑边时放大。双指缩放后双击复位。右下角切换横竖屏，旁边是 CC 和倍速。
- 同一账号同一季记住倍速、画幅和手选音轨、主字幕的语言，临时加速和双指缩放不写入偏好。有明确章节时才显示「跳过片头」或「跳过片尾」，手动跳到下一章，不跳过章后的彩蛋。
- 下一集只找同季相邻集号，优先播放已下载版本。在线播放时可以手动点下一集，使用蜂窝网络需确认；本地播放不自动连接服务器。系统支持画中画时，播放中且没有弹层时回桌面可继续小窗播放。
- 「更多」里可直接选集、跳到章节、调音频延迟、设定时或查看播放统计。自动连播默认关闭；开启后在自然播完时倒计时 5 秒，可取消。选择「播完本集」后不连播。小窗支持暂停、快进和切到已下载的下一集。
- 依据设备声明的解码格式选择硬解，不支持时回退软解；非 HDR 显示屏使用 SDR 色调映射。跨端接力仅定义[协议和接收校验](HANDOFF.md)，尚未开放设备入口。
- 线上播放只使用内存预读，按原片平均码率分配 12–64 MiB，不在手机上落盘。原片读取中断时点「重试」，重新确认蜂窝网络并获取同一账号的原版本。若服务不可用或文件版本变化，保留播放页和已确认的断点，不把失败的跳转当成观看记录。

## 在手机下载原片

只下载手动选择的影片或剧集，不自动补集或删除已看内容。

1. 点右上角「＋」添加媒体。飞牛影视、Emby、Jellyfin 可点「查找局域网设备」，点选设备只填地址，不自动登录。查找使用 Wi-Fi 媒体服务广播。飞牛同时监听系统公布的文件共享和网页服务，只展示公开影视信息校验通过的设备。已填或最近选择的地址会单独验证，不遍历网段。跨路由、访客网络、模拟器或服务未启用发现时，首次连接可能需要手填 IP。每种来源另记一个最近地址，点旁边的 × 移除，不影响已保存的登录状态。
   - 飞牛请开启影视兼容服务，直接填内网 IP 默认使用 8005，Emby 和 Jellyfin 默认 8096。自定义端口或子路径可直接填 IP:端口/路径。域名、公网地址和 443、8443、8920 端口自动补 HTTPS，手动填写协议优先。WebDAV 可匿名使用，直链填写完整文件地址。
   - HTTP 只用于可信内网的私有 IPv4 和 IPv6 ULA 地址，账号密码和视频未加密。域名和公网必须使用 HTTPS。地址不能带内嵌凭据、查询串或片段。Android 17 查找设备和访问内网时需要本地网络权限。
2. 在媒体服务器海报墙可按片名、年份、类型组合筛选，不向服务器发送搜索词。在电影或单集详情点下载图标，再选择原片版本。点剧集详情的下载图标，可多选或全选，多版本的集需要明确指定原片。服务器未提供大小时，点「查询大小」，按单字节区间响应的总长估算容量。整季只查询已选的版本。空间不足时无法开始，传输前按实际响应长度再次核对。
3. Wi-Fi 或热点直接下载，蜂窝网络点「继续下载」确认本次传输，支持锁屏和通知栏暂停。Android 14 及以上使用用户发起的数据传输任务，旧版交给 WorkManager 前台 Worker。断网、切换网络或系统中止时保留断点，不自动切换蜂窝网络或回网自启。只对强 ETag、偏移和总长均匹配的文件续传，否则由用户确认重下。
4. 加入下载后留在当前影片或分集列表，点提示里的「查看」打开下载管理。重启后按实际落盘字节恢复队列进度，不自动续传。用原账号重新连接同一服务后手动继续。文件校验完整并同步写盘后才更名、登记到片库。下载时保留可用的海报和简介，图片缺失时回退到本地取帧。删除下载副本保留本机断点，不删除 NAS 原片；移除导入的本机视频只解除文件授权。
5. 默认尝试保存同版本的外挂文字字幕，可在下载前关闭。目前处理前 8 条 SRT、ASS、VTT 文字轨，每条最多 4 MiB，合计最多 8 MiB。下载失败不阻断视频。离线详情只列同一来源、账号和季的已下载集，播放器只允许切到紧邻的下一集；缺集不跳集、不回源。
6. 在线原片和下载副本共用断点。默认只在来源根目录点「同步观看进度」时提交。开启「我的 → 自动同步观看进度」后，退出播放、退到后台、恢复网络或重新登录时，会尝试提交对应账号的待同步记录。重新打开电影详情或解析在线分集时，有可靠的新进度且本地没有待同步改动才更新续播位置。不会轮询整个片库。
   写回只核对同账号、同版本原片，远端未变化、时长相符且有播放会话才写回，回读确认后才清除对应修订。冲突、基线未知或无法验证会保留本机断点。兼容接口不提供原子比较写入，核对与写入之间仍可能有其他设备同时提交。

### 出门前检查下载

- **补下载字幕**：连接原来的媒体服务器账号，在已下载影片的详情页点「补下载字幕」。通过当前网络解析同一版本并下载外挂文字字幕，不重新下载视频。没有字幕、响应异常或校验失败时保留原有字幕。播放器按影片记住手动选择的音轨、字幕和关闭字幕的设置；原轨道不匹配时沿用播放器默认值。
- **断网播放**：没有网络时自动显示本机内容，不需要手动切换。中断的下载保留断点，回网后可手动继续。
- **存储管理**：进入「我的 → 存储管理」查看容量。可清理在线图片的内存和磁盘缓存以及更新安装包，不影响影片、离线封面、字幕与断点。
- **下载管理**：从「我的」或「存储管理」进入，查看队列、暂停、继续或播放已下载影片。资料库海报上的下载图标表示已有本机副本，也可按「已下载」筛选。点「编辑」时检查文件能否读取、长度是否与入库时一致，并列出外挂字幕数量。检查不解码整片，也不统计内嵌字幕。可勾选整季、单集或电影，确认后删除本机副本、配套字幕和封面，保留播放断点。不删除 NAS 原片或本机导入的视频。

当前任务元数据和片库索引保存在应用私有目录，未完成文件以 `.part` 结尾。后台任务只持有随机标识，应用进程被杀后需重新连接，任务本身不保存请求和认证头。下文工程基线包含计划中的选型，不代表已全部集成。

## 安装和更新

1. 在 [GitHub Releases](https://github.com/928422955/WaveFlow/releases) 的同一版本下，手机选 `WaveFlow_版本_android.apk`，Windows 选 `WaveFlow_版本_x64-setup.exe`。安卓包支持 ARM64 手机和 x86_64 模拟器。
2. 原 Preview #301 及更早版本只会检查旧预发行页。首次改用统一发行版时，手动下载安装一次正式 APK 即可。沿用原包名 `dev.waveflow.android.preview` 和签名，可覆盖升级，**不要卸载**，否则会清除本机下载。
3. 此后在任意联网状态下打开「设置 → 检查更新」，按需下载并确认安装。只有蜂窝网络会在下载按钮上提示流量大小。只读取最新正式版的 `android-update.json` 和该标签下的签名 APK，校验大小、SHA-256、包名、签名和递增版本号。首次安装需要系统授权；不静默安装。无网络时不检查更新。

## 持续集成

Debug 保留未混淆的 Kotlin 和 Rust 开发构建。Preview 与正式 APK 使用 R8、资源裁剪和 Rust release 库；生成 UniFFI 绑定时仍读取同一份源码的开发库。流水线按版本号单独保存 `android-mapping-版本码` 供还原崩溃堆栈，不放入安装包或发行附件。

纯 Kotlin/JVM 模块 `:core:offline` 判断播放来源、下载网络限制和续传响应是否可信，不负责发起请求或播放。接入下载器时必须先确认文件可读、限制实际写入长度并核对落盘结果。

在 `apps/android` 中，Windows 用 `.\gradlew.bat :core:offline:build`，Linux 用 `bash gradlew :core:offline:build`。首次执行需要下载固定版本的 Gradle 和 Maven 依赖。单测报告位于 `core/offline/build/reports/tests/test/index.html`。

[Android 工作流](../../.github/workflows/android.yml) 在安卓目录、共用来源协议或工作流变化时执行，也可在 Actions 手动触发。构建只依赖安卓项目和 `crates/waveflow-core/src/sources.rs`，不编译桌面端。检查 Gradle Wrapper、Kotlin 和 Rust 单测、Lint、调试包、设备测试包、Preview 包、16 KB ZIP 对齐与双架构原生库。CI 在独立的 Android 17 模拟器上使用同次构建的 Debug 和测试 APK，运行 20 项片库、下载入口、选轨与字幕回归。测试只用生成的样片和固定数据，不连接真实账号，也不检查应用更新。日常构建与分发使用 CI，无需在本机生成安装包。

PR 只做验证。main 构建的签名测试包只存 Actions 构件，不再单独发布。正式发版前同步桌面端 `tauri.conf.json` 版本、`CHANGELOG.md` 对应章节和 Android 三语 `preview-notes.json`。推送 `v主.次.补丁` 后，[统一发布工作流](../../.github/workflows/windows.yml) 调用 Android 工作流，双端通过后才创建同一个正式 Release，包含两个安装包、桌面签名、两份更新清单和 SHA256SUMS。每段为 0 到 999，不能有多余前导零；安卓正式版 versionCode = 1000000 + 主 × 1000000 + 次 × 1000 + 补丁。

仅需手动排查签名时，在本地运行 `.\gradlew.bat :app:assemblePreview -PpreviewCode=3` 后执行 `.\scripts\sign-preview.ps1`。签名文件与受 Windows DPAPI 保护的密码保存在仓库外的 `%LOCALAPPDATA%\WaveFlow\android-preview`。仅首次创建签名时才使用 `-Initialize -ConfigureGitHub` 初始化并设置 Actions Secret `ANDROID_PREVIEW_SIGNING`。后续必须复用同一密钥，不能用调试签名替代。

## 本机复跑

在 `apps/android` 的 PowerShell 中执行。下列路径适用于当前 Windows 开发机，不修改其他项目的系统配置。

```powershell
$env:ANDROID_HOME = 'E:\Android\Sdk'
$env:ANDROID_USER_HOME = 'E:\Android\User'
$env:ANDROID_AVD_HOME = 'E:\Android\Avd'
$env:GRADLE_USER_HOME = 'E:\Android\Gradle'
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\28.2.13676358"
$env:Path = "$env:ANDROID_HOME\platform-tools;$env:ANDROID_HOME\emulator;E:\Android\NativeBuild\bin;$env:Path"
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
cargo test --manifest-path native/Cargo.toml --locked --lib
.\gradlew.bat :core:offline:build :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
adb -s emulator-5572 install -r app\build\outputs\apk\debug\app-debug.apk
```

如需启动已创建的模拟器，在执行安装命令前使用 `emulator -list-avds` 确认名称，再用 `emulator -avd WaveFlow_API37 -port 5572 -no-window -no-snapshot -gpu host -memory 4096 -cores 4` 启动，等设备开机。优先用宿主机显卡，显卡不可用时再用 `-gpu swiftshader` 做功能验证，不能用软件渲染的帧耗时判断真机性能。设备回归只对专用英文模拟器执行，不操作实体手机。

1. 准备一分钟的 H.264 文件 `WaveFlow-fixture.mp4`，通过 `adb -s emulator-5572 push WaveFlow-fixture.mp4 /sdcard/Download/` 发送到模拟器。首次用系统选片器打开它，在中段暂停并返回首页。
2. 在模拟器上开启飞行模式并关闭 Wi-Fi。执行 `.\scripts\check-offline.ps1 -Device emulator-5572`。脚本检查最近文件名、暂停跳转、主动回退、强停冷启动与续播后时钟前进。脚本不修改网络状态，结束后手动恢复网络。该检查不涉及 NAS。
3. 调试 APK 包含 arm64-v8a 与 x86_64。联调使用 Maven Central 上的 `dev.jdtech.mpv:libmpv:1.1.0`（AAR SHA-256：`20fd972e70d8e73bf8900d911f3ae0eeae354606baeb0fe58caa1a6380e196aa`）。发布前单独核对原生构建来源、依赖许可和源码交付，不能把当前调试包当正式发行包。

### 模拟器下载回归

专用 API 37 模拟器连接 Wi-Fi 后执行。测试通过 Compose 操作登录、目录、原片选择和暂停。进程内 MockWebServer 只监听模拟器回环地址，覆盖服务端返回整片而非续传、明确重下、页面重建、换账号拦截、同账号续传和逐字节核对。无需真实账号，测试结束关闭回环桩。

```powershell
adb -s emulator-5572 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5572 shell pm grant dev.waveflow.android.debug android.permission.ACCESS_LOCAL_NETWORK
adb -s emulator-5572 shell pm grant dev.waveflow.android.debug android.permission.POST_NOTIFICATIONS
adb -s emulator-5572 shell am instrument -w -e fixture true -e class dev.waveflow.android.FnDownloadTest dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

省略 `-e fixture true` 使用内存测试数据并删除测试副本。加上该参数会读取上述一分钟样片并保留下载副本。打开飞行模式、关闭 Wi-Fi 后运行 `.\scripts\check-offline.ps1 -Device emulator-5572 -Downloaded`，从资料库的「已下载」筛选打开 `Offline sample 数字`，再强停后从首页断点续播。结束后恢复网络，可从影片详情删除测试副本。

### 界面帧采样

在 Android 17 设备上打开 Preview，然后从安卓工程目录运行 `.\scripts\measure-frames.ps1 -Serial $Device -Seconds 20`，在采样期间手动切换栏目、进出详情或打开字幕面板。其他构建用 `-Package` 指定应用包名。脚本只读该应用的窗口帧统计，不操作屏幕、不重置系统计数。输出为 JSON，标明是否模拟器、有效帧数、超过各帧截止时间的比例和 P50/P95/P99 毫秒数。请在同一设备按相同步骤比较，不代表视频解码丢帧或点击到显示的总延迟。

### CC 开合采样

在 Android 17 专用模拟器放置含 32 条内嵌字幕的测试文件 `/sdcard/Download/WaveFlow-ManyTracks.mkv`，安装 Debug 和 AndroidTest 包后执行：

```powershell
adb -s $Device shell am instrument -w -e playerLayout true -e frameSample true -e class dev.waveflow.android.PlayerLayoutTest#rotateAndReturn dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

前两轮预热，随后统计十轮 CC 同步回调耗时和开合期间收到的窗口帧耗时（微秒）。同步回调不含触摸分发和下一帧绘制，窗口帧不包含解码输出。仅用于同一环境下的相对比较，不作为真机帧率或端到端延迟。

### 出行场景回归

自动旅程只使用 Android 17（API 37）专用模拟器，不改变应用的最低兼容版本。安装应用和设备测试包，准备一分钟样片，模拟器使用英文界面、无锁屏密码、Wi-Fi 和模拟蜂窝网络。运行 `.\scripts\check-journey.ps1 -Device emulator-5572`。脚本会切换模拟器网络和屏幕状态，结束时恢复 Wi-Fi、关闭飞行模式并唤醒屏幕。

- 中断阶段在下载写入部分数据后直接强停，第二个进程重新连接相同来源，校验 Range、If-Range、实际偏移与完整内容。额外验证更名前强停只能恢复有写盘完成标记的临时文件。加 `-RecoveryOnly` 可单独执行。
- 在线阶段先验证 Emby、Jellyfin、WebDAV、HTTP 直链的目录和文件下载，在无已保存账号的隔离环境检查字幕偏好和进度自动写回，再检查飞牛海报和目录筛选、锁屏持续写入、通知、切到蜂窝后取消不发请求、确认后可继续、版本变更、超大原片、下载中暂停后断开连接、重新登录及文件一致性。再选取同季第 1、2、4 集，指定第 2 集的另一版本，验证单独补字幕不增加视频请求、字幕失败保留旧文件、缺集停止、远端冲突拦截和完播写回。
- 强停后开启飞行模式。新进程不启动接口桩，检查是否自动显示本机片库。首页按第 1 集断点续播，切换到第 2 集并核对已自动选中补下的字幕，播完后确认没有跳到第 4 集。最后用管理页按季删除本次测试副本，核对播放断点和其他片库条目没有被删除。
- 如果模拟器有 `/sdcard/Download/WaveFlow-Tracks.mkv`，还会在飞行模式下重建播放器，检查音轨和字幕的独立记忆。该一分钟样片包含英语、日语两条音轨和标题为 English、Chinese 的两条内嵌文字字幕。测试使用应用内临时副本，不修改原样片。

- 片库用例覆盖海报往返、组合筛选、最近搜索和首页栏目。在线预览用例核对独立取帧、请求上限和取消拖动后的断点。若有 `/sdcard/Download/WaveFlow-Letterbox.mkv`，还会验证跳片头、主副字幕、智能裁切、双指缩放和画中画。该样片需有对称上下黑边、English 和 Chinese 字幕，以及 0 秒 Opening、12 秒 Feature 章节。

### 真实飞牛原片测试

只在用户明确授权后手动运行。Windows 上需有且只有一个已授权的 WaveFlow 飞牛来源，Android 17 专用模拟器已安装当前调试包和测试包，具备本地网络权限、非计费 Wi-Fi 和至少 2 GiB 可用空间。测试期间不要同时运行设备回归。默认目标为端口 5554 的 `WaveFlow_API37`；独立回归环境可指定 `$env:WAVEFLOW_ANDROID_AVD = 'WaveFlow_Series_37'`，仅匹配端口 5574 同名模拟器。以下命令从仓库根目录执行：

```powershell
$env:WAVEFLOW_ANDROID_LIVE = '1'
try {
    cargo test --manifest-path apps/android/scripts/live/Cargo.toml --test android_fn android_original -- --ignored --exact --nocapture
} finally {
    Remove-Item Env:WAVEFLOW_ANDROID_LIVE -ErrorAction SilentlyContinue
}
```

测试从首个目录的有限候选中选择一份不超过 2 GiB 的原片。Windows 使用现有来源读取片库并通过仅绑定本机的单片转发器传输，不向模拟器提供账号或 NAS 令牌。Android 通过直链来源解析文件，查询大小、完整下载、核对长度并入库，在模拟器飞行模式且 Wi-Fi 已关闭时重建页面，打开本地副本并验证播放进度。最后清理本次临时副本并恢复网络。该测试不验证 Android 直接登录，不上报观看进度，也不随源码监听自动执行。

实测注意：飞牛兼容接口的影片详情可能没有文件大小，HEAD 请求也可能返回网页的大小。容量查询只接受明确匹配 `bytes 0-0/总长` 的单字节媒体响应，其他情况保持未知。支持 Range 不等于能安全续传；缺少强 ETag 时，暂停后的残片不能直接追加。

### 持续检查

准备好 API 37 模拟器、样片和上述权限后，在配置好开发环境的 PowerShell 中运行 `.\scripts\watch-android.ps1`。启动时先检查一次，此后只在 Android 源码、构建定义、回归脚本或共享来源代码变化后运行。连续保存会合并，构建失败不安装应用。仅操作 `emulator-5572` 上的 `WaveFlow_API37`，不启动其他设备。

在另一个终端执行 `.\scripts\watch-android.ps1 -Status` 查看阶段。失败摘要位于 `.gradle/local-check/failure.txt`，下一次通过即清除。用 `.\scripts\watch-android.ps1 -Stop` 停止监听；已开始的设备回归会先恢复网络。本脚本不注册系统服务或开机任务。

## 工程基线

| 范围 | 选型 | 使用边界 |
| --- | --- | --- |
| 工程 | 同仓库独立 Gradle 工程，Kotlin DSL、Version Catalog、Wrapper | 包名拟用 `dev.waveflow.android`，调试包加 `.debug`。不让桌面构建依赖 Android SDK |
| 系统 | 建议最低 Android 10（API 29），compile / target 37 | 先核对首测手机系统和 ABI；最低版本是维护范围选择，不是内核限制 |
| 工具链 | AGP 9.4.0、Gradle 9.6.0、JVM 字节码 17、NDK 28.2.13676358 | 采用 AGP 内置 Kotlin，Compose 编译器与实际 Kotlin 版本一致；Compose BOM 2026.09.00。首次构建再核验插件组合，禁用动态版本 |
| 界面 | 单 Activity、Jetpack Compose、Navigation 3、Material 3 基础控件、Coil 3 | 自定义色彩、字级、动效；海报按显示尺寸加载；不同页签独立保留位置。简中、繁中、英语使用 Android 字符串资源 |
| 状态 | MVVM、单向数据流、ViewModel、StateFlow、协程、Hilt + KSP | 页面只订阅状态和发出意图；下载任务和播放会话不由 Composable 持有 |
| 共享业务 | Rust + Tokio + reqwest、SQLite / rusqlite、UniFFI Kotlin 绑定 | 复用媒体源、版本解析、字幕检索、元数据和进度规则。FFI 只传结构化数据、文件标识、状态和取消信号，不传视频流 |
| Android 存储 | Room、DataStore、Android Keystore | Room 只管下载队列与离线清单，单独文件，不与 Rust 共写表。DataStore 存非敏感偏好；密钥留在 Keystore，用于加密保存凭据 |
| 播放 | 单一 libmpv + FFmpeg + libass，JNI、SurfaceView、MediaCodec | Compose 覆盖控制层；硬解不可用时同一内核软解。音频焦点、耳机和系统媒体控制交给 Android；不引入第二套播放器 |
| 下载 | JobScheduler UIDT（API 34+） / WorkManager 前台 Worker（API 29–33） | Kotlin 调度和通知，OkHttp 绑定获准的 Network 流式写文件。Rust 按任务实时解析来源、精确版本及授权，不重复实现飞牛协议 |
| 验证 | Kotlin/JVM 单测、Rust 单测、Compose UI Test、ADB、Logcat、Perfetto | CI 先覆盖不依赖设备的离线规则，设备验证在本地按需执行。自动化以语义节点、播放时钟、文件和请求记录为准。仅记录异常，不落令牌、完整媒体地址和敏感文件名 |

## 如何接入现有代码

1. 首先隔离 [Catalog 的 Windows 凭据操作](../../crates/waveflow-core/src/catalog.rs)，一起处理 metadata 和 subtitles 对 keyring 的直接引用。桌面仍用系统凭据库。Android 由原生层提供凭据；读不到时要求重登，不退回明文。
2. 从 [来源协议](../../crates/waveflow-core/src/sources.rs) 提取可移植接口。现有播放器可以回退到首个可用版本，下载不能这么做：所选版本消失必须暂停确认。现有网络目标是 reqwest 请求构建器，不能直接经 UniFFI 返回；向传输层提供仅在内存中使用的同源请求参数。不让页面、通知或任务表持有认证材料。
3. 将 [桌面进度队列](../desktop/src-tauri/src/progress.rs) 中与 Tauri 无关的冲突判定抽到共享层。进度和待同步事件由 Rust 管理。以来源、账号、条目、文件版本定位；本地没有稳定解码时钟时不写回。回网先比对离线前的服务器快照，远端未变才补写；有冲突或基线未知就保留本机断点，不自动覆盖远端。不能取最大秒数代替判断。
4. Android 另建播放适配层，不搬 Windows 窗口句柄。旋转时重绑 Surface，不重建整场播放；后台按策略暂停并保存断点。用 Android 文件选择器打开本机视频，处理 URI 授权与文件描述符生命周期，不索要全部文件访问权。
5. 在 Linux 独立构建固定版本的 libmpv 及依赖，记录源码版本、编译选项、许可证和校验值；Windows 侧 Gradle 打包。Rust 另用 cargo-ndk 构建。两条链路均提供 x86_64 和 arm64-v8a，逐个检查原生库及 APK 的 16 KB 对齐。调试包可用 x86_64，首发 APK 只带 arm64-v8a。

## 离线和流量规则

- **下载前**：电影选现有原片版本，剧集支持单集、多选、整季。展示已知大小和所选字幕，空间不足时禁止下载；未知大小明确提示，传输中再次检查空间。不把文件版本包装成任意码率的转码档位。
- **传输中**：仅蜂窝网络需要确认本次视频下载。按系统任务指定的网络绑定连接，网络变化立即暂停并禁止请求重试转到蜂窝。下载与在线播放分别授权，后台不得替用户同意。Android 17 上访问局域网时按需申请权限，拒绝也能打开本地片库。
- **中断后**：任务按文件落盘，保存已确认的字节数和可靠版本校验标记。参考 [relay 的保护逻辑](../../crates/waveflow-core/src/relay.rs)，使用 Range、If-Range，校验 206、区间起点、总长和强 ETag。没有可靠校验、版本变化或返回整文件时不拼接，提示重新下载。进程被杀后核对临时文件，用户主动停止则不自动重启。
- **完成时**：写入应用持久目录中的临时文件，完整性检查通过后同卷更名，最后登记可用状态。视频、海报、简介、季集关系与选定外挂字幕独立记状态；字幕失败可单独补下。清图片缓存不删下载；下载排除系统备份，卸载会删除。只删除下载时保留观看记录。
- **离线时**：已完成且可读的同版本本地文件优先，先出本地页面，不等登录、DNS 或 NAS 探测。断网时不拉远端图片、字幕或进度。文件丢失、损坏、下载未完成、下一集未下载都不自动改播网络版本。删除来源前明确告知本地副本如何处理，不能混入其他账号。

## 首批画板

按“首页 → 剧集详情 → 多选下载 → 下载管理 → 断网重启 → 横屏续播”串联。深色优先，续播用宽剧照，片库用海报。底栏是首页、资料库和我的。首页使用可滑动的续播封面与片架，下载状态和播放进度分开显示。媒体源、下载管理和存储管理从「我的」进入。

补充电影详情、添加媒体、资料库筛选、字幕与音轨面板。重点补画空间不足、等待 Wi-Fi、网络权限拒绝、字幕缺失、下一集未下载。仅用 Pencil MCP 生成画板，参考图不作为客户端资源。

## 调试顺序

| 阶段 | 具体通过标准 |
| --- | --- |
| 工程预检 | Android SDK、NDK、Rust 双目标和模拟器加速均可用。先用最小播放器打开本机短片，确认首帧、声音、字幕和旋转后恢复，再接完整片库 |
| 主模拟器 | API 37 x86_64。验证局域网授权/拒绝、导航回退、下载通知、暂停续传、进程重启、磁盘不足与离线冷启动。用可控来源核对离线请求为零 |
| ARM64 真机 | 检查 HEVC Main 10、4K 丢帧、HDR 显示、ASS 同步、蓝牙、发热与功耗。锁屏下载中断开 Wi-Fi，确认无蜂窝续传；飞行模式重启再播，验证切集与字幕 |
| 飞牛联调 | 先只读确认版本、大小、Range、ETag 和字幕；经允许后用专用条目验证回网同步、双端冲突、重看和完播。模拟器不能替代真实设备硬解、厂商后台限制或实际流量核对 |

## 依据

- [Android 构建工具兼容表](https://developer.android.com/build/releases/agp-9-4-0-release-notes)、[Compose BOM](https://developer.android.com/develop/ui/compose/bom)、[Navigation 3](https://developer.android.com/guide/navigation/navigation-3)
- [后台大文件传输](https://developer.android.com/develop/background-work/background-tasks/uidt)、[网络状态](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)、[局域网权限](https://developer.android.com/privacy-and-security/local-network-permission)
- [UniFFI](https://mozilla.github.io/uniffi-rs/latest/)、[mpv-android 原生构建说明](https://github.com/mpv-android/mpv-android/blob/master/buildscripts/README.md)、[16 KB 兼容](https://developer.android.com/guide/practices/page-sizes)、[模拟器加速](https://developer.android.com/studio/run/emulator-acceleration)
