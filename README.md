<div align="center">

<img src=".github/readme/waveflow.png" alt="" width="80" height="80" />

# WaveFlow

**在 Windows 上浏览 NAS 片库，用本机显卡播放原片。**

飞牛影视 · Emby · Jellyfin · WebDAV · 本地目录

[![Windows x64 下载](https://img.shields.io/github/v/release/928422955/WaveFlow?label=Windows%20x64&color=fa914d&style=flat-square)](https://github.com/928422955/WaveFlow/releases/latest)
[![Windows 构建与升级测试](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml/badge.svg?branch=main)](https://github.com/928422955/WaveFlow/actions/workflows/windows.yml)

### [下载 Windows 最新版 ↓](https://github.com/928422955/WaveFlow/releases/latest) &nbsp; · &nbsp; [更新日志](CHANGELOG.md) &nbsp; · &nbsp; [反馈问题](https://github.com/928422955/WaveFlow/issues)

<a href=".github/readme/home.png"><img src=".github/readme/home.png" width="100%" alt="WaveFlow 首页：从上次暂停的电影继续播放，或浏览收藏和未观看的影片" /></a>

<sub>Windows x64 开发预览版 · 简体中文 / 繁體中文 / English · 界面使用演示片库</sub>

</div>

## 第一次播放

下载并运行 [WaveFlow v0.1.0 · Windows x64 安装包](https://github.com/928422955/WaveFlow/releases/download/v0.1.0/WaveFlow_0.1.0_x64-setup.exe)（53 MB）。安装包已包含 libmpv，无需另装播放器或解码包。

- **已有媒体服务器**：点左下角 **＋**，选择飞牛影视、Emby 或 Jellyfin，填写服务地址并登录。飞牛请使用影视兼容服务地址，通常是 `8005` 端口。
- **影片放在文件夹里**：选择本地目录或 WebDAV。已有的 NFO 可以直接读取，也可以按来源开启 TMDB 刮削。
- **只想看一个文件**：把视频拖进窗口即可播放。一次拖入多个文件，会按顺序加入临时队列。

## 从片库到播放器

<table>
<tr>
<td width="42%" valign="middle">

### 从海报挑一部电影

按类型、评分或观看状态浏览。橙色进度条标出看了一半的影片，海报下方可以直接看到年份、片长和评分。

想找特定影片？按 <kbd>Ctrl</kbd> + <kbd>K</kbd> 搜索已浏览或已索引的内容。

</td>
<td width="58%">
<a href=".github/readme/movies.png"><img src=".github/readme/movies.png" width="100%" alt="电影海报墙，显示评分、片长、类型和播放进度" /></a>
</td>
</tr>
<tr>
<td valign="middle">

### 接着上次那一集

打开剧集就能看到上次停在哪一集、还剩多久。点 **继续播放** 回到暂停处，或展开季列表换一集。

飞牛影视、Emby 和 Jellyfin 默认同步播放进度。本地目录和 WebDAV 的进度保存在这台电脑上。

</td>
<td>
<a href=".github/readme/series.png"><img src=".github/readme/series.png" width="100%" alt="剧集详情：第一季第三集暂停在 22:18，底部可按缩略图选集" /></a>
</td>
</tr>
</table>

### 字幕跟着影片找

播放时按 <kbd>S</kbd> 打开 **音轨与字幕**。搜索会自动带入片名、季和集，再按语言筛选；只有识别有误时才需要改词。已有字幕文件也可以直接拖入。

希望缺字幕时自动查找？在 **样式与同步** 中开启 **自动匹配在线字幕**。这项功能默认关闭。

### 原片在本机解码

WaveFlow 通过 libmpv 播放原片，在兼容设备上使用 D3D11VA 硬件解码。按 <kbd>Shift</kbd> + <kbd>I</kbd> 查看解码器、帧率、码率、音画偏差和缓冲情况。

遇到卡顿时，可以对照看两个数：**拉取速度**是每秒读入的数据量，**缓冲速度**是每秒读入的影片时长。缓存已满时，拉取速度降到零是正常的。

> **当前限制** · 飞牛支持原画直放和切换片库中已有的文件版本，暂不支持请求服务器实时转码切换码率。当前仅提供 Windows x64 安装包。

## 使用指南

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
<summary><strong>如何检查更新？</strong></summary>

点击片库右上角的 WaveFlow 图标即可手动检查、查看更新日志或关闭自动更新。

安装版连接或恢复媒体源后，每 6 小时检查一次。新版会在后台下载并验证签名。右上角出现 **有更新** 后，点击才会重启安装。播放时不会弹窗或自动重启。

</details>

<details>
<summary><strong>哪些数据会离开这台电脑？</strong></summary>

- 飞牛影视、Emby 和 Jellyfin 会收到对应影片的播放进度。来源凭据保存在系统凭据库中。
- 在线字幕搜索会向字幕服务发送片名或影视编号、季集号。只使用内嵌或本地字幕时，无需在线搜索。
- 开启 TMDB 刮削会查询影片信息。检查更新时会访问 GitHub Releases。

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
