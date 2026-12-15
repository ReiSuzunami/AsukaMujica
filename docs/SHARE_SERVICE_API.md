# Asuka Mujica 无状态分享服务接口规范（Share Service API v2）

本文档定义了 **Asuka Mujica**「无状态音乐分享链接服务」的完整 HTTP 接口、安全边界、客户端唤起协议、缓存建议与多环境参考示例。

任何个人、社区或自托管用户均可依据本规范，在 **任意环境**（VPS、Docker、Node.js、Go、Python、Nginx/Caddy、Cloudflare Workers、Vercel、Deno 等）实现并部署兼容的分享服务。用户只需在客户端 **应用设置 → 分享 → 分享链接服务** 中填入对应 HTTPS 地址即可切换，**无需重新编译 APK**。

> **v2（不兼容 v1）**：分享链接改为 `<base>/s/<code>`，曲目信息编码在路径里（见 §3.1），v1 的 `<base>/s?title=...` 与 `asuka-mujica://share?title=...` 已停用。自建 v1 服务需按 §3 更新后才能与新版客户端配合。

> 仓库内置了零依赖的 Cloudflare Workers 完整参考实现：[`share-worker/`](../share-worker/README.md)。

---

## 1. 设计原则与合规分层

### 1.1 核心边界
- **完全无状态**：无需数据库，不存储曲目、用户或分享历史；曲目元信息全部编码在 URL 路径的分享码里。
- **仅做搜索引用，不托管内容**：落地页只展示曲目文字、社交预览卡片（Open Graph）和客户端唤起按钮；**严禁提供音频试听、流代理或下载音频**。
- **跨音源 & 隐私脱敏**：链接只携带纯曲目元信息（歌名、歌手、专辑、时长），**禁止**在链接中携带插件 ID、平台曲目 ID、封面图床 URL 或外部重定向 URL。

### 1.2 最小实现 vs 增强能力

如果你只想在自己的环境里快速搭一个可用节点，只需实现 **MUST（必需）** 项即可被 Asuka Mujica 客户端完整识别：

| 级别 | 能力 | 说明 |
| --- | --- | --- |
| **MUST** | `GET` / `HEAD <base>/s/<code>` | 解码分享码并清洗歌名、歌手、专辑、时长，忽略 Query 参数，返回转义后的 UTF-8 HTML |
| **MUST** | 合法状态码与基础安全头 | 分享码无效返回 `400` + `no-store`；非 `GET`/`HEAD` 返回 `405`；未知路径返回 `404`；输出 `CSP` / `nosniff` / `noindex` |
| **MUST** | 手动点击唤起链接 | Android UA 输出 `intent://share/<code>...`（带自身回退 URL），其他 UA 输出 `asuka-mujica://share/<code>`；禁止自动跳转 |
| **SHOULD** | Open Graph 卡片 + `<base>/og-default.png` | 提供静态 PNG 默认封面（建议 512×512）与 `og:*` / `twitter:*` 标签，保证 Telegram / Discord / 微信 / QQ 正常出卡片 |
| **SHOULD** | 微信内置浏览器引导 + 响应缓存 | 检测到 `MicroMessenger` 时提示右上角浏览器打开；按本规范配置缓存策略 |
| **OPTIONAL** | 公开曲库封面查询 | 服务端按元信息查询公开目录封面（仅放行白名单 HTTPS 图床并设总超时预算与双层缓存） |
| **OPTIONAL** | i18n、深浅色适配、子路径、Favicon | 按 `?lang` / `Accept-Language` 切换中英文，支持子路径挂载（如 `/music`）与浅/深色 Favicon |
| **OPTIONAL** | `/.well-known/assetlinks.json` | 仅自签 APK 域名需要；面向官方 APK 的第三方服务**无需**提供 |

---

## 2. Base URL 规则与端点总览

### 2.1 Base URL 合法性约束（客户端校验规则）

用户在客户端填写的 `<base>` 为不含尾部 `/` 与 `/s` 的 HTTPS 基础地址，支持根域名与子路径部署：

| 输入示例 | 客户端规范化结果 | 是否通过 | 说明 |
| --- | --- | --- | --- |
| `https://share.asuka-mujica.rei.ci` | `https://share.asuka-mujica.rei.ci` | 通过 | 官方默认根域名 |
| `https://share.example.com/s/` | `https://share.example.com` | 通过 | 自动剥离末尾 `/s` 与斜杠 |
| `https://example.com:8443/music/s` | `https://example.com:8443/music` | 通过 | 支持非 443 端口与子路径（443 自动省略） |
| `https://example.com/label..archive/` | `https://example.com/label..archive` | 通过 | 允许段名中含 `..`（非单独点段） |
| `http://share.example.com` | 拒绝 | 拒绝 | 必须使用 `https://` |
| `https://localhost` | 拒绝 | 拒绝 | 主机名必须包含点号（FQDN） |
| `https://user:pass@share.example.com` | 拒绝 | 拒绝 | 禁止凭据 `@` |
| `https://share.example.com/s?x=1` | 拒绝 | 拒绝 | 禁止 Query `?` 或 Fragment `#` |
| `https://share.example.com/music/..` | 拒绝 | 拒绝 | 禁止 `.` / `..` 路径遍历段 |
| `https://share.example.com/music/%2e%2e` | 拒绝 | 拒绝 | 禁止百分号编码点段、非法 `%XX`、`%2f`、`%5c` |

> **前后端路径段一致原则**：服务端若支持 `BASE_PATH` 子路径配置，应使用与上表一致的路径段校验逻辑——允许合法段名（如 `/label..archive`），拒绝空段、`.`、`..`、编码点段（`%2e` / `%2e%2e`）、编码分隔符（`%2f` / `%5c`）及非法百分号转义。

### 2.2 端点总览

| 方法 | 路径 | 必需性 | 用途 |
| --- | --- | --- | --- |
| `GET` / `HEAD` | `<base>/s/<code>`（`/s/` 与 `<code>` 均不区分大小写，容许末尾 `/`） | **MUST** | 分享落地页、Open Graph 预览卡片与客户端唤起入口 |
| `GET` / `HEAD` | `<base>/og-default.png` | **SHOULD** | 静态默认位图封面（PNG/JPEG/WebP，禁止 SVG） |
| `GET` / `HEAD` | `<base>/` | OPTIONAL | 服务首页 / 简介页 |
| `GET` / `HEAD` | `<base>/favicon.ico`、`/favicon-light.png`、`/favicon-dark.png` | OPTIONAL | 浏览器标签页图标（支持深浅色媒体查询） |
| `GET` / `HEAD` | `/.well-known/assetlinks.json` | OPTIONAL | Android App Links 校验文件（必须挂在域名根目录） |
| 非 `GET`/`HEAD` | 任意路径 | **MUST** | 返回 `405 Method Not Allowed` + `Allow: GET, HEAD` |
| 其他路径 | 未定义路径 | **MUST** | 返回 `404 Not Found` + `X-Robots-Tag: noindex, nofollow` |

> `HEAD` 请求必须返回与 `GET` 完全一致的状态码与响应头，且响应体为空。

---

## 3. 核心接口：`GET / HEAD <base>/s/<code>`

### 3.1 分享码格式与清洗规则

分享码是一个 UTF-8 字符串的 **RFC 4648 Base32**（字母表 `A-Z 2-7`，不加 `=` 填充，大小写均可）：

```text
title ␟ artist ␟ seconds            （无专辑）
title ␟ artist ␟ seconds ␟ album    （有专辑）
```

`␟` 是分隔符 `U+001F`；`artist`、`seconds` 没有值时留空，但分隔符保留。例如「春日影 / MyGO!!!!! / 309 秒 / 迷跡波」：

```text
https://share.asuka-mujica.rei.ci/s/42mklzuxuxs33mi7jv4uotzbeeqscii7gmydsh7ix636rn5b42z2e
```

| 字段 | 必填 | 清洗与上限 | 说明 |
| --- | --- | --- | --- |
| `title` | **是** | ≤ 80 个 Unicode 码点 | 曲目名称 |
| `artist` | 否 | ≤ 60 个 Unicode 码点 | 歌手名称（多歌手用逗号等分隔为单个文本） |
| `seconds` | 否 | `1..86400`（不超过 9 位的纯数字秒数） | 曲目时长；非法值（含带符号的 `+7`）视为未提供，`> 86400` 截断为 `86400` |
| `album` | 否 | ≤ 80 个 Unicode 码点 | 专辑名称 |

Query 参数中只有可选的 `?lang=`（`zh` / `zh-*` / `en` / `en-*`）有意义，用于覆盖界面语言。

**解码要求（MUST）**，任一项不满足即视为无效分享码：
1. 只含 `A-Z a-z 2-7`，长度 `1..1536`，且长度模 8 不为 `1`、`3`、`6`（这些长度不对应任何字节串）；
2. 解码结果是合法 UTF-8（不得用 `U+FFFD` 替换后继续）；
3. 恰好 3 段或 4 段，且 `title` 清洗后非空。

**规范化要求（MUST）**：
1. `og:url`、复制链接、客户端唤起链接与缓存键一律使用**清洗后重新编码的小写分享码**，不要直接回显请求里的原文。
2. **忽略所有未知 Query 参数**：`utm_*`、`cover`、`redirect`、`next`、`url`、`fallback` 等绝不进入 HTML、`og:url`、客户端唤起链接或缓存键。
3. **文本清洗管道**（客户端编码前与服务端解码后均执行）：
   - 将 `\r`、`\n`、`\t`、全角空格 `U+3000` 替换为空格；
   - 删除 C0/C1 控制字符（`0x00–0x1F`、`0x7F–0x9F`，含分隔符本身）与 Unicode 双向控制字符（`U+202A–U+202E`、`U+2066–U+2069`）及 `U+FEFF`；
   - 剥离内嵌的 `http://...` / `https://...` URL 文本（防止文案注毒与钓鱼链接）；
   - 合并连续空白并 `trim()`，按 Unicode 码点数（而非 UTF-16 长度或字节数）截断至上限。

### 3.2 HTTP 状态码

| 状态码 | 条件 | 响应头与行为 |
| --- | --- | --- |
| `200 OK` | 分享码有效 | 返回 UTF-8 HTML 落地页；缓存策略见第 4 节 |
| `400 Bad Request` | `/s`、`/s/` 或 `/s/<code>` 的分享码缺失或无效 | 返回提示 HTML（建议提示更新应用后重新分享），`Cache-Control: no-store`，禁止写入缓存 |
| `404 Not Found` | 未定义路径 | 返回纯文本 `Not Found`，`X-Content-Type-Options: nosniff`，`X-Robots-Tag: noindex, nofollow` |
| `405 Method Not Allowed` | 非 `GET` / `HEAD` | 返回纯文本 `Method Not Allowed`，`Allow: GET, HEAD` |

### 3.3 安全响应头（MUST）

所有 HTML 响应（`200` / `400`）必须输出以下安全头：

```http
Content-Type: text/html; charset=utf-8
Vary: User-Agent, Accept-Language
X-Robots-Tag: noindex, nofollow
X-Content-Type-Options: nosniff
Referrer-Policy: no-referrer
Content-Security-Policy: default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; script-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'
```

- 如需内联小脚本（例如「复制链接」与 `#not-installed` 提示展开），将 `script-src` 设为 `'sha256-<base64_digest>'`，**严禁**使用 `script-src 'unsafe-inline'`。
- 如启用外部公开曲库封面查询，仅将受信任图床域名加入 `img-src` 白名单（例如 `img-src 'self' https://*.dzcdn.net https://*.mzstatic.com https://i.scdn.co`），严禁放开 `img-src https:`。
- HTML `<head>` 同步声明 `<meta name="robots" content="noindex,nofollow">`。
- 所有动态文本插入 HTML 文本节点或属性值前**必须**转义 `& < > " '`。

### 3.4 语言选择与 Open Graph 预览规范（SHOULD）

语言解析优先级（参考实现支持 `zh-CN` 与 `en`，第三方可扩展更多语言）：
1. 显式 `?lang=` 参数；
2. HTTP `Accept-Language` 请求头：按 `q` 权重降序挑选最佳受支持语言；`q` 值须严格匹配 `^(0(\.\d{1,3})?|1(\.0{1,3})?)$`，非法权重项应跳过；
3. 无 `Accept-Language`（常见于聊天爬虫）时按曲目文字启发式判断：含 CJK/假名选 `zh-CN`，否则选 `en`。

Open Graph / Twitter Card 推荐标签：

```html
<meta property="og:type" content="music.song">
<meta property="og:site_name" content="Asuka Mujica">
<!-- zh-CN 自然句（无点号 ·、无括号，时长采用 1m20s，不重复与曲名同名的单曲专辑） -->
<meta property="og:title" content="一起听《春日影》">
<meta property="og:description" content="MyGO!!!!! 演唱，收录于《迷跡波》，时长 4m16s">
<!-- en 自然句示例：
<meta property="og:title" content="Listen to “Blinding Lights” Together">
<meta property="og:description" content="By The Weeknd, from After Hours, 3m20s">
-->
<meta property="og:image" content="<cover_or_default_png_url>">
<meta property="og:url" content="<canonical_self_url>">
<meta name="twitter:card" content="summary">
<meta name="twitter:title" content="<og:title>">
<meta name="twitter:description" content="<og:description>">
<meta name="twitter:image" content="<og:image>">
```

- `og:image` **必须**为位图（PNG / JPEG / WebP），不得使用 SVG，也绝不可来自请求 Query。
- 时长格式化建议：`< 60s` 输出 `45s`；整分钟输出 `3m`；常规输出 `4m16s`；`>= 1h` 输出 `1h05m` 或 `1h05m12s`。

### 3.5 客户端唤起协议（App Handoff，MUST）

主按钮（中文推荐「打开 Asuka Mujica 一起听」，英文「Open Asuka Mujica to Listen」）**必须仅由用户点击触发**（严禁 `<meta http-equiv="refresh">` 或页面加载时自动修改 `location.href`）。根据 `User-Agent` 生成不同链接：

1. **Android 浏览器（`User-Agent` 匹配 `/Android/i`）**：
   ```text
   intent://share/<code>#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=<rfc3986_encoded_fallback_url>;end
   ```
   - `fallback_url` **必须**是规范化的当前落地页自身（建议追加 `#not-installed` 锚点，以便未安装应用回退时在页内展示下载提示），**严禁**取自任何请求参数，杜绝开放重定向。

2. **非 Android 浏览器 / 通用回退**：
   ```text
   asuka-mujica://share/<code>
   ```

3. **微信内置浏览器（`User-Agent` 匹配 `/MicroMessenger/i`）**：
   - 微信会拦截自定义 Scheme 与 `intent://`，页面顶部应展示清晰提示：引导用户点击右上角「在浏览器中打开」后再点主按钮，或点击「复制链接」后粘贴到 Asuka Mujica 搜索框。

4. **应用下载链接**：
   - 若页面提供「下载应用」按钮，建议指向官方 GitHub Releases（`https://github.com/ReiSuzunami/AsukaMujica/releases/latest`）或可信发布页，且不要从请求参数动态读取。

> **免重打包机制**：官方 APK 仅对官方域名声明了 Android App Links（`autoVerify="true"`，匹配 `/s/` 与 `/S/` 开头的路径）。第三方服务无需提供 `assetlinks.json`，也无需重新编译 APK——用户点击第三方分享链接后，在浏览器打开落地页，点击主按钮即可通过 `intent://` / `asuka-mujica://share/<code>` 直接唤起官方 APK；亦可直接把链接粘贴到应用搜索框解析。

---

## 4. 封面查询与双层缓存规范（SHOULD / OPTIONAL）

如果服务启用了可选的公开音乐目录封面查询（如参考实现中的 Deezer + iTunes + 可选 OAuth 目录），应遵循以下边界：

1. **Layer 1：规范化 HTML 缓存**
   - 缓存键必须包含：**同源 origin + 规范化 `basePath` + 解析后的 `locale` + 粗粒度 UA 分桶（`android` / `wechat-android` / `wechat-other` / `other`）+ 规范化分享码 + 封面开关 + 下载地址（`GITHUB_RELEASES_URL`）**。
   - **分级 TTL**：
     - 封面命中，或关闭封面查询时：可长缓存 **7 天**（`public, max-age=604800, s-maxage=604800`）。
     - 启用封面查询且**所有被查目录均确认无结果**时：页面 TTL 收敛至 **≤ 6 小时**（`public, max-age=21600, s-maxage=21600`），与负缓存一致。
     - 任一上游目录出现临时故障（`429`、5xx、超时、网络异常、或类似 Deezer 返回 HTTP 200 但响应体含 `{"error": ...}` 配额错误）且未命中封面时：**必须**返回 `Cache-Control: no-store` 且**不得写入任何缓存**，立即降级为 `<base>/og-default.png`。
   - 若在 Cloudflare Workers 上使用 `caches.default`，合成缓存键 URL 的主机名必须归属当前 Zone（如 `<origin>/__cache/page/...`，对外路由返回 `404`），切勿使用 `cache.internal` 等虚拟域名。

2. **Layer 2：封面结果缓存与超时预算**
   - 缓存键：`sha256(norm(title) + "|" + norm(artist) + "|" + norm(album) + "|" + durKey)`。有专辑名时按专辑区分不同发行版；无专辑名且提供有效时长时将时长纳入 `durKey`，防止同名同歌手不同时长版本串用封面。
   - **共享总超时预算**：所有上游查询共享同一个总截止时间（建议 **≤ 3 秒**，确保在 Telegram / Discord / 微信 约 5 秒爬虫超时内返回），且超时中断必须贯穿到响应体（`res.json()`）读取完成；建议多目录并发查询、按优先级取结果。
   - **安全白名单与匹配**：仅放行固定 HTTPS 图床白名单（禁止凭据、自定义端口及非白名单域名）；跨语种别名兜底仅在查询词与候选存在真实文字系统差异（如 CJK ↔ Latin）时启用，禁止仅凭「只返回 1 条结果」放宽校验。
   - 命中缓存 **7 天**，确认无结果负缓存 **6 小时**，临时故障不缓存。

---

## 5. 客户端约定

### 5.1 分享文案格式
客户端点击「分享」生成的标准两行文案如下（不含封面 URL、插件 ID、曲目 ID）：

```text
春日影 — MyGO!!!!!
https://share.asuka-mujica.rei.ci/s/42mklzuxuxs33mi7jv4uotzbeeqscii7gmydsh7ix636rn5b42z2e
```

- 无歌手时第一行仅输出 `<title>`。
- 用户在 **应用设置 → 分享 → 分享链接服务** 配置 `<custom_base>` 后，第二行自动替换为 `<custom_base>/s/<code>`。

### 5.2 客户端解析与匹配行为
- **深链唤起**：`asuka-mujica://share/<code>` 与官方域名 `/s/<code>` 直接关闭播放页/设置页并退回「搜索」根页，展示居中解析弹窗（实时进度条显示各音源进度），在「单曲 + 全部可搜音源」检索。
- **搜索框粘贴兜底**：支持粘贴任意兼容本规范的第三方 HTTPS 分享链接（`https://<任意主机>[/<前缀>]/s/<code>`）或整段分享文案（自动提取独立 URL token，忽略前后附言），且不会将分享链接发送给音源联想补全（`suggest`）接口。
- **严格播放确认**：仅当音源具备播放能力（`stream` 或 `remotePlay`）且歌名、歌手集合、专辑与时长（`≤ 3s`）全部一致时归类为精确匹配，部分一致归类为疑似匹配；无论哪种情况都由用户确认后再播放，**永不自动开播**。

### 5.3 歌词卡片二维码
歌词分享卡片上的二维码指向同一个落地页，写法有两点不同，目的都是减少码点、方便识别：

```text
HTTPS://SHARE.ASUKA-MUJICA.REI.CI/S/4WSJZ2EIVIP6NGE74WYZDZFZSDSZXIQ7GIZDQ
```

- **全大写**：整条 URL 落在 QR 字母数字模式（数字、大写字母与 ` $%*+-./:`）内，所以服务端必须接受大写的 `/S/` 与分享码。使用 `<custom_base>` 时地址保持原样（路径可能区分大小写），只有分享码大写。
- **不含专辑**：扫码打开后按歌名、歌手、时长匹配，由用户确认播放。
- 歌名与歌手过长（超过 49×49 模块）时码点太细、难以识别，卡片不放二维码。

---

## 6. 多环境最小参考实现

以下示例均为可直接运行的最小合规服务端（实现全部 **MUST** 要求 + 基础 Open Graph 文字标签；不含 `og:image` 与 `/og-default.png`，需要预览图时按 §3.4 自行补充），按你的部署环境任选其一扩展即可。

### 6.1 Node.js（零依赖 `node:http`，Node 18+）

```js
import http from "node:http";

const PORT = Number(process.env.PORT || 8787);
const BASE_URL = (process.env.BASE_URL || "https://share.example.com").replace(/\/+$/, "");
const DOWNLOAD_URL = "https://github.com/ReiSuzunami/AsukaMujica/releases/latest";

const escapeHtml = (s) =>
  s.replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

function cleanField(raw, maxCp) {
  if (!raw) return "";
  const s = raw
    .replace(/[\r\n\t\u3000]/g, " ")
    .replace(/[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069\ufeff]/g, "")
    .replace(/https?:\/\/[^\s<>"')\]}]*/gi, " ")
    .replace(/\s+/g, " ")
    .trim();
  return Array.from(s).slice(0, maxCp).join("").trim();
}

const ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";

function encodeCode(fields) {
  let bits = "";
  for (const b of Buffer.from(fields.join("\x1f"), "utf8")) bits += b.toString(2).padStart(8, "0");
  return bits.replace(/.{1,5}/g, (g) => ALPHABET[parseInt(g.padEnd(5, "0"), 2)]);
}

function parseCode(raw) {
  if (!/^[a-z2-7]{1,1536}$/i.test(raw) || [1, 3, 6].includes(raw.length % 8)) return null;
  let bits = "";
  for (const ch of raw.toLowerCase()) bits += ALPHABET.indexOf(ch).toString(2).padStart(5, "0");
  const bytes = Uint8Array.from(bits.match(/.{8}/g) || [], (g) => parseInt(g, 2));
  let fields;
  try {
    fields = new TextDecoder("utf-8", { fatal: true }).decode(bytes).split("\x1f");
  } catch {
    return null;
  }
  if (fields.length !== 3 && fields.length !== 4) return null;
  const title = cleanField(fields[0], 80);
  if (!title) return null;
  const artist = cleanField(fields[1], 60);
  const seconds = /^\d{1,9}$/.test(fields[2]) ? Math.min(86400, Number(fields[2])) : 0;
  const album = cleanField(fields[3], 80);
  const code = encodeCode([title, artist, seconds || "", ...(album ? [album] : [])]);
  return { title, artist, album, seconds, code };
}

http.createServer((req, res) => {
  if (req.method !== "GET" && req.method !== "HEAD") {
    res.writeHead(405, { Allow: "GET, HEAD", "Content-Type": "text/plain; charset=utf-8" });
    return res.end(req.method === "HEAD" ? "" : "Method Not Allowed");
  }
  const url = new URL(req.url || "/", BASE_URL);
  const route = /^\/s(?:\/([^/]*))?\/?$/i.exec(url.pathname);
  if (!route) {
    res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8", "X-Robots-Tag": "noindex, nofollow" });
    return res.end(req.method === "HEAD" ? "" : "Not Found");
  }
  const meta = parseCode(route[1] || "");
  const headers = {
    "Content-Type": "text/html; charset=utf-8",
    Vary: "User-Agent, Accept-Language",
    "X-Robots-Tag": "noindex, nofollow",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy":
      "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; script-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
  };
  if (!meta) {
    res.writeHead(400, { ...headers, "Cache-Control": "no-store" });
    return res.end(req.method === "HEAD" ? "" : "<!doctype html><meta name=robots content=noindex,nofollow><p>Invalid share link</p>");
  }
  const ua = String(req.headers["user-agent"] || "");
  const selfUrl = `${BASE_URL}/s/${meta.code}`;
  const isAndroid = /Android/i.test(ua);
  const isWeChat = /MicroMessenger/i.test(ua);
  const openHref = isAndroid
    ? `intent://share/${meta.code}#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=${encodeURIComponent(`${selfUrl}#not-installed`)};end`
    : `asuka-mujica://share/${meta.code}`;

  const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex,nofollow">
<meta property="og:type" content="music.song">
<meta property="og:site_name" content="Asuka Mujica">
<meta property="og:title" content="${escapeHtml(`一起听《${meta.title}》`)}">
<meta property="og:description" content="${escapeHtml(meta.artist || "打开 Asuka Mujica 搜索这首曲目")}">
<meta property="og:url" content="${escapeHtml(selfUrl)}">
<title>${escapeHtml(meta.title)} - Asuka Mujica</title></head><body>
${isWeChat ? "<p>请点击右上角在浏览器中打开</p>" : ""}
<h1>${escapeHtml(meta.title)}</h1><p>${escapeHtml(meta.artist)}</p>
<p><a href="${escapeHtml(openHref)}">打开 Asuka Mujica 一起听</a></p>
<p><a href="${escapeHtml(DOWNLOAD_URL)}">下载应用</a></p>
</body></html>`;
  res.writeHead(200, { ...headers, "Cache-Control": "public, max-age=604800" });
  res.end(req.method === "HEAD" ? "" : html);
}).listen(PORT, () => console.log(`Asuka share service listening on :${PORT}`));
```

### 6.2 Go（零依赖 `net/http`，单文件二进制）

```go
package main

import (
	"encoding/base32"
	"fmt"
	"html"
	"log"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"
)

var (
	urlStripRe  = regexp.MustCompile("(?i)https?://[^\\s\\p{Z}<>\"')\\]}]*")
	ctrlBidiRe  = regexp.MustCompile("[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069\ufeff]")
	multiSpRe   = regexp.MustCompile(`[\s\p{Z}]+`)
	routeRe     = regexp.MustCompile(`(?i)^/s(?:/([^/]*))?/?$`)
	codeRe      = regexp.MustCompile(`^[A-Za-z2-7]{1,1000}[A-Za-z2-7]{0,536}$`)
	secondsRe   = regexp.MustCompile(`^[0-9]{1,9}$`)
	b32         = base32.StdEncoding.WithPadding(base32.NoPadding)
)

func cleanField(raw string, maxRunes int) string {
	s := strings.NewReplacer("\r", " ", "\n", " ", "\t", " ", "\u3000", " ").Replace(raw)
	s = ctrlBidiRe.ReplaceAllString(s, "")
	s = urlStripRe.ReplaceAllString(s, " ")
	s = strings.TrimSpace(multiSpRe.ReplaceAllString(s, " "))
	r := []rune(s)
	if len(r) > maxRunes {
		return strings.TrimSpace(string(r[:maxRunes]))
	}
	return s
}

// parseCode returns the sanitized title and the canonical (re-encoded, lower-case) code.
func parseCode(raw string) (title, code string, ok bool) {
	if !codeRe.MatchString(raw) || len(raw)%8 == 1 || len(raw)%8 == 3 || len(raw)%8 == 6 {
		return "", "", false
	}
	data, err := b32.DecodeString(strings.ToUpper(raw))
	if err != nil || !utf8.Valid(data) {
		return "", "", false
	}
	f := strings.Split(string(data), "\x1f")
	if len(f) != 3 && len(f) != 4 {
		return "", "", false
	}
	if title = cleanField(f[0], 80); title == "" {
		return "", "", false
	}
	seconds := ""
	if n, _ := strconv.Atoi(f[2]); secondsRe.MatchString(f[2]) && n > 0 {
		seconds = strconv.Itoa(min(n, 86400))
	}
	fields := []string{title, cleanField(f[1], 60), seconds}
	if len(f) == 4 {
		if album := cleanField(f[3], 80); album != "" {
			fields = append(fields, album)
		}
	}
	return title, strings.ToLower(b32.EncodeToString([]byte(strings.Join(fields, "\x1f")))), true
}

func main() {
	baseURL := strings.TrimRight(os.Getenv("BASE_URL"), "/")
	if baseURL == "" {
		baseURL = "https://share.example.com"
	}
	http.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.Header().Set("Allow", "GET, HEAD")
			http.Error(w, "Method Not Allowed", http.StatusMethodNotAllowed)
			return
		}
		route := routeRe.FindStringSubmatch(r.URL.Path)
		if route == nil {
			w.Header().Set("X-Robots-Tag", "noindex, nofollow")
			http.Error(w, "Not Found", http.StatusNotFound)
			return
		}
		title, code, ok := parseCode(route[1])
		h := w.Header()
		h.Set("Content-Type", "text/html; charset=utf-8")
		h.Set("Vary", "User-Agent, Accept-Language")
		h.Set("X-Robots-Tag", "noindex, nofollow")
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; script-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
		if !ok {
			h.Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusBadRequest)
			if r.Method != http.MethodHead {
				_, _ = w.Write([]byte("<!doctype html><meta name=robots content=noindex,nofollow><p>Invalid share link</p>"))
			}
			return
		}
		selfURL := baseURL + "/s/" + code
		ua := r.UserAgent()
		openHref := "asuka-mujica://share/" + code
		if strings.Contains(strings.ToLower(ua), "android") {
			openHref = fmt.Sprintf("intent://share/%s#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=%s;end", code, url.QueryEscape(selfURL+"#not-installed"))
		}
		h.Set("Cache-Control", "public, max-age=604800")
		w.WriteHeader(http.StatusOK)
		if r.Method == http.MethodHead {
			return
		}
		fmt.Fprintf(w, `<!doctype html><meta charset="utf-8"><meta name="robots" content="noindex,nofollow"><meta property="og:title" content="%s"><meta property="og:url" content="%s"><p><a href="%s">打开 Asuka Mujica 一起听</a></p>`,
			html.EscapeString("一起听《"+title+"》"), html.EscapeString(selfURL), html.EscapeString(openHref))
	})
	log.Fatal(http.ListenAndServe(":8787", nil))
}
```

### 6.3 Nginx / Caddy 子路径反向代理示例

若将分享服务挂载在现有网站的 `/music` 子路径下（用户在客户端填写 `https://example.com/music`）：

```nginx
# Nginx：将 /music/s 与 /music/og-default.png 代理到本机 8787 端口（服务内部挂载在根路径）
location ^~ /music/ {
    proxy_pass http://127.0.0.1:8787/;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-Proto https;
    # 注意：服务端 BASE_URL 需配置为 https://example.com/music，使 og:url 与 fallback_url 带上 /music 前缀
}
```

```caddyfile
# Caddy
example.com {
    handle_path /music/* {
        reverse_proxy 127.0.0.1:8787
    }
}
```

---

## 7. 自建服务合规验收清单（`curl` 自检）

部署完成后，用以下命令逐项验证你的接口是否 100% 兼容 Asuka Mujica 客户端（将 `BASE` 替换为你的 HTTPS 基础地址）：

```bash
BASE="https://share.example.com"

# 分享码：§3.1 的「春日影」与「Lemon / Kenshi Yonezu」；第 6 项的歌名是 <script>alert(1)</script> https://evil.test

# 1. 正常请求：200 OK、安全响应头、OG 元信息、无自动跳转
curl -i "$BASE/s/42mklzuxuxs33mi7jv4uotzbeeqscii7gmydsh7ix636rn5b42z2e"

#    大写写法（二维码）应返回同一页面
curl -s "$BASE/S/JRSW233OD5FWK3TTNBUSAWLPNZSXU5I7" | grep "/s/jrsw233od5fwk3ttnbusawlpnzsxu5i7"

# 2. HEAD 请求：与 GET 状态码和响应头一致、空响应体
curl -sI "$BASE/s/jrsw233od5fwk3ttnbusawlpnzsxu5i7"

# 3. Android UA：应输出 intent://share/<code> 及自身回退 URL
curl -sA "Mozilla/5.0 (Linux; Android 14)" "$BASE/s/jrsw233od5fwk3ttnbusawlpnzsxu5i7" | grep "intent://share/"

# 4. 微信 UA：应包含浏览器打开引导
curl -sA "Mozilla/5.0 (Linux; Android 14) MicroMessenger/8.0.48" "$BASE/s/jrsw233od5fwk3ttnbusawlpnzsxu5i7" | grep -E "浏览器|browser"

# 5. 分享码缺失或无效：必须返回 400 且 Cache-Control: no-store
curl -i "$BASE/s/"
curl -i "$BASE/s/mfrgg"

# 6. XSS 与开放重定向防护：输出中绝不可出现未转义的注入脚本或 evil.test（兼容带 CSP 哈希的合法复制脚本）
curl -s "$BASE/s/hrzwg4tjob2d4ylmmvzhikbrfe6c643dojuxa5b6ebuhi5dqom5c6l3fozuwyltumvzxihy7?next=https://evil.test&cover=https://evil.test/x.png" | grep -E "<script>alert\(1\)|evil\.test" && echo "FAIL" || echo "PASS"

# 7. 非法方法与未知路径：必须返回 405 (Allow: GET, HEAD) 与 404
curl -i -X POST "$BASE/s/jrsw233od5fwk3ttnbusawlpnzsxu5i7"
curl -i "$BASE/unknown-path"

# 8. 畸形 Accept-Language 权重不应污染语种选择（如实现多语言）
curl -s -H "Accept-Language: zh-CN;q=0.9.9, en;q=0.8" "$BASE/s/42mklzuxuxs33mi7jv4uotzbeeqscii7gmydsh7ix636rn5b42z2e" | grep 'og:title'
```

验收全部通过后，打开 **Asuka Mujica → 应用设置 → 分享 → 分享链接服务**，填入 `BASE` 保存并分享一首曲目，即可端到端验证自建服务。
