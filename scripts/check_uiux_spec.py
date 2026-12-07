#!/usr/bin/env python3
"""Automated CI guard for Asuka Mujica UI/UX invariants (see CONTRIBUTING.md §7).

Design principles for new UI work beyond static checks:
- Closed-loop motion: every enter/push/expand has a coherent exit/pop/collapse respecting reduceMotion.
- State-invariant geometry: keep control sizes stable across states; prefer icons over verbose mobile labels.
- Calm, human-friendly copy: no third-party trademarks, no tech jargon in changelogs, no dialog clutter.
- M3 cohesion: live themeTokens, rounded menus/cards/Snackbars, distinct light/dark crimson like heart.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

FORBIDDEN_VISIBLE_BRANDS = ("Spotify", "Apple Music")
FORBIDDEN_CHANGELOG_JARGON = (
    "ReplayGain",
    "ETag",
    "Snackbar",
    "16 KB",
    "FileProvider",
    "Stale-While-Revalidate",
    "extractNativeLibs",
    "zipalign",
)
MAX_AUTHORED_LINES = 500
EXEMPT_LONG_FILES = {
    "packages/mygo-core/android/src/main/kotlin/mygo_core/Mygocore.asuka.kt",
    "go/mygo-bridge/pkg/plugin/plugin.go",
    "go/mygo-bridge/pkg/plugin/install.go",
    "go/mygo-bridge/pkg/plugin/plugin_test.go",
    "go/mygo-bridge/pkg/plugin/host.go",
    "go/mygo-bridge/pkg/plugin/install_test.go",
}


class Audit:
    def __init__(self) -> None:
        self.errors: list[str] = []
        self.passed: list[str] = []

    def check(self, rule_id: str, ok: bool, detail: str) -> None:
        if ok:
            self.passed.append(f"PASS  [{rule_id}] {detail}")
        else:
            self.errors.append(f"FAIL  [{rule_id}] {detail}")


def read_text(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


def load_locale(rel: str) -> dict[str, str]:
    return json.loads(read_text(rel))


def audit_brand_and_docs(audit: Audit) -> None:
    # UX-BRAND-01: "MyGo Music" always has a space in user-facing docs and locales.
    bad_hits: list[str] = []
    for doc in ("README.md", "CONTRIBUTING.md"):
        text = read_text(doc)
        for idx, line in enumerate(text.splitlines(), 1):
            if "MyGoMusic" in line:
                bad_hits.append(f"{doc}:{idx}")
    for loc_path in sorted((ROOT / "locales").glob("*.json")):
        data = json.loads(loc_path.read_text(encoding="utf-8"))
        for k, v in data.items():
            if isinstance(v, str) and "MyGoMusic" in v:
                bad_hits.append(f"{loc_path.relative_to(ROOT)}:{k}")
    audit.check(
        "UX-BRAND-01",
        not bad_hits,
        "Consistent 'MyGo Music' spacing across docs and locales"
        + ("" if not bad_hits else f" (found MyGoMusic at {', '.join(bad_hits)})"),
    )

    # UX-BRAND-02: README has dark/light <picture> for both icon and pure-vector wordmark SVGs.
    readme = read_text("README.md")
    has_wordmark_pic = (
        "docs/assets/wordmark-dark.svg" in readme
        and "docs/assets/wordmark-light.svg" in readme
        and readme.count("prefers-color-scheme: dark") >= 2
        and readme.count("prefers-color-scheme: light") >= 2
    )
    svg_issues: list[str] = []
    for rel, expected_dot in (
        ("docs/assets/wordmark-light.svg", "#D92646"),
        ("docs/assets/wordmark-dark.svg", "#FF4D6D"),
    ):
        p = ROOT / rel
        if not p.is_file():
            svg_issues.append(f"missing {rel}")
            continue
        svg = p.read_text(encoding="utf-8")
        if "<path" not in svg:
            svg_issues.append(f"{rel} lacks vector <path> outlines")
        if "@font-face" in svg or "http://" in svg or "https://" in svg.replace("http://www.w3.org/2000/svg", ""):
            # Allow only standard SVG namespace URI
            stripped = svg.replace("http://www.w3.org/2000/svg", "")
            if "@font-face" in stripped or "http://" in stripped or "https://" in stripped:
                svg_issues.append(f"{rel} references external font/URL")
        if expected_dot not in svg:
            svg_issues.append(f"{rel} missing brand dot {expected_dot}")
    audit.check(
        "UX-BRAND-02",
        has_wordmark_pic and not svg_issues,
        "README theme-aware icon & pure-vector wordmark SVGs"
        + ("" if (has_wordmark_pic and not svg_issues) else f" ({'; '.join(svg_issues) or 'missing <picture> switcher'})"),
    )

    # UX-BRAND-03: Zero visible third-party streaming trademarks in locales or README.
    tm_hits: list[str] = []
    for tm in FORBIDDEN_VISIBLE_BRANDS:
        if tm.lower() in readme.lower():
            tm_hits.append(f"README.md:{tm}")
    for loc_path in sorted((ROOT / "locales").glob("*.json")):
        data = json.loads(loc_path.read_text(encoding="utf-8"))
        for k, v in data.items():
            if not isinstance(v, str):
                continue
            for tm in FORBIDDEN_VISIBLE_BRANDS:
                if tm.lower() in v.lower():
                    tm_hits.append(f"{loc_path.relative_to(ROOT)}:{k}({tm})")
    audit.check(
        "UX-BRAND-03",
        not tm_hits,
        "Zero visible third-party streaming trademarks in user copy"
        + ("" if not tm_hits else f" ({', '.join(tm_hits)})"),
    )


def audit_copy_and_changelogs(audit: Audit) -> None:
    # UX-COPY-01: Concise, human-friendly built-in changelogs with zero tech jargon.
    cl_issues: list[str] = []
    for loc_rel, max_line_len in (("locales/zh-CN.json", 65), ("locales/en.json", 110)):
        data = load_locale(loc_rel)
        for k, v in data.items():
            if not re.match(r"^changelogV\d+", k):
                continue
            lines = [ln.strip() for ln in v.splitlines() if ln.strip()]
            if not (2 <= len(lines) <= 6):
                cl_issues.append(f"{loc_rel}:{k} has {len(lines)} lines (expected 2..6)")
            for idx, ln in enumerate(lines, 1):
                if len(ln) > max_line_len:
                    cl_issues.append(f"{loc_rel}:{k} L{idx} too long ({len(ln)} > {max_line_len})")
                for jargon in FORBIDDEN_CHANGELOG_JARGON:
                    if jargon.lower() in ln.lower():
                        cl_issues.append(f"{loc_rel}:{k} L{idx} contains jargon '{jargon}'")
    audit.check(
        "UX-COPY-01",
        not cl_issues,
        "Built-in changelogs are concise and free of implementation jargon"
        + ("" if not cl_issues else f" ({'; '.join(cl_issues)})"),
    )

    # UX-COPY-02: About dialog stays free of license/hosting clutter; no broken GitHub mirror copy.
    about = read_text("src/components/about_sheet.asuka")
    clutter_issues: list[str] = []
    if "AGPL" in about:
        clutter_issues.append("about_sheet.asuka displays AGPL clutter")
    for loc_rel in ("locales/zh-CN.json", "locales/en.json"):
        data = load_locale(loc_rel)
        for k, v in data.items():
            if "托管于 GitHub" in v or "GitHub 镜像" in v or "GitHub Mirror" in v:
                clutter_issues.append(f"{loc_rel}:{k}")
    audit.check(
        "UX-COPY-02",
        not clutter_issues,
        "About dialog & settings free of license/mirror clutter"
        + ("" if not clutter_issues else f" ({', '.join(clutter_issues)})"),
    )


def audit_color_layout_and_motion(audit: Audit) -> None:
    theme_src = read_text("src/theme/theme.asuka")
    toml_src = read_text("asuka.toml")
    polish_src = read_text("packages/mygo-core/android/src/main/kotlin/mygo_core/ui/WindowPolish.kt")
    about_src = read_text("src/components/about_sheet.asuka")
    update_src = read_text("src/components/update_sheet.asuka")
    settings_src = read_text("src/screens/app_settings.asuka")

    # UX-COLOR-01 / 02 / 03
    color_ok = (
        "#FF4D6D" in theme_src
        and "#D92646" in theme_src
        and "dynamicColor = true" in toml_src
        and 'android:extractNativeLibs" = "true"' in toml_src
        and "snackbarMetricsPx" in polish_src
        and "snackbarBottomMarginPx" in polish_src
        and "ThemeOverlay_MyGo_RoundedPopupMenu" in polish_src
    )
    audit.check("UX-COLOR-01", color_ok, "Monet dynamicColor, dual crimson like-heart, rounded Snackbars & PopupMenus")

    # UX-LAYOUT-06: Centered Overlay dialogs, no Scroll { maxHeight }, scrim ripple suppression.
    layout_issues: list[str] = []
    for name, src in (("about_sheet.asuka", about_src), ("update_sheet.asuka", update_src)):
        if "Overlay {" not in src or "side: .center" not in src:
            layout_issues.append(f"{name} must use centered Overlay")
        if re.search(r"Scroll\s*\{[^}]*maxHeight", src, re.S):
            layout_issues.append(f"{name} uses forbidden Scroll {{ maxHeight }} inside Overlay")
        if "scrimRef.pressed" not in src:
            layout_issues.append(f"{name} missing scrimRef.pressed ripple suppression")
    if "notesFade" not in update_src:
        layout_issues.append("update_sheet.asuka missing bottom gradient fade mask for notes scroll")
    audit.check(
        "UX-LAYOUT-06",
        not layout_issues,
        "Centered modal Overlay layout invariants & ripple suppression"
        + ("" if not layout_issues else f" ({'; '.join(layout_issues)})"),
    )

    # UX-LAYOUT-04: Settings uses unified SegmentedControl across all 6 multi-option rows.
    seg_count = settings_src.count("components.SegmentedControl(")
    audit.check(
        "UX-LAYOUT-04",
        seg_count >= 6,
        f"AppSettingsBody unifies multi-choice rows via SegmentedControl (found {seg_count} >= 6)",
    )

    # UX-MOTION-02 / UX-MOTION-05: In-place modal scale+fade & choreographed update footer motion.
    motion_issues: list[str] = []
    for name, src in (("about_sheet.asuka", about_src), ("update_sheet.asuka", update_src)):
        if "theme.menuOpen" not in src or "theme.menuClose" not in src:
            motion_issues.append(f"{name} missing menuOpen/menuClose in-place animation")
    for token, desc in (
        ("theme.stageSmooth", "stageSmooth choreography"),
        ("barExpanded", "left-to-right progress bar unfold state"),
        ("-barTrackW", "GPU translationX left-to-right track sweep"),
        ("-28.0", "left curtain-split secondary exit"),
        ("28.0", "right curtain-split secondary exit"),
        ("monospacedDigits: true", "tabular monospaced progress digits"),
        ("env.reduceMotion", "reduceMotion accessibility respect"),
    ):
        if token not in update_src:
            motion_issues.append(f"update_sheet.asuka missing {desc} ({token})")
    audit.check(
        "UX-MOTION-05",
        not motion_issues,
        "Modal in-place motion, curtain-split exit & GPU left-to-right bar unfold"
        + ("" if not motion_issues else f" ({'; '.join(motion_issues)})"),
    )


def audit_player_updater_and_modularity(audit: Audit) -> None:
    # UX-PLAYER-01: No interlude hot-comment overlay cards inside lyrics or settings.
    subpages = read_text("src/screens/now_playing_subpages.asuka")
    settings = read_text("src/screens/app_settings.asuka")
    lyrics_kt = read_text("packages/mygo-core/android/src/main/kotlin/mygo_core/ui/MyGoLyricsView.kt")
    interlude_hits = [
        name
        for name, src in (
            ("now_playing_subpages.asuka", subpages),
            ("app_settings.asuka", settings),
            ("MyGoLyricsView.kt", lyrics_kt),
        )
        if re.search(r"interlude.*comment|comment.*interlude|间奏.*评", src, re.I)
    ]
    audit.check(
        "UX-PLAYER-01",
        not interlude_hits,
        "Distraction-free lyrics free of interlude comment overlays"
        + ("" if not interlude_hits else f" (found interlude-comment ref in {', '.join(interlude_hits)})"),
    )

    # UX-UPDATE-01: Manifest permission & isolated AppUpdateFileProvider + URL allowlist.
    manifest = read_text("packages/mygo-core/android/src/main/AndroidManifest.xml")
    checker = read_text("packages/mygo-core/android/src/main/kotlin/mygo_core/runtime/AppUpdateChecker.kt")
    update_issues: list[str] = []
    if "REQUEST_INSTALL_PACKAGES" not in manifest:
        update_issues.append("missing REQUEST_INSTALL_PACKAGES permission")
    if "mygo_core.runtime.AppUpdateFileProvider" not in manifest:
        update_issues.append("missing isolated AppUpdateFileProvider")
    if "androidx.core.content.FileProvider" in manifest:
        update_issues.append("bare androidx FileProvider collides with Asuka host manifest")
    if "isAllowedApkDownloadUrl" not in checker:
        update_issues.append("AppUpdateChecker missing strict APK URL allowlist")
    audit.check(
        "UX-UPDATE-01",
        not update_issues,
        "In-app APK updater manifest isolation & HTTPS allowlist"
        + ("" if not update_issues else f" ({'; '.join(update_issues)})"),
    )

    # UX-ENG-01: Every authored .asuka / .kt / .go / .py file stays <= 500 lines.
    over: list[str] = []
    scan_roots = [ROOT, ROOT / "src", ROOT / "packages/mygo-core", ROOT / "scripts", ROOT / "go/mygo-bridge"]
    seen: set[Path] = set()
    for base in scan_roots:
        if not base.exists():
            continue
        entries = [p for p in base.iterdir() if p.is_file()] if base == ROOT else list(base.rglob("*"))
        for p in sorted(entries):
            if p in seen or not p.is_file():
                continue
            seen.add(p)
            if any(part in {".git", "build", ".cxx", "dist"} for part in p.parts):
                continue
            if p.suffix not in {".asuka", ".kt", ".go", ".py"}:
                continue
            rel = p.relative_to(ROOT).as_posix()
            if rel in EXEMPT_LONG_FILES:
                continue
            lines = sum(1 for _ in p.open("r", encoding="utf-8", errors="ignore"))
            if lines > MAX_AUTHORED_LINES:
                over.append(f"{rel} ({lines} > {MAX_AUTHORED_LINES})")
    audit.check(
        "UX-ENG-01",
        not over,
        f"All authored source/test files adhere to <= {MAX_AUTHORED_LINES} lines"
        + ("" if not over else f" ({', '.join(over)})"),
    )


def main() -> int:
    audit = Audit()
    audit_brand_and_docs(audit)
    audit_copy_and_changelogs(audit)
    audit_color_layout_and_motion(audit)
    audit_player_updater_and_modularity(audit)

    for line in audit.passed:
        print(line)
    for line in audit.errors:
        print(line, file=sys.stderr)
    print(f"\nUI/UX spec audit: {len(audit.passed)} passed, {len(audit.errors)} failed.")
    return 1 if audit.errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
