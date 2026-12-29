<div align="center">

<img src=".github/readme/waveflow.png" alt="" width="80" height="80" />

# WaveFlow

在 Windows 和 Android 上浏览自己的电影和剧集，直接播放电脑、手机或 NAS 里的原片。

[![最新正式版](https://img.shields.io/github/v/release/928422955/WaveFlow?label=Release&color=fa914d&style=flat-square)](https://github.com/928422955/WaveFlow/releases/latest)
[![Windows 构建与升级测试](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)
[![Android 构建与签名](https://github.com/928422955/WaveFlow/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/android.yml)

**[下载 Windows x64 安装包](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_x64-setup.exe)** &nbsp; · &nbsp; **[下载 Android APK](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_android.apk)**

[安卓使用指南](#android) &nbsp; · &nbsp; [桌面端功能](#windows) &nbsp; · &nbsp; [更新日志](CHANGELOG.md) &nbsp; · &nbsp; [反馈问题](https://github.com/928422955/WaveFlow/issues)

<a href=".github/readme/home.png"><img src=".github/readme/home.png" width="100%" alt="WaveFlow Windows 首页：继续观看、收藏和未观看的影片" /></a>

</div>

## 支持平台

| 平台 | 系统与安装 | 适合的使用场景 |
| :--- | :--- | :--- |
| [Android](#android) | Android 10 及以上 · [APK](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_android.apk) | 在家连接 NAS，出门前下载几集，在路上离线观看 |
| [Windows](#windows) | Windows x64 · [EXE](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_x64-setup.exe) | 整理多个来源的电影和剧集，在大屏上播放原片 |

两个安装包来自[同一个正式版](https://github.com/928422955/WaveFlow/releases/latest)，均支持简体中文、繁體中文和 English。WaveFlow 不提供影片资源，需要添加自己的文件或媒体服务器。

## Android

手机上可以直接播放飞牛影视、Emby 和 Jellyfin 里的原片，也可以打开本机视频、WebDAV 目录和 HTTP(S) 视频直链。连接多个媒体服务器后，首页会汇总各个片库的电影、剧集和续播记录。

### 连接片库

1. 手机和 NAS 连上同一个 Wi-Fi。点首页右上角 **＋**，选择媒体服务，再点 **查找局域网设备**。Android 17 首次访问内网时，请允许本地网络权限。
2. 选中设备并登录。找不到设备时，可直接填内网 IP 或 `IP:端口`，应用会补全协议。飞牛需先开启影视兼容服务，默认端口为 `8005`；Emby 和 Jellyfin 默认为 `8096`。公网连接请使用 HTTPS。
3. 回到首页，点海报查看详情，或从续播卡片继续播放。在底栏上滑可搜索影片，资料库支持按年份、类型和来源组合筛选。

### 出门前下载几集

打开剧集详情，点下载图标，选 **接下来 3 集**，也可以只勾选想看的几集。电影有多个版本时，可先选原片再下载。支持锁屏下载，进度和暂停操作在 **我的 → 下载管理**。

- **在路上**　直接从首页或资料库播放已下载的影片，不需要连接 NAS。下一集没下载时会停下，不会自动改用流量在线播放。
- **看字幕**　下载时可一并保存外挂文字字幕。漏了字幕，重新连上原来的服务器，在详情页点 **补下载字幕**，不用重下整部影片。
- **回到家**　在媒体源根目录点 **同步观看进度**，或在 **我的** 开启 **自动同步观看进度**。同步成功后，电脑连接同一账号、打开同一版本的影片就可以接着看。

只下载你选中的内容，不自动补集或删除已看剧集。删除手机上的下载副本不会删除 NAS 原片。

### 播放与字幕

<a href=".github/readme/android-gestures.svg"><img src=".github/readme/android-gestures.svg" width="100%" alt="安卓播放手势：左侧上下滑调亮度，右侧调音量，横滑定位。双击左、中、右分别后退 10 秒、暂停或播放、前进 10 秒。长按临时两倍速，双指缩放，长按 CC 开关字幕。" /></a>

- **画面**　横滑时可预览附近画面，松手才跳转。双指放大后双击复位，也可以开启智能裁黑边。设备支持画中画时，播放中回到桌面即可小窗观看。
- **双字幕**　点 **CC** 切换音轨或字幕。有两条以上字幕时，可同时显示主、副字幕，分别调整字号和位置。长按 **CC** 可隐藏字幕，再次长按恢复。
- **搜索字幕**　点 **CC → 搜索字幕**，按片名查找并按语言筛选。点结果直接使用。也可在 **我的 → 字幕偏好** 开启自动查找，默认关闭。

<details>
<summary><strong>开发版新增功能（不含在 v0.3.0 中）</strong></summary>

- 用拼音、首字母、原名或演员查找影片，双指缩放海报墙。同一部电影可以切换来源和版本。
- 播放中选集、跳章节、调音频延迟，或设置播完本集后停止。
- 先预览字幕对白再使用，或导入手机里的 SRT、ASS、VTT 文件。选一句对白校准时间，越往后偏差越大时，再选第二句校准。

详见 [Android 端说明](apps/android/README.md) 和 [Android 构建记录](https://github.com/928422955/WaveFlow/actions/workflows/android.yml)。

</details>

## Windows

| 媒体源 | 支持范围 | 播放进度 |
| :--- | :--- | :--- |
| Emby、Jellyfin、飞牛影视 | 服务器片库、电影与剧集详情、原画播放 | 与服务器双向同步 |
| 本地目录、Windows 共享文件夹 | 增量索引、同名 NFO、TMDB 刮削 | 保存在本机 |
| WebDAV | 匿名或 Basic 认证、目录索引、TMDB 刮削 | 保存在本机 |
| HTTP / HTTPS | 单个视频文件直链 | 无服务器同步 |

<table>
<tr>
<td width="44%" valign="middle">

### 媒体库

按类型、评分或观看状态浏览电影和剧集。支持跨媒体源搜索和观看历史。

“全部来源”按 IMDb、TMDB 编号合并电影和剧集。电影可在详情页切换片源与版本，剧集可在选季时切换来源。收藏按作品显示，播放进度按文件和版本保存。

首页栏目可以排序或隐藏。电影系列默认按上映年份排列，也可以自定义播放顺序。详情页推荐同系列、同类型的影片。媒体服务器支持人物查询时，还能查看导演和演员的其他作品。

本地目录和 WebDAV 可按文件名识别影片、归并剧集，支持手动纠错和在线刮削。海报和背景图可换成本机图片，刷新片库时保留设置。

</td>
<td width="56%">
<a href=".github/readme/movies.png"><img src=".github/readme/movies.png" width="100%" alt="电影海报墙" /></a>
</td>
</tr>
<tr>
<td valign="middle">

### 剧集与续播

按季选集，查看分集简介和剩余时长。正片支持跨季连播，特别篇和番外单独列出，切换片源时按标题定位。播放目录中的“预读下一集”默认关闭，开启后只在连播倒计时期间预读开头 1 MiB。

来源菜单可开启“自动检查新集”，每 6 小时检查当前媒体服务器上浏览过的季。本地和 WebDAV 智能片库可开启“自动更新片库”。这两项默认关闭，播放时暂停。清除新集提醒不影响观看进度。

在其他设备上看过的影片，回到窗口或刷新片库时会更新观看进度。服务器未提供续播列表时，按已有记录逐条查询。暂停、跳转或退出播放时同步进度。断线重连期间也可以拖动时间轴，恢复后从新位置继续播放。

</td>
<td>
<a href=".github/readme/series.png"><img src=".github/readme/series.png" width="100%" alt="剧集详情与分季选集" /></a>
</td>
</tr>
</table>

### 播放器

- **解码**　支持 D3D11VA 硬件解码和软件解码。直接播放原始文件，无需服务器转码。
- **画面**　宽高比、色彩调节、HDR 跟随显示器、HDR 转 SDR。
- **音频**　多音轨切换、首选语言、输出设备选择、音画同步调整。换季或切换剪辑版本时按音轨标签匹配配音，优先使用该版本单独选过的音轨。
- **播放控制**　时间轴缩略图、章节跳转、逐帧定位、0.5–2 倍速、播放队列。可根据服务器或 IntroDB 标记跳过片头、前情和片尾。
- **桌面集成**　全屏、置顶小窗、键盘快捷键和 Windows 系统媒体控制。
- **播放信息**　解码器、帧率、码率、丢帧数、网络读取速度和缓冲状态。

### 字幕

- 支持内嵌字幕、外挂字幕和双轨字幕，可调整字号、位置与延迟。文字字幕提供默认、暖黄、衬线和高对比四种样式。
- 同一影片的不同剪辑分别记住字幕选择。内嵌字幕顺序变化后，按语言、标题和格式恢复。
- 按片名、季和集搜索媒体服务器、OpenSubtitles 和迅雷的字幕，按首选语言筛选。
- 开启自动匹配后，若缺少首选语言的字幕，播放器会从迅雷查找与原片时长相近的版本。

<details>
<summary><strong>文件格式与编解码器</strong></summary>

| 类别 | 格式 |
| :--- | :--- |
| 视频文件 | MKV、MP4、MOV、AVI、WebM、M4V、TS、M2TS、MTS、FLV、WMV、MPG、MPEG |
| 视频编码（已测试） | H.264、HEVC Main 10（4K）、AV1、VP9、MPEG-2 |
| 音频编码（已测试） | FLAC、Opus、AC-3、E-AC-3 |
| 外挂字幕 | SRT、ASS、SSA、VTT、SUP、IDX |

硬件解码取决于显卡、驱动和视频编码。按 <kbd>Shift</kbd> + <kbd>I</kbd> 可查看实际解码方式。

</details>

## 路线图

### 播放与媒体库

- [ ] Windows 独立画中画窗口
- [ ] 服务端实时转码与码率切换
- [ ] 接入更多媒体服务器的原生字幕搜索接口
- [ ] 根据文件指纹、帧率和发布组匹配字幕版本
- [ ] 跨语言片名识别与 Bangumi 元数据

### 平台与兼容性

- [ ] Android：优化首次切换栏目与打开字幕面板的流畅度，验证不同手机的硬解、HDR 和锁屏下载
- [ ] Windows：多屏缩放、HDR 显示器及多声道输出验证
- [ ] macOS：原生播放窗口、VideoToolbox 硬件解码与应用打包
- [ ] Linux：X11 与 Wayland 支持、VA-API 与 NVDEC 硬件解码

## 安装与使用

<details>
<summary><strong>Windows 安装与媒体源配置</strong></summary>

从 [Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载并运行 `x64-setup.exe` 安装包，内含 libmpv。点击片库左下角的 **＋** 添加媒体源，或直接拖入视频文件。

- **媒体服务器**：使用服务地址和服务器账号登录。可切换片库中已有的文件版本，暂不支持实时转码切换码率。
- **Windows 共享**：先在文件资源管理器中连接 SMB 共享，再以本地目录方式添加。
- **本地目录与 WebDAV**：在来源菜单开启智能片库。仅本地目录读取 NFO。在线刮削需配置 TMDB API Read Access Token。
- **HTTP(S)**：仅支持不含内嵌凭据和查询参数的视频文件地址。

</details>

<details>
<summary><strong>Windows 字幕设置与来源</strong></summary>

按 <kbd>S</kbd> 打开音轨与字幕面板。自动匹配默认关闭，可在 **样式与同步** 中开启。字幕库、FIX 字幕侠和人人影视等标记表示文件发布来源，相关文件由迅雷分发。

</details>

<details>
<summary><strong>Windows 常用快捷键</strong></summary>

| 操作 | 快捷键 |
| :--- | :--- |
| 播放 / 暂停 | `Space` |
| 后退 / 前进 10 秒 | `←` / `→` |
| 调整音量 / 静音 | `↑` `↓` / `M` |
| 上一章 / 下一章 | `Page Up` / `Page Down` |
| 减速 / 加速 | `[` / `]` |
| 音轨与字幕 / 显示或隐藏字幕 | `S` / `V` |
| 画面设置 / 播放信息 | `Q` / `I` |
| 置顶小窗 / 全屏 | `P` / `F` |
| 取消拖动、收起面板或退出当前模式 | `Esc` |

</details>

<details>
<summary><strong>Windows 播放信息与卡顿排查</strong></summary>

按 <kbd>Shift</kbd> + <kbd>I</kbd> 查看播放信息。**拉取速度**是每秒读入的数据量，**缓冲速度**是每秒读入的影片时长。缓存已满时，拉取速度降到零是正常的。如果预读充足但画面仍不流畅，可继续查看硬解状态和丢帧数。

</details>

<details>
<summary><strong>版本更新</strong></summary>

**Android**　在「我的」里点「检查更新」，下载完成后确认安装。也可以从同一版 Releases 下载 APK。

**Windows**　点击片库右上角的 WaveFlow 图标即可手动检查、查看更新日志或关闭自动更新。

安装版连接或恢复媒体源后，每 6 小时检查一次。新版会在后台下载并验证签名。右上角出现 **有更新** 后，点击才会重启安装。播放时不会弹窗或自动重启。

</details>

<details>
<summary><strong>网络请求与隐私</strong></summary>

- 播放进度仅同步到影片所属的媒体服务器。Windows 使用系统凭据库。Android 选择保持登录后，使用 Android Keystore 中的密钥加密服务器会话，不保存密码。
- 在线字幕搜索会向字幕服务发送片名或影视编号、季集号。只使用内嵌或本地字幕时，无需在线搜索。
- Windows 开启 TMDB 刮削会查询影片信息。启用 IntroDB 社区标记后，在服务器缺少标记时会查询对应影片的片段信息。检查更新时会访问 GitHub Releases。

</details>

## 开发与发布

Android 使用 Kotlin、Jetpack Compose 和 libmpv，通过 UniFFI 调用 Rust。参见 [Android 工程](apps/android) 和 [构建与签名工作流](.github/workflows/android.yml)。

<details>
<summary><strong>Windows 开发环境与本地构建</strong></summary>

桌面端使用 Tauri 2、Vue 和 Rust，播放核心位于 [waveflow-core](crates/waveflow-core)。前端任务由 Turborepo 管理。

需要 Visual Studio C++ 构建工具、Windows SDK、WebView2、Rust MSVC、Node.js 24 和 pnpm 10.12.4。

```powershell
git clone https://github.com/928422955/WaveFlow.git
cd WaveFlow
pnpm install --frozen-lockfile
pnpm setup:mpv
pnpm dev
```

`setup:mpv` 通过系统的 `curl.exe` 和支持 7z 的 `tar.exe` 下载并校验固定版本的 libmpv，输出到 `.local`。

</details>

<details>
<summary><strong>测试、签名与发布</strong></summary>

| 命令 | 用途 |
| :--- | :--- |
| `pnpm check` / `pnpm test` | 类型检查、前端与 Rust 单元测试 |
| `pnpm e2e` | 桌面端回归测试。需要 FFmpeg 和空闲的 1420 端口 |
| `pnpm test:desktop` | 隔离运行进度、离线、跨季连播、字幕、万条片库专项和桌面全量回归。需要 FFmpeg 和空闲的 1431 端口 |
| `pnpm test:update` | 使用临时密钥构建两版独立安装包，验证错误签名、缓存损坏、静默下载、重启及配置保留 |
| `pnpm package:windows` | 使用与内置公钥匹配的 `TAURI_SIGNING_PRIVATE_KEY` 生成安装包、签名、SHA-256 和更新清单 |

[Windows 工作流](.github/workflows/windows.yml) 在推送到 main 时执行完整升级测试。发版前同步 Tauri 和 Rust 版本，补充 [更新日志](CHANGELOG.md)，再推送对应的 `vX.Y.Z` 标签。标签构建会同时生成 Windows 安装包和 Android APK。两个平台的安装包、更新清单、Windows 签名和校验文件一起发布到同一个 Release。

更新包签名用于客户端验签，不等同于 Windows Authenticode 签名。请勿提交私钥。

</details>

[报告问题](https://github.com/928422955/WaveFlow/issues) 时请附上应用版本、系统版本、媒体源类型和复现步骤，并隐去账号、服务器地址和私人文件路径。
