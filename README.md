<div align="center">

<img src=".github/readme/waveflow.png" alt="" width="80" height="80" />

# WaveFlow

Windows 和 Android 上的个人媒体库播放器

[![最新正式版](https://img.shields.io/github/v/release/928422955/WaveFlow?label=Release&color=fa914d&style=flat-square)](https://github.com/928422955/WaveFlow/releases/latest)
[![Windows 构建与升级测试](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)
[![Android 构建与签名](https://github.com/928422955/WaveFlow/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/android.yml)

**[下载最新正式版](https://github.com/928422955/WaveFlow/releases/latest)** &nbsp; Windows x64 · Android 10+

[所有版本](https://github.com/928422955/WaveFlow/releases) &nbsp; · &nbsp; [更新日志](CHANGELOG.md) &nbsp; · &nbsp; [问题反馈](https://github.com/928422955/WaveFlow/issues)

</div>

![WaveFlow Windows 首页，展示继续观看、收藏和未观看的影片](.github/readme/home.png)

WaveFlow 将 Emby、Jellyfin 和飞牛影视的片库合并展示，也能播放本地文件、WebDAV 目录中的视频和 HTTP(S) 直链。原片由本机的 libmpv 解码，无需服务器转码。

[Windows](#windows) 可为本地目录和 SMB 共享建立片库。[Android](#android) 可下载电影和剧集，离线观看后再将进度同步到服务器。WaveFlow 不提供影视资源。

## Windows

将视频拖入窗口即可播放。要添加整个目录或连接服务器，点击片库左下角的「＋」。

<details>
<summary>媒体源配置</summary>

| 来源 | 添加方式 |
| :--- | :--- |
| Emby、Jellyfin、飞牛影视 | 输入服务器地址并登录。飞牛影视需先开启影视兼容服务。 |
| 本地目录、SMB 共享 | 选择 Windows 可访问的文件夹。开发版也可直接输入 SMB 地址或 UNC 路径，使用当前 Windows 账号。 |
| DLNA / UPnP（开发版） | 输入设备描述文件地址，按目录浏览。视频、字幕和封面需与设备描述文件同源。 |
| WebDAV | 输入目录地址，支持匿名访问或 Basic 认证。 |
| HTTP / HTTPS | 输入视频文件直链，地址不能包含账号、密码或查询参数。 |

</details>

「全部来源」按 IMDb 或 TMDB 编号合并重复条目。同一部电影有多个版本时，可在详情页切换。每个版本单独保存播放进度、书签和字幕选择。

<a href=".github/readme/movies.png"><img src=".github/readme/movies.png" width="49%" alt="Windows 电影资料库" /></a>
<a href=".github/readme/series.png"><img src=".github/readme/series.png" width="49%" alt="Windows 剧集详情与分季选集" /></a>

剧集按季排列，正片可以跨季连播，特别篇单独列出。播放时按 <kbd>C</kbd> 打开播放目录，按 <kbd>B</kbd> 在当前位置添加书签。

按 <kbd>S</kbd> 打开「音轨与字幕」。可同时显示两条字幕，也可从媒体服务器、OpenSubtitles 和迅雷搜索字幕。自动匹配默认关闭，可在「样式与同步」中开启。

<details>
<summary>片库设置</summary>

- 本地目录和 WebDAV 可在来源菜单中开启「智能片库」，按文件名识别电影和剧集。本地目录还会读取同名 NFO 文件。使用 TMDB 获取海报和简介需要配置 API Read Access Token。开发版可按来源选用 Bangumi。
- 首页栏目可以排序或隐藏。电影系列默认按上映年份排列，也可以手动调整顺序。
- 媒体服务器可开启「自动检查新集」，每 6 小时检查已浏览的季。本地目录和 WebDAV 可开启「自动更新片库」。两项功能默认关闭，播放期间暂停检查。

</details>

<details>
<summary>播放格式与硬件解码</summary>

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

点首页右上角的「＋」添加媒体服务器。同一局域网内可选择「查找局域网设备」。登录后，电影、剧集和续播记录会出现在首页。从底部导航栏向上滑动可搜索影片。

<details>
<summary>局域网连接与默认端口</summary>

Android 17 首次访问局域网时，请允许 WaveFlow 访问本地网络。

如果列表为空，可以直接输入内网 IP 或 `IP:端口`，无需填写协议。飞牛影视需开启影视兼容服务，默认端口为 `8005`；Emby 和 Jellyfin 默认为 `8096`。

HTTP 仅限可信局域网内的私有 IP，传输内容未加密。域名和公网地址须使用 HTTPS。

</details>

### 离线播放

在详情页点下载图标，选择电影版本或要下载的分集。剧集也可以直接选「接下来 3 集」。下载支持锁屏和断点续传，任务在「我的 → 下载管理」中查看。

已下载的影片在海报上有标记，可从首页直接播放，也可在资料库筛选「已下载」。下一集未下载时，离线连播会停止，不会改用移动网络播放。

<details>
<summary>字幕补下载、进度同步与文件管理</summary>

- 下载时可一并保存外挂文字字幕。缺少字幕时，重新连接原服务器，在详情页点「补下载字幕」，无需重下视频。
- 同一版本的在线原片和下载副本共用播放进度。联网后，在媒体源根目录点「同步观看进度」，或开启「我的 → 自动同步观看进度」。
- 在「我的 → 下载管理」中删除下载只会移除手机上的副本，服务器原片和播放进度都会保留。

</details>

### 播放手势与字幕

![在画面左侧上下滑动调亮度，右侧调音量，横滑调整进度。双击左侧后退 10 秒，双击中间暂停或播放，双击右侧前进 10 秒。长按临时两倍速，双指缩放，长按 CC 开关字幕。](.github/readme/android-gestures.svg)

点「CC」切换音轨、设置双字幕或按片名搜索字幕。主、副字幕的字号和位置可分别调整。如需自动查找字幕，在「我的 → 字幕偏好」中开启。

## 更新与隐私

- **Windows**：点击片库右上角的 WaveFlow 图标检查更新。播放期间不会自动重启。
- **Android**：打开「我的 → 检查更新」。手动更新时请直接覆盖安装，卸载应用会清除已下载的影片。

<details>
<summary>账号、观看记录与第三方服务</summary>

- Windows 使用系统凭据库。Android 选择保持登录后，使用 Android Keystore 中的密钥加密会话，不保存密码。
- 观看进度只与影片所属的媒体服务器同步。本地文件、SMB、WebDAV 和 DLNA 的播放记录保存在当前设备。
- 在线字幕搜索会将片名或影视编号、季集号发送给字幕服务。使用内嵌或本地字幕无需在线搜索。
- Windows 启用 TMDB、Bangumi（开发版）或 IntroDB 后，会向相应服务查询影片信息。检查更新时会访问 GitHub Releases。

</details>

## 开发

| 客户端 | 技术栈 | 构建 |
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
git tag -a v0.4.1 -m "修复字幕切换后偶尔不显示的问题"
git push origin v0.4.1
```

标签必须为 `vX.Y.Z`，每段为 0–999 的整数，不带前导零，且高于当前正式版。CI 在构建目录中同步 Tauri、Rust、Android 和更新清单的版本，不会回写分支。普通提交只做检查，不打包。

Windows 升级测试以最近的正式版号为起点。更新说明优先取 [CHANGELOG.md](CHANGELOG.md) 中对应版本的内容，否则使用标签说明或提交标题。Android 使用[多语言更新说明](apps/android/preview-notes.json)。

Windows 更新包使用与内置公钥匹配的 `TAURI_SIGNING_PRIVATE_KEY` 签名。该签名用于客户端验签，不是 Windows Authenticode 签名。请勿提交私钥。

</details>

<details>
<summary>开发计划</summary>

- Windows：独立画中画窗口、多屏缩放、HDR 与多声道输出兼容性。
- Android：优化栏目切换和字幕面板，验证不同机型的硬件解码、HDR 和锁屏下载。
- 媒体服务器：转码与码率切换，接入更多服务器的字幕搜索接口。
- 片库与字幕：跨语言片名识别、Bangumi 元数据，以及按文件指纹、帧率和发布组匹配字幕。
- macOS 与 Linux：原生播放窗口、硬件解码和应用打包。

</details>

[提交问题](https://github.com/928422955/WaveFlow/issues) 时请附上应用版本、系统版本、媒体源类型和复现步骤。请隐去账号、服务器地址和私人文件路径。
