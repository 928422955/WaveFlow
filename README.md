<div align="center">

<img src=".github/readme/waveflow.png" alt="WaveFlow" width="96" />

# WaveFlow

**面向自托管媒体库的跨平台播放器。**

把飞牛影视、Emby、Jellyfin、WebDAV 和本地媒体汇聚到一个界面，在 Windows 和 Android 上直接播放原片，统一处理字幕、续播与离线观看。

<br>

[![最新版本](https://img.shields.io/github/v/release/928422955/WaveFlow?style=for-the-badge&label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=fa914d)](https://github.com/928422955/WaveFlow/releases/latest)
[![总下载量](https://img.shields.io/github/downloads/928422955/WaveFlow/total?style=for-the-badge&label=%E4%B8%8B%E8%BD%BD&color=3a3a3a)](https://github.com/928422955/WaveFlow/releases)
[![Windows 构建](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)
[![Android 构建](https://github.com/928422955/WaveFlow/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/android.yml)

<br>

![Windows x64](https://img.shields.io/badge/Windows-x64-0078D6?style=flat-square&logo=windows&logoColor=white)
![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Tauri 2](https://img.shields.io/badge/Tauri-2-24C8DB?style=flat-square&logo=tauri&logoColor=white)
![libmpv](https://img.shields.io/badge/playback-libmpv-ff6b35?style=flat-square)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)

<br>

<a href="https://github.com/928422955/WaveFlow/releases/latest"><b>下载最新版</b></a>
&nbsp;·&nbsp;
<a href="#功能">功能</a>
&nbsp;·&nbsp;
<a href="#界面">界面</a>
&nbsp;·&nbsp;
<a href="#媒体源">媒体源</a>
&nbsp;·&nbsp;
<a href="CHANGELOG.md">更新日志</a>
&nbsp;·&nbsp;
<a href="apps/android/README.md">Android 文档</a>

</div>

<p align="center">
  <img src=".github/readme/home.png" alt="WaveFlow Windows 首页：继续观看、个人收藏与片库栏目" width="100%" />
  <br>
  <sub>Windows 首页：继续观看、收藏与自定义片库栏目</sub>
</p>

WaveFlow 为自托管媒体库提供一套轻量、完整的跨平台播放体验。片库继续留在 NAS 或媒体服务器，浏览、解码、字幕处理和离线下载都在本地完成。

## 功能

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>多来源统一片库</h3>
      <p>连接飞牛影视、Emby、Jellyfin、WebDAV、本地目录、SMB、DLNA 和 HTTP(S) 直链。「全部来源」按 IMDb 或 TMDB 编号合并重复影片，同一作品可以直接切换来源和剪辑版本。</p>
    </td>
    <td width="50%" valign="top">
      <h3>视频解码与画质</h3>
      <p>Windows 默认播放原画，支持 D3D11VA 硬件解码、HDR 输出、HDR 转 SDR 和蓝光原盘。媒体服务器提供转码时，可手动选择分辨率和码率。Android 使用 libmpv 与 MediaCodec 硬件解码。</p>
    </td>
  </tr>
  <tr>
    <td valign="top">
      <h3>字幕与对白校准</h3>
      <p>支持内嵌、外挂和在线搜索字幕，可同时显示主副两条。Windows 支持搜索对白、按影片版本保存时间校准。Android 可分别调整主副字幕的字号和位置，并将外挂字幕保存到下载目录。</p>
    </td>
    <td valign="top">
      <h3>Android 离线下载</h3>
      <p>手动选择电影版本或分集下载，支持断点续传、锁屏下载和离线播放。重新连接服务器后可以补下载外挂字幕，并把观看进度同步回媒体服务器。</p>
    </td>
  </tr>
  <tr>
    <td valign="top">
      <h3>片单与追剧</h3>
      <p>Windows 支持跨来源片单、稍后观看和海报静音预览。可将组合筛选保存为智能片单，在「追剧」查看待看集数和缺集，或在「今晚看什么」挑选电影。</p>
    </td>
    <td valign="top">
      <h3>Windows 与 Android</h3>
      <p>两端使用同一套媒体源协议和播放核心，支持跨语言片名搜索、组合筛选、收藏与片源切换。观看进度按服务器和版本分别保存。</p>
    </td>
  </tr>
</table>

## 界面

<p align="center">
  <a href=".github/readme/movies.png"><img src=".github/readme/movies.png" alt="Windows 电影资料库" width="49%" /></a>
  <a href=".github/readme/series.png"><img src=".github/readme/series.png" alt="Windows 剧集详情与分季选集" width="49%" /></a>
  <br>
  <sub>Windows 电影资料库 · 剧集详情与分季选集</sub>
</p>

## 下载

从 [GitHub Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载最新版本：

| 平台 | 安装包 | 系统要求 |
| :--- | :--- | :--- |
| Windows | `WaveFlow_<版本>_x64-setup.exe` | Windows x64 |
| Android | `WaveFlow_<版本>_android.apk` | Android 10 及以上（arm64-v8a / x86_64） |

Windows 可在「设置 → 软件更新」中手动检查更新。自动下载完成后，片库右上角会出现更新图标，点击后确认重启安装。Android 可在「我的 → 检查更新」中下载新版本；更新时直接覆盖安装，卸载会清除已下载的影片。

## 媒体源

| 来源 | 添加方式 |
| :--- | :--- |
| 飞牛影视、Emby、Jellyfin | 输入服务器地址并登录。飞牛影视需先开启影视兼容服务。 |
| 本地目录、SMB 共享 | 在 Windows 选择文件夹或输入 `smb://NAS/Movies`、`\\NAS\Movies`。共享可使用当前 Windows 身份或指定账户。 |
| DLNA / UPnP | Windows 可查找局域网媒体服务器。两端均可输入设备描述文件地址，如以 `rootDesc.xml` 结尾的地址。视频、字幕和封面需与设备描述文件同源。 |
| WebDAV | 输入目录地址，支持匿名访问或 Basic 认证。Windows 还可播放单行 STRM 文件指向的 HTTP(S) 视频，视频请求不会携带 WebDAV 凭据。 |
| HTTP / HTTPS | 输入视频文件直链，地址不能包含账号、密码或查询参数。 |

「全部来源」按 IMDb 或 TMDB 编号合并重复条目。同一部电影有多个版本时，可在详情页切换；每个版本的播放进度、书签和字幕选择分别保存。

## 快速上手

### Windows

下载安装包并启动后，将视频拖入窗口即可播放。要添加整个目录或连接媒体服务器，点击片库左下角的「＋」。

右键点击海报即可加入片单。点击侧栏「我的片单」管理列表或保存筛选条件。详情页可对比各版本的分辨率、码率、音轨、字幕及文件大小。悬停预览默认只读取本地视频，网络预览可在首页布局中单独开启。

在画面设置中可按住对比预设、调整构图，并为单片或整部剧保存设置。本地视频支持识别黑边。要按对白估算外挂字幕偏移，请将 `ffmpeg.exe` 加入系统 `PATH`；播放网络原片时，先暂停并等待缓冲充足。

播放时按 <kbd>C</kbd> 打开播放目录，按 <kbd>B</kbd> 在当前时间添加书签，按 <kbd>S</kbd> 打开音轨与字幕。可同时显示两条字幕；自动匹配默认关闭，可在「样式与同步」中开启。

<details>
<summary>常用快捷键</summary>

| 操作 | 快捷键 |
| :--- | :--- |
| 播放 / 暂停 | `Space` |
| 后退 / 前进 10 秒 | `←` / `→` |
| 调整音量 / 静音 | `↑` `↓` / `M` |
| 上一章 / 下一章 | `Page Up` / `Page Down` |
| 减速 / 加速 | `[` / `]` |
| 添加书签 / 播放目录 | `B` / `C` |
| 音轨与字幕 / 显示或隐藏字幕 | `S` / `V` |
| 画面设置 / 播放信息 | `Q` / `I` |
| 小窗 / 全屏 | `P` / `F` |
| 收起面板或退出当前模式 | `Esc` |

</details>

<details>
<summary>片库与刮削</summary>

- 本地目录和 WebDAV 可在来源菜单中开启「智能片库」，按文件名识别电影和剧集。本地目录还会读取同名 NFO 文件。
- 使用 TMDB 获取海报和简介需要配置 API Read Access Token。
- 首页栏目可以拖动排序或隐藏，海报大小可在首页布局里调整。电影系列默认按上映年份排列，也可以手动调整顺序。
- 媒体服务器可开启「自动检查新集」，每 6 小时检查已浏览的季；本地目录和 WebDAV 可开启「自动更新片库」。两项功能默认关闭，播放期间暂停检查。

</details>

<details>
<summary>格式与硬件解码</summary>

| 类别 | 格式 |
| :--- | :--- |
| 视频文件 | MKV、MP4、MOV、AVI、WebM、M4V、TS、M2TS、MTS、FLV、WMV、MPG、MPEG |
| 蓝光原盘 | BDMV 文件夹、M2TS、ISO |
| 视频编码（已测试） | H.264、HEVC Main 10（4K）、AV1、VP9、MPEG-2 |
| 音频编码（已测试） | FLAC、Opus、AC-3、E-AC-3 |
| 外挂字幕 | SRT、ASS、SSA、VTT、SUP、IDX |

Windows 支持 D3D11VA 硬件解码、软件解码、HDR 输出和 HDR 转 SDR。能否使用硬件解码取决于显卡、驱动和视频编码。按 <kbd>Shift</kbd> + <kbd>I</kbd> 可查看解码方式、丢帧数和网络缓冲状态。「设置」中还可以调整音频输出设备、声道与透传、自动去隔行、去色带、高质量放大和网络缓冲。

</details>

### Android

点首页右上角的「＋」添加媒体服务器或本机文件。同一局域网内可以选择「查找局域网设备」。登录后，电影、剧集和续播记录会出现在首页。从底部导航栏向上滑动可搜索影片。

搜索支持片名、原名、演员、拼音和首字母。播放时可从底栏切换版本、画幅、解码方式和声音，在「更多」中查找章节、设置定时暂停或标记本季片头片尾。

<details>
<summary>局域网连接与默认端口</summary>

Android 17 首次访问局域网时，请允许 WaveFlow 访问本地网络。

如果列表为空，可以直接输入内网 IP 或 `IP:端口`，无需填写协议。飞牛影视需开启影视兼容服务，默认端口为 `8005`；Emby 和 Jellyfin 默认为 `8096`。

HTTP 仅限可信局域网内的私有 IP，传输内容未加密。域名和公网地址须使用 HTTPS。

</details>

<details>
<summary>离线下载与进度同步</summary>

在详情页点下载图标，选择电影版本或要下载的分集。剧集也可以直接选「接下来 3 集」。下载支持锁屏和断点续传，任务在「我的 → 下载管理」中查看。

已下载的影片会在海报上标记，可从首页直接播放，也可在资料库筛选「已下载」。下一集未下载时，离线连播会停止，不会改用移动网络播放。

- 下载时可一并保存外挂文字字幕。缺少字幕时，重新连接原服务器，在详情页点「补下载字幕」，无需重下视频。
- 同一版本的在线原片和下载副本共用播放进度。联网后，在媒体源根目录点「同步观看进度」，或开启「我的 → 自动同步观看进度」。
- 在「我的 → 下载管理」中删除下载只会移除手机上的副本，服务器原片和播放进度都会保留。

</details>

<details>
<summary>播放与字幕</summary>

在「我的 → 播放手势」中，快进和后退可分别设置为 5、10、15 或 30 秒，长按加速可设为 1.5、2、2.5 或 3 倍；画中画沿用快进和后退秒数。

点「CC」切换音轨、设置双字幕或按片名搜索字幕。主、副字幕的字号和位置可分别调整；需要自动查找字幕时，在「我的 → 字幕偏好」中开启。更多操作说明见 [Android 文档](apps/android/README.md)。

</details>

## 更新与隐私

- **Windows**：可在设置中手动检查更新。开启自动更新后，安装包会在后台下载，下载完成后右上角才会显示更新图标。点击并确认即可重启安装。
- **Android**：打开「我的 → 检查更新」。更新时请直接覆盖安装，卸载应用会清除已下载的影片。

<details>
<summary>账号、观看记录与第三方服务</summary>

- Windows 使用系统凭据库。Android 选择保持登录后，使用 Android Keystore 中的密钥加密会话，不保存密码。
- 观看进度只与影片所属的媒体服务器同步。本地文件、SMB、WebDAV 和 DLNA 的播放记录保存在当前设备。
- 在线字幕搜索会将片名或影视编号、季集号发送给字幕服务。使用内嵌或本地字幕无需在线搜索。
- Windows 启用 TMDB 或 IntroDB 后，会向相应服务查询影片信息。检查更新时会访问 GitHub Releases。

</details>

## 开发

| 客户端 | 技术栈 | 目录 |
| :--- | :--- | :--- |
| Windows | Tauri 2、Vue、Rust | [apps/desktop](apps/desktop) |
| Android | Kotlin、Jetpack Compose、Rust、libmpv | [apps/android](apps/android) |
| 核心 | Rust | [crates/waveflow-core](crates/waveflow-core) |

<details>
<summary>Windows 开发环境</summary>

需要 Visual Studio C++ 构建工具、Windows SDK、WebView2、Rust MSVC、Node.js 24 和 pnpm 10.12.4。

```powershell
git clone https://github.com/928422955/WaveFlow.git
cd WaveFlow
pnpm install --frozen-lockfile
pnpm setup:mpv
pnpm dev
```

`pnpm setup:mpv` 使用系统的 `curl.exe` 和支持 7z 的 `tar.exe` 下载并校验指定版本的 libmpv，文件保存在 `.local`。

</details>

Android 构建、设备测试和发布流程见 [Android 文档](apps/android/README.md)。桌面端测试和发布说明见 [开发文档](docs/development.md)。

```sh
pnpm check
pnpm test
pnpm e2e
```

## 路线图

- Android：默认全屏沉浸播放、播放器二级面板与设置菜单、统一图标系统、硬件解码和 HDR 机型覆盖。
- Windows：独立画中画窗口、多屏缩放、HDR 与多声道输出兼容性。
- 片库与字幕：跨语言片名识别、Bangumi 元数据，以及按文件指纹、帧率和发布组匹配字幕。
- 媒体源与跨平台：原生 SMB、NFS、SFTP、Plex、DLNA 设备发现，以及 macOS 和 Linux 客户端。

完整计划见 [路线图](docs/roadmap.md)，技术说明见 [开发文档](docs/development.md)、[播放核心](docs/playback.md)、[媒体源](docs/media-sources.md) 和 [实测记录](docs/verification.md)。

---

WaveFlow 不提供影视资源。提交 [Issue](https://github.com/928422955/WaveFlow/issues) 时请附上应用版本、系统版本、媒体源类型和复现步骤，并隐去账号、服务器地址和私人文件路径。
