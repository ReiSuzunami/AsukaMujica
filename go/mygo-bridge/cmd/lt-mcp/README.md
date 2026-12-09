# Asuka Mujica Listen Together MCP (`cmd/lt-mcp`)

> **实验性功能 / Experimental**：接口与工具参数可能随「一起听」迭代调整。

`lt-mcp` 是面向外部程序与 LLM Agent 的无头「一起听」访客客户端，通过本地 `stdio` JSON-RPC 2.0 暴露标准 MCP 工具。

- **无需 Server Mode**：直接与 Android 端 Asuka Mujica（`v0.2.0+`）的「一起听」房间互通。
- **即插即用**：以普通 1v1 访客身份加入房间，支持 6 位房间码或 `mygo-music://jam/join?...` 邀请链接；同一 Wi-Fi 下自动走局域网直连，跨网走信令 + STUN/TURN。
- **最小权限边界**：手机不开放任何 HTTP 端口，不传输插件账号、Cookie 或上游直链；退出房间或切歌时自动清理临时音频文件。

## 编译

需要 Go 1.24+：

```bash
cd go/mygo-bridge
go build -o lt-mcp ./cmd/lt-mcp
```

## 命令行参数与环境变量

| 参数 | 环境变量 | 说明 |
| --- | --- | --- |
| `--join-url` | `LT_JOIN_URL` | 可选。启动时立即加入房间（支持 6 位房间码或完整邀请链接） |
| `--signal-url` | `LT_SIGNAL_URL` | 可选。覆盖默认信令服务器地址（自建 `jam-worker` / `lt-server` 时使用） |

不传 `--join-url` 时，`lt-mcp` 以空闲状态启动，可随时由 Agent 调用 `join_room` 加入房间。

## 接入 MCP 宿主

以标准 `stdio` MCP 配置为例（适用于支持本地 stdio MCP 的客户端或桌面 Agent）：

```json
{
  "mcpServers": {
    "asuka-listen-together": {
      "command": "/path/to/lt-mcp",
      "args": []
    }
  }
}
```

## 可用工具

| 工具名 | 参数 | 说明 |
| --- | --- | --- |
| `join_room` | `joinUrl`（必填）, `signalUrl`（可选） | 通过邀请链接或 6 位房间码加入房间 |
| `leave_room` | 无 | 离开当前房间并清理临时音频文件 |
| `now_playing` | 无 | 返回当前曲目元信息、同步播放进度、当前歌词行与房间状态 |
| `get_queue` | 无 | 返回当前共享队列与播放模式 |
| `get_lyrics` | 无 | 返回当前曲目的同步歌词（若来源端已共享） |
| `listen` | 无 | 按需拉取当前播放曲目的音频到房间临时目录，返回文件路径与 MIME 类型（供多模态音频模型读取，60 秒超时） |
| `control` | `action`（`play` / `pause` / `next` / `prev` / `seek`）, `positionMs`（`seek` 时使用） | 发送播控指令并等待房主确认（受房主 `guestPolicy` 权限控制） |

## 相关文档

- 协议与架构规范：[docs/LISTEN_TOGETHER.md](../../../docs/LISTEN_TOGETHER.md)（§6）
- 自建信令与 TURN 节点：[jam-worker/README.md](../../../jam-worker/README.md)
