# Contributing to Asuka Mujica

Thank you for contributing to **Asuka Mujica** (**AGPL-3.0**).

## Prerequisites

- **Asuka CLI** `0.3.3` ([egoist/asuka releases](https://github.com/egoist/asuka/releases/tag/v0.3.3))
- **Go** `1.27.2+`
- **JDK** `17`
- **Android SDK** (API 36) + **Android NDK** `29.x` + CMake `3.22.1+`

## Local Build & Verification

### 1. Cross-compile Go Plugin Bridge (3 ABIs, 16 KB ELF alignment)

```bash
export ANDROID_HOME="$HOME/Library/Android/sdk" # Linux: ~/Android/Sdk
bash go/mygo-bridge/scripts/build-android.sh
```

Outputs `packages/mygo-core/android/src/main/jniLibs/{arm64-v8a,armeabi-v7a,x86_64}/libmygoplugin.so` and enforces `0x4000` (16 KB) ELF `LOAD` alignment.

### 2. Run Test Matrix

```bash
git diff --check
python3 scripts/check_uiux_spec.py
asuka check --json
asuka i18n check
asuka platform generate --check ./packages/mygo-core
asuka test --no-cache ./src/models
asuka test --no-cache -t android
(cd go/mygo-bridge && go test ./...)
```

For Android Kotlin changes, also run Gradle Debug & Release JVM unit tests (`:native-mygo-core:testDebugUnitTest :native-mygo-core:testReleaseUnitTest`) with zero Kotlin warnings.

### 3. Release Signing & GitHub Actions Releases

Never commit `.jks` / `.keystore` files or passwords to Git.

- **Local signed APK**: configure a temporary `keystore` and `keyAlias` under `[android]` in `asuka.toml` (restore afterward), set `ASUKA_KEYSTORE_PASSWORD` and `ASUKA_KEY_PASSWORD`, then run `asuka build -t android --apk`.
- **Automated GitHub Releases** ([`.github/workflows/release.yml`](.github/workflows/release.yml)): push a `v*` tag (e.g. `git tag v0.1.0 && git push origin v0.1.0`) with these repository Actions Secrets configured:
  - `ANDROID_KEYSTORE_BASE64` — base64-encoded release `.jks`
  - `ANDROID_KEYSTORE_PASSWORD` — keystore password
  - `ANDROID_KEY_ALIAS` — key alias (e.g. `release`)
  - `ANDROID_KEY_PASSWORD` — key password

## Architectural Invariants

All contributions must preserve the invariants in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md):

1. **License & Attribution**: Keep **AGPL-3.0** and preserve upstream copyright headers when syncing packages from `egoist/mygo-music` under `go/mygo-bridge/`.
2. **Single Android Platform Package**: Keep all Android native code in `packages/mygo-core` behind typed `platform interface`s. Do not import Asuka's built-in `platform/audio`, `platform/nowplaying`, or `platform/js`.
3. **Background Playback Ownership**: `MediaSessionService` (Media3) owns the playback queue, live `stream()` resolution, `HeadersFor` + redirect credential stripping, `played()` reporting, and `PlaybackRemote` polling independently of `AsukaActivity`.
4. **Origin Isolation & Session-Scoped Caching**:
   - Persist plugin origin locks in `plugin-data/<id>/.origin-lock.json`; ignore embedded `.origin.json` on local imports.
   - Cache keys must scope by `sessionGen` — never plaintext cookies or `127.0.0.1:<port>` URLs.
   - Artwork cache lookups must validate disk files via `ThemePalette.validArtwork` first.
   - Cross-site redirects strip credential headers; `https -> http` downgrades strip credentials and `Referer`.
   - Preserve `@raw/asuka_isrg_root_x1` and `@raw/asuka_isrg_root_x2` in `mygo_network_security.xml`.
   - `host.webSignIn` must check `WebViewFeature.MULTI_PROFILE` and never wipe the default `CookieManager`.
5. **16 KB Page Alignment**: All packaged `.so` binaries across all 3 ABIs must pass `0x4000` ELF alignment and `zipalign -c -P 16 4`.
6. **Modularity**: Keep authored source and test files (`.asuka`, `.kt`, `.go`, `.py`) at or under **500 lines** (excluding generated `*.asuka.kt` glue and verbatim upstream-synced files).
7. **UI/UX Guardrails** (enforced by `scripts/check_uiux_spec.py` and `uiux_spec_test.asuka`):
   - **Closed-loop motion**: every enter/push/expand transition must have a matching exit/pop/collapse animation respecting `reduceMotion`; centered modals scale+fade in-place (never drop downward).
   - **State-invariant geometry**: controls keep consistent size across states (active/inactive/loading), prefer icons over verbose badges on mobile, and unify multi-choice settings with `SegmentedControl`.
   - **Optical geometry & rhythm (`UX-GEO-01`–`UX-GEO-04`)**:
     - *Corner-mounted badges*: circular badges protruding from rounded `Artwork(S, R)` corners must satisfy `0.33 ≤ D/S ≤ 0.42`, inner disc curvature `0.85 ≤ r_in/R ≤ 1.05`, opaque cutout ring `1.5–2.0dp`, bottom clearance `≥ 3.5dp` inside the pressable row outline, and right clearance `≥ 7.5dp`.
     - *Concentric pill controls*: leading icons and trailing `IconControl`s inside `radius: 999` pills must mirror concentrically around the endcap centers (`≤ 1.5dp` delta) with unified `onSurfaceVariant` ink.
     - *Vertical rhythm & adaptive tabs*: filter strips keep balanced above/below gaps (`≤ 2.5dp` delta), section eyebrows group closer to the list below than to controls above while keeping `≥ 32dp` dismiss / `≥ 48dp` chip touch targets, and fixed tab bars spread evenly across full width (`justify: .spaceBetween`) while degrading cleanly to horizontal scroll on overflow.
     - *Flattened modals*: keep centered dialogs free of nested card-in-card frames and decorative square icon boxes; use elevated `surfaceContainerHighest` fills for inputs inside `surfaceContainerHigh` sheets.
   - **Calm, zero-clutter copy**: use `Asuka Mujica` and `MyGo Music` (with spaces), zero visible third-party streaming trademarks, concise human-friendly changelogs free of implementation jargon, and no extra license/mirror clutter in dialogs.
   - **Now Playing follows the album (`UX-COLOR-04`)**: buttons in `now_playing*.asuka` are `components.AlbumButton`, and colors come from `player.albumPalette` (only error red from `themeTokens`).
   - **One toast everywhere (`UX-TOAST-01`)**: show messages with `snackbar(...)`; `SnackbarPolish` styles and places them in the activity and in bottom sheets (a sheet is its own window, where the toast sits above the sheet, off its buttons). No `Toast.makeText` / `Snackbar.make`.
   - **Theme & surface cohesion**: bind live M3 `themeTokens`, round all cards/menus/Snackbars (`16dp`–`24dp`), keep semantic like-heart red in both themes, and suppress raw grey rectangular ripple flashes on custom scrims/rows.
