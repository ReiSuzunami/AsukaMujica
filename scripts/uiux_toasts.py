"""UX-TOAST-01, for check_uiux_spec.py: one look and place for every toast, in every window.

A bottom sheet is a window of its own: unguarded, its toasts come up in Material's default
style, on top of the sheet's buttons.
"""

from __future__ import annotations

import re
from pathlib import Path


def kotlin_block(src: str, opening: str) -> str:
    """The braces block that starts at `opening` ("" when it is missing), without comments."""
    start = src.find(opening)
    if start < 0:
        return ""
    depth = 0
    for i in range(src.index("{", start), len(src)):
        depth += {"{": 1, "}": -1}.get(src[i], 0)
        if depth == 0:
            return re.sub(r"//[^\n]*|/\*.*?\*/", "", src[start : i + 1], flags=re.S)
    return ""


def toast_issues(root: Path) -> list[str]:
    issues: list[str] = []
    ui = "packages/mygo-core/android/src/main/kotlin/mygo_core"
    for path in sorted((root / ui).rglob("*.kt")):
        for idx, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if re.search(r"\bToast\.makeText\(|\bSnackbar\.make\(", line.split("//", 1)[0]):
                issues.append(f"{path.name}:{idx} shows its own toast instead of Asuka's snackbar(...)")
    window = (root / ui / "ui/WindowPolish.kt").read_text(encoding="utf-8")
    toast = (root / ui / "ui/SnackbarPolish.kt").read_text(encoding="utf-8")
    for opening, needs, why in (
        ("private fun guardSubtree(", ("SnackbarPolish.apply(view)",), "guarded windows must style their toasts"),
        ("private fun attachScrollbarGuard(", ("addOnWindowFocusChangeListener(sheetWindowGuard)",), "the activity must watch for sheets"),
        ("private val sheetWindowGuard", ("guardSheetWindows()",), "a new sheet must be guarded"),
        ("private fun guardSheetWindows(", ("BottomSheetDialog", "guardSubtree(decor)", "addOnWindowFocusChangeListener(sheetWindowGuard)"), "sheets (and sheets over them) must be guarded"),
    ):
        block = kotlin_block(window, opening)
        issues += [f"WindowPolish.kt: {opening.split()[-1].rstrip('(')} lacks {need} ({why})" for need in needs if need not in block]
    if "WindowPolish.sheetSnackbarBottomMarginPx(" not in kotlin_block(toast, "fun pinMargins("):
        issues.append("SnackbarPolish.kt: pinMargins must place a sheet's toast above the sheet, off its buttons")
    return issues
