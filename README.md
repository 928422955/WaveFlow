<div align="center">

<img src=".github/readme/waveflow.png" alt="" width="80" height="80" />

# WaveFlow

支持 Windows 和 Android 的视频播放器，可连接本地片库和网络媒体服务。

[![Windows x64 下载](https://img.shields.io/github/v/release/928422955/WaveFlow?label=Windows%20x64&color=fa914d&style=flat-square)](https://github.com/928422955/WaveFlow/releases/latest)
[![Windows 构建与升级测试](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)

**[下载 Windows / Android 版](https://github.com/928422955/WaveFlow/releases/latest)** &nbsp; · &nbsp; [更新日志](CHANGELOG.md) &nbsp; · &nbsp; [反馈问题](https://github.com/928422955/WaveFlow/issues)

<a href=".github/readme/home.png"><img src=".github/readme/home.png" width="100%" alt="WaveFlow 首页：从上次暂停的电影继续播放，或浏览收藏和未观看的影片" /></a>

[支持平台](#支持平台) &nbsp; · &nbsp; [核心功能](#核心功能) &nbsp; · &nbsp; [路线图](#路线图)

</div>

## 支持平台

| 平台 | 安装包 | 主要功能 |
| :--- | :--- | :--- |
| Windows x64 | [安装程序](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_x64-setup.exe) | 统一片库、硬件解码、双字幕、时间书签、跨端续播 |
| Android 10 及以上 | [APK](https://github.com/928422955/WaveFlow/releases/download/v0.3.0/WaveFlow_0.3.0_android.apk) | 局域网发现、离线下载、双字幕、手势播放、画中画 |

两端均支持简体中文、繁體中文和 English。以下媒体源与功能说明以 Windows 版为准。

| 媒体源 | 支持范围 | 播放进度 |
| :--- | :--- | :--- |
| Emby、Jellyfin、飞牛影视 | 服务器片库、电影与剧集详情、原画播放 | 与服务器双向同步 |
| 本地目录、Windows 共享文件夹 | 增量索引、同名 NFO、TMDB 刮削 | 保存在本机 |
| WebDAV | 匿名或 Basic 认证、目录索引、TMDB 刮削 | 保存在本机 |
| HTTP / HTTPS | 单个视频文件直链 | 无服务器同步 |

## 核心功能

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

- [ ] 独立画中画窗口
- [ ] 服务端实时转码与码率切换
- [ ] 接入更多媒体服务器的原生字幕搜索接口
- [ ] 根据文件指纹、帧率和发布组匹配字幕版本
- [ ] 跨语言片名识别与 Bangumi 元数据

### 平台与兼容性

- [ ] Windows：多屏缩放、HDR 显示器及多声道输出验证
- [ ] macOS：原生播放窗口、VideoToolbox 硬件解码与应用打包
- [ ] Linux：X11 与 Wayland 支持、VA-API 与 NVDEC 硬件解码

---

<details>
<summary><strong>安装与媒体源配置</strong></summary>

从 [Releases](https://github.com/928422955/WaveFlow/releases/latest) 下载并运行 `x64-setup.exe` 安装包，内含 libmpv。点击片库左下角的 **＋** 添加媒体源，或直接拖入视频文件。

- **媒体服务器**：使用服务地址和服务器账号登录。可切换片库中已有的文件版本，暂不支持实时转码切换码率。
- **Windows 共享**：先在文件资源管理器中连接 SMB 共享，再以本地目录方式添加。
- **本地目录与 WebDAV**：在来源菜单开启智能片库。仅本地目录读取 NFO。在线刮削需配置 TMDB API Read Access Token。
- **HTTP(S)**：仅支持不含内嵌凭据和查询参数的视频文件地址。

</details>

<details>
<summary><strong>字幕设置与来源</strong></summary>

按 <kbd>S</kbd> 打开音轨与字幕面板。自动匹配默认关闭，可在 **样式与同步** 中开启。字幕库、FIX 字幕侠和人人影视等标记表示文件发布来源，相关文件由迅雷分发。

</details>

<details>
<summary><strong>常用快捷键</strong></summary>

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
<summary><strong>播放信息与卡顿排查</strong></summary>

按 <kbd>Shift</kbd> + <kbd>I</kbd> 查看播放信息。**拉取速度**是每秒读入的数据量，**缓冲速度**是每秒读入的影片时长。缓存已满时，拉取速度降到零是正常的。如果预读充足但画面仍不流畅，可继续查看硬解状态和丢帧数。

</details>

<details>
<summary><strong>版本更新</strong></summary>

点击片库右上角的 WaveFlow 图标即可手动检查、查看更新日志或关闭自动更新。

安装版连接或恢复媒体源后，每 6 小时检查一次。新版会在后台下载并验证签名。右上角出现 **有更新** 后，点击才会重启安装。播放时不会弹窗或自动重启。

</details>

<details>
<summary><strong>网络请求与隐私</strong></summary>

- 播放进度仅同步到影片所属的媒体服务器。来源凭据保存在系统凭据库中。
- 在线字幕搜索会向字幕服务发送片名或影视编号、季集号。只使用内嵌或本地字幕时，无需在线搜索。
- 开启 TMDB 刮削会查询影片信息。启用 IntroDB 社区标记后，在服务器缺少标记时会查询对应影片的片段信息。检查更新时会访问 GitHub Releases。

</details>

<details>
<summary><strong>开发环境与本地构建</strong></summary>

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

[Windows 工作流](.github/workflows/windows.yml) 在推送到 main 时执行完整升级测试。发版前同步 Tauri 和 Rust 版本，补充 [更新日志](CHANGELOG.md)，再推送对应的 `vX.Y.Z` 标签。核对草稿中的四个附件后，将其公开为 Latest，客户端才能获取更新。

更新包签名用于客户端验签，不等同于 Windows Authenticode 签名。请勿提交私钥。

</details>

[报告问题](https://github.com/928422955/WaveFlow/issues) 时请附上应用版本、系统版本、媒体源类型和复现步骤，并隐去账号、服务器地址和私人文件路径。
