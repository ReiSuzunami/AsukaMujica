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



def _enclosing(src: str, pos: int) -> list[int]:
    """Where each braces block around pos opens, innermost first."""
    out, depth = [], 0
    for i in range(pos - 1, -1, -1):
        depth += {"}": 1, "{": -1}.get(src[i], 0)
        if depth < 0:
            out.append(i)
            depth = 0
    return out


def _block_end(src: str, start: int) -> int:
    depth = 0
    for i in range(start, len(src)):
        depth += {"{": 1, "}": -1}.get(src[i], 0)
        if depth == 0:
            return i
    return len(src)


def _code(src: str) -> str:
    """The source without comments, and with string literals blanked (their braces aren't code)."""
    src = re.sub(r'"(?:\\.|[^"\\\n])*"', lambda m: '"' + " " * (len(m[0]) - 2) + '"', src)
    return re.sub(r"//[^\n]*", "", src)


def _opens_sheet(src: str, brace: int) -> bool:
    return re.search(r"\bSheet\s*$", src[max(0, brace - 400) : brace]) is not None


# Where a handler's body opens: `on event {`, `on event(args) {`, `fn name(args) -> T {`.
_HANDLER = re.compile(r"(\bon\s+\w+(\s*\([^(){}]*\))?|\bfn\s+\w+\s*\([^(){}]*\)[^{}=\n]*)\s*$")


def _handler(src: str, opens: list[int]) -> str:
    """The body of the event handler or function the position is in ("" when there is none)."""
    for o in opens:
        if _HANDLER.search(src[max(0, o - 200) : o]):
            return src[o : _block_end(src, o)]
    return ""


def closing_toast_issues(root: Path) -> list[str]:
    """UX-TOAST-02: a toast must not be raised by the handler that closes its sheet.

    Android's host puts a toast on whichever sheet is still showing when it presents it, and the
    sheet takes it down as it closes: a `snackbar(...)` in the same handler as `emit close`
    (or `emit dismiss`, or the sheet's own `open` state turned off) is never seen. The sheet's
    content reports what happened; the screen closes the sheet and raises the toast from a
    `task` keyed on a counter, which runs once the sheet is gone. A toast while the sheet stays
    open is fine, and so is a component that keeps itself mounted (an Overlay).
    """
    paths = sorted([root / "app.asuka", *(root / "src").rglob("*.asuka")])
    srcs = {p: _code(p.read_text(encoding="utf-8")) for p in paths}
    in_sheet: set[str] = set()
    for src in srcs.values():
        for m in re.finditer(r"\b([A-Z]\w*)\s*[({]", src):
            if any(_opens_sheet(src, o) for o in _enclosing(src, m.start())):
                in_sheet.add(m[1])
    issues: list[str] = []
    for path, src in srcs.items():
        # the states that open this file's sheets (`open: shown`, `open: picked.isSome()`)
        states = {m[1] for m in re.finditer(r"\bSheet\s*\{[^{}]*?\bopen:\s*!?(\w+)", src)}
        closes = r"\bemit\s+(close|dismiss)\b" + "".join(f"|\\b{re.escape(n)}\\s*=\\s*(false|none)\\b" for n in sorted(states))
        for m in re.finditer(r"\bsnackbar\(", src):
            body = _handler(src, _enclosing(src, m.start()))
            if not body:
                continue
            comp = re.findall(r"\bcomponent\s+(\w+)", src[: m.start()])
            sheet_content = bool(comp) and comp[-1] in in_sheet
            if re.search(closes, body) and (sheet_content or states):
                line = src.count("\n", 0, m.start()) + 1
                issues.append(f"{path.relative_to(root)}:{line} raises a toast in the handler that closes its sheet; raise it from a task once the sheet is gone")
    return issues
