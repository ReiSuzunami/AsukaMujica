<div align="center">

<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/icon-vinyl-dark.png">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/icon-vinyl-light.png">
    <img alt="Asuka Mujica" src="docs/assets/icon-vinyl-light.png" width="112" height="112">
  </picture>
</p>

<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/wordmark-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/wordmark-light.svg">
    <img alt="Asuka Mujica" src="docs/assets/wordmark-light.svg" width="262" height="54">
  </picture>
</p>

<p>
  面向移动平台的开源 <a href="https://github.com/egoist/mygo-music">MyGo Music</a> 音乐播放器客户端（当前仅支持 Android）<br>
  <sub>An open-source mobile client for MyGo Music (currently Android only) with pluggable sources, synced lyrics, offline downloads &amp; native Material 3 motion.</sub>
</p>

<p>
  <a href="https://github.com/ReiSuzunami/AsukaMujica/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/ReiSuzunami/AsukaMujica/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://github.com/ReiSuzunami/AsukaMujica/releases"><img alt="Download APK" src="https://img.shields.io/badge/Download-APK-2B2538?style=flat&logo=github&logoColor=white"></a>
  <a href="https://github.com/ReiSuzunami/AsukaMujica/releases"><img alt="Android 7.0+" src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat&logo=android&logoColor=white"></a>
  <a href="https://github.com/egoist/mygo-music"><img alt="MyGo Music Plugins" src="https://img.shields.io/badge/Plugins-MyGo%20Music-5B4B8A?style=flat"></a>
  <a href="LICENSE"><img alt="License: AGPL-3.0" src="https://img.shields.io/badge/License-AGPL--3.0-E6324B?style=flat"></a>
</p>

<p>
  <a href="https://github.com/ReiSuzunami/AsukaMujica/releases">下载安装</a> ·
  <a href="CONTRIBUTING.md">参与开发</a> ·
  <a href="docs/ARCHITECTURE.md">架构设计</a> ·
  <a href="docs/SHARE_GUIDE.md">分享指南</a> ·
  <a href="docs/SHARE_SERVICE_API.md">分享服务规范</a> ·
  <a href="docs/LISTEN_TOGETHER.md">一起听规范</a>
</p>

</div>

---

## 功能亮点 / Highlights

- **插件化音源**：兼容 MyGo Music 插件生态，可从社区目录一键安装或导入本地 `.zip` 插件，自由切换多个音乐源。
- **原生质感与动效**：支持 Android 莫奈动态取色、随专辑封面流动的氛围背景、紧凑 / 舒展双风格同步歌词、MiniPlayer 跟手横滑切歌与多款可选桌面图标（默认黑胶图标随系统深浅色自动切换）。
- **跨音源分享与一起听（实验性）**：一键生成不绑定平台的无状态分享链接，打开或粘贴即可跨源匹配播放（详见 [跨音源音乐分享使用指南](docs/SHARE_GUIDE.md)）；另提供无需账号的点对点「一起听」实验性功能。
- **后台播放与离线下载**：支持锁屏与通知栏媒体控制、歌单与队列管理、自定义目录离线下载与离线音乐库。
- **本地优先与隔离**：纯本地运行，无追踪统计；不同音源插件的登录会话与缓存彼此隔离，切换账号或卸载插件不残留历史数据。

---

## 下载与使用 / Download & Quick Start

1. 前往 [Releases](https://github.com/ReiSuzunami/AsukaMujica/releases) 下载最新版 `.apk` 安装包（要求 Android 7.0 及以上）。
2. 打开应用，点击首页 **添加音乐源**（或进入 **应用设置 → 音乐音源**）。
3. 从社区目录安装或本地导入兼容的 MyGo Music 音源插件，即可开始发现与播放音乐。

> 本应用本身不内置或提供任何音乐内容，所有音源能力均由用户自行安装的插件提供。

---

## 参与开发 / Development

关于本地环境配置、源码编译、测试矩阵、发布签名与架构设计，请查阅：

- [CONTRIBUTING.md](CONTRIBUTING.md) — 构建、测试与发布指南
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — 架构与安全设计说明
- [docs/SHARE_GUIDE.md](docs/SHARE_GUIDE.md) — 跨音源音乐分享使用指南（打开、粘贴匹配、开启直达与自定义节点）
- [docs/SHARE_SERVICE_API.md](docs/SHARE_SERVICE_API.md) — 无状态分享服务接口规范与多环境自建指南（附 [`share-worker/`](share-worker/README.md) 参考实现）
- [docs/LISTEN_TOGETHER.md](docs/LISTEN_TOGETHER.md) — 「一起听（实验性）」点对点协议与架构规范（附 [`jam-worker/`](jam-worker/README.md) 信令自建指南）
- [go/mygo-bridge/cmd/lt-mcp/README.md](go/mygo-bridge/cmd/lt-mcp/README.md) — 一起听无头 MCP 接入指南（实验性功能，支持外部程序与 LLM 接入）

---

## 致谢与协议 / Credits & License

- 插件协议与项目灵感：[egoist/mygo-music](https://github.com/egoist/mygo-music)（AGPL-3.0）
- 跨平台原生界面框架：[egoist/asuka](https://github.com/egoist/asuka)
- 嵌入式插件运行时：[MoeForge/moejs](https://github.com/MoeForge/moejs)
- 内置字体：Shippori Mincho、UnifrakturMaguntia（SIL OFL 1.1，详见 `assets/fonts/`）

本项目以 **GNU AGPL-3.0** 协议开源，详见 [LICENSE](LICENSE)。
