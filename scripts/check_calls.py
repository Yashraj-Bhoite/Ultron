r"""Ultron call check: watches for 60 seconds and prints every NEW window that appears
(for example the incoming-call pop-up), with its buttons and text. Nothing is clicked.
Run from the OpenUltron folder:  .venv\Scripts\python.exe scripts\check_calls.py
then call your phone."""
import ctypes
import ctypes.wintypes as w
import time

import psutil
import uiautomation as auto

from openjarvis.server.work_tools import _call_ui

user32 = ctypes.windll.user32


def windows() -> dict[int, tuple[str, str, str]]:
    out: dict[int, tuple[str, str, str]] = {}

    @ctypes.WINFUNCTYPE(w.BOOL, w.HWND, w.LPARAM)
    def cb(hwnd, _):
        if user32.IsWindowVisible(hwnd):
            pid = w.DWORD()
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            title = ctypes.create_unicode_buffer(256)
            user32.GetWindowTextW(hwnd, title, 256)
            cls = ctypes.create_unicode_buffer(256)
            user32.GetClassNameW(hwnd, cls, 256)
            try:
                proc = psutil.Process(pid.value).name()
            except Exception:
                proc = "?"
            out[hwnd] = (proc, title.value, cls.value)
        return True

    user32.EnumWindows(cb, 0)
    return out


def dump(hwnd: int) -> None:
    try:
        win = auto.ControlFromHandle(hwnd)
        for c, _d in auto.WalkControl(win, maxDepth=16):
            if c.Name and c.ControlTypeName in ("ButtonControl", "TextControl", "ListItemControl", "GroupControl"):
                print(f"      {c.ControlTypeName:16} | {c.Name[:90]}")
    except Exception as exc:
        print("      (could not read:", exc, ")")


with auto.UIAutomationInitializerInThread():
    before = windows()
    print(f"{len(before)} windows open now. Phone-related ones:")
    for h, (p, t, c) in before.items():
        if any(k in (p + t).lower() for k in ("phone", "notification", "call")):
            print(f"   {p} | {t!r} | {c}")
            dump(h)
    print("\nWatching for 60 seconds... CALL YOUR PHONE NOW and keep it ringing ~10 s.")
    shown = set(before)
    end = time.time() + 60
    while time.time() < end:
        now = windows()
        for h, (p, t, c) in now.items():
            changed = h not in shown or before.get(h, (None, None, None))[1] != t
            if changed and h not in shown:
                shown.add(h)
                print(f"\nNEW WINDOW: {p} | {t!r} | {c}")
                dump(h)
        if _call_ui():
            ui = _call_ui()
            print(f"\n>>> ULTRON SEES THE CALL: caller={ui['caller']!r}, buttons={sorted(ui['buttons'])}")
            break
        time.sleep(0.5)
    else:
        print("\nDone. Ultron did not recognise a call yet - please send a screenshot of everything above.")
