# WaveFlow Android

WaveFlow 的原生 Android 客户端，使用 Kotlin、Jetpack Compose 和 libmpv。最低支持 Android 10（API 29），提供 arm64-v8a 和 x86_64 两种架构。

[正式版使用说明](../../README.md#android) · [本机增量调试](#本机增量调试) · [设备测试](#设备测试) · [持续集成](#持续集成)

## 安装和更新

从 [GitHub Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载 `WaveFlow_版本_android.apk`。安装后可在「我的 → 检查更新」中下载新版本。安装前会核对文件大小、SHA-256、包名、签名和版本号，最后由系统提示确认安装。

**从 Preview #301 或更早版本升级**：旧版无法发现正式版，请手动下载 APK 并覆盖安装。正式版沿用 `dev.waveflow.android.preview` 包名和原签名。不要先卸载，否则会清除已下载的影片。

## 使用说明

以下内容对应 `main` 分支。拼音搜索、字幕预览和对白校时等功能不包含在 v0.3.0 中。

### 资料库

从首页「＋」添加飞牛影视、Emby、Jellyfin、DLNA、WebDAV、视频直链或本机文件。选择「保持登录」后，首页先显示上次保存的片库，再在后台刷新。DLNA 填写设备的描述地址（如 `http://192.168.1.20:8200/rootDesc.xml`），不需要账号密码，连接后会保留来源，重启后点选即可重新连接。移除服务器账号不会删除已下载的影片。

- **继续观看**：电影和剧集按观看时间排列。同一账号下的剧集优先显示最近没看完的一集。播完后，确认同季有紧邻的下一集才显示推荐，不会自动下载。
- **最近观看**：合并本机和已连接片库的记录，保留看完的分集。关闭进度同步不影响本机记录。
- **选集**：打开剧集时优先定位有断点的季和集。多季剧集可左右滑动季标签，切季后留在选集位置。
- **首页栏目**：在「我的 → 首页栏目」按住右侧三条横线直接拖动排序，用开关选择要显示的栏目。
- **搜索**：从底部导航栏上滑，或点资料库右上角的放大镜。支持片名、原名、演员、全拼和首字母。可用空格、句点或短横线组合关键词，输入「流浪地球２０１９」也能按片名和年份一起查。搜索范围包括本机影片和已建立索引的服务器影片。
- **筛选**：按年份、类型和来源组合筛选，双指缩放调整海报列数。长按海报标记已看或未看，只影响本机分类。
- **电影**：同一作品有多个来源或版本时，在详情页切换。各版本分别保存进度、音轨和字幕选择。
- **剧集**：点剧照直接播放，点集名查看分集简介。再次打开剧集时，默认定位到上次播放的季。
- **片名字标**：详情页和首页横幅优先显示媒体服务器提供的片名艺术字，没有时显示片名文字。

### 播放与字幕

轻点画面显示控件，顶部中央显示手机当前时间（24 小时制）。双击画面任意位置暂停或继续，横滑预览进度，松手后跳转。

点右上角「更多」选集、跳转章节或调整音频延迟。横屏时从右侧展开，向右滑动收起。点底栏的画幅按钮会打开播放设置并切到「画幅」页签，可选择原始比例、智能裁边、铺满或指定比例。

点底栏的倍速数字，在按钮上方选择 0.5× 至 2× 之间的六档速度。点空白处或按返回键取消。长按画面可以临时加速，松手恢复原来的倍速。

同一部剧会沿用上次选的倍速和画幅。切集时按语言、格式、字幕组或声道匹配音轨和字幕，不照搬上一集的轨道编号。单集有过手动选择时，优先使用该集的记录。

在「更多 → 选项」中可开启「暂停 5 分钟后回看 5 秒」，退出后再续播也适用。剧集还可以在片头结束、片尾开始的位置分别标记「本季片头片尾」。片尾按离结束还剩多少秒计算。有相应章节时优先用章节，点跳过才会快进。

在「我的 → 播放手势」中，快进和后退可分别设置为 5、10、15 或 30 秒，默认都是 10 秒。点播放按钮两旁的箭头按设置的步长跳转，画中画沿用快进和后退秒数，有下一集时优先显示换集而非后退。长按速度可选 1.5、2、2.5 或 3 倍，默认 2 倍。当前倍速更高时，长按不会减速。

- **耳机和媒体键**：播放器和画中画支持播放、暂停、快进和后退。快进和后退沿用手势设置。只有下一集已下载时才提供换集；退出播放器或退到后台后不再响应媒体键。
- **自动连播**：开启后，本集播完会在底部显示下一集。点卡片立即播放，点「不连播」只取消这一次。切到后台、进入小窗或打开面板都会取消倒计时。
- **定时暂停**：在「更多 → 播放选项」中选择时长或「本片结束」。定时期间可以查看剩余时间或加 10 分钟。换集不重置计时，暂停后屏幕按系统设置休眠。

有章节的影片会在进度条上标出分界，拖动时显示目标章节名和按当前倍速估算的剩余时间。选集列表会显示已有的剧照、简介和观看进度。选集或章节列表达到 8 项时，点放大镜可按集号、章号、名称或章节时间（如 `12:30`）查找。滚动到看不见当前项时，点橙色箭头即可回到当前项，不改变播放进度。

点「CC」从底部面板选择音轨和字幕，下滑收起。长按「CC」可同时隐藏或恢复主、副字幕。文字字幕支持分别调整字号和位置，也可在字幕调节中切换标准、暖黄、衬线或高对比样式；预设只影响普通文字字幕，不覆盖 ASS 版式。位图字幕只支持调整时间。

通过搜索下载的字幕排在主字幕列表首位，显示语言、文件名和格式。每个版本保留一份搜索或导入的外挂字幕；成功换用另一份后才替换旧文件。点该轨右侧的删除图标并确认，只会移除手机中保存的这份外挂字幕。不会删除导入时选择的源文件、内封字幕或服务器字幕。

要保留当前外挂字幕，打开「CC → 字幕调整 → 保存到下载」。文件保存在手机的 `Download/WaveFlow` 目录，重名时另存一份。导出的是播放器正在使用的字幕文件，保留其空格、时间轴和样式，不包含播放时手动设置的延迟。

- **字幕偏好**：在「我的 → 字幕偏好」中选择首选语言、文字样式和文字大小。海报上的示例文字会随字号和样式变化，离线也能预览。影片或整季单独调过的字号优先于全局设置。首选语言选「关闭」后，未手动选轨的影片默认隐藏字幕，自动查找暂停，仍可通过 CC 手动打开。
- **首选音轨**：在「我的 → 首选音轨」中选择原声、中文、英语、日语或韩语。只在影片和整季都没有手动选轨时使用，手动选择仍优先。
- **服务器字幕**：在线播放时，CC 列出当前版本的外挂字幕。带下载图标的轨道点选后才获取，已保存的轨道可以直接切换。补下载时按字幕内容识别格式，空文件或没有对白的字幕不会替换原字幕。
- **字幕搜索**：搜索结果可按 SRT、ASS 和语言组合筛选。再点一次取消该条件，点「全部」清空筛选。点结果即可使用，不必先预览。同集同语言的候选会参考时长、片源版本和字幕组排序。点结果页右侧的放大镜可重新搜索。
- **预览与导入**：预览和使用新字幕都会下载完整文件，需要连接不计流量的 Wi-Fi。已保存的字幕可离线使用，也可导入不超过 4 MiB 的 SRT、ASS、SSA 或 WebVTT 文件。加载失败时保留原字幕。
- **损坏字幕**：在不计流量的 Wi-Fi 下，优先检查缺少时长的字幕和 ASS、SSA 的文件头，每次最多 24 份。列表为空时，首个通过初检的结果会先显示。预览或使用时再检查整份文件，过滤时间无效或没有文字的对白。确认损坏的版本会从本次搜索结果中移除，网络错误仍可重试。
- **自动查找**：在「我的 → 字幕偏好」中开启。仅当在线播放缺少首选语言字幕时才会搜索。本机文件和下载副本不会自动联网查找字幕。
- **时间校准**：可按 0.1 秒微调。外挂文字字幕还可以选择一句对白对齐；如果偏差随播放时间增加，再选间隔至少 10 秒的第二句校准。

### 播放与画质

看片时点底栏倍速旁的播放设置图标，可切换原片版本、调整画幅、画面、解码器、HDR、杜比视界和声音；底栏画幅按钮和右上角「更多 → 选项」也保留同样的入口。点选后面板保持打开，方便边看边比较，轻点画面空白处收起。面板较窄或系统字号较大时，顶部页签可横向滑动，卡片高度保持不变。这里的调整只对本次播放生效，默认值在「我的 → 播放与画质」设置。

- **画质与版本**：可按分辨率或文件大小设置选片偏好，已选版本和续播断点优先。仅展示服务器提供的版本和可用档位。时长相近的版本沿用当前进度，剪辑差异较大时从头播放。切换时保留原画面，新版本解码失败或接管后 12 秒仍未出图，恢复原来的版本和暂停状态。有多个转码档位时，播放器会参考解码方式、读速、倍速和本次播放的缓冲及掉帧记录标出建议档位。不会自动切换。
- **画幅**：可选原始比例、智能裁边、铺满，或固定为 16:9、4:3 和 2.35:1。临时双指缩放不覆盖保存的选择。
- **解码器**：默认自动。可选硬解优先、兼容硬解或软件解码。遇到硬解画面异常时，可以先试兼容硬解。实际使用的解码方式见「更多 → 信息」。
- **画面处理**：流畅、均衡和高品质调整本机缩放方式，不改变下载量。HDR 显示可选自动、转为 SDR 或柔和 SDR。杜比视界 P7、P8 可优先使用兼容基础层，P5 不提供这个选项。
- **刷新率与 HDR 状态**：在 HDR 页签开启「匹配影片帧率」后，播放时会切换到影片帧率的整数倍刷新率，退出播放恢复系统原设置。同页显示屏幕支持范围、片源动态范围、内核报告的视频传递函数和实际使用的解码器。
- **声音模式**：夜间模式使用 AC-3 系列音轨携带的动态范围信息，音量平衡依赖 ReplayGain 标签。音画不同步时，可在此调整声音延迟。
- **实时统计**：默认关闭。打开后可拖动位置，轻点收起或展开。帧率是内核估算值。卡顿时根据缓冲余量和新增丢帧提示数据不足、解码丢帧或输出丢帧。

「更多 → 信息」分别显示片源编码、屏幕支持的格式和播放器输出声道。Dolby Vision 标识来自片源，不能据此判断屏幕已进入杜比视界模式。Dolby Digital、Dolby Digital Plus 和 TrueHD 如果输出为 PCM，表示播放器已解码，不代表全景声直通。「分享播放诊断」只发送性能数值和解码方式，不包含片名、文件路径、字幕名、服务器地址或账号。

### 下载与离线播放

在详情页选择电影版本或分集。只下载你选中的内容，不自动补集，也不删除已看剧集。查原片大小、下载影片和补下载外挂字幕只使用不计流量的 Wi-Fi。在线播放可以单独确认使用蜂窝流量。

下载中断后，已保存登录的账号会在 Wi-Fi 恢复且应用回到前台时自动续传。临时账号需要重新连接原服务器，再点「继续」。手动暂停的任务不会自动恢复。

在线播放中断时，应用在前台等待最多 12 秒。如果恢复了不计流量的 Wi-Fi，且没有手动暂停，会尝试重新打开原账号的同一版本。每次播放只自动尝试一次；转码、手动重试和离线播放不走这条路径。

「全部继续」按账号恢复已暂停的任务。某一集被删除、换了版本或返回无效视频时，其他集继续下载。断网、空间不足或账号失效时会停止当前批次。

| 操作 | 位置 |
| :--- | :--- |
| 暂停、继续或删除下载 | 我的 → 下载管理 |
| 查看已下载影片 | 资料库 → 已下载，或在下载管理中点「已下载」 |
| 行前抽检视频和随片字幕 | 我的 → 下载管理 → 已下载 → 检查离线副本 |
| 补全字幕或重新下载损坏的原片 | 已下载影片详情，临时账号需先连接原服务器 |
| 清理图片缓存与更新包 | 我的 → 存储管理 |
| 手动同步播放进度 | 媒体源根目录 → 同步观看进度 |
| 开启自动同步 | 我的 → 自动同步观看进度 |

离线连播只播放同季相邻的已下载分集。例如，已下载第 1、2、4 集时，第 2 集播完即停止。下一集的文件丢失或大小不符时，播放器会留在当前集，不跳集，也不改用在线播放。

新下载的副本会记录文件大小，并在开头、中间和结尾各抽检最多 4 KiB。抽检不能发现所有损坏，旧副本仍按原有记录检查。确认重新下载后，原文件会保留到新文件写完。打开下载详情或点「检查离线副本」时，还会检查外挂字幕能否读取、格式是否匹配、是否有有效对白。服务器字幕可以单独补下，不用重下视频。

删除下载会移除手机上的视频、配套字幕和封面，保留播放进度和完播状态，不影响服务器原片。开启自动同步后，如果在外面连不上服务器，回到 Wi-Fi 时会重试。其他设备已更新进度时，手机不会把旧断点写回服务器。如果服务器上的某集已删除或换了版本，该集保留本机进度，不影响其他集同步。

## 工程结构

[ASS 字幕可读性改造计划](ASS-READABILITY.md)记录了小米真机上的英文间距对照、备用字体修复方案和验收条件。

| 模块 | 职责 |
| :--- | :--- |
| [app](app) | Compose 界面、播放会话、片库缓存、下载调度和系统通知 |
| [core:offline](core/offline) | Kotlin/JVM 模块，判断播放来源、网络条件和续传响应，不发起网络请求 |
| [native](native) | Rust 媒体源适配与 UniFFI 绑定，复用桌面端的[来源协议](../../crates/waveflow-core/src/sources.rs) |

Android 使用独立的 Gradle 工程，不依赖桌面端构建。工具链版本见 [版本目录](gradle/libs.versions.toml)、[Gradle Wrapper](gradle/wrapper/gradle-wrapper.properties) 和 [应用配置](app/build.gradle.kts)。跨端接力目前仅有[协议和接收校验](HANDOFF.md)，尚未提供设备配对或传输功能。

<details>
<summary>片库缓存与账号隔离</summary>

登录会话使用 Android Keystore 中的密钥加密，不保存密码。临时账号不持久化首页数据和在线封面。移除已保存账号时清除对应缓存。

首页快照保存在 SQLite 中，有效期为 2 分钟。数据库开启 WAL，后台事务按账号、栏目和位置更新有变化的行。网络恢复或切换时立即刷新。请求失败时保留已有内容，登录失效时清除该账号的首页数据。

完整索引独立存储，在非蜂窝网络下分页更新，15 分钟内复用。单个来源每次最多请求 1,500 页、读取 50,000 条。断网、重复页、超限或请求失败时保留上次完整索引。在线封面的磁盘缓存上限为 64 MiB。

资料库搜索使用 AndroidX 随包 SQLite 的 FTS5。片名、原名、演员、类型和拼音在片库变化后进入倒排索引，输入关键词时只读取命中的条目。按字符位置匹配，单字、两字片名和片名中间的连续文字都能查。多个关键词需同时命中。已保存的片库复用磁盘索引，临时登录只使用内存库；断网后只搜本机影片。

</details>

<details>
<summary>局域网访问与原片读取</summary>

Android 17 访问内网需要本地网络权限。设备发现依赖局域网广播，跨路由或访客网络可能无法发现服务。支持手动输入 `IP:端口/路径`。飞牛影视兼容服务默认使用 `8005`，Emby 和 Jellyfin 默认使用 `8096`。

仅可信内网的私有 IPv4 和 IPv6 ULA 地址允许 HTTP。域名和公网地址必须使用 HTTPS，DLNA 设备描述和同源资源例外，可使用局域网 HTTP。地址不能包含内嵌凭据、查询串或片段。

在线播放原片时，应用在 `127.0.0.1` 的临时端口为 libmpv 提供本次播放的单个文件。每次打开生成独立路径，退出后关闭。播放器不接收服务器的地址或认证头。离线文件直接交给 libmpv，不启动这条通道。

原片服务器需要支持 HTTP Range 并返回有效的 206 响应。在线播放先读最多 64 KiB 识别文件，随后随机跳转通常请求 2 MiB，已知大文件回到开头时可请求 8 MiB，顺序读取每段最多 16 MiB。读取片尾索引时，给尚未读完的首段最多 32 ms 释放连接，逾时取消。短暂断流时在原网络上从未读位置最多重试两次，分别等待 80、300 毫秒。认证失败、版本变化或网络切换不重试。读取失败或尚未到片尾就收到结束信号时，保留最后确认的进度。

普通设备按平均码率、倍速和可用内存设置 12–96 MiB 的预读预算。常速目标为 6 秒片长，2 倍速为 12 秒片长。读取速度接近或低于消耗速度、2 倍速出现缓冲，或 30 秒内连续缓冲两次时，内存允许才把目标翻倍。读取样本 12 秒后过期，缓冲记录保留一分钟。低内存机型上限为 12 MiB、4 秒片长。预读不写磁盘，也不要求缓存填满才起播。

「更多 → 信息」中的首帧耗时从打开原片开始，截止到内核就绪且视频表面可读，不含选源和界面淡出时间。缓冲可播时长已折算为当前倍速。读取速度统计面板打开期间实际读入的数据量，缓存充足时可能为零，不代表网络断开。缓冲次数只统计播放期间进入等待的次数，不含主动暂停和拖动。

拖动时复用本次播放最近 6 张缩略图。没有缓存时，在线预览会等手指停稳再取帧，仅使用原非蜂窝网络。每段最多读取 512 KiB，每次拖动最多读取 6 MiB。文件版本或大小不符时只显示时间。

</details>

<details>
<summary>下载、续传与进度冲突</summary>

Android 14 及以上使用用户发起的数据传输任务，旧版使用 WorkManager 前台 Worker。后台任务仅持有随机标识，不保存认证头。锁屏不打断已经开始的传输。切网或 Wi-Fi 变为计费网络时暂停；如果在后台恢复网络，等应用回到前台后才恢复已保存账号的会话。自动续传从 `.part` 的实际长度开始，手动暂停会清除自动续传标记。

- **续传**：未完成文件保存在应用私有目录，扩展名为 `.part`。只有 206 响应的区间起点、总长度和强 ETag 均匹配时才追加数据。版本变化或服务器返回整片时，需确认后重新下载。
- **容量**：服务器未提供大小时，通过单字节区间请求读取总长度。下载前和开始写入时均检查空间，文件校验完成后才更名并登记到片库。
- **字幕**：默认尝试保存前 8 条 SRT、ASS 或 VTT 外挂字幕，每条最多 4 MiB，合计最多 8 MiB。字幕下载失败不影响视频，补下载失败时保留已有字幕。
- **进度**：仅向同一账号、同一版本的原片写回。有播放会话、时长相符且远端进度未变化时才提交，回读确认后清除待同步记录。无法确认或发生冲突时保留本机进度。服务器不支持原子写入时，其他设备仍可能在核对后同时提交。

</details>

## 本机增量调试

在 `apps/android` 目录打开 PowerShell，默认使用 `WaveFlow_API37`（`emulator-5572`）。加 `-Device emulator-5574` 可改用 `WaveFlow_Series_37`。脚本先核对设备名、Android 17、x86_64 和开机状态，只覆盖 Debug，不清空数据，也不操作实体手机或 Preview。

```powershell
.\scripts\watch-android.ps1 -Once
.\scripts\watch-android.ps1 -Once -Smoke
```

第一条只增量编译、安装和启动模拟器版 Debug。第二条按需构建设备测试包，运行 43 项片库、播放目录、画质与手势设置、缓冲策略、媒体键、顶栏、断网提示、下载入口、选轨、章节和副本抽检用例。需提前在 `/sdcard/Download/` 放好一分钟的 `WaveFlow-fixture.mp4` 和带双字幕的 `WaveFlow-Letterbox.mkv`；不切换网络、不检查更新、不使用真实账号。

默认工具目录是 `E:\Android`，可用 `-AndroidRoot` 指定其他目录。需有 `Sdk`（含 NDK 28.2.13676358）、`User`、`Avd`、`Gradle` 和 `NativeBuild\bin`，并已安装 JDK、Rust、x86_64 Android target 和 cargo-ndk。脚本使用已缓存的依赖离线构建；Gradle 用户缓存复用 `Gradle`，项目缓存、Kotlin、Rust target、构建临时目录和 APK 均写入 `WaveFlow\debug`。环境变量仅在脚本运行期间生效。

为避免 Kotlin 跨盘写入增量缓存失败，脚本把 Android 构建输入、共享的 `sources.rs` 以及 `sources/`、`fnos/` 源码目录增量同步到 `WaveFlow\debug\workspace`，不复制桌面工程。只在原仓库编辑，副本里的源码会被覆盖或清理。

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

**固定片库转场**。性能包使用独立包名 `dev.waveflow.android.benchmark`、本机调试签名和非调试模式，允许 shell 采样。不混用 Dev 的登录信息。原生桥沿用 Debug，未做发布版压缩，结果不能代替真机测试。只在构建副本里执行以下命令，先按本页「本机增量调试」配置 SDK、Gradle、Cargo 和临时目录。日常构建默认不启用该变体。

```powershell
.\gradlew.bat -PbenchmarkRun=true :app:assembleBenchmark :app:assembleBenchmarkAndroidTest
```

回到仓库的 `apps/android`，启动专用 Android 17 模拟器 `WaveFlow_Series_37`（5574），运行：

```powershell
.\scripts\measure-details.ps1 -Install
.\scripts\measure-details.ps1 -Section Series -Trace
.\scripts\measure-details.ps1 -Section Movie -Enforce
```

脚本只对 5574 生效。测试在回环地址提供固定电影、12 集剧集和内置图片，不需要 NAS。每个页面测三轮。`-Trace` 将 Perfetto 文件保存到 `E:\Android\WaveFlow\debug\tmp`，可用 `WaveFlow.Series`、`WaveFlow.Movie` 定位窗口。跟踪会增加开销，帧率验收时关闭。`-Enforce` 要求每一轮超时帧都低于 5%。`app/src/main/baseline-prof.txt` 是手写的启动、片架、详情和播放器热点规则；打包时合并依赖的规则，不代表设备已完成预编译。

在 Android 17 设备上打开 Preview，然后从安卓工程目录运行 `.\scripts\measure-frames.ps1 -Serial $Device -Seconds 20`，在采样期间手动切换栏目、进出详情或打开字幕面板。其他构建用 `-Package` 指定应用包名。脚本只读该应用的窗口帧统计，不操作屏幕、不重置系统计数。输出为 JSON，标明是否模拟器、有效帧数、超过各帧截止时间的比例和 P50/P95/P99 毫秒数。请在同一设备按相同步骤比较，不代表视频解码丢帧或点击到显示的总延迟。

</details>

<details>
<summary>全文检索与万条片库采样</summary>

在 Android 17 专用模拟器上安装同一次构建的 Debug 和 AndroidTest 包，运行：

```powershell
adb -s $Device shell am instrument -w -e class dev.waveflow.android.SearchIndexTest dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

`engines` 报告系统库和随包库的 FTS5 建表结果。`searchMetrics` 使用一万条合成片名，分别统计首次建库、相同数据复用、25 次双关键词查询和逐条字符串匹配。查询时间不含输入防抖、海报加载或 Compose 绘制；大量重复片名会提高拼音缓存命中率。

`shelf20us` 单独测已有万条索引时恢复 20 个片架条目。非完整快照只查当前键，不删除其余条目；完整快照才移除失效行。只更新观看进度且条目顺序、检索字段未变时，沿用本地条目映射。

2027-01-02，Android 17 模拟器 Debug：首次建立一万条合成片名索引 2379 ms，全量复用 63 ms，恢复 20 条 6.36 ms。双关键词命中 10 条，25 次查询 P50 / P95 为 413 / 1973 µs，逐条匹配 P50 为 16755 µs。

1 月 2 日在小米 23113RKC6C（Android 16，Debug）复测同一组数据：首建 1837 ms，复用 60 ms，恢复 20 条 0.37 ms。查询 P50 / P95 为 0.37 / 0.45 ms，逐条匹配 P50 为 16.18 ms。系统 SQLite 3.44.5 不支持 FTS5，随包 SQLite 3.50.1 支持。

</details>

<details>
<summary>首帧与 2 倍速采样</summary>

在专用 Android 17 模拟器上安装同一次构建的 Debug 和 AndroidTest 包。准备三段 H.264 彩条样片（24 fps、AAC 音频，MP4 索引前置），分别为 1080p 8 Mbps（14 秒）、4K 20 Mbps（12 秒）和 4K 60 Mbps（10 秒）。按码率命名为 `wave-perf-8.mp4`、`wave-perf-20.mp4`、`wave-perf-60.mp4`，放入设备的 `/data/local/tmp/`。

```powershell
foreach ($rate in 8,20,60) {
    adb -s $Device shell am instrument -w -e isolated true -e sampleMbps $rate -e class dev.waveflow.android.PlaybackPerformanceTest#firstPictureAndDoubleSpeed dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
}
```

`playbackMetrics` 包含打开原片到首次读到非黑彩条的毫秒数、变速后的播放进度增量、解码和输出丢帧、缓冲次数及时间、预读片长、Range 请求次数和进程 PSS。测试在本机拦截请求，返回样片的对应字节区间。加 `-e sampleMbps 60 -e sustained true` 改读一分钟的 `wave-perf-long-60.mp4`，采样 20 秒。需要从外部启动的手机加 `-e externalActivity true`，在测试启动后 15 秒内打开 Debug 应用。

2027-01-01，真机小米 23113RKC6C，Android 16，Debug，硬解方式为 `mediacodec-copy`。下表从打开样片计到 PixelCopy 读到彩条，不含选片和 NAS 请求。跳转计到内核确认新位置，不代表新画面已经上屏。

| 本地 Range 样片 | 首帧 | 向前跳 1 秒 | 2× 采样时长 | 播放推进 | 缓冲 / 解码丢帧 / 输出丢帧 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| 1080p H.264 8 Mbps | 1181 ms | 80 ms | 3.00 s | 5.58 s | 0 / 0 / 0 |
| 4K H.264 20 Mbps | 806 ms | 86 ms | 3.00 s | 5.46 s | 0 / 0 / 0 |
| 4K H.264 60 Mbps | 784 ms | 97 ms | 3.00 s | 5.42 s | 0 / 0 / 0 |
| 4K HEVC Main 10，PQ，约 21 Mbps | 944 ms | 119 ms | 3.00 s | 6.00 s | 0 / 0 / 0 |
| 4K H.264 60 Mbps，471 MB | 1425 ms | 338 ms | 20.00 s | 39.52 s | 0 / 0 / 0 |

- 另测 10 次 4K 60 Mbps 短片，按最近秩统计：首帧 P50 / P95 为 806 / 880 ms，跳转为 82 / 105 ms。短片可完整预读，不能代表长片；长片有一次跳转超过 300 ms。
- 给一分钟样片追加 `-e endurance true` 可循环采样 600 秒。本轮调整 Range 分段前，真机 2× 循环推进 1195.8 秒，内核计数为 0 次缓冲、0 解码丢帧、0 输出丢帧。进程 PSS 每分钟采样，最高约 573 MiB，最后约 364 MiB。分段调整后，20 秒采样的请求数从 54 降到 38；首帧从 1339 ms 变为 1425 ms，两次单样本不足以判断首帧趋势。
- `-e sampleMbps 20 -e pq true` 改读 `wave-perf-pq.mp4`。这次使用带 BT.2020 和 SMPTE 2084 标记的 4K 测试图，内核回报 PQ，不是对屏幕亮度、HDR 显示或杜比视界输出的认证。

2026-12-31 在 `emulator-5574`（x86_64、Android 17 模拟器、软件解码）上使用 4K 24 fps H.264 彩条与 AAC 样片的结果：20 Mbps（12 秒、30,180,896 字节）首帧 2181 ms，2× 三秒推进 5.58 秒，输出丢帧 79、解码丢帧 0、预读 4.20 秒、5 次 Range；60 Mbps（10 秒、78,525,486 字节）首帧 2237 ms，2× 三秒推进 5.46 秒，输出丢帧 72、解码丢帧 0、预读 2.35 秒、11 次 Range。2× 三秒的理论进度为 6.0 秒；模拟器软件解码未完全跟上 4K 48 fps，该结果不能替代真机硬件解码或真实 NAS 网络测试。样片仅放在测试机 `/data/local/tmp/`，不随应用分发。

**真机离屏解码对照**。使用独立的 HEVC Main 10 彩条文件 `/data/local/tmp/wave-perf-hevc-sdr.mp4`（3840 × 1920、24 fps、约 21 Mbps、14 秒）。仅在授权设备上运行。先查硬解声明，再按解码方式分别启动 libmpv，不更改应用偏好。

```powershell
$runner = 'dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner'
adb -s $Device shell am instrument -w -r -e externalActivity true -e class 'dev.waveflow.android.PlaybackPerformanceTest#hevcCapabilities' $runner
foreach ($decoder in 'auto','direct','copy','cpu') {
    adb -s $Device shell am instrument -w -r -e offscreen true -e decoder $decoder -e class 'dev.waveflow.android.OffscreenDecodeTest#hevcDoubleSpeed' $runner
}
```

1 月 2 日，小米 23113RKC6C（Android 16，Debug）每种模式测三次。关闭音频，输出到 1920 × 960 的离屏缓冲区。收到至少两帧且时钟开始推进后，每轮按 2× 采样 4 秒；表内不含起播前的丢帧。

| 选择 | 实际解码器 | 三轮输出丢帧 | 三轮解码丢帧 |
| --- | --- | --- | --- |
| 自动 | `mediacodec-copy` | 0 / 0 / 0 | 0 / 0 / 0 |
| 直接硬解 | `mediacodec` | 5 / 12 / 0 | 0 / 0 / 0 |
| 复制硬解 | `mediacodec-copy` | 10 / 0 / 0 | 0 / 0 / 0 |
| 软件解码 | CPU | 0 / 0 / 0 | 0 / 0 / 0 |

12 轮中 3 轮未通过零丢帧检查。自动和复制硬解实际走的是同一条路径，短测差异不足以给解码器排名。`startupMs` 不代表屏幕首帧。要验证屏幕输出和音画偏差，在前台样片测试中使用 `-e sampleMbps 20 -e hevc true -e decoder direct`（或 `copy`、`cpu`、`auto`）。真实飞牛测试另见下文。

</details>

<details>
<summary>播放中旋转</summary>

在 Android 17 专用模拟器安装 Debug 和 AndroidTest 包，保持系统动画开启。此项检查需要一分钟的 16:9 横向彩条视频（FFmpeg 的 `testsrc2=size=640x360:rate=30`，H.264），放在 `/sdcard/Download/WaveFlow-fixture.mp4`。普通影片的颜色不符合采样条件，不能用于这项检查。

```powershell
adb -s $Device shell am instrument -w -e playerLayout true -e movingRotation true -e class dev.waveflow.android.PlayerLayoutTest#rotateAndReturn dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

用例先在暂停状态下切换方向和字幕面板，再恢复播放并连续旋转四次。每次从点击前开始检查缓冲区尺寸、画面缩放比例和中间帧的彩条位置。采样读取的是视频表面，系统转场合成效果需另看录屏。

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

使用没有保存服务器的专用模拟器，关闭自动同步进度和在线字幕搜索。脚本在打开应用页面和切换网络前检查这些条件，不满足时停止，不会删除账号。以下示例使用 `WaveFlow_Series_37`。不要在已登录真实账号的模拟器上执行。

```powershell
.\scripts\watch-android.ps1 -Device emulator-5574 -Once -Smoke
.\scripts\check-journey.ps1 -Device emulator-5574 -OfflineOnly
```

只验证下载和离线播放时加 `-OfflineOnly`。这一组不检查应用更新，仍会切换模拟器网络、锁屏、强停应用，并在结束时恢复网络。如果只需复查飞牛选集、切网重试和断网冷启动，改用 `-SeasonOnly`。这两个参数不能同时使用。

2027-01-02，Android 17（API 37）专用模拟器完成一次完整的 `-OfflineOnly` 回归。飞牛接口由本机测试服务提供，实际切换了 Wi-Fi 计费状态和飞行模式。第 1 集跳转后立即退出，强停并断网冷启动后能从新断点续播；第 2 集能开关补下的字幕，播完因缺第 3 集停止。重新连接时未覆盖另一设备更新的进度。另用双音轨 MKV 检查拖动预览、取消拖动和重开选轨。测试后恢复了网络，之前暂停的任务及其残片仍保留。

- 中断阶段在下载写入部分数据后直接强停。临时登录账号的第二个进程重新连接相同来源，校验 Range、If-Range、实际偏移与完整内容；已保存登录的账号在第二个进程里自动续传，不需要重新登录或进入服务器页面。额外验证更名前强停只能恢复有写盘完成标记的临时文件，以及已保存账号在计费 Wi-Fi 恢复为不计流量 Wi-Fi 时自动续传、手动暂停后保持暂停。加 `-RecoveryOnly` 可单独执行前两项强停检查。
- 计费检查要求模拟器的 `AndroidWifi` 使用默认计费策略。下载中临时标为计费，检查任务暂停、重试和查容量不请求原片。恢复默认设置后，临时账号需手动继续，已保存账号在前台自动续传，在后台则等到再次打开应用。另验手动暂停后切网不会触发请求，两个已保存账号可以一起继续且不切换当前资料库。加 `-MeteredOnly` 可单独执行。
- 副本修复检查让首集返回 404，确认后两集仍可下载。篡改已下载文件的首字节，检查修复失败不覆盖原文件，重试只请求原版本，丢失的字幕可以单独补全。
- 进度检查先让回环服务在蜂窝网络下拒绝访问，验证切回 Wi-Fi 后自动同步一次。再开启飞行模式，分别修改本机和远端进度，验证重连和重新下载同一版本后，手机保留本机断点，服务器没有收到覆盖进度的播放事件。
- 连播检查在播放期间截断下一集的本地测试文件，确认手动切集不会退出当前播放器，播完也不会跳到更后的分集。
- 在线阶段先验证 Emby、Jellyfin、WebDAV、DLNA、HTTP 直链的目录和文件下载，在无已保存账号的隔离环境检查字幕偏好和进度自动写回，再检查飞牛海报和目录筛选、锁屏持续写入、通知、切到蜂窝后重试不发原片请求、恢复 Wi-Fi 后手动继续、版本变更、超大原片、下载中暂停后断开连接、重新登录及文件一致性。再选取同季第 1、2、4 集，指定第 2 集的另一版本，验证单独补字幕不增加视频请求、字幕失败保留旧文件、缺集停止、远端冲突拦截和完播写回。
- 强停后开启飞行模式。新进程不启动接口桩，检查是否自动显示本机片库。从首页续播第 1 集，核对系统媒体控件首次收到的播放位置与断点一致。切换到第 2 集，核对补下的 WebVTT 已选中、关闭后能恢复，播完后确认没有跳到第 4 集。最后用管理页按季删除本次测试副本，核对播放断点和其他片库条目没有被删除。
- 如果模拟器有 `/sdcard/Download/WaveFlow-Tracks.mkv`，还会在飞行模式下重建播放器，检查音轨和字幕的独立记忆。该一分钟样片包含英语、日语两条音轨和标题为 English、Chinese 的两条内嵌文字字幕。测试使用应用内临时副本，不修改原样片。
- 片库用例覆盖海报往返、组合筛选、最近搜索和首页栏目。在线预览用例核对独立取帧、请求上限和取消拖动后的断点。若有 `/sdcard/Download/WaveFlow-Letterbox.mkv`，还会验证跳片头、主副字幕、智能裁切、双指缩放和画中画。该样片需有对称上下黑边、English 和 Chinese 字幕，以及 0 秒 Opening、12 秒 Feature 章节。样片达到 8 章时，还会核对按时间搜索和暂停跳转。

</details>

<details>
<summary>真实飞牛在线播放：首帧、缓冲与切集</summary>

仅在已获授权的设备上运行。安装同一版 Debug 和 AndroidTest，连接不计流量的 Wi-Fi，Debug 中只保留一个已登录的局域网飞牛来源，关闭自动同步，确认没有排队中的下载。脚本不读取 Windows 账号，不接收密码，不切网或清除应用数据。它从已有片库查找《暗黑》第三季，使用独立的临时播放记录，不写入 NAS 观看进度。

```powershell
.\scripts\measure-original.ps1 -Serial $Device
.\scripts\measure-original.ps1 -Serial $Device -Mode transport
.\scripts\measure-original.ps1 -Serial $Device -Mode buffered
.\scripts\measure-original.ps1 -Serial $Device -Mode short
.\scripts\measure-original.ps1 -Serial $Device -Mode switch
.\scripts\measure-original.ps1 -Serial $Device -Mode long
```

默认只检查前提。`-Decoder` 可传 `saved`（默认，沿用设置）、`auto`、`direct`、`copy`、`cpu`。只改变测试播放实例，不改用户偏好。视频测试同时输出请求和实际解码方式；指定直接硬解、复制硬解或软解时，回退到其他路径也判失败。示例：`.\scripts\measure-original.ps1 -Serial $Device -Mode short -Decoder copy`。

各模式独立执行：

- `transport` 不启动播放器。先读 64 KiB，再连续读两段 8 MiB，最后用两条连接同时读另外两段 8 MiB。每段校验响应区间和原片版本，数据不落盘。串行结果按「大小 KiB:取得连接 / 等响应头 / 读完响应体」列出，耗时单位为 ms；并行结果是两段全部读完的总耗时。
- `buffered` 显示首帧后暂停，调到 2×，等预读够播 5 秒再播放 5 秒。最多等 15 秒，预读不足也记录结果，但不算通过。
- `short` 分别播放第三集 5 秒（1×、1.5×、2×），`long` 以 2× 运行 600 秒。`switch` 同季连续打开 11 次，按最近秩检查从查询版本到首帧的 `totalMs`，要求 P50 ≤ 1 秒、P95 ≤ 2 秒。下表早期记录只计 `pictureMs`，不含版本和地址查询。

播放时每秒读取一次音画偏差，结束时再读一次。缺少有效样本、绝对偏差超过 100 ms、实际推进比预期少超过 0.5 秒、发生缓冲、跳转超过 300 ms 或未能验证跳转，均判失败。

- `versionsMs`、`issueMs` 分别是版本查询和获取播放地址的耗时。`rangeMs`、`readMs`、`openedMs`、`pictureMs` 从打开原片开始计时，不能累加。`totalMs` 还包括获取版本和地址。
- `ranges` 记录前 12 次响应的相对时间、字节区间（KiB）和等待响应头的时间（ms）。`timeline` 每秒记录累计读入量（KiB）、当前倍速下剩余可播秒数、累计缓冲时间（ms）和视频码率（Mbps），最多 5 次。
- `progress` 是采样期间播放时钟推进的秒数，`audio` 是采样结束时的音频时间戳，不是增量。`drift`、`peakDrift` 是结束时的音画偏差与采样绝对峰值（秒），`drops` 分别是解码和输出丢帧数。零缓冲不代表音画同步。
- `seekMs=null` 代表当时预读不足，`-1` 代表未确认跳转。`seekRequests` 和 `seekKiB` 是跳转期间新增的响应数和读入量，可能包含顺序预读。没有新增请求不代表没有网络传输。

2027-01-01，Android 17 模拟器通过已登录会话直读 3840 × 1920 HEVC SDR 原片，使用 CPU 解码。以下是同季连续切换 10 次、共 11 次打开的三轮记录，不代表真机硬解性能。

| 版本 | 首帧 P50 / P95 | 发生缓冲 | 首帧后进程 PSS |
| --- | --- | --- | --- |
| 调整前 | 3290 / 4427 ms | 11 / 11 | 381–454 MiB |
| 64 KiB 首段、提前指定字幕语言 | 2294 / 2466 ms | 2 / 11 | 397–450 MiB |
| 加入首段收尾等待 | 2724 / 3587 ms | 4 / 11 | 412–451 MiB |

第二轮有 7 次跳转在 1060–2055 ms 确认，1 次未确认，3 次预读不足。最后一轮有 7 次跳转在 969–2220 ms 确认，4 次预读不足；2× 下每次采样 5 秒，仅推进 3–7 秒。三轮都未通过。

1 月 1 日重新构建后再切换 10 次，首帧 P50 / P95 为 3181 / 3651 ms；计入版本和地址查询后为 3236 / 3707 ms。11 次打开中 1 次发生缓冲，8 次跳转耗时 1113–1990 ms，另 3 次预读不足，均未通过。首帧后 PSS 在 400–452 MiB 之间波动，没有持续上升。缓冲次数减少，但首帧未变快。这组短测不代替 10 分钟连续播放。

另外对第三集做 1×、1.5×、2× 短测。加入收尾等待前，片尾索引响应分别耗时 519、514、506 ms；加入后为 20、37、13 ms。后一次 2× 没有缓冲，但 5 秒只推进 6 秒，输出丢帧 122。索引响应加快不等于播放达标，切集测试也未显示稳定收益。

再测第三集时，首次 64 KiB 请求取得连接用了 37 ms，等响应头用了 446 ms，读完用了 14 ms。同一连接随后两段 8 MiB 的响应体分别读了 2293、6944 ms。两轮串行读取 16 MiB 分别约 4.26、9.28 秒，双路并行约 5.37、5.65 秒。区间和时间不同，不能据此认定并发一定更快。

`buffered` 实测从版本查询到首帧 3259 ms。按 2× 预读够播 5.04 秒后恢复播放，5 秒内没有缓冲，播放时钟只推进 6.38 秒，音画偏差最高 4.06 秒，解码丢帧 0、输出丢帧 126。向前跳 1 秒用时 1586 ms，期间没有新请求，但仍从现有响应中读入 4934 KiB。预读充足时仍能复现，不能仅归因于网络。

1 月 2 日，Android 17 模拟器通过局域网读取同一季原片，复用每次打开时最初的 64 KiB。11 次打开的总首帧 P50 / P95 为 3120 / 3784 ms，3 次发生缓冲。8 次跳转返回 26–1811 ms，另 3 次预读不足，未达标。不能仅凭 26 ms 那一次认定命中了缓存。

第三集指定 CPU 解码，实际为 CPU。首帧 4634 ms，按 2× 预读够播 5.10 秒再播放 5 秒，缓冲 0 次，实际只推进 4.33 秒，音画偏差峰值 6.44 秒，解码丢帧 0、输出丢帧 77。向前跳 1 秒用时 1338 ms，新增 1 次请求、读入 4408 KiB。这组数据不能代替真机硬解长测。

用 `MobileInteractionTest` 的 `liveMovieDetail` 和 `liveSeriesDetail` 测首页进入详情的窗口帧时长。转场只配对选中的海报，剧集先绘制封面和标题，分集断点在后台整理。Android 17 模拟器 Debug 单轮采样，电影有 9 / 33 帧、剧集有 11 / 19 帧超过截止时间，均未达到 5% 目标。样本包含首次布局，不能换算成视频解码帧率。

`slowMs` 只记录前 18 个超时帧，格式为「帧序号:总耗时=未知延迟/输入/动画/布局测量/绘制/同步/提交命令/GPU」，单位为毫秒。各阶段可能重叠。

另用 `SeriesFrameTest` 测真实时钟下的详情转场。按测试方法名分别传入 `-e liveSeriesFrames true` 或 `-e liveMovieFrames true`，在前台打开已登录的 Debug 首页。每种详情连续打开同一张海报三次，独立线程收集点击后 950 ms 内开始绘制的帧，另列前 300 ms 的超时帧数。只统计有截止时间的帧，漏回调或没有样本时采集失败。`OK` 只表示采集完成，需另看 `missed` 是否低于 5%。这里不使用 Compose 测试时钟，不能和 `MobileInteractionTest` 直接比较。

Android 17 模拟器 Debug、1280 × 2856，三轮均未丢采样回调。剧集超时帧为 14/15、17/19、18/19，电影为 13/16、21/27、22/24。首次打开剧集最慢帧 403 ms，其中绘制 136 ms；电影最慢帧 227 ms，其中动画阶段 162 ms。两者都未达标。

2027-01-02，在 5574 上用固定片库和独立性能包复测。前一轮剧集三次打开共 29/51 帧超时，电影 40/70。最后一轮剧集 38/46、电影 50/61，均未丢采样，也都没达到低于 5% 的目标。单独抓取的 Perfetto 记录显示，主线程在等渲染线程提交帧，剧集还存在重复测量。保留点击位置缩放和滑入效果，减少了详情区块分批挂载次数。

</details>

<details>
<summary>真实飞牛下载与离线播放</summary>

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

[Android 工作流](../../.github/workflows/android.yml) 检查 Gradle Wrapper，执行 Kotlin 和 Rust 单测、Lint，编译 Debug 和独立性能包的设备测试代码，检查 Baseline Profile 合并。Android 工程和共享来源协议、飞牛客户端的变动都会触发检查。设备测试在本机执行，CI 不启动模拟器。发版时另行构建 Debug、设备测试包和 Preview，检查双架构原生库及 16 KB ZIP 对齐。

Debug 保留调试信息。Preview 和正式版启用 R8、资源裁剪和 Rust release 构建。用于还原崩溃堆栈的 `android-mapping-版本码` 仅保存在 Actions 构件中。

PR、main 分支推送和手动运行只做验证，不生成或签名 APK。正式发版前同步桌面端 `tauri.conf.json` 版本、`CHANGELOG.md` 对应章节和 Android 三语 `preview-notes.json`。推送新的 `v主.次.补丁` 标签后，[统一发布工作流](../../.github/workflows/windows.yml) 调用 Android 工作流，双端通过后才创建同一个正式 Release，包含两个安装包、桌面签名、两份更新清单和 SHA256SUMS。每段为 0 到 999，不能有多余前导零；安卓正式版 versionCode = 1000000 + 主 × 1000000 + 次 × 1000 + 补丁。

签名沿用 Actions Secret `ANDROID_PREVIEW_SIGNING`。Windows 上的签名文件和受 DPAPI 保护的密码保存在仓库外的 `%LOCALAPPDATA%\WaveFlow\android-preview`，不要重新初始化或改用调试签名。

## 参考资料

- [Android 构建工具兼容表](https://developer.android.com/build/releases/agp-9-4-0-release-notes)、[Compose BOM](https://developer.android.com/develop/ui/compose/bom)
- [后台大文件传输](https://developer.android.com/develop/background-work/background-tasks/uidt)、[网络状态](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)、[局域网权限](https://developer.android.com/privacy-and-security/local-network-permission)
- [UniFFI](https://mozilla.github.io/uniffi-rs/latest/)、[mpv-android 原生构建说明](https://github.com/mpv-android/mpv-android/blob/master/buildscripts/README.md)、[16 KB 兼容](https://developer.android.com/guide/practices/page-sizes)、[模拟器加速](https://developer.android.com/studio/run/emulator-acceleration)
