# AsukaMujica Server Mode & `mygo-server` Architecture Specification (v1 Lean Kernel)

> **Status**: Design Reviewed (Astra + Fable Audited) — Ready for Phase 1 Implementation  
> **Alignment**: Built to match [ARCHITECTURE.md](ARCHITECTURE.md) §2 Threat Model (Personal Single-User Player) and [LISTEN_TOGETHER.md](LISTEN_TOGETHER.md) Lean Kernel principles.

---

## 1. Positioning, Goals & Non-Goals

### Positioning
- **Server Mode is an optional operating mode** (`Local Mode` ↔ `Server Mode` binary switch) inside AsukaMujica. Existing Local Mode behavior remains untouched, and local `OfflineLibrary` stays available in both modes.
- **`mygo-server` is a personal single-owner, self-hosted Go single binary** (zero external database), developed initially inside `go/mygo-bridge/` (`cmd/mygo-server` + extracted `pkg/ltserver`) before any future repo split.
- **Single-Owner Auth Model (V1)**: One owner Bearer token grants full access (playback, library actions, plugin settings, install/remove, sign-in/sign-out). Multi-user token sharing is explicitly deferred because upstream music plugins assume single-session usage.

### Goals
1. **Credentials & Plugins Live on the Server**: Upstream cookies, tokens, and `moejs` plugin execution stay on `mygo-server`. Same-egress resolution + fetch eliminates mobile-vs-VPS IP-bound `403` failures.
2. **Phone-Manageable Without Server WebView**: Users can adjust plugin settings, install/update plugins, sign out, and sign in from Android (QR relay + phone WebView cookie handoff) without SSHing for every cookie refresh or running a browser engine on the server.
3. **Server L2 Cache & Bandwidth Offload**: Owner playback and downloads stream directly from `mygo-server` with HTTP `Range` and bounded disk LRU caching.
4. **Zero-Config Guest Listen Together Fast-Path**: When a Server Mode Host listens together with an ordinary Local Mode Guest, control stays on existing PQC mTLS QUIC (`pkg/lt`), while Host-sourced tracks stream directly from Host's server L2 cache over HTTPS—driving Host phone audio uplink to zero when fast-path succeeds.
5. **Zero-Knowledge Short Links**: Shareable HTTPS links (`https://<server>/s/<code>#r=<roomSecret>`) work across chat apps without ever exposing `roomSecret` to `mygo-server`.

### Explicit Non-Goals (V1)
- No full Web music player UI (only a minimal static HTML landing page for `/s/{code}`).
- No multi-user accounts, open registration, or shared client tokens.
- No cloud sync of playlists, favorites, or listening history (`user.db` stays local).
- No real-time `ffmpeg` transcoding (pass through original upstream audio bytes; zero external `ffmpeg` binary dependency).
- No per-plugin outbound proxy in V1 (instance-level global outbound proxy only; `SetHTTPProxy` is currently process-global).
- No HLS/DASH adaptive streaming in Server Mode V1 (explicitly returns `unsupported`, matching Listen Together Phase 1).
- No simultaneous mixing of local and remote plugins (clean binary mode switch; local `OfflineLibrary` always stays available).
- No separate repo split in V1 (`go/mygo-bridge/go.mod` currently cannot be `go get` from an external repo).

---

## 2. High-Level Architecture & Module Layout

```text
go/mygo-bridge/
├── pkg/bridgecore/        # Shared Manager, versioned plugins, identityEpoch, RPC dispatch
├── pkg/plugin/            # Upstream moejs runtime + Go L1 virtual ffmpeg SpawnHandler
├── pkg/lt/                # Existing P2P QUIC PQC mTLS engine (unchanged on Android)
├── pkg/ltserver/          # Extracted reusable signaling (H(secret)) + STUN/UDP TURN package
├── cmd/lt-server/         # Thin standalone wrapper around pkg/ltserver (kept compatible)
└── cmd/mygo-server/       # Unified single-binary daemon + thin CLI client (Unix socket / local admin HTTP)
```

### Daemon + Thin CLI Ownership (Single Writer Invariant)
- `pkg/plugin` holds `p.storage` in memory and rewrites `storage.json` wholesale on `storage.set` (`pkg/plugin/host.go:214-246`).
- **Rule**: CLI subcommands (`mygo-server plugin install|remove|login|grant|set-setting|import-cookie`) MUST NOT mutate `plugin-data/` directly as a second process. CLI acts strictly as a thin client calling the running daemon over a local Unix socket (or loopback admin HTTP) so all mutations serialize through the single live `Manager`.

---

## 3. Server API Surface (`mygo-server` v1)

All owner endpoints require `Authorization: Bearer <ownerToken>`. Media streaming routes MUST NOT inherit `cmd/lt-server`'s 25s global `http.Server.WriteTimeout` (`cmd/lt-server/main.go:468-475`); enforce timeouts per non-streaming handler instead.

### 3.1 Plugin Host, Management & RPC
| Endpoint | Auth | Contract |
| :--- | :--- | :--- |
| `GET /v1/health` | Bearer | Returns `{version, capabilities: ["rpc","media","l2","lt-fastpath","shortlink"], serverId}` for settings connection test. |
| `GET /v1/plugins` | Bearer | Returns client-safe plugin DTO list (strips server-local `dir` path from `manager.go:398`), including per-plugin **`identityEpoch`**. |
| `GET /v1/plugins/{id}/icon` | Bearer | Serves plugin icon bytes cleanly (avoids leaking server `file://` icon paths rejected by `ArtworkResolver.kt:97-103`). |
| `POST /v1/rpc` | Bearer | Executes `Manager.Call(pluginId, method, params)` and returns standard `CallResult` + current `identityEpoch`. Blocks synchronous `signIn` (must use `/v1/plugins/{id}/signin` to avoid 5-minute RPC stall). For `stream`: strips upstream `headers`, rejects HLS/DASH with `unsupported`, rewrites `url` to `/v1/media?...`. |
| `POST /v1/plugins/install` / `DELETE /v1/plugins/{id}` / `POST /v1/plugins/{id}/reload` / `POST /v1/plugins/{id}/grant` | Bearer | Remote management plane for installing from repo, removing, reloading, and granting process permissions (default deny). |
| `POST /v1/plugins/{id}/signin` (+ `GET .../events` SSE & `POST .../cookie-handoff` / `DELETE ...`) | Bearer | Sign-in relay: streams `signInPrompt` QR/text to Android via SSE; for `webSignIn`, phone runs its existing isolated WebView and posts resulting Cookie/storage payload back to server (zero browser on server). Plugins requiring loopback `waitForRedirect` (`host.go:292`) return explicit `unsupported`. |

### 3.2 Owner Media, Artwork & L2 Disk Cache
| Endpoint | Auth | Contract |
| :--- | :--- | :--- |
| `GET /v1/media?plugin=&track=&quality=` | Bearer | Owner playback & `TrackDownloader` endpoint. No short-lived owner tickets—naturally supports HTTP `Range`, pause/resume, and offline downloads. |
| `GET /v1/art?plugin=&u=&px=` | Bearer | Server attaches upstream `HeadersFor(url, "image")` (with `music.HeadersStay` redirect policy), downsamples/caches, and streams bytes. Queue files and `user.db` keep original `artworkUrl` (never expiring tickets). |

- **L2 Content Key**: `SHA-256(pluginId | trackId | requestedQuality | identityEpoch | representationId)` — never keyed by upstream signed URL or LT share ticket.
- **V1 Cache Strategy (Lean & Race-Free)**:
  - Cache hit → serve directly from bounded disk LRU with full HTTP `Range` (`200`/`206` + `Content-Range`).
  - Cache miss → transparently proxy upstream `Range` to client while populating complete progressive objects into disk LRU (no complex multi-reader partial-file tailing vs LRU eviction races in V1).
  - Upstream `403` / representation refresh mints a new `representationId` and never splices old cached prefixes with new bytes.

### 3.3 Server Core Hardening (`go/mygo-bridge`)
1. **Go L1 Virtual `ffmpeg` `SpawnHandler`**: Non-Android builds fall through to `exec.Command` when no `SpawnHandler` is registered (`pkg/plugin/host.go:520-526`). `mygo-server` MUST install an explicit Go `SpawnHandler` porting `VirtualSpawnManager.kt`'s L1 `-listen 1 http://127.0.0.1:<port>/` interceptor (including `-request_size` chunking and probe verification) and rejecting all other `exec` invocations.
2. **VM Lifecycle**: Run a periodic idle `TrimMemory` timer (Android relies on OS memory callbacks) and hold `RetainSession(pluginId)` for the duration of active media/ticket reads so VMs are not evicted mid-stream (`manager_memory.go:103-125`).
3. **Server SSRF Guard**: Deny plugin `fetch` and media/artwork proxy requests targeting loopback (`127.0.0.0/8`, `::1`) and link-local/metadata (`169.254.0.0/16`, `fe80::/10`) by default, with an explicit config allowlist only for self-hosted LAN sources (e.g., Navidrome/Subsonic).
4. **Outbound Proxy**: Instance-level HTTP/SOCKS5 proxy in V1 shared across plugin `fetch`, media fetch, and artwork fetch.

### 3.4 Zero-Knowledge Short Links (Phase 2)
- `POST /v1/links` (Bearer) accepts `{p: hostPeerId, s?: signalOrigin}` only—**never `roomSecret`**—and returns a short code (bounded in-memory TTL store, e.g. 24h, rate-limited).
- Client appends `#r=<roomSecret>` locally: `https://<server>/s/<code>#r=<roomSecret>`.
- `GET /s/{code}` (Public) serves a tiny static HTML page:
  - Client-side JS reads `location.hash`, reconstructs `mygo-music://lt/join?r=...&p=...&s=...`, attempts deep-link launch, and provides a one-tap **"Copy Invite"** button for WeChat/QQ in-app browsers that block custom URL schemes.
  - Access logs, reverse proxies, link-preview bots, and `mygo-server` itself never see `roomSecret`.
- Update [deeplink.asuka](../src/models/deeplink.asuka) so AsukaMujica also accepts pasting `https://<any>/s/<code>#r=...` directly in the Join sheet.

---

## 4. Client Architecture (Zero-Invasion Seam in AsukaMujica)

### 4.1 Split `BridgeBackend` Under `BridgeCoordinator`
Engine calls currently span `BridgeCoordinator.kt`, `EngineLifecycle.kt`, `PluginRegistryAndMarket.kt`, `AuthManager`, and `VirtualSpawnManager`. Split cleanly into two interfaces under `BridgeCoordinator`:
- **`CallBackend`**: `init`, `discover`, cached `listPlugins` (never main-thread HTTP), `call`, `headersMap` (remote returns empty map locally—Bearer rides in `TrackStream.headers`, letting existing `headersForTarget` keep/strip policy apply), `resolveArtwork`, `sessionGen` (returns server `identityEpoch`), `retainSession`/`releaseSession`.
- **`ManagementBackend`**: `install`/`remove`/`reload`/`grant`, `setSetting`, `signIn` (local WebView/QR vs remote SSE QR + WebView cookie handoff), `signOut`.
- **Listen Together JNI Stays Local**: All `ltCall` invocations continue using local `libmygoplugin.so` and host callbacks in both Local Mode and Server Mode.
- **Keep `QueueTrack.remoteMode` Untouched**: `remoteMode = true` retains its existing meaning ("plugin controls playback on another device", filtered by `listen_store.asuka:93`). Server Mode tracks decoded on the phone have `remoteMode = false`.

### 4.2 Cold Start, Persistence & Mode Switch Isolation
1. **Native Config Persistence**: Store `{mode, serverUrl, serverId}` in native `mygo_core.bridge` prefs and `ownerToken` wrapped in AndroidKeyStore (excluded from Android Backup whitelist, matching [ARCHITECTURE.md](ARCHITECTURE.md) §3.5) so media-button/Bluetooth cold starts (`EngineLifecycle.kt:100-116`) immediately boot the right backend.
2. **Backend-Namespaced State**: Namespace all mode-dependent persisted state by `backendId` (`"local"` vs `"remote:" + sha256(serverId)`):
   - Queue file (`mygo_queue_state.<backendId>.json`) and saved position prefs.
   - `sessionGen` prefs (`sessionGen:<backendId>:<pluginId>`).
   - L1 `SimpleCache` key hash interior (`SHA-256(backendId | pluginId | trackId | quality | sessionGen)`), while **preserving** the `safePluginDirName(pluginId)|` prefix required by `AudioCache.removePlugin` (`StreamDataSources.kt:48-56`).
   - Download ledger entries record `backendId` (completed offline files always play via local SAF/file URI regardless of active mode).
3. **Atomic Mode Switch Barrier**:
   1. If Listen Together room is active → leave room cleanly.
   2. Cancel & drain active downloads for the outgoing backend (`TrackDownloader.cancelAndDrainPlugin`).
   3. Stop playback and flush outgoing backend's queue file synchronously (using `PlaybackStatePublisher`'s existing flush barrier, never wiping the old mode's saved queue).
   4. Switch `backendId`, hydrate incoming backend's queue file (paused), and refresh plugin snapshot. Local `plugin-data/` stays completely untouched on disk.
4. **Offline & Dev Ergonomics**:
   - When `mygo-server` is unreachable, surface a clear non-blocking status banner and fall back gracefully to `OfflineLibrary`.
   - Warn in Settings if an owner configures plaintext `http://` with a Bearer token toward a non-LAN host.
   - Bypass `loopbackPort` virtual-relay rejection (`StreamRegistry.kt:74-80`, `StreamDataSources.kt:159-162`) for Remote Mode so `http://127.0.0.1` (`adb reverse` / Termux) development works cleanly.

---

## 5. Listen Together Fast-Path (Phase 2: Server Mode Host + Local Mode Guest)

### 5.1 Design: Same PQC Control Plane, Opaque Ticket Data Fast-Path
Control plane (queue, playback sync, clock offset, lyrics, and artwork extras via `ListenExtrasTransfer.kt`) stays **100% on existing PQC mTLS QUIC (`pkg/lt`)**. No `artUrl` is added (artwork already travels over the bounded 2 MiB extras channel).

1. **Host Prepares Track (Backward-Compatible)**:
   - Host resolves track on `mygo-server` and **still registers the real Go `LtBlob`** via `blob_register` (`ListenBlobTransfer.kt:102-133`) so legacy Guests and `cmd/lt-mcp` continue pulling via P2P unchanged.
   - Simultaneously, Host requests an opaque single-track read-only **lease ticket** (`POST /v1/lt/ticket` with `{pluginId, trackId, quality, epoch, representationId}` → `{ticketId, leaseSec: 120}`). Server pins the corresponding L2 cache entry against LRU eviction while the lease is live.
   - Host includes optional `mediaTicket` (opaque string only—**never an arbitrary URL**) inside the PQC-encrypted `source.ready` / snapshot `blob`.
2. **Guest Origin Binding & Strict Fetch**:
   - `pkg/lt` returns the **actual resolved signaling origin** (`scheme + host + port`, covering invite `s=`, `signalUrlOverride`, default server, and persistent friend envelopes) to Kotlin on room join.
   - Guest accepts `mediaTicket` **strictly when `wireItem.sourcePeer == hostPeerId`** (never forwarding Guest-originated tickets as trusted) and `signalOrigin.scheme == "https"`.
   - Guest constructs `https://<signalOrigin>/v1/lt/media/<mediaTicket>` locally and plays it through a **dedicated OkHttp client** with:
     - `followRedirects(false)` and NO `HeadersStay` redirect interceptor (`HeadersStay.kt:36-41`),
     - zero cookies / zero auth headers,
     - direct `ProgressiveMediaSource` bypassing `CacheDataSource` (`simplecache_new_keys = 0`).
   - Result: When fast-path succeeds, Host phone audio uplink = **0 B/s** (control, extras, and fallback traffic excluded); Guest gets full server bandwidth and HTTP `Range` seek.
3. **Lease Renewal, Revocation & Fallback State Machine**:
   - Host renews `POST /v1/lt/ticket/{id}/renew` periodically (~60s) while `blobId` remains active; releases on `cancelSource` (`ListenBlobTransfer.kt:273-291`) via `DELETE /v1/lt/ticket/{id}`.
   - Server immediately revokes active tickets if the plugin's `identityEpoch` advances or upstream representation changes (returning `410 Gone` so Guest never splices mismatched bytes).
   - If Guest's fast-path fails (initial connect error, `403`/`404`/`410`, mid-stream `Range` failure, or LAN HTTP server), Guest records `fastPathFailedBlobIds.add(blobId)` and immediately falls back to existing P2P `blob_pull` at the current room clock position—preventing infinite fast-path retry loops.
   - If Host's own upstream expires (`403`), Host runs existing `replaceBlob` (`LtBlob.kt:260-269`) and mints a fresh `mediaTicket` for the new `blobId`.
4. **Docs & Redaction Updates**:
   - Update [LISTEN_TOGETHER.md](LISTEN_TOGETHER.md) §3.3 to document opaque `mediaTicket` (and clarify that HTTPS fast-path exposes Guest IP/timing to Host's server, while Guest-sourced tracks remain pure P2P E2EE).
   - Add `/v1/lt/media/` ticket and `Bearer` patterns to `tests/redaction_vectors.json`.

---

## 6. Phased Delivery & Verification Gates

### Phase 1 — Server Mode Foundation (`cmd/mygo-server` + Client `BridgeBackend`)
- **Deliverables**:
  - Extract `pkg/ltserver` from `cmd/lt-server`; add `cmd/mygo-server` (daemon + Unix-socket thin CLI, global proxy config, `TrimMemory` timer, `RetainSession`, per-handler timeouts).
  - Go L1 virtual `ffmpeg` `SpawnHandler` + SSRF loopback/link-local guard.
  - Endpoints: `/v1/health`, `/v1/plugins` (DTO + `identityEpoch`), `/v1/plugins/{id}/icon`, `/v1/rpc` (stripped headers, HLS/DASH `unsupported`), `/v1/media`, `/v1/art`, management + sign-in relay (QR SSE + WebView cookie handoff).
  - Bounded disk LRU L2 cache (complete object caching + cold-cache transparent `Range`).
  - Android `CallBackend` / `ManagementBackend`, Keystore token storage, full backend-namespaced queues/prefs/L1 cache, atomic mode switch barrier, Settings UI, `OfflineLibrary` fallback, `127.0.0.1` loopback bypass.
- **Verification Gates**:
  - Server login/sign-out/VIP upgrade increments `identityEpoch` → Android immediately plays updated identity without stale L1/L2 cache hits.
  - Mode switch (`Local` ↔ `Server`) + `am kill` cold start restores each mode's independent queue cleanly without cross-backend resolution.
  - Progressive playback, seek, `TrackDownloader` resume, artwork loading, and `OfflineLibrary` playback all pass; HLS/DASH fails cleanly with `unsupported`.
  - CLI mutations while daemon is live never get overwritten by subsequent `storage.set`.

### Phase 2 — Listen Together Fast-Path & Zero-Knowledge Short Links
- **Deliverables**:
  - Server `/v1/lt/ticket` (create/renew/delete + L2 pin + `identityEpoch` revocation + `410` on representation drift) and `/v1/lt/media/{ticket}`.
  - Go `pkg/lt` returns actual resolved `signalOrigin`; Android `ListenBlobTransfer` adds origin-pinned opaque `mediaTicket` fast-path with dedicated no-redirect client + `fastPathFailedBlobIds` P2P fallback state machine.
  - Server `/v1/links` + `/s/{code}` static landing page (`#r=` fragment reconstruction + Copy Invite) + `deeplink.asuka` https short-link support.
- **Verification Gates**:
  - Server Mode Host + Local Mode Guest: audio plays at server speed with 0 Host audio-payload upload; real Guest `SimpleCache` key set diff = `0`.
  - Guest pauses 30 minutes → resumes cleanly via lease renewal.
  - Ticket revoke / server unreachable mid-track → Guest falls back seamlessly to P2P `blob_pull` on the same `playRev`.
  - Legacy Guest (ignoring `mediaTicket`) and Guest-sourced tracks play normally over P2P.
  - Friend-room (no invite `s=`) uses fast-path via resolved `signalOrigin`.
  - Short link server logs contain zero `roomSecret` occurrences.
