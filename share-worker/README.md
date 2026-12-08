# Asuka Mujica Share Worker

零外部依赖的 Cloudflare Worker，为 Asuka Mujica 的无状态分享搜索链接提供边缘落地页、Open Graph 预览卡片与 Android App Links 验证文件。

完整接口规范与第三方自建接入说明见 [无状态分享服务接口规范](../docs/SHARE_SERVICE_API.md)。

## 路由说明

| 路径 | 说明 |
| --- | --- |
| `GET /s?title=...&artist=...&album=...&duration=...` | 曲目分享落地页（双层 `caches.default` 缓存、深浅色自适应、零自动跳转） |
| `GET /.well-known/assetlinks.json` | Android App Links 校验文件（包名 `dev.asukamujica.app`） |
| `GET /og-default.png` | 512×512 PNG 默认品牌封面（兼容 Telegram / 聊天软件爬虫） |

## 部署步骤

1. 安装 Wrangler 并登录 Cloudflare 账号：

   ```bash
   npx wrangler login
   ```

2. 在 `share-worker/` 目录执行部署（亦可在 Cloudflare Dashboard → **Workers & Pages** 直接绑定 Git 仓库，将根目录设为 `share-worker`、部署命令设为 `npx wrangler deploy` 实现自动部署）：

   ```bash
   cd share-worker
   npx wrangler deploy
   ```

3. 绑定自定义域名 `share.asuka-mujica.rei.ci`：
   - 推荐在 Cloudflare Dashboard → **Workers & Pages** → `asuka-mujica-share` → **Settings → Domains & Routes → Add → Custom Domain** 添加 `share.asuka-mujica.rei.ci`（或在 `wrangler.toml` 中取消 `[[routes]]` 注释后重新部署）。
   - **四级域名证书说明**：`share.asuka-mujica.rei.ci` 属于四级子域（`*.asuka-mujica.rei.ci` 超出 Universal SSL 仅覆盖一级子域 `*.rei.ci` 的范围）。使用 **Workers Custom Domain**（而非传统 Route + 手动 DNS）时，Cloudflare 会自动为该四级主机名签发并续期专属边缘证书，无需购买 Advanced Certificate Manager。

## 环境变量

在 `wrangler.toml` 的 `[vars]` 或 Cloudflare Dashboard 中配置：

- `ENABLE_ITUNES_COVER`（默认 `"false"`，生产部署可设为 `"true"`）：设为 `"true"` 时，边缘节点按 `sha256(norm(title)|norm(artist)|norm(album))` 查询公开正版曲库封面（默认优先 Deezer 公开目录，未命中时回退 iTunes；若配置了可选 Secret `SPOTIFY_CLIENT_ID` / `SPOTIFY_CLIENT_SECRET` 则优先查询），命中缓存 7 天、未命中负缓存 6 小时，限流（429）或超时不缓存并立即退回 `/og-default.png`。
- `GITHUB_RELEASES_URL`（默认 `https://github.com/ReiSuzunami/AsukaMujica/releases/latest`）：下载按钮目标地址，仅允许指向 `https://github.com/ReiSuzunami/AsukaMujica/`，禁止开放重定向。
- `BASE_PATH`（默认空字符串 `""`）：可选子路径前缀（例如 `"/music"`），用于将服务挂载到非根路径（对应 `<origin>/music/s` 与 `<origin>/music/og-default.png`）。

## 本地测试

零外部依赖，直接使用 Node 内置测试运行器：

```bash
node --test share-worker/test/worker.test.mjs
```
