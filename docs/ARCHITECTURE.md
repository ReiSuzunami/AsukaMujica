# AsukaMujica Architecture Specification (v3)

- **License**: GNU AGPL-3.0 (compatible with `egoist/mygo-music`)
- **Distribution**: GitHub Releases only (sideloaded APKs; not targeting Google Play) — 4 APKs per release (`arm64-v8a`, `x86_64`, `armeabi-v7a` passive community support, and `universal`)
- **Pinned Upstreams**:
  - `egoist/asuka`: CLI `0.3.3` (audited commit `8f18081dc8f153a9517fc0dedc84cfe2dfec2333`)
  - `egoist/mygo-music`: commit `a717245f18e773f27ffe9ee08b330dd101218515`
  - `egoist/mygo-music-youtube-music`: commit `eb4e42abc22e5fbd04df691aa0633cdaa1ad7a63`

---

## 1. High-Level Architecture

Thin `.asuka` UI layer (native Android Material 3 Expressive) + single Android Gradle Platform Package (`packages/mygo-core`) backed by a Go `c-shared` plugin engine (`go/mygo-bridge`, embedding `MoeForge/moejs` + upstream `plugin`/`music`/`i18n` packages).

```text
AsukaMujica/
├── LICENSE                              # AGPL-3.0
├── CONTRIBUTING.md                      # Contribution guidelines & architectural invariants
├── asuka.toml                           # id, scheme="mygo-music", [android.manifest] networkSecurityConfig
├── docs/ARCHITECTURE.md                 # This specification
├── tests/redaction_vectors.json         # Shared Go + Kotlin log-redaction test vectors
├── go/mygo-bridge/                      # Go c-shared module -> libmygoplugin.so (16KB aligned)
│   ├── pkg/{i18n,music,plugin}/         # Synced upstream packages + surgical Android hooks
│   ├── pkg/bridgecore/                  # Thread-safe plugin registry, versioned install, JSON-RPC dispatch
│   ├── bridge/                          # C ABI exported functions & host callback bridge
│   └── scripts/build-android.sh         # NDK 29 cross-compile for arm64-v8a, armeabi-v7a, x86_64
├── packages/mygo-core/                  # Unified Android Platform Package (1 Gradle module)
│   ├── mygo_core.asuka                  # platform interface: MyGoHost, MyGoPlayer, MyGoMarket
│   └── android/
│       ├── src/main/jni/                # Thin C JNI shim calling libmygoplugin.so
│       ├── src/main/jniLibs/<abi>/      # libmygoplugin.so
│       ├── src/main/kotlin/.../
│       │   ├── runtime/                 # Bridge JNI bindings, host callbacks, L1 virtual ffmpeg, HeadersStay
│       │   ├── auth/                    # ProfileStore WebView, Client Hints, CustomTabs loopback, QR export
│       │   ├── player/                  # Media3 1.11.1 ExoPlayer + MediaSessionService + ResolvingDataSource
│       │   └── market/                  # Coordinator for discovery, 302 checks, SAF import, deferred hot-swap
│       ├── src/main/res/xml/mygo_network_security.xml  # Preserves ISRG X1/X2 + allows self-hosted/CDN HTTP
│       └── consumer-rules.pro           # Targeted R8 keep rules for JNI & AsukaModuleProvider
└── src/                                 # Thin MD3E Asuka UI (.asuka): theme, components, screens, stores, models
```

---

## 2. Threat Model (Personal Single-User Music Player)

AsukaMujica runs on a single user's Android device with user-chosen plugins. Security defenses MUST be calibrated to this threat model so engineering complexity and user experience stay healthy.

### 2.1 Real Threats (Strictly Enforced)
1. **Cross-Origin Plugin Impersonation**: Uninstalling plugin source A and installing source B with the same plugin ID MUST NOT inherit A's cookies, `storage.json`, `settings.json`, or `granted.json`. Enforced via `plugin-data/<id>/.origin-lock.json`, ignoring embedded `.origin.json` on local imports, and requiring explicit Clean Reset on cross-origin conflicts or replacements.
2. **Cross-Account Cache Leakage**: Signing out or switching accounts MUST NOT serve the previous account's cached audio or authenticated artwork. Enforced via `sessionGen` in hashed audio/artwork cache keys, explicit cache purge + playback stop on `signOut` / `removePlugin` / clean-reset install, and a write-ahead `identityDirty:<id>` flag surviving process kills between Go disk writes and prefs commits.
3. **Cross-Site & HTTPS→HTTP Downgrade Credential Leakage**: Redirects MUST NOT forward credential headers (`Cookie`, `Authorization`, `Proxy-Authorization`, or custom headers containing `auth`/`token`/`key`/`secret`/`session`) to cross-site hosts, and `https -> http` downgrades (even same-host) MUST strip credentials and `Referer`.
4. **WebView, Backup & First-Party Token Safety**: `host.webSignIn` MUST check `WebViewFeature.MULTI_PROFILE` and NEVER wipe the default `CookieManager`. First-party GitHub API/PAT/OAuth calls are strictly HTTPS-only. Optional HTTPS GitHub prefix mirrors (`SetGitHubMirror`) are user-chosen trust roots for marketplace metadata/archives; personal GitHub PATs and cookies MUST NEVER be sent to mirrors, mirror requests/redirects MUST remain HTTPS-only (while permitting HTTPS CDN redirects so real-world mirrors work seamlessly), and mirror routing is snapshotted once per marketplace operation. Cloud/device backup (M2) uses an explicit `<include>` whitelist while keeping `plugin-data/` and `queue_state.json` under `noBackupFilesDir/`.
5. **Accidental Secret Disclosure in Logs & UI Errors**: Shared Go/Kotlin redaction strips URL userinfo/fragment, masks query parameter values, masks credential headers, `Bearer`/`Basic`, exact sensitive key-value pairs with value length >= 16, and >= 40-char opaque blobs before surfacing errors or release logs.
6. **Path Traversal & Arbitrary Execution**: Canonical cache-directory containment in `resolveArtwork`; pure-JS plugin bundles only (never `execve` from writable storage); preserve Android 7.0 ISRG Root X1/X2 certificates in `mygo_network_security.xml`.

### 2.2 Out-of-Scope Paranoia (Do NOT Re-Introduce)
- **Ordinary `host.storage` writes are NOT identity changes**: Plugins use `host.storage` as a general KV store (likes, playlists, playback tokens, `stream()` state). `storage.set`/`remove` MUST NEVER increment `sessionGen`, clear caches, or interrupt live playback.
- **No mid-stream playback circuit breakers for UI/auth taps**: Tapping Sign In, cancelling a QR/WebView prompt, or changing a plugin setting MUST NOT abort currently playing audio. Never re-introduce per-read `SessionGuardDataSource` checks or audio buffer zeroing.
- **No per-host HTTP interception popups for plugins**: Plugin HTTP requests (including NetEase/CDN/NAS `http://` media URLs) are governed by `manifest.permissions.network`, not interactive prompts.
- **No multi-file digest/state-rev reconciliation machinery**: Write-ahead `identityDirty:<id>` covers mid-mutation process kills cleanly without `.state-rev` fsyncs, four-file SHA digests, or volatile cache bypasses.
- **No whole-JSON redaction clobbering**: Keep URL paths, readable diagnostics (`"token expired"`), and benign JSON fields (`"author"`, `"design"`, `"signal"`) intact.

---

## 3. Core Subsystem Designs

### 3.1 Go Plugin Runtime Bridge (`go/mygo-bridge`)
- Compiles upstream `moejs` (JS + build-free TS type stripping + WebAPI + `Intl` + static export discovery for all **46** `source.go`/`plugin.go` methods) + `headers.go` + `install.go` + `community.go` into `libmygoplugin.so` via `CGO_ENABLED=1 go build -buildmode=c-shared`.
- **3-ABI Native Build & 4-APK Distribution**: Built via `go/mygo-bridge/scripts/build-android.sh` with NDK 29 and strict `0x4000` (16 KB) ELF LOAD alignment across `arm64-v8a`, `x86_64`, and `armeabi-v7a` (with a minimal Go `-overlay` fixing `moejs`'s 32-bit `whatwgurl` `int` overflow). `armeabi-v7a` is maintained under **passive community support**: CI enforces compilation, `GOARCH=arm GOARM=7` Go tests (qemu-user), 16 KB ELF alignment, and `zipalign`, and releases ship 4 APKs (`arm64-v8a`, `x86_64`, `armeabi-v7a`, `universal`).
- **Surgical Android Hooks & Policies**:
  1. `SetSpawnHandler(fn)`: Replaces direct `os/exec` with a pluggable host callback (`SpawnProcess` interface), preserving exact upstream error contracts.
  2. `SetWebSignIn`, `SetOpenURL`, `OnSignInPromptAttempt`: Bridged through C callbacks to Kotlin `mygo-core/auth`.
  3. `SetHTTPProxy`: Passes Android system HTTP proxy settings to Go `http.Transport.Proxy` (VPNs route transparently via kernel).
  4. **Origin-Lock Persistence**: Stores `{repo}` in `plugin-data/<id>/.origin-lock.json`. Different-repo conflict requires Clean Reset (`mode=1`). Local-to-local reinstall (even after uninstall) lets the user choose Keep Data (`mode=2`) or Clean Reset (`mode=1`). When another source currently owns `<id>`, the user gets a 1-step "Replace & Reset" (`mode=1`, atomically wiping old code and old data) instead of a dead-end Cancel prompt. Local imports always ignore embedded `.origin.json`.
  5. **Adaptive Mobile Memory Limit**: `SetMemoryLimit` scales by device RAM when Kotlin passes `0` (`< 3 GB` RAM → `64 MiB`, `< 6 GB` → `128 MiB`, `>= 6 GB` → `256 MiB` matching desktop upstream), retaining upstream timeout and 1s heartbeat watchdog behavior.
  6. **Unified Redirect Policy**: Aligned across Go plugin `fetch`, Go `music.HeadersStay`, and Kotlin `HeadersStay` / ExoPlayer:
     - Same host or subdomain on the same effective port (including default-port `http -> https` upgrades): keep headers (matching upstream desktop behavior).
     - Cross-site or cross-port redirect: strip credential headers (`Cookie`, `Authorization`, `Proxy-Authorization`, and custom headers whose name contains `auth`/`token`/`key`/`secret`/`session`); preserve `Referer`, `Origin`, `User-Agent`, `Range`, `Content-Type`.
     - `https -> http` downgrade (even same-host): strip credential headers AND `Referer`.
  7. **Rate-Limit-Free Update Checks**: HTTP 302 `Location` tag probing on `https://github.com/<repo>/releases/latest` + git smart HTTP `info/refs` HEAD probe before falling back to GitHub REST API.
  8. **Platform Asset Matching**: Recognizes `"android"` alongside desktop platforms (pure JS/asset bundles only).
  9. **Official Web Catalog + Zero-API HTTPS GitHub Download Mirror (`SetGitHubMirror`)**: Community discovery loads upstream's official catalog (`https://music.egoist.dev/plugins/`, 15s timeout, 5-minute TTL cache with stale-cache fallback and local search & pagination, falling back to `api.github.com` only if unavailable). Plugin installs and updates use zero-`api.github.com` `github.com` paths (`releases/latest` → `expanded_assets` → `git/info/refs` → `archive/*.zip`) so non-Cloudflare file-only mirrors (`ghfast.top`, `wget.la` [source-archive fallback], `eogh.719831.xyz`, `hub.glowp.xyz`, plus custom HTTPS mirrors) work without hitting GitHub API rate limits; repos confirmed to have no GitHub Release track default-branch HEAD SHA to stay consistent with direct mode. Personal GitHub PATs are NEVER attached when a mirror is active; each operation snapshots its mirror once; mirror traffic and redirects remain strictly HTTPS-only (allowing mirror CDN redirects without credentials); `plugin.fetch()` and `HeadersFor` are unaffected.

### 3.2 `host.spawn` Android Compatibility
- **L1 (Active)**: Socketless virtual `ffmpeg` interceptor for known `-listen 1 http://127.0.0.1:<port>/` invocations (normalizing bare `ffmpeg`, `/opt/homebrew/bin/ffmpeg`, `/usr/local/bin/ffmpeg`). Probes upstream URL via OkHttp before emitting `"Input #0"` so ExoPlayer streams original Opus/AAC/WebM/HLS directly with zero local socket overhead or battery drain, and exits non-zero on probe failure so plugin fallbacks run naturally.
- **L2 (M4 Optional `Full` Codec Variant)**: Delivered in M4 inside the same `packages/mygo-core` module gated by Gradle property `-PmygoFullCodecs=true` (`ORG_GRADLE_PROJECT_mygoFullCodecs=true`), shipping an optional `Full` variant APK with in-process FFmpeg decoding (ALAC/APE/WMA/AC3/DTS) and edge-case stream adaptation while keeping the default `Standard` APK lean.
- **L3 (Dropped)**: No bundled `yt-dlp` / NewPipeExtractor.

### 3.3 Media3 Background Player, Identity Generation & Caching (`packages/mygo-core/.../player`)
- **Media3 1.11.1** (`media3-exoplayer`, `hls`, `dash`, `datasource-okhttp`, `session`), matching Asuka's own Media3 version.
- **`MediaSessionService` (`foregroundServiceType="mediaPlayback"`)** owns the playback queue (`itemId`, `queueVersion`, `repeatMode`, `shuffle`, `setQuality`, consecutive-failure circuit breaker, IO-thread atomic `queue_state.json`), live `stream()` resolution, `played()` reporting, `PlaybackRemote` 1s polling, audio focus, and `ACTION_AUDIO_BECOMING_NOISY`.
- **Decoupled `sessionGen` Lifecycle**:
  - `sessionGen` is strictly a **cache & remote-session namespace**, NOT a mid-stream read abort guard.
  - Increments ONLY on: `signIn` success (once, after Go returns), failed/cancelled `signIn` ONLY when `storageMutated == true`, `signOut` success, `setSetting` success, `removePlugin`, and clean-reset install.
  - **Explicit Playback Stop**: `signOut`, `removePlugin`, and clean-reset install invoke `MyGoMediaSessionService.stopPluginPlayback(pluginId, reason)` to cleanly stop that plugin's active track (showing `"Signed out"` instead of an IO error). `signIn` success and `setSetting` success purge caches without interrupting the currently playing track (next track resolves under the new identity/settings).
  - **Write-Ahead Persistence (~30 LOC)**: Before invoking Go on an identity-mutating call, synchronously `commit()` `identityDirty:<id> = true`. After Go returns, purge that plugin's disk caches, then atomically `commit()` incremented `sessionGen` and clear `identityDirty:<id>`. On cold start, any `identityDirty:<id> == true` triggers cache purge + `sessionGen` advance + dirty clear.
- **Session-Isolated Caching**:
  - Audio (`SimpleCache` custom `CacheKeyFactory`): SHA-256 of `"{pluginId}|{trackId}|{quality}|{sessionGen}"` (never keyed by `127.0.0.1:<port>`, never contains plaintext cookies).
  - Authenticated Artwork (`HeadersFor(url, "image")`): Fetched via OkHttp with unified `HeadersStay`, downsampled to adaptive max dimension (`480px` on low-RAM / API < 28, `1200px` otherwise), cached on disk keyed by SHA-256 of `(pluginId, sessionGen, sizeBucket, url)`, plus an in-memory path cache in `BridgeCoordinator` (cleared on `bumpSessionGen`) for zero-stat repeat lookups.

### 3.4 Authentication, Deep Links & Atomic Hot-Updates
- **`host.webSignIn`**: Uses `androidx.webkit:1.14.0` `ProfileStore` + `WebViewCompat.setProfile` when `WebViewFeature.MULTI_PROFILE` is supported; strips `; wv` and overrides both `userAgentString` and `WebSettingsCompat.setUserAgentMetadata` (Client Hints). Fails gracefully when `MULTI_PROFILE` is absent.
- **`host.signInPrompt`**: Renders QR via `std/qrcode` plus Save to Gallery (`MediaStore` / SAF), Open in App/Browser, and Copy.
- **`host.waitForRedirect`**: Chrome Custom Tabs + `127.0.0.1:<port>` listener returning an escaped, CSP-hardened page with `mygo-music://auth-complete`.
- **Atomic Deferred Hot-Update**: Immutable versioned directories (`plugins/.versions/<id>/<ts>-<rand>/`) + atomic `<id>.active.json` pointer (`fsync` + `rename` + `prevDir` rollback) + cold-start GC. Active playback/sign-in defers VM swap until idle; permission expansion (`asksForMore`) revokes inherited process grants and requires confirmation.

### 3.5 Network Security & Selective Backup
- **`mygo_network_security.xml`**: Overrides `@xml/asuka_network_security` via `[android.manifest].applicationAttributes` (`tools:replace="android:networkSecurityConfig"`). Explicitly retains `<certificates src="system" />`, `@raw/asuka_isrg_root_x1`, and `@raw/asuka_isrg_root_x2` for Android 7.0 (API 24) HTTPS compatibility while permitting cleartext traffic for loopback, CDN media, and self-hosted HTTP servers (Navidrome/Subsonic/NAS).
- **Selective Backup (Implemented in M2)**: Keeps `allowBackup="true"` with strict `<include>` whitelists in `dataExtractionRules` (API 31+) and `fullBackupContent` (API 24–30):
  - **Excluded by placement in `noBackupFilesDir/`**: `plugin-data/` (cookies, `storage.json`, `settings.json`, `granted.json`, `.origin-lock.json`) and `queue_state.json` (may contain signed artwork URLs).
  - **Excluded by omission**: `mygo_core.bridge` prefs (`sessionGen` / dirty flags), WebView profiles, audio/artwork caches.
  - **Included in whitelist**: `mygo_user.xml` (UI preferences, mirrored language/quality), `user.db` (favorites, history, playlists, SAF root metadata, and installed source intent `(id, repo, version, kind)` so restored devices offer one-tap "Restore N sources" via normal `InstallVersionedWithOriginLock` with fresh origin locks and zero copied cookies).

### 3.6 UI Architecture (Native Asuka MD3E)
- Uses Asuka 0.3.3's native Android **Material 3 Expressive (MD3E)** host (`Theme.Material3Expressive.DayNight.NoActionBar`, `com.google.android.material:material:1.14.0`, `dynamicColor = true`, accent `#7c3aed`).
- Strict typography, 4dp spacing grid, shape tokens (`Small 8dp`, `Medium 12dp`, `Large 16dp`, `LargeIncreased 20dp`, `ExtraLarge 28dp`, `Full 999dp`), and MD3E spring presets live in `src/theme/theme.asuka`. Media lists use `List(appearance: .bare)` with unified 16dp row margins; settings/library/sources groups use segmented rounded containers (`16dp` outer / `4dp` inner / `2dp` gap).
- **Two-Layer Color Boundary**: App shell roles come from Monet / `#7c3aed` via `MyGoHost.themeTokens()` (with early frame-0 `DynamicColors` pre-create wrapping while `AsukaRuntime.themeVersion == 0` so custom and native widgets never split across palettes); Now Playing renders a real blurred album-cover ambient backdrop (`MyGoAmbientBackdrop`: API 31+ `RenderEffect` / API 24–30 64px box-blurred wash with contrast-capped alpha verified against composed tint, veil-free band, and crossfade layers so `onSurface >= 7:1` even on pure-white covers in dark mode) paired with `MyGoHost.extractAlbumPalette(path, dark)`, falling back to live `themeTokens` when artwork is absent.
- **Native Expressive UI Modules (`packages/mygo-core/.../ui/`)**: `ThemePalette` (`themeTokens`, `extractAlbumPalette`, API 24–36 `haptic`), `ArtworkBitmaps` (validation-first artwork cache keyed by `(canonicalPath, lastModified, sidePx, variant)`), `MyGoAmbientBackdrop` (visibility-gated blurred cover wash + crossfade + scrim), `MyGoArtworkFrame` (API 28+ chromatic hardware drop glow, 1px specular glass rim, deterministic FNV-1a 8-triad generative radial vinyl monogram fallback), `MyGoIcon` (7 official Material Symbols Rounded vector drawables: `lyrics`, `shuffle`, `repeat`, `repeat_one`, `queue_add`, `album`, `music_note`), `WindowPolish` (API 24–26 opaque black navigation bar + non-capturing `OnHierarchyChangeListener` horizontal scrollbar guard), `MyGoWavySeekbar` (48dp touch height with centered 4.5dp/8dp wavy track & 3.5×16dp pill thumb), `MyGoPlayButton` (AndroidX `SpringAnimation` morph), `MyGoLyricsView` (Apple Music depth-of-field `RecyclerView`: 23sp/15sp, left-anchored `0.92×` scale, 0.24 focus band, API 31+ progressive distance blur cleared on recycle, 14sp active credit, 72dp edge fade), and `MyGoLoadingIndicator` (MDC 1.14.0 contained polygon morph).
- **3-Tab Shell, Full-Window Utility Overlay, Same-Window `Overlay` NowPlaying & Floating Concentric `MiniPlayer`**: Primary navigation uses 3 tabs (`Discover`, `Search`, `Library`), while `AppSettings`, `Sources`, and `PluginSettings` run in a full-window modal `Overlay` (`UtilityPanel`, matching host `MaterialToolbar` at 64dp/`.title3`/`arrow.backward` with fade transition) that hides the bottom bar and unwinds history via Back without stack cycles. `SourceCapsule` opens a dedicated `"Switch Source"` bottom sheet (eliminating Material PopupMenu radio leaks). Now Playing runs in a same-window modal `Overlay` (with `shared:` cover transition, vertical drag-down dismiss, continuous height-aware `coverSize` across 16:9 and 20:9 displays, and step-back `dismissOn: [.escape, .back]`); the floating concentric `MiniPlayer` (`radius: 20`, `padding: 8`, `radius: 12` artwork, `20dp`-inset bottom progress hairline, unified album foreground roles, rail/landscape `safeBottom`/`safeRight` insets, `360dp` bottom-right dock in wide layouts, and `92dp + safeBottom` list clearance) hovers cleanly above the tab bar.
- **Landscape Lyrics Stage**: A phone in landscape (`models.usesLyricsStage`) shows only lyrics (`LyricsStage`), laid out in the full window so neither the system bars nor the controls move a line; a window 500dp tall or more keeps the cover beside the controls (`LandscapeSplit`) and offers a remembered switch. The controls come at a tap and leave after 3 s of playing. `MyGoWindowStage` hides the bars (through the host's own `AsukaDisplay`) and keeps the screen on only while the stage is shown, focused and uncovered. `MyGoFlowBackdrop` composites four twisted copies of the cover opaquely at 1/8 scale under one contrast-capped alpha; its pulse reads `EnergyTimeline`, low-end levels stamped with media time in each player's audio tap, at the playhead, because the sink is fed well before it is heard.
- Strictly neutral empty state (zero hardcoded third-party plugin repo names in shipped UI/locales).

---

## 4. Milestones & Acceptance Gates

### M0 — Feasibility & Release-APK Spike (Completed: `0a2961c`, `3438ce0`)
- Cross-compiled `go/mygo-bridge` with NDK 29 across all 3 ABIs (16 KB ELF aligned); passed `go test -race ./...` + 46-export `demo-plugin`.
- Built signed R8 Release APK embedding `packages/mygo-core`, verified `zipalign -c -P 16 -v 4`, and smoke-tested YouTube Music, Bilibili, and NetEase plugins on API 36 & API 24 emulators.

### M1 — Core Engine Hardening & Usable NetEase-First Client (Completed: `992e8d5..0573e9d`)
- Immutable versioned plugin directories + atomic `.active.json` pointer + crash-safe GC; attempt-scoped single-flight sign-in; structured `CallResult`; Media3 service-owned queue & persistence; modular Asuka UI & i18n (`en` / `zh-CN`); G1–G5 gates passed across API 36 & API 24.

### M1.5 — De-bloat, Threat-Model Calibration & MD3E UI Refresh (Completed: `0573e9d..30dc15b`)
- **Go & Kotlin De-bloat (~500 net LOC removed)**: Removed `onStorageMutated` `sessionGen` hook, pre/failed sign-in bumps, `SessionGuardDataSource` & buffer zeroing, `.state-rev` / four-file digest reconciliation machine, and legacy pre-release cleanup code. Replaced with ~30-line write-ahead `identityDirty:<id>` persistence and explicit `stopPluginPlayback` on `signOut` / `removePlugin` / clean-reset.
- **Compatibility Calibration**: Unified Go + Kotlin redirects (same-host/subdomain + `http->https` upgrade keep; cross-site credential denylist keeping `Referer`/`Origin`; `https->http` downgrade strips credentials + `Referer`); simplified Go + Kotlin log redaction backed by shared `tests/redaction_vectors.json` (16 vectors); adaptive JS memory cap (`64/128/256 MiB`); DPR-scaled artwork (`480/1200px`) + in-memory path map; local reinstall keep/reset + 1-step cross-origin "Replace & Reset".
- **MD3E UI Refresh**: Initial `src/theme/theme.asuka`, icon-driven `NowPlaying`, auto-loaded Community Directory + menu-collapsed plugin cards in `Sources`, virtualized `List` track lists, zero-flash `Artwork`.
- **Exit Gates Passed**: Playback continuity during sign-in/cancel/setting/like; `signOut` stop + cache purge + kill-9 dirty-flag recovery; Go + Kotlin redirect matrices; 16 shared redaction vectors; live 4-plugin matrix (NetEase × 2, Bilibili, YouTube Music) on API 36 & API 24; signed 16 KB Release APK; threat-model-calibrated cross-family review.

### M1.6 — MD3E UI/UX, Native Expressive Components & Motion Overhaul (Completed: `fffb17e..028fc4e`)
- **Native Expressive UI Modules (`packages/mygo-core/.../ui/`)**: `ThemePalette` (`themeTokens`, perceptual HCT `extractAlbumPalette` with WCAG `≥4.5:1` on API 24–36, API-tiered `haptic`), `MyGoWavySeekbar`, `MyGoPlayButton`, `MyGoLyricsView`, `MyGoLoadingIndicator`, plus `MyGoPlayer.insertIntoQueue` for position-preserving Queue Undo.
- **Design System & Shell**: Verified Asuka `text.xml` type hierarchy (eliminating `.title` 28sp section headers), 4dp spacing grid, unified 16dp horizontal alignment, `≥48×48dp` touch targets, `List(appearance: .bare)`, segmented rounded containers, dedicated top-level `AppSettings` screen, unified top source capsule across Discover/Search/Library, and `detents: [.fit]` + `grabber: true` bottom sheets.
- **Hero Motion & NowPlaying Overlay**: Two calibrated Hero Moments (same-window `Overlay` MiniPlayer ↔ Cover `shared:` expansion + vertical drag-down dismiss; `MyGoPlayButton` spring morph + `MyGoWavySeekbar`), static HCT tonal gradient + 80% scrim background, `16dp/12dp` keyboard- and Rail-aware `MiniPlayer` with horizontal swipe-to-skip, optimistic Like heart, centered `MyGoLyricsView`, and Queue thumbnails + swipe-delete Undo Snackbar (queue drag-reorder deferred to M2).
- **Exit Gates**: Zero `asuka check` / `lintRelease` / Kotlin warnings; full Go/Kotlin/Asuka tests; signed 16 KB Release APK; dual-emulator (API 36 Light/Dark/Landscape/1.3x fontScale/reduceMotion + API 24) visual & E2E verification; cross-family code & UX reviews.

### M1.6.5 — Flagship Visual Craft, 3-Tab Navigation & Icon Polish (Completed: `a73d304..394b03f`)
- **Native Visual & Icon Core (`packages/mygo-core`)**: Fixed Monet frame-0 cold-start race (`ThemePalette.shouldApplyEarlyDynamicColors`); added native `MyGoIcon` with 7 Material Symbols Rounded VectorDrawables (`lyrics`, `shuffle`, `repeat`, `repeat_one`, `queue_add`, `album`, `music_note`); un-flattened NowPlaying HCT palette and tamed dark primary chroma (`<= 0.12`); fixed `MyGoWavySeekbar` short-segment wave ramp & 4dp flush inset; upgraded `MyGoLyricsView` to Apple Music depth-of-field (`1.0 / 0.50 / 0.35`), 64dp zero-padding edge fade, 13sp credit block, and capped 28dp interlude lane with generation-fenced smooth scroll (`LaneScrollFence`); added `WindowPolish` (opaque black nav bar + light-icon override on API 24–26 across config changes, plus `HorizontalScrollView` scrollbar hiding).
- **3-Tab Shell, Complete Pill Icons & UX Polish (`.asuka`)**: Slimmed primary nav to 3 tabs (`Discover`, `Search`, `Library`) with `Sources` in Discover toolbar, always-interactive `SourceCapsule` menu, `AppSettings`, and de-cardified neutral onboarding; added leading icons across all functional pills, buttons, filter chips, navigation strips, and popup menus; un-flattened NowPlaying `cover` backdrop (scrim on `lyrics`/`queue` only), unified 24dp alignment axis, sleek 32dp outlined quality tag, and `maxWidth: 420` landscape right column; de-bloated Discover (removed redundant Home heading, edge-to-edge single-row nav pills, landscape single-row header, pull-to-refresh); unified `Detail` hero + equal-width `Play All` / `Shuffle` buttons; cleaned Library unauthenticated state; compacted `Sources` community rows with `Installed` state & grouped permission card; upgraded `ToggleLine` to visible text + native `MaterialSwitch`; tightened `MiniPlayer` flush 12dp-inset hairline without muddy shadow.
- **Exit Gates Passed**: `asuka platform generate --check` (0 drift); `asuka check` (0 diagnostics); `asuka i18n check` (206/206); `asuka test` 61/61 (24 default + 24 `-t android` + 13 models); Kotlin offline Gradle 191/191 unit tests, 0 compiler warnings, 0 lint errors, 0 new lint warnings; cross-family reviews (Sol on Kotlin, Fable 5.2 on `.asuka` catching Android `Toggle` label Blocker & refresh/shuffle edge cases); signed 16 KB Release APK (`dist/AsukaMujica.apk`, `zipalign -P 16` + `apksigner` v2); dual-emulator visual re-verification across API 36 (Light/Dark/True Landscape/1.3× fontScale/Lyrics/Queue/No-Artwork Monet) and API 24 (Android 7.0 opaque black nav bar), 0 Logcat errors.

### M1.7 — Flagship Anti-Mechanical UI Overhaul & Strict Optical Alignment (Completed: `d275d8f..HEAD`)
- **Stage A Native Expressive Graphics, Lyrics & Window Engine (`packages/mygo-core`, `d275d8f` + `ffa9deb`)**:
  - Added `ArtworkBitmaps.kt` (validation-first cache keyed by validated `(canonicalPath, lastModified, sidePx, variant)` + unconditional `onAttachedToWindow` revalidation), `MyGoAmbientBackdrop.kt` (API 31+ `RenderEffect` / API 24–30 64px box-blurred album cover wash, visibility-gated crossfade/scrim animations, and `AmbientBackdropMath` contrast cap checking composed tint, veil-free center band, and crossfade frames so `onSurface >= 7:1` even on pure-white covers in dark mode), and `MyGoArtworkFrame.kt` (API 28+ chromatic hardware drop glow, 1px specular border, 8-triad FNV-1a generative vinyl monogram fallback).
  - Upgraded `MyGoLyricsView.kt` (23sp/15sp, left-anchored `0.92×` scale, active immediate alpha + glow, 0.24 focus band, API 31+ progressive distance blur cleared in `onViewRecycled`, 14sp active credit, 72dp edge fade), `MyGoWavySeekbar.kt` (4.5dp/8dp wavy track + 3.5×16dp pill thumb centered in 48dp touch height), and `WindowPolish.kt` (pre-create Monet + shared non-capturing `OnHierarchyChangeListener` scrollbar guard).
- **Stage B Anti-Mechanical UI & Pixel-Exact Alignment Overhaul (`.asuka`, `6210e2b` + `db0fc7d` + post-audit 16:9/Bento polish)**:
  - Replaced flat template patterns with full-window `UtilityPanel` overlay (64dp/`.title3`/`arrow.backward` `MaterialToolbar` parity, fade transition, step-back history without `AppSettings <-> Sources` loops), compact horizontal 3-segment Quality & Language switchers (`48dp` touch height), `"Switch Source"` bottom sheet (zero PopupMenu purple radio leak), `Discover` Bento feature tiles (`176×76dp`) pulling colorful carousels above the fold, `Detail` `barColor` seamlessly merged into hero album gradient with single-album cover/metadata deduplication + hidden `0:00` + unified `60dp` track row height, and `Search` underline tab strip (`48dp`, zero horizontal scrollbar).
  - Enforced strict optical rails across every surface: `16dp` shell rail including trailing `⋯` overflow icons (`TrackRow`, `Library`, `Sources`, `SourceCapsule`), `24dp` Now Playing optical rail (including seekbar `margin: [0, -2]` flush caps, containerless Prev/Next, inline quality pill, 4-icon bottom bar, and continuous height-aware `coverSize` keeping all controls visible on both 16:9 and 20:9 screens), floating concentric `MiniPlayer` (`20/8/12dp`, `20dp`-inset progress hairline, unified album foreground roles, rail/landscape `safeBottom`/`safeRight` insets, `+137px` portrait / `+127px` landscape bottom clearance), and zero-flash artwork-to-artwork palette transitions.
- **Exit Gates Passed**: `asuka platform generate --check` (0 drift); `asuka check --json` (0 diagnostics); `asuka i18n check` (209/209 synchronized, 0 unused); `asuka test` 70/70 (28 default + 28 `-t android` + 14 models); Kotlin offline Gradle 211/211 unit tests, 0 compiler warnings, 0 lint errors, 0 new lint warnings; cross-family reviews (Sol on Stage A Kotlin catching pre-validation cache bypass & composed backdrop contrast; Fable 5.2 on Stage B `.asuka` catching rail-mode `MiniPlayer` safe-area regression, 48dp seekbar pairing, trailing `⋯` 16dp alignment, and Utility toolbar parity); signed 16 KB Release APK (`dist/AsukaMujica.apk`, `zipalign -c -P 16` + `apksigner` v2); dual-emulator live-playback visual & quantitative coordinate audit on API 36 (`Medium_Phone`, 0px `Play All`/`Shuffle` & `Active`/`Select` & available/unavailable album row deltas, 63px/24dp NowPlaying rails, pure-white dark-mode contrast, true landscape, `fontScale=1.3`) and API 24 (`Android 7.0`, 16:9 full bottom controls, 64px box-blurred backdrop, live lyrics, opaque pure-black 3-button nav bar), 0 Logcat errors.

### M2 (`v0.1.0`) — Daily-Driver Streaming & Automated Releases
- Selective backup (`noBackupFilesDir/plugin-data/` + `queue_state.json`, `<include>` whitelist for `mygo_user.xml` & `user.db` source intents with one-tap restore).
- GitHub Actions Release pipeline building 4 signed APKs (`arm64-v8a`, `x86_64`, `armeabi-v7a` passive CI with qemu-user Go tests, `universal`) + 16 KB ELF + `zipalign` + `apksigner` checks.
- Differential parity harness against pinned upstream desktop `mygo-music`; optional GitHub PAT stored in Android Keystore; Gate C real-account Google `webSignIn` device report; headset/Bluetooth media keys, sleep timer, and queue drag-reorder.

### M3 (`v0.2.0`) — Local Library & Rich Playback
- Built-in local source (`id="local"`) supporting both `MediaStore` AND incremental SAF folder indexing (`.nomedia` FLAC/OST directories with metadata/embedded cover extraction).
- ReplayGain, gapless playback, crossfade, Android AudioFX equalizer integration, offline track caching & playlist export, tablet/landscape adaptive layouts & large-cover UX.

### M4 (`v1.0.0`) — Ecosystem Polish & Optional Full Codec Variant
- Optional `Full` variant APK built from the same `packages/mygo-core` module (`-PmygoFullCodecs=true` / `ORG_GRADLE_PROJECT_mygoFullCodecs=true`) bundling in-process FFmpeg audio decoding (ALAC/APE/WMA/AC3/DTS) and L2 edge-case stream adapter without bloating the default `Standard` APK.
- Android Auto (`MediaLibraryService`), ecosystem compatibility hardening, and v1.0.0 release polish.
