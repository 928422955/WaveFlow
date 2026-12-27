<h1 align="center">
  <img src="apps/desktop/src-tauri/icons/icon.ico" alt="" width="64" valign="middle" /> WaveFlow
</h1>

<p align="center">
  <img alt="Windows x64" src="https://img.shields.io/badge/Windows-x64-363639?style=flat" />
  <img alt="Tauri 2" src="https://img.shields.io/badge/Tauri-2-363639?style=flat" />
  <img alt="libmpv" src="https://img.shields.io/badge/playback-libmpv-363639?style=flat" />
  <img alt="Developer preview" src="https://img.shields.io/badge/status-preview-FFB16F?style=flat" />
</p>

<h2 align="center">片库留在 NAS，原片交给电脑播放。</h2>

<p align="center">从海报墙选片，接着手机上的进度看。缺字幕时，播放器已经替你填好了片名和集数。</p>

<h3 align="center">
  <a href="#快速开始">在 Windows 上运行</a> &nbsp;·&nbsp;
  <a href="CHANGELOG.md">更新日志</a> &nbsp;·&nbsp;
  <a href="https://github.com/928422955/WaveFlow/actions/workflows/windows.yml">Windows 构建</a>
</h3>

## 从选片到播放

| 想做什么 | 怎么用 |
| --- | --- |
| 接入已有片库 | 连接飞牛 NAS、Emby、Jellyfin、WebDAV 或本地目录。优先读取 NFO，也可按来源开启 TMDB。 |
| 接着看 | 从首页选择「继续观看」。飞牛、Emby 和 Jellyfin 默认同步进度，本地与 WebDAV 记录在这台电脑上。 |
| 找到这一集的字幕 | 按 `S` 搜索，自动带入片名和季集，按语言筛选。也可以拖入字幕文件。 |
| 临时放一部电影 | 直接把视频拖进窗口，不需要导入整个目录。 |

### 原画播放，读得懂的播放信息

画面由本机 **libmpv** 解码，支持在兼容的 Windows 设备上使用 D3D11VA 硬解。按 `I` 看简要信息，按 `Shift + I` 看详细参数。

- **拉取速度**看每秒读到了多少数据；**缓冲速度**看每秒多读了几秒影片。缓存已满时，拉取速度可以降到零。
- **影片版本**指片库里已有的不同文件。飞牛原画播放可用，WaveFlow 的飞牛服务端转码切档还没接通。

## 快速开始

目前从源码运行。需要 Windows x64、Visual Studio C++ 构建工具及 Windows SDK、WebView2、Rust MSVC、Node.js 24 和 pnpm 10.12.4。

```powershell
git clone https://github.com/928422955/WaveFlow.git
cd WaveFlow
pnpm install --frozen-lockfile
pnpm setup:mpv
pnpm dev
```

`setup:mpv` 使用系统的 `curl.exe` 和支持 7z 的 `tar.exe`，下载并校验固定版本的 libmpv，放在本地 `.local` 目录。启动后直接进入片库，点 **添加来源**，或拖入视频临时播放。

<details>
<summary><strong>快捷键</strong></summary>

| 操作 | 按键 |
| --- | --- |
| 搜索已浏览或已索引的内容 | `Ctrl + K` |
| 返回 / 前进 | `Alt + ←` / `Alt + →` |
| 播放 / 暂停 | `Space` |
| 音轨与字幕 / 切换字幕显示 | `S` / `V` |
| 画面设置 / 播放信息 | `Q` / `I` |
| 置顶小窗 / 全屏 | `P` / `F` |
| 取消拖动、收起面板或退出当前模式 | `Esc` |

</details>

<details>
<summary><strong>哪些信息会发给外部服务？</strong></summary>

在线搜索会把片名或影视编号、季集号发给字幕服务，不需要单独填写令牌。自动匹配默认关闭，在「字幕 → 样式与同步」中按需开启。也可以只加载本地字幕。

飞牛、Emby 和 Jellyfin 向对应服务器报告当前播放进度，不批量上传本机历史。来源凭据保存在系统凭据库。

</details>

## 版本与更新

安装版在连接或恢复媒体源后自动检查更新，之后每 6 小时检查一次。发现新版本后在后台下载、校验签名。**右上角出现「有更新」后，点击就会重启安装。** 播放时不弹窗，也不会自动重启。

点击右上角的 WaveFlow 图标可手动检查、查看更新日志或关闭自动下载，无需连接 NAS。安装包和更新清单只从 [正式发布页](https://github.com/928422955/WaveFlow/releases) 获取。尚未发布正式版本时不会提供在线更新。

## 参与开发

Turborepo 管理前端任务，Tauri 2 连接 Vue 和 Rust，播放内核位于 `crates/waveflow-core`。本地运行 `pnpm check` 和 `pnpm test`。桌面端到端测试另需 FFmpeg，运行 `pnpm e2e` 前先退出占用 1420 端口的开发实例。

### Windows 打包与升级测试

- `pnpm test:update`：使用一次性密钥和本机回环服务构建两个测试版本，安装独立的 Windows 测试应用，检查错误签名、后台下载、重启升级、来源保留和手动检查。结束后卸载测试应用。
- `pnpm package:windows`：使用环境变量 `TAURI_SIGNING_PRIVATE_KEY` 生成安装包、签名、SHA-256 和 `latest.json`，输出到 `.local/release`。密钥必须与应用内公钥对应，不能提交到仓库。
- GitHub Actions 在推送到 main 或手动触发时执行完整升级测试；PR 只跑检查和单测。发布前同步 Tauri 版本、Rust 版本和 [更新日志](CHANGELOG.md)。推送对应的 `vX.Y.Z` 标签生成 GitHub Release 草稿，核对附件后再公开。更新签名不等于 Windows Authenticode 签名。

Windows x64 优先，macOS 和 Linux 尚未提供安装包。
