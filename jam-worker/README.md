# Asuka Mujica Jam Worker

零外部依赖的 Cloudflare Worker（免费版 Durable Objects），为 Asuka Mujica 的「一起听（实验性）」提供极简无状态 ICE 信令会合与公共 STUN / 可选 Cloudflare Realtime TURN 凭据下发。

- **零密钥接触**：仅接收 `roomSlot = H("lt-slot:" || roomSecret)` 与 ICE 候选地址；服务端**永远看不到** `roomSecret`、歌曲元信息或任何音频流。
- **极简存储**：房间信令状态纯内存驻留在按槽位隔离的 Durable Object 中，15 分钟无活动自动过期；6 位短码只把客户端加密后的密文存入该 Durable Object 的存储，15 分钟后由 alarm 清理，同一槽位未过期时拒绝覆写（409），首位访客入房后即删除。

## 路由说明

| 路径 | 说明 |
| --- | --- |
| `GET /healthz` | 健康检查 |
| `POST /turn-creds?slot=<slot>` | 返回公共 STUN 列表（配置 Cloudflare TURN Secret 后自动附带免费 1 TB/月短期 UDP + TURNS 443 兜底凭据） |
| `POST / GET /slot/<slot>/offer` | 房主发布 / 访客长轮询 ICE Offer（`X-LT-Seq` 单调递增） |
| `POST / GET /slot/<slot>/answer` | 访客发布 / 房主长轮询 ICE Answer（`X-LT-Seq` 单调递增） |
| `POST / GET / DELETE /code/<slot>` | 6 位短码的加密邀请密文：发布（槽位已占用返回 409）/ 读取 / 删除，15 分钟过期 |

## 部署步骤

1. 登录 Cloudflare（如已登录可跳过）：

   ```bash
   npx wrangler login
   ```

2. 在 `jam-worker/` 目录执行部署：

   ```bash
   cd jam-worker
   npx wrangler deploy
   ```

3. （可选，改善移动蜂窝网络对称 NAT 穿透）配置 Cloudflare Realtime TURN（每月免费 1 TB）：

   ```bash
   npx wrangler secret put CF_TURN_TOKEN_ID
   npx wrangler secret put CF_TURN_API_TOKEN
   ```

## 本地测试

```bash
node --test jam-worker/test/worker.test.mjs
```
