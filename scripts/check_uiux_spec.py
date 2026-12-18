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

from uiux_toasts import closing_toast_issues, toast_issues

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
    modal_files = (
        ("about_sheet.asuka", about_src),
        ("update_sheet.asuka", update_src),
        ("share_link_guide_dialog.asuka", read_text("src/components/share_link_guide_dialog.asuka")),
        ("share_service_dialog.asuka", read_text("src/components/share_service_dialog.asuka")),
        ("shared_track_dialog.asuka", read_text("src/components/shared_track_dialog.asuka")),
    )
    layout_issues: list[str] = []
    for name, src in modal_files:
        if "Overlay {" not in src or "side: .center" not in src:
            layout_issues.append(f"{name} must use centered Overlay")
        if re.search(r"Scroll\s*\{[^}]*maxHeight", src, re.S):
            layout_issues.append(f"{name} uses forbidden Scroll {{ maxHeight }} inside Overlay")
        if "scrimRef.pressed" not in src:
            layout_issues.append(f"{name} missing scrimRef.pressed ripple suppression")
        if "a11yHidden: !open" not in src or "disabled: !open" not in src:
            layout_issues.append(f"{name} missing closing-animation a11y/touch guard")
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
    for name, src in modal_files:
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


def audit_geometry_invariants(audit: Audit) -> None:
    # UX-GEO-01: Artwork corner-mounted circular badges must match host corner curvature,
    # use an opaque cutout ring (1.5-2.0dp), and keep safe bottom/right clearance against clipping.
    geo1_issues: list[str] = []
    tr_src = read_text("src/components/track_row.asuka")
    art_m = re.search(r"Artwork\([^\n]*\)\s*\{[^}]*size:\s*([0-9.]+)\s*;\s*cornerRadius:\s*([0-9.]+)", tr_src)
    badge_m = re.search(
        r"absolute:\s*true\s*;\s*bottom:\s*-([0-9.]+)\s*;\s*right:\s*-([0-9.]+)\s*;"
        r"\s*width:\s*([0-9.]+)\s*;\s*height:\s*([0-9.]+)\s*;\s*radius:\s*([0-9.]+)",
        tr_src,
    )
    ring_m = re.search(r"border:\s*([0-9.]+)\s*;\s*borderColor:\s*([^\n]+)", tr_src)
    row_m = re.search(
        r"ref:\s*rowRef\s*\n\s*minHeight:\s*if\s+hideCover\s*\{\s*[0-9.]+\s*\}\s*else\s*\{\s*([0-9.]+)\s*\}"
        r"[^\n]*\n[^\n]*gap:\s*(?:if\s+hideCover\s*\{\s*[0-9.]+\s*\}\s*else\s*\{\s*([0-9.]+)\s*\}|([0-9.]+))",
        tr_src,
    )
    if not (art_m and badge_m and ring_m and row_m):
        geo1_issues.append("track_row.asuka missing parseable Artwork/badge/row geometry tokens")
    else:
        s_dp, r_c = float(art_m.group(1)), float(art_m.group(2))
        p_bot, p_right = float(badge_m.group(1)), float(badge_m.group(2))
        d_w, d_h, rad = float(badge_m.group(3)), float(badge_m.group(4)), float(badge_m.group(5))
        ring_w, ring_expr = float(ring_m.group(1)), ring_m.group(2)
        row_h = float(row_m.group(1))
        row_gap = float(row_m.group(2) or row_m.group(3))
        if abs(d_w - d_h) > 0.1 or abs(rad - d_w / 2.0) > 0.1:
            geo1_issues.append(f"badge must be circular (w={d_w}, h={d_h}, r={rad})")
        if not (0.33 <= d_w / s_dp <= 0.42):
            geo1_issues.append(f"badge diameter ratio {d_w/s_dp:.2f} outside [0.33, 0.42]")
        r_in = (d_w - 2.0 * ring_w) / 2.0
        if not (0.85 <= r_in / r_c <= 1.05):
            geo1_issues.append(f"inner badge radius {r_in:.1f}dp vs cover corner {r_c:.1f}dp out of curvature band")
        if not (1.5 <= ring_w <= 2.0) or ".opacity(" in ring_expr:
            geo1_issues.append(f"cutout ring must be opaque 1.5-2.0dp (got {ring_w}dp)")
        bot_clear = (row_h - s_dp) / 2.0 - p_bot
        right_clear = row_gap - p_right
        if bot_clear < 3.5:
            geo1_issues.append(f"bottom clearance {bot_clear:.1f}dp < 3.5dp (risk of edge tangency or outline clip)")
        if right_clear < 7.5:
            geo1_issues.append(f"right clearance {right_clear:.1f}dp < 7.5dp (too close to neighbor column)")
    audit.check(
        "UX-GEO-01",
        not geo1_issues,
        "Artwork corner badge matches corner curvature with opaque cutout ring & safe clearances"
        + ("" if not geo1_issues else f" ({'; '.join(geo1_issues)})"),
    )

    # UX-GEO-02: Pill SearchBar concentric symmetry, adaptive evenly-spread SearchTabBar & touch floors.
    geo2_issues: list[str] = []
    search_src = read_text("src/screens/search.asuka")
    scope_src = read_text("src/screens/search_scope.asuka")
    pill_m = re.search(
        r"radius:\s*999\s*;\s*minHeight:\s*([0-9.]+)\s*;\s*padding:\s*\[\s*0\s*,\s*([0-9.]+)\s*,\s*0\s*,\s*([0-9.]+)\s*\]",
        search_src,
    )
    if not pill_m:
        geo2_issues.append("search pill missing explicit [0, right, 0, left] symmetric padding")
    else:
        pill_h, pad_r, pad_l = float(pill_m.group(1)), float(pill_m.group(2)), float(pill_m.group(3))
        left_center = pad_l + 12.0
        right_center = pad_r + 24.0
        if abs(left_center - right_center) > 1.5:
            geo2_issues.append(f"search pill icon centers asymmetric (L={left_center:.1f}dp vs R={right_center:.1f}dp)")
        if abs(right_center - pill_h / 2.0) > 2.0:
            geo2_issues.append(f"clear button center {right_center:.1f}dp not concentric with pill cap {pill_h/2:.1f}dp")
    if not re.search(r'IconControl\("xmark",\s*tr\.searchClear\(\)\)\s*\{[^}]*onSurfaceVariant', search_src, re.S):
        geo2_issues.append("search clear IconControl should match onSurfaceVariant ink")
    if not re.search(r"minWidth:\s*(?:env\.width|targetRowMinW)", scope_src) or "justify: .spaceBetween" not in scope_src:
        geo2_issues.append("SearchTabBar must evenly spread across full width when fitting")
    ctx_btn = re.search(r'IconControl\("xmark",\s*tr\.searchSharedDismiss\(\)\)\s*\{[^}]*size:\s*([0-9.]+)', scope_src, re.S)
    if not ctx_btn or float(ctx_btn.group(1)) < 32.0:
        geo2_issues.append("SharedContextRow dismiss IconControl touch size must stay >= 32dp")
    audit.check(
        "UX-GEO-02",
        not geo2_issues,
        "Search pill concentric symmetry, adaptive evenly-spread tabs & eyebrow touch floors"
        + ("" if not geo2_issues else f" ({'; '.join(geo2_issues)})"),
    )

    # UX-GEO-03: Flattened centered share modals free of decorative square icon boxes & recessed inputs.
    geo3_issues: list[str] = []
    for name in ("share_link_guide_dialog.asuka", "share_service_dialog.asuka", "shared_track_dialog.asuka"):
        src = read_text(f"src/components/{name}")
        if re.search(r"width:\s*(?:3[2-9]|4[0-4])\s*;\s*height:\s*(?:3[2-9]|4[0-4])[^}\n]*radius:\s*1[0-4][^}\n]*background:", src):
            geo3_issues.append(f"{name} contains decorative square icon box")
        if "border: 0.75" not in src or "surfaceContainerHigh" not in src:
            geo3_issues.append(f"{name} diverges from unified M3 centered modal surface/border")
    if "surfaceContainerHighest" not in read_text("src/components/share_service_dialog.asuka"):
        geo3_issues.append("share_service_dialog.asuka input must use elevated surfaceContainerHighest")
    audit.check(
        "UX-GEO-03",
        not geo3_issues,
        "Flattened centered modals free of nested icon boxes & recessed input surfaces"
        + ("" if not geo3_issues else f" ({'; '.join(geo3_issues)})"),
    )


def audit_now_playing_palette(audit: Audit) -> None:
    # UX-COLOR-04: what Now Playing and the share sheet show takes the album's palette, never the app theme's accent
    # (a Sheet's own surface can't: Asuka's Sheet has no background on Android).
    issues: list[str] = []
    for path in sorted((ROOT / "src/screens").glob("now_playing*.asuka")):
        for idx, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            code = line.split("//", 1)[0]
            where = f"{path.name}:{idx}"
            # The platform Button tints its icon (and itself) with the app's accent.
            if re.search(r"(?<![\w.])Button\(", code):
                issues.append(f"{where} uses Button( instead of components.AlbumButton(")
            # Error red is semantic; every other role comes from player.albumPalette.
            for role in re.findall(r"themeTokens\.(\w+)", code):
                if role not in ("error", "onError"):
                    issues.append(f"{where} uses themeTokens.{role} instead of the album palette")
            if re.search(r"(?<!, )\.accent\b", code):
                issues.append(f"{where} uses .accent other than as a palette color's fallback")
    button = read_text("src/components/album_button.asuka")
    if "player.albumPalette" not in button or "themeTokens" in button:
        issues.append("album_button.asuka must take its colors from player.albumPalette")
    audit.check(
        "UX-COLOR-04",
        not issues,
        "Now Playing buttons & accents follow the album palette" + ("" if not issues else f" ({'; '.join(issues)})"),
    )


def audit_toasts(audit: Audit) -> None:
    issues = toast_issues(ROOT)
    audit.check(
        "UX-TOAST-01",
        not issues,
        "Toasts share one style in every window and stay off a sheet's buttons" + ("" if not issues else f" ({'; '.join(issues)})"),
    )
    closing = closing_toast_issues(ROOT)
    audit.check(
        "UX-TOAST-02",
        not closing,
        "A toast is raised by the screen after its sheet closes, not by the closing sheet" + ("" if not closing else f" ({'; '.join(closing)})"),
    )


def main() -> int:
    audit = Audit()
    audit_brand_and_docs(audit)
    audit_copy_and_changelogs(audit)
    audit_color_layout_and_motion(audit)
    audit_now_playing_palette(audit)
    audit_toasts(audit)
    audit_player_updater_and_modularity(audit)
    audit_geometry_invariants(audit)

    for line in audit.passed:
        print(line)
    for line in audit.errors:
        print(line, file=sys.stderr)
    print(f"\nUI/UX spec audit: {len(audit.passed)} passed, {len(audit.errors)} failed.")
    return 1 if audit.errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
