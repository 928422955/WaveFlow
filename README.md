<div align="center">

<img src=".github/readme/waveflow.png" alt="" width="80" height="80" />

# WaveFlow

**为 NAS 和本地片库打造的 Windows 播放器**

飞牛影视 · Emby · Jellyfin · WebDAV · Windows 共享 · 本地目录 · HTTP(S)

在电脑上接着手机的进度看原片。WaveFlow 用 libmpv 在本机解码，按当前影片和语言找字幕。

[核心功能](#核心功能) &nbsp; · &nbsp; [媒体源支持](#媒体源支持) &nbsp; · &nbsp; [功能清单](#功能清单) &nbsp; · &nbsp; [路线图](#路线图) &nbsp; · &nbsp; [快速开始](#快速开始)

[![Windows x64 下载](https://img.shields.io/github/v/release/928422955/WaveFlow?label=Windows%20x64&color=fa914d&style=flat-square)](https://github.com/928422955/WaveFlow/releases/latest)
[![Windows 构建与升级测试](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)

### [下载 Windows 最新版 ↓](https://github.com/928422955/WaveFlow/releases/latest) &nbsp; · &nbsp; [更新日志](CHANGELOG.md) &nbsp; · &nbsp; [反馈问题](https://github.com/928422955/WaveFlow/issues)

<a href=".github/readme/home.png"><img src=".github/readme/home.png" width="100%" alt="WaveFlow 首页：从上次暂停的电影继续播放，或浏览收藏和未观看的影片" /></a>

<sub>Windows x64 开发预览版 · 简体中文 / 繁體中文 / English · 界面使用演示片库</sub>

</div>

## 核心功能

### 原片直放，解码交给电脑

从飞牛影视、Emby 或 Jellyfin 选片后，WaveFlow 直接读取原片，由 **libmpv** 解码并渲染。视频不经过浏览器播放器，也不需要 NAS 先转成低码率视频。兼容的显卡可使用 **D3D11VA** 硬解，不支持的格式可回退到软件解码。

### 自动找字幕，先匹配这一集

不用照着文件名重输片名。打开字幕搜索时，WaveFlow 会带入片名、季和集，汇总媒体服务器、迅雷和 OpenSubtitles 的结果，按首选语言筛选。迅雷结果还会参考原片时长排序，降低选错剪辑版本的概率。

开启 **自动匹配在线字幕** 后，如果没有首选语言的字幕，播放器会尝试从迅雷匹配并加载。也可以手动改词、换版本，或同时显示两条字幕。

<table>
<tr>
<td width="42%" valign="middle">

### 多个片库，一次搜索

同一台电脑可以添加多个服务器和文件夹。按 <kbd>Ctrl</kbd> + <kbd>K</kbd> 搜索已浏览或已索引的影片，同名结果会标明来源。

只有文件夹也能建海报墙。开启智能片库后，可按电影、剧集、类型和观看状态浏览，识别有误时能手动修正。

</td>
<td width="58%">
<a href=".github/readme/movies.png"><img src=".github/readme/movies.png" width="100%" alt="电影海报墙，显示评分、片长、类型和播放进度" /></a>
</td>
</tr>
<tr>
<td valign="middle">

### 换台设备，接着看

手机上看到第三集 22:18，回到电脑就能从这里继续。飞牛影视、Emby 和 Jellyfin 默认读取服务器断点，并把新的播放进度写回同一账号。

按季选集、查看分集简介，或者让播放器自动连播。临时想停在这一集，也可以只取消这一次连播。

</td>
<td>
<a href=".github/readme/series.png"><img src=".github/readme/series.png" width="100%" alt="剧集详情：第一季第三集暂停在 22:18，底部可按缩略图选集" /></a>
</td>
</tr>
</table>

## 媒体源支持

| 来源 | 片库与播放 | 观看进度 |
| :--- | :--- | :--- |
| **飞牛影视** | 通过影视兼容服务浏览媒体库、按季选集、原画直放、切换已有文件版本 | 与服务器双向同步 |
| **Emby** | 使用服务器账号登录，读取电影、剧集和原片；不依赖 Emby Connect | 与服务器双向同步 |
| **Jellyfin** | 浏览媒体库、播放原片，读取服务器提供的片段标记 | 与服务器双向同步 |
| **本地目录** | 文件夹浏览、增量索引、同名 NFO、可选 TMDB 刮削 | 保存在本机 |
| **Windows 共享目录** | 通过系统已授权的 SMB 共享路径访问，按本地目录管理 | 保存在本机 |
| **WebDAV** | 匿名或 Basic 认证，按需递归索引、识别季集、可选 TMDB 刮削 | 保存在本机 |
| **HTTP / HTTPS** | 播放单个原片直链，不支持网页解析或带签名参数的临时链接 | 不与服务器同步 |

> **飞牛画质说明**：如果片库里已有 4K 和 1080p 两份文件，可以切换版本。只有一份 4K 原片时，当前版本还不能让飞牛实时转码成 1080p。

## 功能清单

以下是 **Windows x64 · v0.1.0** 已提供的功能。

| 类别 | 已支持 |
| :--- | :--- |
| **片库管理** | 多来源切换、海报墙、电影与剧集分类、分季选集、资料纠错、收藏、继续观看、最近看完 |
| **离线浏览** | 来源离线时保留收藏与观看记录，可搜索已缓存的条目；播放远程原片仍需连接来源 |
| **播放控制** | 进度条缩略图预览、章节跳转、逐帧前后定位、0.5–2 倍速、多文件拖放队列、自动连播 |
| **跳过片段** | 根据服务器标记跳过前情、片头或片尾；缺少标记时可选用 IntroDB 社区数据 |
| **画面与音频** | 画面比例、色彩调节、HDR 跟随显示器或映射到 SDR、多音轨、首选语言、输出设备选择、音画同步调整 |
| **字幕** | 内嵌、外挂与在线字幕，双轨上下显示，字号、位置、延迟、语言偏好及下载缓存 |
| **播放诊断** | 解码器、帧率、音视频码率、拉取速度、缓冲速度、预读时长、音画偏差 |
| **桌面体验** | 全屏、置顶小窗、右键菜单、快捷键、Windows 系统媒体控制、简体中文 / 繁體中文 / English |
| **版本更新** | 定时检查、静默下载、签名校验、重启安装、手动检查与更新日志 |

<details>
<summary><strong>视频、音频与字幕格式</strong></summary>

- **视频文件**：MKV、MP4、MOV、AVI、WebM、M4V、TS、M2TS、MTS、FLV、WMV、MPG、MPEG。
- **视频解码**：Windows 样片覆盖 H.264、4K HEVC Main 10、AV1、VP9 和 MPEG-2。实际硬解能力取决于显卡、驱动和片源，可按 <kbd>Shift</kbd> + <kbd>I</kbd> 查看当前解码方式。
- **音频**：样片覆盖 FLAC、Opus、AC-3 和 E-AC-3。多声道音轨解码不等同于 HDMI 源码透传。
- **外挂字幕**：SRT、ASS、SSA、VTT、SUP、IDX。

</details>

<details>
<summary><strong>字幕库、字幕侠和人人影视是独立搜索源吗？</strong></summary>

不是。搜索结果中可能出现字幕库、FIX 字幕侠和人人影视等发布标记，这些文件由迅雷分发。发布组名称不代表 WaveFlow 已直连对应站点。媒体服务器可用的字幕也取决于服务端配置。

</details>

## 路线图

### 优先完善 Windows 版

- [ ] **飞牛实时转码**：根据服务器提供的档位切换分辨率与码率，切换后保留播放位置。
- [ ] **飞牛原生字幕聚合**：接入飞牛影视网页端使用的聚合搜索，沿用当前影片与语言偏好。
- [ ] **字幕版本匹配**：结合文件指纹、帧率和发布组区分不同剪辑版本，降低同名误匹配。
- [ ] **智能片库**：支持跨语言别名和 Bangumi 元数据，改善动画及多季剧集识别。
- [ ] **独立画中画**：在现有置顶小窗之外，支持独立播放窗口。

### 兼容性与跨平台

- [ ] **Windows 实机验证**：覆盖更多显卡、HDR 显示器、多屏缩放和多声道输出设备。
- [ ] **macOS**：接入原生播放视图与 VideoToolbox 硬解，提供安装包。
- [ ] **Linux**：验证 X11、Wayland 下的播放与 VA-API、NVDEC 硬解，提供安装包。

这些是开发方向，不代表已发布功能或确定的交付日期。欢迎在 [Issues](https://github.com/928422955/WaveFlow/issues) 描述你最需要的设备、协议和使用场景。

## 快速开始

1. 下载并运行 [Windows x64 安装包 · v0.1.0](https://github.com/928422955/WaveFlow/releases/download/v0.1.0/WaveFlow_0.1.0_x64-setup.exe)，或查看 [最新发行版](https://github.com/928422955/WaveFlow/releases/latest)。安装包已包含 libmpv，无需另装解码包。
2. 点击片库左下角 **＋** 添加媒体源。飞牛影视请填写影视兼容服务地址，通常使用 `8005` 端口。只想临时播放时，直接把文件拖进窗口即可。
3. 播放时按 <kbd>S</kbd> 选择音轨与字幕。在 **样式与同步** 中可开启默认关闭的 **自动匹配在线字幕**。

<details>
<summary><strong>如何为本地目录或 WebDAV 补全海报和简介？</strong></summary>

在来源菜单开启 **智能片库**。本地目录可读取同名 NFO；WebDAV 扫描只根据路径和文件名识别，不下载远程 NFO。需要在线补全时，按来源开启 **在线刮削** 并配置自己的 TMDB API Read Access Token。播放和普通字幕搜索不需要这个令牌。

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
<summary><strong>播放卡顿时，怎么看网络和解码状态？</strong></summary>

按 <kbd>Shift</kbd> + <kbd>I</kbd> 查看播放信息。**拉取速度**是每秒读入的数据量，**缓冲速度**是每秒读入的影片时长。缓存已满时，拉取速度降到零是正常的。如果预读充足但画面仍不流畅，可继续查看硬解状态和丢帧数。

</details>

<details>
<summary><strong>如何检查更新？</strong></summary>

点击片库右上角的 WaveFlow 图标即可手动检查、查看更新日志或关闭自动更新。

安装版连接或恢复媒体源后，每 6 小时检查一次。新版会在后台下载并验证签名。右上角出现 **有更新** 后，点击才会重启安装。播放时不会弹窗或自动重启。

</details>

<details>
<summary><strong>哪些数据会离开这台电脑？</strong></summary>

- 飞牛影视、Emby 和 Jellyfin 会收到对应影片的播放进度。来源凭据保存在系统凭据库中。
- 在线字幕搜索会向字幕服务发送片名或影视编号、季集号。只使用内嵌或本地字幕时，无需在线搜索。
- 开启 TMDB 刮削会查询影片信息。启用 IntroDB 社区标记后，在服务器缺少标记时会查询对应影片的片段信息。检查更新时会访问 GitHub Releases。

</details>

## 参与开发

桌面端使用 Tauri 2、Vue 和 Rust，播放核心位于 [waveflow-core](crates/waveflow-core)。前端任务由 Turborepo 管理。

<details>
<summary><strong>在 Windows 上从源码运行</strong></summary>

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
| `pnpm test:update` | 使用临时密钥构建两版独立安装包，验证错误签名、缓存损坏、静默下载、重启及配置保留 |
| `pnpm package:windows` | 使用与内置公钥匹配的 `TAURI_SIGNING_PRIVATE_KEY` 生成安装包、签名、SHA-256 和更新清单 |

[Windows 工作流](.github/workflows/windows.yml) 在推送到 main 时执行完整升级测试。发版前同步 Tauri 和 Rust 版本，补充 [更新日志](CHANGELOG.md)，再推送对应的 `vX.Y.Z` 标签。核对草稿中的四个附件后，将其公开为 Latest，客户端才能获取更新。

更新包签名用于客户端验签，不等同于 Windows Authenticode 签名。请勿提交私钥。

</details>

遇到问题时，请在 [Issues](https://github.com/928422955/WaveFlow/issues) 附上应用版本、Windows 版本、媒体源类型和复现步骤。请移除服务器地址、账号、令牌及私人文件路径。
