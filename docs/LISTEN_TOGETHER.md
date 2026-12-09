# AsukaMujica Listen Together Architecture Specification (v1 Lean Kernel)

> **Status**: Phase 1 + Phase 2 Core Implemented & Verified (HLS/DASH & MCP queue-reorder deferred to Phase 2.5/3)  
> **Alignment**: Built to match [ARCHITECTURE.md](ARCHITECTURE.md) §2 Threat Model (Personal Single-User Player), §2.2 Out-of-Scope Paranoia, and M1.5 De-bloat principles.

---

## 1. Goals & Non-Goals

### Goals
1. **Anonymous Accountless P2P Listen Together (1v1, Experimental)**: Two AsukaMujica devices join a room via a 6-character room code (`XXX-XXX`, end-to-end AES-256-GCM sealed) or `mygo-music://jam/join` deep link, with optional local display nickname (`peer.hello`), zero central accounts, zero persistent friend graphs, and zero tracking.
2. **Equal Control, Heterogeneous Sources**: Both peers can add tracks from their own installed plugins or local offline library without the other peer installing the plugin, holding VIP, or ever seeing upstream URLs/cookies.
3. **Post-Quantum Ready Handshake**: Leverage Go 1.27 standard library (`X25519MLKEM768` + `crypto/mldsa`) with zero third-party crypto dependencies and algorithm-agile 32-byte `peerId` pinning.
4. **First-Class LLM / Headless Peer Extensibility (`cmd/lt-mcp`)**: Because `pkg/lt` is a pure Go package, an AI/LLM bridge joins as an ordinary headless guest Peer over the exact same protocol—zero extra sockets on Android, zero cookie exports to a VPS.

### Explicit Non-Goals (Phase 1)
- No web browser viewer / WebRTC (`pion/webrtc`) in the Android `.so`.
- No CRDT, dual-master queue merging, or runtime re-election of a track's source peer.
- No custom sparse-file `RangeSet` cache, no binary JNI audio bridge, no `127.0.0.1` loopback HTTP server.
- No HLS/DASH streaming or crossfade coordination in Phase 1 (explicitly skipped/short-circuited; deferred to Phase 2).
- No persistent friend list / mailbox (rooms stay anonymous & ephemeral; peers may share an optional local nickname via `peer.hello`).

---

## 2. Minimal Layered Architecture

Keep the entire feature inside **1 Go package**, **3 Kotlin files**, and **1 cross-language channel** (1 new JSON C ABI export mirroring `mygo_call` + existing host callback + shared append-only file):

```text
┌ src/ (.asuka) ──────────────────────────────────────────────────────────────────────┐
│ listen_store.asuka · listen_sheet.asuka · NowPlaying badge · deeplink (jam/join)    │
│ (Zero playback-control interception in UI; only default tap -> enqueueNext UX)      │
├ packages/mygo-core/mygo_core.asuka ─────────────────────────────────────────────────┤
│ platform interface MyGoListen (create / join / leave / currentState / watchState)   │
├ packages/mygo-core/.../listen/ (3 Kotlin files, mirroring PlaybackRemoteController) ┤
│ 1. ListenController.kt  — lifecycle, Go events, Service/Queue/BT forwarding         │
│ 2. LtRoomState.kt       — pure-data snapshot codec, drift check, handoff (JVM)      │
│ 3. LtBlob.kt            — append-only temp file + tailing DataSource + filler       │
│        ↕ Single Channel: JSON C ABI (new mygo_lt_call + invokeHost) + file path     │
├ go/mygo-bridge/pkg/lt/ (1 Go package in libmygoplugin.so; Go 1.27 · 3-ABI · 16KB)   ┤
│ identity.go (PQC/peerId) · conn.go (pion/ice+quic-go+clock) · wire.go · blob.go     │
└───────────────────────────────────────┬─────────────────────────────────────────────┘
                                        │ ICE + QUIC PQC mTLS
                 ┌──────────────────────┴──────────────────────┐
                 ▼                                             ▼
     Peer AsukaMujica App                           Optional cmd/lt-mcp (Guest Peer)
     (identical pkg/lt)                             (reuses pkg/lt -> stdio MCP)
                 └──────────────────────┬──────────────────────┘
                                        ▼
     cmd/lt-server (stateless Go binary, in-memory TTL only: H(roomSecret) + ICE + UDP TURN)
```

### Existing File Touchpoints (Surgical Only)
- `go/mygo-bridge/bridge/main.go`: Add 1 JSON export `mygo_lt_call` alongside `mygo_call` (`main.go:173`); events reuse existing `invokeHost("lt.event", payload)`.
- `packages/mygo-core/.../player/StreamDataSources.kt`: Extract 6-line `upstreamFactory(context, stream, bypassCache)` from `mediaSource()` (`StreamDataSources.kt:100`) so `LtBlob` reuses `SimpleCache -> ResolvingDataSource -> ChunkedHttpDataSource -> HeadersStay OkHttp` (with `bypassCache = true` available for 403 representation refreshes).
- `packages/mygo-core/.../player/MyGoMediaSessionService.kt` & `PlaybackQueueCommands.kt`: Intercept **all** transport **and** queue commands (`play`, `pause`, `seekTo`, `skipNext`, `skipPrevious`, `playItem`, `stepQueue`, `setQueueAndPlay`, `insertIntoQueue`, `enqueueNext`, `append`, `remove`, `move`, `clear`, `setRepeat`, `setShuffle`) when a room is active—rejecting unrouted `setQueueAndPlay`/`insertIntoQueue` with an explicit error code as a safety net—so guest UI, notification bar, headset, and Bluetooth controls all forward uniformly to the room sequencer. `onDestroy()` leaves any active room cleanly.
- `packages/mygo-core/.../player/PlaybackStreamLoader.kt` & `PlaybackStreamResolver.kt`:
  - Add `startLt` parallel to `offline` (`PlaybackStreamLoader.kt:203`), exposing `resolveStream` (`PlaybackStreamResolver.kt:190`) as `internal`.
  - Route `onTrackEnded` (`PlaybackStreamLoader.kt:455`) and `advanceAfterFailure` (`PlaybackStreamLoader.kt:306`) through `ListenController` while in a room (never locally auto-advancing ExoPlayer or local repeat-one `seekTo(0)`).
  - Use `C.WAKE_MODE_NETWORK` (NOT `WAKE_MODE_LOCAL`) during rooms so QUIC stays alive screen-off (`AudioLevelTapProcessor.kt:215`).
  - Set `playedReported = true` on the receiving peer so it never calls `played()` against a nonexistent local plugin.
- `packages/mygo-core/.../player/PlaybackStatePublisher.kt`: Gate persistence inside **both** `persist()` (`:299`) and `persistPosition()` (`:283`) via the single source of truth `svc.listen.active` (see §5.3 for exact entry/exit barriers).
- `packages/mygo-core/.../player/CrossfadeController.kt`: Short-circuit all 3 crossfade entry points (`:213`, `:233`, `:276`) when `svc.listen.active` and cancel any active secondary deck on room entry without mutating user settings.
- `AndroidManifest.xml`: Zero new permissions or foreground service types (reuses `mediaPlayback`; `mygo-music://jam/join` deep link).
- **Minimal `.asuka` UI Touchpoints (4 files only; `search.asuka`, `detail.asuka`, `downloads.asuka` need no queue-routing edits)**:
  - `src/stores/player_store.asuka` (`setQueueTracks` `:358`): Single convergence point for single-track taps across Discover, Search, Detail, OfflineLibrary (`:207`), and Downloads (`:183`) -> routes to `enqueueNext(qTracks[startIndex])` during a room, plus one batch-append helper and atomic `pick` intent.
  - `src/screens/discover.asuka` (`PlayShuffleButtons` `:156`, `playSection` `:213`, single `sourcePlayAll` `:250`, station cards `:285-292`): Branch on `listen.active` **before** `setShuffle` / `setPlayMode("shuffle")` (avoiding unintended `repeat=all`/shuffle mutation). Keep `PlayShuffleButtons` 48dp equal-width layout/colors untouched; swap icons/labels & a11y `label:` (`lines: 1`) in-place to `Symbol("plus")` + `tr.sourceEnqueueAll()` and `Add shuffled` / 「随机加入」; disable bulk buttons on `snap.isRemote()` plugins; hide duplicate `detail.asuka:254` toolbar `⋯` while in room.
  - `src/screens/offline_library.asuka` (`playAll` `:89,146`, Library card `CircleAction` `:114`, detail `PlayShuffleButtons` `:200`, menu `:25`): Branch before `setShuffle`/`setPlayMode`, swap `:114` `CircleAction` to `plus` + `tr.sourceEnqueueAll()`, expose 3 queue verbs in menu.
  - `src/components/track_row.asuka` (`:38`): Expose explicit 3 queue verbs (`Play next`, `Add to queue`, `Play now`) during a room (omitted when guest is `read_only`).

---

## 3. PQC Handshake, Mutual Admission & Security Boundaries

Verified locally on Go `1.27.2` + `quic-go v0.66.0`: `crypto/mldsa` + `X25519MLKEM768` mutual TLS 1.3 works natively with zero third-party crypto libraries (5.4 ms loopback handshake).

### 3.1 Cryptographic Choices & Mutual Authentication
- **Key Exchange (Mandatory)**: Lock `tls.Config.CurvePreferences = []tls.CurveID{tls.X25519MLKEM768}` to defend against Harvest-Now-Decrypt-Later with zero downgrade to classical-only X25519.
- **Identity Signature (Phase 0 Gated)**:
  - Default target: **`ML-DSA-44`** (FIPS 204, ~30% smaller than ML-DSA-65's 5,392 B DER cert + 3,309 B `CertificateVerify`, which can exceed QUIC's ~7.2 KB 3× amplification limit for +1 RTT).
  - Phase 0 gate: If `ML-DSA-44` handshake p95 `< 800 ms` under 2% packet loss / 1500 MTU, ship `ML-DSA-44` in Phase 1; otherwise fall back to `Ed25519` (1-line change, zero wire breakage because `peerId` is algorithm-tagged).
- **Canonical `peerId` Formula** (single shared encoder + test vectors):
  - `peerId = base64url_nopad(SHA-256("lt-v1:" || alg || ":" || rawPubKey))` (32 bytes / 43 chars — QR stays sparse regardless of ML-DSA key size).
- **Mutual Room Admission (Untrusted Signaling Server, Zero SAS Needed)**:
  - Invite link: `mygo-music://jam/join?r=<roomSecret>&p=<hostPeerId>[&s=<server>]` where `roomSecret` is a 128-bit CSPRNG secret. `s=` is omitted for the default server, so a link without it always means the default server (a guest's custom-server setting applies only to 6-char codes). **The full invite link is zero-knowledge to the signaling server: it never sees `roomSecret`.**
  - 6-char room code (`XXX-XXX`) is a convenience trade-off: the invite URL is AES-256-GCM sealed under a key derived from the code and stored as ciphertext at `/code/<H(code)>` for 15 minutes (first writer wins, deleted as soon as the first guest is admitted). With only ~30 bits of code space, this does **not** protect against an operator of the signaling node brute-forcing the code offline; use the full invite link when strict signaling-server zero knowledge is required.
  - **Signaling server never sees `roomSecret`**: both peers register/lookup using `roomSlot = base64url_nopad(SHA-256("lt-slot:" || roomSecret))`.
  - **Guest verifies Host**: inside `tls.Config.VerifyConnection`, Guest checks `peerId(hostLeafCert) == hostPeerId`.
  - **Host verifies Guest**: inside the established PQC mTLS connection, Guest sends `HMAC-SHA256(roomSecret, tls.ExportKeyingMaterial("lt-admit-v1", nil, 32))`. Host verifies and **atomically consumes** the single guest slot before sending the first snapshot or enabling `blob.pull`.
  - **`SessionTicketsDisabled = true`** on both sides: Go skips `VerifyPeerCertificate` on resumption; disabling tickets guarantees room exit / revocation cannot be bypassed by old tickets.

### 3.2 Ephemeral Identity & Local Nickname
- **Ephemeral Room Key**: Every room session generates a fresh ephemeral ML-DSA-44 keypair in memory (`r=<roomSecret>` admission only; no persisted key material, no cross-room identity correlation, no friend list/mailbox).
- **Optional Local Nickname**: Each client may optionally set a display nickname saved locally (`listenNickname`) and exchanged inside the encrypted QUIC control channel via `peer.hello`.

### 3.3 Structural Credential Isolation (Aligned with `ARCHITECTURE.md` §2)
- **Allowed on the Wire**: `peerId`, freshly minted room `itemId`, `blobId`, `artBlobId`, `lyricsBlobId`, `length`, `mime`, display metadata (`title`, `artist`, `album`, `durationMs`), downsampled artwork bytes, raw `music.Lyrics` JSON bytes, compressed audio bytes.
- **Structurally Excluded from Wire Types**: Private key / seed, `roomSecret` (never sent to `lt-server`), original `pluginId`, original `trackId` (may contain tokens), upstream `url`, HTTP `headers` / cookies, local filesystem paths, `SimpleCache` keys.
- **Authorization & Resource Bounds**:
  - Source serves blobs **strictly** from an in-memory registry for admitted connections and currently-referenced `blobId`s; wire IDs are never mapped to filesystem paths.
  - Cap at **1 in-flight pull per `(peer, blobId)`** (coalesce or reject duplicates), rate-limit re-pulls from offset 0, cap single audio blob at 100 MB (artwork 1 MB, lyrics 512 KiB), and cap room queue at 200 items.
  - `signOut` / `removePlugin` / clean-reset invoke `source.revoke(blobId)` immediately (invalidating blob and RESETting open streams); ordinary `host.storage` writes or sign-in taps never interrupt active playback (§2.2).
  - `mygo-music://jam/join` `r=` / `p=` / `s=` parameters are covered in `tests/redaction_vectors.json`.

---

## 4. `LtBlob` Unified Media Primitive (Pull-on-Demand)

One primitive — **`LtBlob`** (an append-only temporary file under `cacheDir/lt/<roomId>/<blobId>` with explicit state `filling | done | aborted`) — serves both source and receiver, eliminating `RangeSet`, binary JNI, and receiver `SimpleCache` writes.

### 4.1 Explicit States, Stream Direction & Decoupled Readers
- **File length is watermark, NOT EOF**: Every `LtBlob` tracks `{writtenBytes, state: filling | done | aborted}` so neither local ExoPlayer nor Go `blob.go` mistakes temporary read-ahead catch-up for stream completion.
- **Source Peer (`sourcePeer`)**:
  1. Immediately starts the **single filler** once the track is authorized and preparing for playback (never waiting for a remote `pull`, so local playback never stalls if an LLM peer doesn't call `listen`).
  2. Filler streams bytes sequentially via `upstreamFactory` (progressive or offline `content://` holding SAF grant) into `LtBlob`. HLS/DASH and `remoteMode` tracks fail fast with explicit `unsupported`.
  3. Local ExoPlayer reads `LtBlob` via a tailing `DataSource` (sleeps when `offset == writtenBytes && state == filling`; returns EOF only when `state == done`; throws `IOException` when `state == aborted`).
  4. Each remote `blob.pull` runs an **independent Go reader goroutine** doing `ReadAt` up to `writtenBytes`—slow remote QUIC backpressure **never** blocks the local filler or local ExoPlayer.
- **Receiving Peer (Pull-on-Demand over Bidi QUIC Stream)**:
  1. Receiver opens a **bidirectional QUIC stream**, writes `{blobId}`, and reads back the byte stream (`FIN` = `done`; `RESET(gone)` = invalidated/revoked; receiver cancels via `CancelRead`, which stops only that remote reader).
  2. Go `blob.go` appends received bytes sequentially into its own `LtBlob` file and signals Kotlin via JSON event (`open / done / aborted`). Kotlin plays it with the **same** tailing `DataSource`.
  3. Any length mismatch, size cap violation, or disk-full (`ENOSPC`) transitions `LtBlob` to `aborted` and sends `RESET` (never normal `FIN`).

### 4.2 Zero-Timer Lifecycle & Edge Cases
- **Reference-Based Retention**: A `blobId` stays pullable iff referenced by the source's latest applied snapshot (or freshly published awaiting snapshot). As soon as a snapshot drops it (track switch, 403 refresh, `revoke`, or room exit), the source marks it `aborted`, cancels upstream, RESETs active QUIC streams with `gone`, wakes readers, releases SAF/relay handles, and deletes the file. Audio blobs on disk stay bounded: current + draining previous + at most one next-track preload (§5.5), which is itself pullable only while it is the next-up item.
- **Late Pulls**: Receiving `RESET(gone)` means the caller's snapshot is stale—do not retry; follow the latest snapshot. In `cmd/lt-mcp`, `listen` binds to the active `blobId` and, on `gone`, returns whatever prefix was received with `superseded: true`.
- **403 Refresh & `SimpleCache` Safety**: Because `SimpleCache` is keyed by `pluginId|trackId|quality|sessionGen` (`PlaybackQueueSupport.kt:163`), a 403 re-resolve for the same quality can return a different container/bitrate. Therefore, on 403 retry the source **must** fill the newly minted `blobId` from offset 0 with **`bypassCache = true`**, never splicing an old cached prefix with new upstream bytes.
- **Forward Seek Trade-Off**: Seeking within downloaded bytes is instant; seeking ahead waits for sequential download to catch up (with UI buffering indicator and immediate skip/leave responsiveness). Decode-level seekability is inferred by ExoPlayer from the shared bytes (no separate `seekable` wire flag).

---

## 5. Minimal 3-ID State Machine, Handoff & Queue Preservation

### 5.1 Wire Snapshot (3 Core IDs + Copied `playRev`)
The room creator is the fixed **Sequencer** (protocol role only; equal UX permissions). It serializes intents from both peers, applies them to `PlayQueue`, and broadcasts the sanitized snapshot (transport-only updates may omit `items` and `playOrder` over the reliable ordered QUIC control stream):

```json
{
  "rev": 12,
  "playRev": 10,
  "phase": "playing",
  "guestPolicy": "full",
  "currentItemId": "r_9f2a1c",
  "paused": false,
  "positionMs": 42150,
  "positionAtMonoMs": 891240,
  "repeatMode": "off",
  "shuffle": false,
  "playOrder": ["r_9f2a1c", "r_4b8e0d"],
  "blob": {
    "blobId": "b_7c31",
    "length": 8421390,
    "mime": "audio/mpeg",
    "artBlobId": "a_11f0",
    "lyricsBlobId": "l_44e2"
  },
  "items": [
    {
      "itemId": "r_9f2a1c",
      "sourcePeer": "peerB",
      "title": "...",
      "artist": "...",
      "album": "...",
      "durationMs": 231000
    }
  ]
}
```

- **`phase`**: Explicit 4-state enum: `"empty" | "preparing" | "playing" | "ended"`.
- **`rev`**: Monotonic snapshot version (every queue or transport mutation).
- **`itemId`**: Freshly minted random UUID on room insertion (private map holds `itemId -> real QueueTrack`). **Important**: `PlayQueue.withIds()` (`PlayQueue.kt:74`) silently mints a new UUID on collision, so Sequencer **must** deduplicate against both `pq` and **within-batch duplicate `itemId`s** before calling `append`/`enqueueNext`.
- **`blobId`** vs **`playRev`**:
  - `blobId` changes **only** when audio bytes change (track switch or 403 re-resolve).
  - `playRev` copies `rev` on track switch, repeat-one restart (same `blobId`, both sides `seekTo(0)`), manual replay from `ended`, or 403 re-resolve (new `blobId`, preserve `positionMs`).
  - Queue edits/reorders/lazy lyrics arrival bump `rev` only—never touching `playRev`/`blobId` or stuttering ExoPlayer. Transport intents carry `expectedPlayRev` and are dropped silently if stale.
- **Current-Track Artwork & Lyrics as Blobs**: Artwork (`blob.artBlobId`, reusing `Loaded.artworkPath`) and lyrics (`blob.lyricsBlobId`, raw plugin `lyrics()` JSON from `.asuka` lazy load) attach to the current `blob` only—avoiding N×200 upstream requests on playlist add and preserving full word-by-word lyrics + translations (`pkg/music.Lyrics`). Covers of upcoming queue items arrive later in the background (§5.5), never at add time.

### 5.2 Guest-Sourced Track Handoff, Queue End & Auto-Advance
- **Static `sourcePeer`**: Bound to whoever added the track (`addedBy === sourcePeer`).
- **`preparing -> ready / failed` Handoff**:
  1. When playback moves to `itemId`, Sequencer broadcasts `phase: "preparing"` for `(itemId, playRev)` (preserving current `paused` intent so a user pause during `preparing` is never overwritten by `ready`).
  2. Only the bound `sourcePeer` resolves its private local track, starts its `LtBlob` filler, and sends `source.ready(itemId, playRev, blob)` or `source.failed(itemId, playRev, reason)`.
  3. Sequencer accepts results matching current `(itemId, playRev)` from the bound `sourcePeer` connection only; on `ready`, broadcasts `phase: "playing"` (keeping `paused` intact) with `blob`.
  4. **403 Refresh**: Source reports `source.replaceBlob(itemId, playRev, oldBlobId, newBlob)`; only Sequencer commits the new `(rev, playRev, blob)` preserving `positionMs`.
- **Single-Source Progression, Failures & Queue End**:
  - **Natural End**: On `STATE_ENDED`, both peers emit `next(expectedPlayRev)` instead of locally advancing ExoPlayer; Sequencer consumes only once while `phase == "playing"` and `expectedPlayRev` matches, dropping duplicates.
  - **Source Failure**: On matching `source.failed`, Sequencer consumes once and uses `pq.recordAutoFailure()` / `pq.nextAfterFailure()` to select the next track, bumping `playRev` and entering `phase: "preparing"` (never calling local `loader.load()` directly); if circuit-broken or no next track exists, enters `phase: "ended"` (`paused = true`, `positionMs = 0`). Guest local decode failure stays local and never skips for the host.
  - **Queue End (`repeatMode == "off"`)**: When the last item finishes (`pq.next(auto = true) == null`), Sequencer enters `phase: "ended"` (`paused = true`, `positionMs = 0`, staying on the last item) while keeping the room connection and shared queue alive. Manual `play` in `phase: "ended"` replays the last item from 0 (`playRev = rev`, `phase: "preparing"`).

### 5.3 Pre-Room Queue Preservation (Zero Extra Files, Crash-Safe)
- **Entering a room**: Serialize queue mutations, run `publisher.persist(immediate = true)` and **synchronously confirm atomic file replacement + synchronized/cleared position pref** on the single writer (`PlaybackQueueSupport.kt:125,287`). If persistence fails, abort room entry.
- **During a room**: Both `persist()` and `persistPosition()` short-circuit while `svc.listen.active == true`.
- **Exiting a room (Exact Order)**:
  1. Keep persistence gate **CLOSED**.
  2. `stopAll()` + cancel active `LtBlob` / loader jobs / crossfade decks / stale callbacks.
  3. Clear room state: `pq.set(emptyList(), 0)` + `status.resumeAt(0)` (prevents room tracks leaking if `mygo_queue_state.json` is unreadable/missing).
  4. Reset `hydrated = false` and call `ensureHydrated()` (restores private queue paused).
  5. Open persistence gate, keep the last shared track (below), and `publish()`.
- **Last shared track on exit** (`LtQueueHandoff.planExit` / `findKept`, applied in `LtSeamlessHandoff.finishExit`): the room's last current item (any phase but `empty`) stays the private current entry when this device can play it. A track this device sourced is matched in the restored queue by its private identity, or inserted right before the restored current entry (`PlayQueue.insertAsCurrent`) so the private queue resumes after it. A track streamed from the other peer is never replayed from room blobs; it becomes current only when the same song (title + artist, duration within 2s) is already in the private queue, otherwise the private queue is restored unchanged. The kept track resumes at the live room position (`ended`: 0) and keeps playing only on a manual leave of an audibly playing room; host-ended exits leave it paused. The result is persisted once the gate is open.
- **Process kill (`kill -9`)**: Cold start `onCreate()` naturally hydrates the untouched `mygo_queue_state.json`.

### 5.4 Global Add-Song UX, Etiquette, Clock & Host Policy
- **Global Add-Song Flow (No Closed Room Picker)**: Users swipe down `NowPlayingOverlay` and freely browse `Discover`, `Search`, `Library`, `Detail`, and `OfflineLibrary` (including switching plugin sources) while the room stays alive (live dot on floating `MiniPlayer`). The shared queue subpage provides a `＋ Add songs` shortcut that collapses `NowPlayingOverlay` to `Search`.
- **Add-Song Semantics, Atomic Batch Append & Auto-Play Boundary**:
  - **Single track tap**: Converges at `PlayerStore.setQueueTracks` -> defaults to `enqueueNext` (non-interrupting); track `⋯` menu (`track_row.asuka:38`, `offline_library.asuka:25`) exposes all 3 explicit verbs (`Play next`, `Add to queue`, atomic `Play now` `pick`). If Asuka's `snackbar` supports action buttons, also attach `[Play now]`; otherwise rely on `⋯ -> Play now`.
  - **Bulk playlist / album / offline / station action (Plan A)**: Pre-filter `track.unavailable` and `remoteMode` tracks client-side, then send one batch `append` (client-shuffled for `Add shuffled`). Sequencer atomically: validates `guestPolicy` -> preserves order while deduplicating against both `pq` and within-batch `itemId`s -> truncates to `200 - pq.size` -> commits once -> replies with `{acceptedIds, truncated}` so sender retains private mappings strictly for `acceptedIds`, drops rejected/truncated pending mappings, and displays accurate feedback (`"Added N, queue full"` / `"Queue full"`). Full or 0-accepted batches never trigger auto-play.
  - **Atomic Auto-Play on `empty` or `ended`**: Inside the same Sequencer commit, if pre-commit `phase` was `"empty"` or `"ended"` and `acceptedIds` is non-empty, Sequencer atomically selects the first accepted item (pinning it at the start of the newly appended segment in `playOrder` even when `shuffle == true`), zeroes `positionMs`, sets `paused = false`, bumps `playRev = rev`, and transitions to `phase = "preparing"`. Adding tracks while **manually paused** (`paused == true && phase != "ended"`, even at `positionMs == 0`) stays paused and never unexpectedly resumes.
  - **Drag Seek**: Commits on release only.
- **Human Pause vs Machine Pause**: Manual pause syncs `paused = true`; headset unplug (`ACTION_AUDIO_BECOMING_NOISY`), audio focus loss, calls, and buffering pause locally only. Volume stays local.
- **Clock Sync in Go (`pkg/lt`)**: 5-second ping + min-RTT offset estimator lives in `pkg/lt` (shared by Android and `lt-mcp`, zero JNI jitter). `positionAtMonoMs` uses a monotonic room clock (immune to wall-clock jumps); seek only when drift `> 2000 ms` on the same `playRev` while both play.
- **Host Policy (`guestPolicy`)**: Phase 1 ships `full` (default for human friends) and `read_only`, carried in the snapshot (plus explicit `NACK(read_only)` on rejected intents so guest UI never shows false success). `read_only` blocks active guest controls/queue mutations while **never** blocking `source.ready`/`source.failed` reports for already-queued tracks. On a `read_only` guest: personal browse/likes/downloads stay normal; `PlayShuffleButtons` stay in place disabled/dimmed (no layout shift); track rows stay full opacity and toast `"Host set room to read-only"` on tap; `⋯` omits the 3 queue verbs; never falls back to local playback.

### 5.5 Background Prefetch: Next Track at 70% & Queue Covers
Both are best-effort and outside the Sequencer: they never change `rev`, `playRev` or the snapshot, and any failure only drops the prefetch (the current track is never skipped or interrupted).
- **Shared policy** (`NextPreloadPolicy`, also used by normal playback with crossfade off): the next item is exactly what an automatic advance plays (`playOrder`, `repeatMode`, `shuffle`; none on `repeat one` or at queue end). It is armed once the current item is `playing` with its blob, not paused, and the room-clock position reaches 70% of `durationMs` (> 0).
- **Next-track preload** (`LtNextPreloader`): at most one per room. The next item's `sourcePeer` fills a fresh `LtBlob` from its private track (HLS/DASH, `remoteMode` and missing tracks are skipped silently), registers it in Go and sends `source.preload {itemId, blob: {blobId, length, mime}}`; the other peer accepts it only for the next-up item that sender owns and pulls it in the background. A preload starts only after the current track's own transfer has finished filling. When that item becomes current (auto-advance or a manual skip to it), the source promotes the running fill and reports `source.ready` with its `blobId` at once; the receiver adopts the running pull when the `playing` snapshot carries that `blobId`. Each peer derives the next item from the same snapshot, so either side revokes / cancels its half on its own as soon as the next-up item changes (`enqueueNext`, `remove`, `shuffle`, `repeat`, `clear`, `playItem`), on plugin revocation, on `room.disconnected`, on room exit, or when the fill fails (including 403).
- **Queue covers** (`LtQueueArtPrefetch`): once the current item is `playing`, each peer resolves covers (≤ 1 MiB) for the items it sourced, one at a time, upcoming first (play order after the current item, wrapping, window of 40, ≤ 24 MiB held), publishes each as a complete room-scoped art blob and sends `source.queueArt {arts: [{itemId, artBlobId}]}`; the other peer pulls them one at a time. Covers live in the room's `art/` dir and reach the UI only as `lt-art:<blobId>` refs that resolve inside that dir; they are dropped when their item leaves the queue, when the source plugin is revoked, and on room exit. Both messages are re-sent after a reconnect.

---

## 6. Headless LLM Peer Extension (`cmd/lt-mcp`, Phase 2 Companion)

Because `pkg/lt` has zero Android dependencies, an AI agent listens together by running **`cmd/lt-mcp`** as an ordinary **guest Peer** (occupying the 1v1 guest slot):

- **Transport**: Phase 2 ships **local `stdio` only** (for Claude Code / Codex / desktop agents; `pion/ice` automatically picks LAN direct on the same Wi-Fi). Remote HTTPS + Bearer bridge is deferred until real demand (and if added, must require explicit opt-in, Bearer auth on **every** tool including read-only, and never expose arbitrary server paths).
- **Zero-Waste Audio Access**: Continuously receives `rev` snapshots + current `lyricsBlobId` (decoded with `pkg/music.Lyrics`); **only sends `blob.pull(blobId)` when the LLM invokes `listen`**. Only the current blob is kept in a room-scoped temp dir (deleted on switch/exit; no LRU needed).
- **MCP Surface**:
  - Read: `now_playing` (metadata, elapsed time, active lyric line), `get_queue`, `get_lyrics`, `listen` (pulls active `blobId` and returns `{path, mime, complete, superseded}` for multimodal audio models).
  - Write (gated by host `guestPolicy`): `control` (`play`/`pause`/`next`/`prev`/`seek`), awaiting host `ack`/`nack`. Queue reorder of existing `itemId`s and optional local-file playback (`lt-mcp` as `sourcePeer`) are deferred to Phase 2.5/3. (AI never triggers remote plugin resolution; song suggestions for host's plugins, if ever added, are explicit host-UI suggestion toasts.)
- **Security Framing**: Phone exposes zero HTTP ports, leaks zero cookies/URLs, and AI cannot touch likes/follows/auth. Leaving the room immediately stops all future access (without claiming to recall bytes already handed to a model).

---

## 7. Phased Implementation Plan & Verification Gates

### Phase 0 — Feasibility Spike (Verified — ALL 3 GATES PASSED)
1. **Binary Size, 16 KB ELF Alignment & API 36 `net.Interfaces()` — PASS**:
   - `arm64-v8a` delta `+4.10 MB` (`14.92 -> 19.02 MB`, gate `≤ +5 MB`); `armeabi-v7a` `+3.94 MB`, `x86_64` `+4.42 MB`; all 3 ABIs pass `0x4000` (16 KB) ELF LOAD alignment.
   - Native `armeabi-v7a` `pkg/lt` Go test suite passes on Android 16 hardware.
   - Verified under real production SELinux domain `u:r:untrusted_app:s0` (`sdk_int=36`, `target_sdk=36`): Go stdlib `net.Interfaces()` fails (`netlinkrib: permission denied`), while `wlynxg/anet` (patched in temporary `GOWORK` to strip both `zoneCache` `//go:linkname` directives with `grep -c` guards) succeeds (`9` interfaces, `2` UDP host candidates) — **Kotlin `LinkProperties` injection is NOT needed**. `pkg/lt` must always receive `context.cacheDir/lt` (Android `untrusted_app` denies `/data/local/tmp`).
2. **PQC Handshake Budget (`vnet` 2% loss / 1500 MTU / ~55 ms WAN RTT, 40 trials) — PASS**:
   - **`ML-DSA-44` (`4,011 B` cert) + `X25519MLKEM768`**: QUIC+Admit p50=`205 ms`, **p95=`394 ms`** (ICE+QUIC+Admit p95=`549 ms`, 0 failures, 0 MTU drops) vs `Ed25519` QUIC+Admit p95=`265 ms`.
   - **Locked for Phase 1**: `X25519MLKEM768` + `ML-DSA-44` + `SessionTicketsDisabled = true` + fail-closed out-of-band `expectedHostPeerId` pinning + channel-bound `lt-admit-v1` EKM HMAC (re-admitting same `peerId` on reconnect while rejecting any other `peerId`).
3. **End-to-End `LtBlob` Playback over UDP TURN — PASS**:
   - Forced `relay <-> relay` UDP TURN on real Android 16 `u:r:untrusted_app:s0` -> Media3 1.11.1 `ExoPlayer`: admitted **`pull_open_to_ready_ms = 117 ms`** (`first_byte_to_ready_ms = 102 ms`, gate `< 1500 ms`), `simplecache_new_keys = 0`.
   - Host-first `Revoke()` unblocks flow-controlled `stream.Write` in `0 ms` via direct `CancelWrite(ErrCodeGone)`; duplicate `(peer, blobId)` pulls replace the stale reader cleanly; `FIN` verifies `expectedLength`; Kotlin `LtBlobDataSource` throws non-retryable `FileNotFoundException` on abort/truncation and `POSITION_OUT_OF_RANGE` past done EOF (note: M4A with `moov` at EOF naturally waits for full download under sequential tailing).
   - Fixed synthetic `icePacketConn` remote address (no spurious QUIC migration; reconnect via fresh ICE + QUIC on `Failed`). `lt-server` enforces slot TTL, bounded slots, ephemeral HMAC TURN credentials, and a `PermissionHandler` denying loopback/private peer relay targets.

### Phase 1 — MVP (Ephemeral 1v1 Rooms)
- **Deliverables**: `pkg/lt`, `jam-worker/` (Cloudflare Workers free-tier Durable Object signaling + sealed `/code/` + STUN/TURN creds), `cmd/lt-server` (self-hostable Go binary with in-memory `H(roomSecret)` + `/code/` + ICE + UDP STUN/TURN + Dockerfile), Kotlin `mygo_core.listen` (`ListenController.kt`, `ListenBlobTransfer.kt`, `ListenExtrasTransfer.kt`, `LtBridgeClient.kt`, `LtWire.kt`, `LtRoomState.kt`, `LtBlob.kt`), surgical player hooks, `MyGoListen` + `.asuka` UI (`listen_store`, `listen_sheet`, `listen_server_dialog`, Experimental Settings toggle + deep jump, NowPlaying badge beside audio output, `jam/join` deep-link confirmation + 6-char room code, Plan A global add-song, current-track artwork & synced lyrics P2P blobs), `redaction_vectors.json` update.
- **Verification**:
  - `go test -race ./pkg/lt...` (including shared `peerId` / `roomSlot` / admission HMAC vectors).
  - JVM unit tests: `LtRoomState` (dedup before `PlayQueue` insert, `preparing -> ready/failed` handoff, concurrent `next(expectedPlayRev)`, repeat-one preserving `blobId`, 403 `bypassCache` returning different known bytes without splicing cached prefix, `guestPolicy` filtering); `LtBlob` (3-state EOF/abort, slow reader non-blocking, `RESET(gone)` on drop, 1 pull per `(peer, blobId)`).
  - Dual-emulator E2E (API 36 + API 24): join via deep link, guest notification/media-button skip, guest-sourced track playback, concurrent skip, `svc wifi` toggle recovery, pre-room persistence failure & post-commit `am kill` private queue restore, room exit interleaving with `onDestroy()`, `signOut` immediate revoke.

### Phase 2 — Headless MCP Peer (`cmd/lt-mcp`, Implemented)
- `cmd/lt-mcp` headless guest Peer (`stdio` JSON-RPC 2.0: `join_room`, `leave_room`, `now_playing`, `get_queue`, `get_lyrics`, `listen`, `control`).

### Phase 2.5 / 3 — Deferred Edge Formats & Extensions
- HLS/DASH sanitized manifest + segment proxy; optional playback-speed drift smoothing (`0.97–1.03×`); gated TURN over TLS/443 and range-offset `LtBlob`; `cmd/lt-mcp` queue reorder & local-file playback.
