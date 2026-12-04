r"""Run WHILE the incoming-call pop-up is on screen:
    .venv\Scripts\python.exe scripts\find_call_popup.py
Finds the window that says "Incoming Call" and prints where it lives. Nothing is clicked."""
import ctypes
import ctypes.wintypes as w

import psutil
import uiautomation as auto

from openjarvis.server.work_tools import _call_ui

user32 = ctypes.windll.user32
wins = []


@ctypes.WINFUNCTYPE(w.BOOL, w.HWND, w.LPARAM)
def cb(hwnd, _):
    if user32.IsWindowVisible(hwnd):
        wins.append(hwnd)
    return True


user32.EnumWindows(cb, 0)
found = False
with auto.UIAutomationInitializerInThread():
    for hwnd in wins:
        pid = w.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        try:
            proc = psutil.Process(pid.value).name()
        except Exception:
            proc = "?"
        title = ctypes.create_unicode_buffer(256)
        user32.GetWindowTextW(hwnd, title, 256)
        cls = ctypes.create_unicode_buffer(128)
        user32.GetClassNameW(hwnd, cls, 128)
        r = w.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(r))
        win = auto.ControlFromHandle(hwnd)
        names = []
        try:
            for c, _d in auto.WalkControl(win, maxDepth=20):
                if c.Name:
                    names.append((c.ControlTypeName, c.Name[:70]))
                if len(names) > 400:
                    break
        except Exception:
            continue
        if any("incoming" in n.lower() for _t, n in names):
            found = True
            print(f"FOUND: process={proc} class={cls.value!r} title={title.value!r} "
                  f"size={r.right - r.left}x{r.bottom - r.top}")
            for t, n in names[:40]:
                print(f"   {t:16} | {n}")
    if not found:
        print("No window says 'Incoming Call'. Was the pop-up on screen when you ran this?")
    ui = _call_ui()
    print("\nULTRON SEES:", {"caller": ui["caller"], "buttons": sorted(ui["buttons"])} if ui else "nothing")
