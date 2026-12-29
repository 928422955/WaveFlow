<div align="center">

<img src=".github/readme/waveflow.png" alt="WaveFlow" width="96" />

# WaveFlow

**Windows 和 Android 上的自托管影视播放器。**

连接飞牛影视、Emby、Jellyfin、WebDAV 和本地目录，原片直接在本机解码。<br>
不搬文件，不依赖服务器转码，也不用为了看一部电影打开浏览器。

<br>

[![最新版本](https://img.shields.io/github/v/release/928422955/WaveFlow?style=for-the-badge&label=最新版本&color=fa914d)](https://github.com/928422955/WaveFlow/releases/latest)
[![总下载量](https://img.shields.io/github/downloads/928422955/WaveFlow/total?style=for-the-badge&label=下载&color=3a3a3a)](https://github.com/928422955/WaveFlow/releases)
[![Windows 构建](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)
[![Android 构建](https://github.com/928422955/WaveFlow/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/android.yml)

<br>

![Windows x64](https://img.shields.io/badge/Windows-x64-0078D6?style=flat-square&logo=windows&logoColor=white)
![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Tauri 2](https://img.shields.io/badge/Tauri-2-24C8DB?style=flat-square&logo=tauri&logoColor=white)
![libmpv](https://img.shields.io/badge/playback-libmpv-ff6b35?style=flat-square)
![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)

<br>

<a href="https://github.com/928422955/WaveFlow/releases/latest"><b>下载最新版</b></a>
&nbsp;·&nbsp;
<a href="CHANGELOG.md">更新日志</a>
&nbsp;·&nbsp;
<a href="apps/android/README.md">Android 文档</a>
&nbsp;·&nbsp;
<a href="https://github.com/928422955/WaveFlow/issues">问题反馈</a>

</div>

<p align="center">
  <img src=".github/readme/home.png" alt="WaveFlow Windows 首页：继续观看、个人收藏与未观看影片" width="100%" />
</p>

WaveFlow 是一个只负责播放的客户端。片库继续留在 NAS 或媒体服务器上，播放时由本机直接解码原片。Windows 端适合大屏和键盘操作，Android 端适合手机浏览、手势播放和离线下载。

## 功能

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>多来源统一片库</h3>
      <p>连接飞牛影视、Emby、Jellyfin、WebDAV、本地目录、SMB 和 HTTP(S) 直链。「全部来源」会按 IMDb 或 TMDB 编号合并重复影片，同一作品可以在详情页切换来源和剪辑版本。</p>
    </td>
    <td width="50%" valign="top">
      <h3>原片本机解码</h3>
      <p>视频由本机 libmpv 直接播放，不依赖服务器转码。Windows 支持 D3D11VA 硬件解码、HDR 输出和 HDR 转 SDR。</p>
    </td>
  </tr>
  <tr>
    <td valign="top">
      <h3>字幕</h3>
      <p>支持内嵌、外挂和在线搜索字幕，可同时显示主副两条。Windows 可以预览字幕并按对白校准时间；Android 可按对白校准、微调延迟，并分别调整主副字幕的字号和位置。</p>
    </td>
    <td valign="top">
      <h3>播放控制</h3>
      <p>章节、播放目录、时间书签、倍速、小窗 / 画中画、自动连播和定时暂停。Android 的快进、后退和长按倍速可以在设置里调整，也支持耳机和媒体键。</p>
    </td>
  </tr>
  <tr>
    <td valign="top">
      <h3>离线下载（Android）</h3>
      <p>在详情页手动选择电影版本或分集下载，支持断点续传、锁屏下载，以及重新连接服务器后补下载外挂字幕。离线时只播放已下载的剧集。</p>
    </td>
    <td valign="top">
      <h3>片库浏览</h3>
      <p>首页栏目可以排序或隐藏，海报大小可调；支持拼音、首字母、原名和演员搜索，按年份、类型和来源筛选。片名字标优先显示服务器提供的艺术字。</p>
    </td>
  </tr>
</table>

## 截图

<table>
  <tr>
    <td width="50%"><img src=".github/readme/movies.png" alt="Windows 电影资料库"></td>
    <td width="50%"><img src=".github/readme/series.png" alt="Windows 剧集详情与分季选集"></td>
  </tr>
  <tr>
    <td align="center"><sub>电影资料库：海报、评分、年份和类型</sub></td>
    <td align="center"><sub>剧集详情：片名字标、分集简介与分季选集</sub></td>
  </tr>
</table>

<p align="center">
  <img src=".github/readme/android-gestures.svg" alt="Android 播放手势：左侧上下滑动调亮度，右侧调音量，横滑调整进度；双击左侧后退，双击中间暂停或播放，双击右侧前进；长按临时加速，双指缩放，长按 CC 开关字幕" width="100%" />
  <br>
  <sub>Android 播放手势：左侧调亮度，右侧调音量，横滑调整进度；双击两侧快退 / 快进，双击中间暂停，长按临时加速</sub>
</p>

## 下载

到 [GitHub Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载最新版本：

| 平台 | 安装包 | 系统要求 |
| :--- | :--- | :--- |
| Windows | `WaveFlow_<版本>_x64-setup.exe` | Windows x64 |
| Android | `WaveFlow_<版本>_android.apk` | Android 10 及以上（arm64-v8a / x86_64） |

Windows 安装后可在片库右上角的 WaveFlow 图标检查更新，播放期间不会自动重启。Android 可在「我的 → 检查更新」中下载新版本；更新时直接覆盖安装，卸载会清除已下载的影片。

从 Preview #301 或更早版本升级时，需要手动下载 APK 覆盖安装。安装和签名说明见 [Android 文档](apps/android/README.md#安装和更新)。

## 媒体源

| 来源 | 添加方式 |
| :--- | :--- |
| Emby、Jellyfin、飞牛影视 | 输入服务器地址并登录。飞牛影视需先开启影视兼容服务。 |
| 本地目录、SMB 共享 | 选择 Windows 可访问的文件夹。开发版也可直接输入 `smb://NAS/Movies` 或 `\\NAS\Movies`，使用当前 Windows 账号。 |
| DLNA / UPnP（开发版） | 输入设备描述文件地址，例如以 `rootDesc.xml` 结尾的地址。视频、字幕和封面需与设备描述文件同源。 |
| WebDAV | 输入目录地址，支持匿名访问或 Basic 认证。 |
| HTTP / HTTPS | 输入视频文件直链，地址不能包含账号、密码或查询参数。 |

「全部来源」按 IMDb 或 TMDB 编号合并重复条目。同一部电影有多个版本时，可在详情页切换；每个版本的播放进度、书签和字幕选择分别保存。

## Windows

将视频拖入窗口即可播放。要添加整个目录或连接服务器，点击片库左下角的「＋」。

剧集按季排列，特别篇单独列出。播放时按 <kbd>C</kbd> 打开播放目录，按 <kbd>B</kbd> 在当前时间添加书签，按 <kbd>S</kbd> 打开音轨与字幕。可同时显示两条字幕；自动匹配默认关闭，可在「样式与同步」中开启。

<details>
<summary>片库与刮削</summary>

- 本地目录和 WebDAV 可在来源菜单中开启「智能片库」，按文件名识别电影和剧集。本地目录还会读取同名 NFO 文件。
- 使用 TMDB 获取海报和简介需要配置 API Read Access Token；开发版可按来源改用 Bangumi。
- 首页栏目可以拖动排序或隐藏，海报大小可在首页布局里调整。电影系列默认按上映年份排列，也可以手动调整顺序。
- 媒体服务器可开启「自动检查新集」，每 6 小时检查已浏览的季；本地目录和 WebDAV 可开启「自动更新片库」。两项功能默认关闭，播放期间暂停检查。

</details>

<details>
<summary>格式与硬件解码</summary>

| 类别 | 格式 |
| :--- | :--- |
| 视频文件 | MKV、MP4、MOV、AVI、WebM、M4V、TS、M2TS、MTS、FLV、WMV、MPG、MPEG |
| 视频编码（已测试） | H.264、HEVC Main 10（4K）、AV1、VP9、MPEG-2 |
| 音频编码（已测试） | FLAC、Opus、AC-3、E-AC-3 |
| 外挂字幕 | SRT、ASS、SSA、VTT、SUP、IDX |

Windows 支持 D3D11VA 硬件解码、软件解码、HDR 输出和 HDR 转 SDR。能否使用硬件解码取决于显卡、驱动和视频编码。

按 <kbd>Shift</kbd> + <kbd>I</kbd> 可查看解码方式、丢帧数和网络缓冲状态。缓存已满时，读取速度降至零属于正常现象。

</details>

<details>
<summary>默认快捷键</summary>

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
| 置顶小窗 / 全屏 | `P` / `F` |
| 取消拖动、收起面板或退出当前模式 | `Esc` |

</details>

## Android

点首页右上角的「＋」添加媒体服务器。同一局域网内可以选择「查找局域网设备」。登录后，电影、剧集和续播记录会出现在首页。从底部导航栏向上滑动可搜索影片。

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
<summary>播放手势与字幕</summary>

在「我的 → 播放手势」中，快进和后退可分别设置为 5、10、15 或 30 秒，长按加速可设为 1.5、2、2.5 或 3 倍；画中画沿用快进和后退秒数。

点「CC」切换音轨、设置双字幕或按片名搜索字幕。主、副字幕的字号和位置可分别调整；需要自动查找字幕时，在「我的 → 字幕偏好」中开启。

</details>

## 更新与隐私

- **Windows**：点击片库右上角的 WaveFlow 图标检查更新。播放期间不会自动重启。
- **Android**：打开「我的 → 检查更新」。更新时请直接覆盖安装，卸载应用会清除已下载的影片。

<details>
<summary>账号、观看记录与第三方服务</summary>

- Windows 使用系统凭据库。Android 选择保持登录后，使用 Android Keystore 中的密钥加密会话，不保存密码。
- 观看进度只与影片所属的媒体服务器同步。本地文件、SMB、WebDAV 和 DLNA 的播放记录保存在当前设备。
- 在线字幕搜索会将片名或影视编号、季集号发送给字幕服务。使用内嵌或本地字幕无需在线搜索。
- Windows 启用 TMDB、Bangumi（开发版）或 IntroDB 后，会向相应服务查询影片信息。检查更新时会访问 GitHub Releases。

</details>

## 开发

| 客户端 | 技术栈 | 文档与构建 |
| :--- | :--- | :--- |
| [Windows](apps/desktop) | Tauri 2、Vue、Rust | [Windows 工作流](.github/workflows/windows.yml) |
| [Android](apps/android/README.md) | Kotlin、Jetpack Compose、Rust、UniFFI | [Android 工作流](.github/workflows/android.yml) |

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

`pnpm setup:mpv` 使用系统的 `curl.exe` 和支持 7z 的 `tar.exe` 下载并校验指定版本的 libmpv，文件保存在 `.local`。播放核心见 [waveflow-core](crates/waveflow-core)。

</details>

<details>
<summary>测试与发布</summary>

| 命令 | 用途 |
| :--- | :--- |
| `pnpm check` / `pnpm test` | 类型检查、前端与 Rust 单元测试 |
| `pnpm e2e` | 桌面端回归测试，需要 FFmpeg 和空闲的 1420 端口 |
| `pnpm test:desktop` | 片库、播放、字幕和桌面端完整回归，需要 FFmpeg 和空闲的 1431 端口 |
| `pnpm test:update` | 构建两个版本，验证升级、签名异常、缓存损坏和配置保留 |
| `pnpm package:windows` | 生成安装包、签名、SHA-256 和更新清单 |

发布只需给目标提交打标签并推送，例如：

```sh
git tag -a v0.5.1 -m "修复字幕切换后偶尔不显示的问题"
git push origin v0.5.1
```

标签必须为 `vX.Y.Z`，每段为 0–999 的整数，不带前导零，且高于当前正式版。CI 在构建目录中同步 Tauri、Rust、Android 和更新清单的版本，不会回写分支。普通提交只做检查，不打包。

Windows 升级测试以最近的正式版号为起点。更新说明优先取 [CHANGELOG.md](CHANGELOG.md) 中对应版本的内容，否则使用标签说明或提交标题。Android 使用[多语言更新说明](apps/android/preview-notes.json)。

Windows 更新包使用与内置公钥匹配的 `TAURI_SIGNING_PRIVATE_KEY` 签名。该签名用于客户端验签，不是 Windows Authenticode 签名。请勿提交私钥。

</details>

## 开发计划

- Windows：独立画中画窗口、多屏缩放、HDR 与多声道输出兼容性。
- Android：优化栏目切换和字幕面板，验证不同机型的硬件解码、HDR 和锁屏下载。
- 媒体服务器：转码与码率切换，接入更多服务器的字幕搜索接口。
- 片库与字幕：跨语言片名识别、Bangumi 元数据，以及按文件指纹、帧率和发布组匹配字幕。
- macOS 与 Linux：原生播放窗口、硬件解码和应用打包。

更多技术细节见 [开发文档](docs/development.md)、[实测记录](docs/verification.md) 和 [开发计划](docs/roadmap.md)。

---

WaveFlow 不提供影视资源。提交[问题](https://github.com/928422955/WaveFlow/issues)时请附上应用版本、系统版本、媒体源类型和复现步骤，并隐去账号、服务器地址和私人文件路径。
