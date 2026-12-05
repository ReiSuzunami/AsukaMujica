# Upstream Provenance

Packages under `pkg/i18n`, `pkg/music`, and `pkg/plugin` are derived from
[`egoist/mygo-music`](https://github.com/egoist/mygo-music) under the **GNU Affero General Public License v3.0 (AGPL-3.0)**.

- **Pinned upstream commit**: `a717245f18e773f27ffe9ee08b330dd101218515`
- **Test fixture**: `examples/demo-plugin` from the same commit

## Surgical Android Bridge Additions

All Android-specific hooks and safety fixes are isolated in dedicated files (`pkg/plugin/android_hooks.go`, `pkg/plugin/origin_lock.go`, `pkg/plugin/android_hooks_test.go`) with minimal single-line hook points in `plugin.go`, `host.go`, and `install.go` to keep future upstream rebases straightforward:

1. `SetMemoryLimit` (configurable per-plugin memory cap; Android defaults to 64 MiB).
2. `SetSpawnHandler` (pluggable `SpawnProcess` interface preserving exact upstream permission/grant checks & error text).
3. `SetHTTPProxy` & `SetGitHubToken` (runtime injection from Android host).
4. Persistent `plugin-data/<id>/.origin-lock.json` preventing uninstall-then-reinstall credential/grant inheritance across different repos, plus stripping embedded `.origin.json` on local imports.
5. `pickAsset` recognizes `"android"` alongside `"darwin"`, `"linux"`, `"windows"`.
6. Rate-limit-free `CheckLatestReleaseTag` via HTTP 302 `Location` on `github.com/<repo>/releases/latest`.
