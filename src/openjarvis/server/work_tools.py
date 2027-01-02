"""Ultron work tools: meetings, phone calls, WhatsApp, contacts and the stock market.

Same interface as assistant_tools: TOOLS, NAMES, run(name, args, said) and
execute(action, args) for actions the user approved.

- Meetings: finds the Google Meet / Zoom / Teams link in today's calendar
  events (GOOGLE_CALENDAR_ICS) and opens it; a background thread warns about
  each meeting a few minutes before it starts.
- Calls: dials through Windows Phone Link (your own paired phone, free) via a
  tel: link. Placing a call always needs the user's "yes".
- WhatsApp: opens WhatsApp with the message pre-filled; the user presses Send.
- Contacts: a local file, ~/.openjarvis/contacts.csv (name,phone), never sent
  anywhere except the number being dialled.
- Market: NSE/BSE indices and a watchlist (JARVIS_WATCHLIST, e.g.
  "RELIANCE.NS,TCS.NS") from Yahoo Finance's public chart API.

Safety: contacts are only saved when the user's own words ask for it, and
calendar text is passed on as untrusted data (invites come from other people).
"""

from __future__ import annotations

import csv
import logging
import os
import re
import threading
import time
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any
from urllib.parse import quote

import httpx

logger = logging.getLogger(__name__)

CONTACTS = Path.home() / ".openjarvis" / "contacts.csv"
_MEET_LINK = re.compile(
    r"https://(?:meet\.google\.com/[a-z0-9-]+|[\w.-]*zoom\.us/(?:j|my|w)/[^\s<>\"']+"
    r"|teams\.microsoft\.com/l/meetup-join/[^\s<>\"']+|teams\.live\.com/meet/[^\s<>\"']+)",
    re.I,
)
_INDICES = {"NIFTY 50": "^NSEI", "SENSEX": "^BSESN", "BANK NIFTY": "^NSEBANK"}


def _fn(name: str, desc: str, props: dict[str, Any] | None = None, required: list[str] | None = None) -> dict:
    return {"type": "function", "function": {"name": name, "description": desc, "parameters": {
        "type": "object", "properties": props or {}, **({"required": required} if required else {})}}}


_S = {"type": "string"}

TOOLS = [
    _fn("next_meeting", "The user's next meeting today (or tomorrow): title, start time, minutes until it starts "
        "and whether it has a Meet/Zoom/Teams link."),
    _fn("join_meeting", "Open the video-call link (Google Meet, Zoom or Teams) of the user's current or next meeting "
        "in the browser. Optional 'title' picks a specific meeting by words in its name.", {"title": _S}),
    _fn("call_contact", "Phone call through the user's own phone (Windows Phone Link). 'who' is a saved contact name "
        "or a phone number. Asks the user to confirm before dialling.", {"who": _S}, ["who"]),
    _fn("whatsapp_message", "Open WhatsApp with a message ready to send to a saved contact or phone number; "
        "the user presses Send themselves.", {"who": _S, "message": _S}, ["who", "message"]),
    _fn("save_contact", "Save a contact's phone number (only when the user asks to save/add a contact).",
        {"name": _S, "phone": _S}, ["name", "phone"]),
    _fn("list_contacts", "List the names of the user's saved contacts."),
    _fn("market_brief", "Live Indian stock market update: NIFTY 50, SENSEX, BANK NIFTY and the user's watchlist "
        "(price and % change), plus whether NSE is open now."),
    _fn("stock_price", "Live price and % change of one stock or index. 'symbol' is an NSE ticker like RELIANCE, "
        "TCS, INFY (adds .NS) or a Yahoo symbol like ^NSEI or AAPL.", {"symbol": _S}, ["symbol"]),
]
TOOLS.append(_fn(
    "organize_email",
    "Clean up or sort the user's Gmail inbox. action: 'trash' (delete: moves to Gmail Trash, recoverable "
    "for 30 days), 'archive' (remove from inbox, keep in All Mail), 'mark_read', 'mark_unread', or 'label' "
    "(add the Gmail label in 'label'; with also_archive true it moves them out of the inbox into that label). "
    "Pick emails with days / from_ / about / unread_only. Trash and archive ask the user to confirm first.",
    {"action": {"type": "string", "enum": ["trash", "archive", "mark_read", "mark_unread", "label"]},
     "days": {"type": "integer"}, "from_": _S, "about": _S, "unread_only": {"type": "boolean"},
     "label": _S, "also_archive": {"type": "boolean"}},
    ["action"],
))

TOOLS += [
    _fn("answer_call", "Answer the phone call that is ringing right now (through Windows Phone Link)."),
    _fn("decline_call", "Decline (reject) the phone call that is ringing right now."),
    _fn("end_call", "Hang up the current phone call in Phone Link."),
    _fn("missed_calls", "The user's recent missed calls from their phone (via Phone Link): who and when."),
    _fn("call_back", "Call back a missed caller through the user's phone (Phone Link). 'who' is optional; "
        "without it, the most recent missed call. Asks the user to confirm first.", {"who": _S}),
    _fn("phone_call", "Call someone from the contacts on the user's PHONE by name, through Phone Link "
        "(use when the name isn't a saved Ultron contact). Asks the user to confirm first.", {"who": _S}, ["who"]),
    _fn("message_caller", "Decline the ringing call with a text message to the caller (Phone Link's "
        "Message button), e.g. 'I'm in a meeting, will call back'.", {"text": _S}, ["text"]),
]
NAMES = {t["function"]["name"] for t in TOOLS}
_MAX_ORGANIZE = 500


# -- incoming calls (Windows Phone Link, free: your own phone over Bluetooth) ------------
# Phone Link shows a small "incoming call" window with Accept / Decline buttons.
# Ultron watches for it, announces who is calling, and presses the button you ask for.
_PHONE_PROCS = {"phoneexperiencehost.exe", "phonelink.exe", "yourphone.exe"}
# Phone Link usually shows an incoming call as a Windows pop-up notification ("toast"),
# which belongs to the Windows shell, not to Phone Link's own window.
_SHELL_PROCS = {"shellexperiencehost.exe", "explorer.exe", "startmenuexperiencehost.exe"}
_ACCEPT = re.compile(r"^(accept|answer|pick up)\b", re.I)
_DECLINE = re.compile(r"^(decline|reject|ignore)\b", re.I)
_HANGUP = re.compile(r"^(end call|hang up|end)\b", re.I)
_MESSAGE = re.compile(r"^(message|reply|text)\b", re.I)
_NOT_POPUP_PROCS = {"python.exe", "pythonw.exe", "msedge.exe", "chrome.exe", "code.exe", "cursor.exe",
                    "windowsterminal.exe", "powershell.exe", "openconsole.exe", "conhost.exe"}


def _phone_windows(popups_only: bool = False) -> list[tuple[int, bool]]:
    """(window, is_popup): small Windows pop-ups (where Phone Link shows "Incoming Call"
    with Accept on PC / Message / Decline) and, unless popups_only, Phone Link's own window."""
    import ctypes
    import ctypes.wintypes as w

    import psutil

    user32 = ctypes.windll.user32
    found: list[tuple[int, bool]] = []

    @ctypes.WINFUNCTYPE(w.BOOL, w.HWND, w.LPARAM)
    def cb(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        pid = w.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        try:
            proc = psutil.Process(pid.value).name().lower()
        except Exception:
            return True
        title = ctypes.create_unicode_buffer(256)
        user32.GetWindowTextW(hwnd, title, 256)
        cls = ctypes.create_unicode_buffer(128)
        user32.GetClassNameW(hwnd, cls, 128)
        r = w.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(r))
        width, height = r.right - r.left, r.bottom - r.top
        if proc in _SHELL_PROCS or proc in _PHONE_PROCS:
            # Notification pop-ups are small (whichever Windows component draws them);
            # skip the taskbar, Start, task switcher and desktop. What's inside is checked
            # afterwards: only "Incoming Call" with an Accept button counts.
            small = 150 < width <= 1000 and 60 < height <= 800
            skip = cls.value in {"Shell_TrayWnd", "Shell_SecondaryTrayWnd", "Progman", "WorkerW"} or \
                re.search(r"task switching|start|search|widgets", title.value, re.I)
            if small and not skip:
                found.append((hwnd, True))
                return True
        if not popups_only and (proc in _PHONE_PROCS or (
                proc == "applicationframehost.exe" and re.search(r"phone link", title.value, re.I))):
            found.append((hwnd, False))
        return True

    user32.EnumWindows(cb, 0)
    return found


_ACCEPT_NAMES = ("Accept on PC", "Accept", "Answer", "Accept call")


def _find_named(ctrl: Any, names: tuple[str, ...]) -> Any:
    """First descendant whose Name is one of names: one UI Automation query per name, done
    by Windows itself (cheap), instead of reading the whole window ourselves."""
    import uiautomation as auto

    # Underscore names aren't re-exported by `import uiautomation`; take it from the module.
    from uiautomation.uiautomation import _AutomationClient

    uia = _AutomationClient.instance().IUIAutomation
    cond = None
    for nm in names:  # one combined query: Name == a OR Name == b ...
        c = uia.CreatePropertyCondition(auto.PropertyId.NameProperty, nm)
        cond = c if cond is None else uia.CreateOrCondition(cond, c)
    try:
        el = ctrl.Element.FindFirst(4, cond)  # 4 = TreeScope_Descendants
    except Exception:
        el = None
    return auto.Control.CreateControlFromElement(el) if el else None


def _toplevel_controls() -> list[Any]:
    """Pop-up-sized top-level windows from Windows' accessibility list (big app windows like a
    browser or editor are skipped so searching them never slows the PC down)."""
    import uiautomation as auto

    out = []
    try:
        kids = auto.GetRootControl().GetChildren()
    except Exception:
        return out
    for c in kids:
        try:
            r = c.BoundingRectangle
            w_, h_ = r.right - r.left, r.bottom - r.top
            if 120 < w_ <= 1000 and 60 < h_ <= 800 and c.ClassName not in ("Shell_TrayWnd", "Progman", "WorkerW"):
                out.append(c)
        except Exception:
            pass
    return out


_SEEN_TOP: dict[tuple, float] = {}


def _log_new_toplevels() -> None:
    """Diagnostics: note new top-level windows (name/class/process) and whether they hold the
    call buttons, so calls.log shows where the incoming-call box lives on this PC."""
    import psutil

    now = time.time()
    for c in _toplevel_controls():
        try:
            key = (c.Name, c.ClassName, c.ProcessId)
        except Exception:
            continue
        if key in _SEEN_TOP:
            _SEEN_TOP[key] = now
            continue
        _SEEN_TOP[key] = now
        try:
            proc = psutil.Process(c.ProcessId).name()
        except Exception:
            proc = "?"
        has = _find_named(c, _ACCEPT_NAMES + ("Decline", "Message"))
        _calllog(f"new window: name={c.Name!r} class={c.ClassName!r} proc={proc} "
                 f"call-button={(has.Name if has else None)!r}")
    for k in [k for k, t in _SEEN_TOP.items() if now - t > 120]:
        del _SEEN_TOP[k]


def _call_ui() -> dict[str, Any] | None:
    """The incoming-call box's buttons and caller (must run inside a UIA thread).
    Phone Link draws it inside its own window ("Calls ... Incoming Call ... Accept on PC /
    Message / Decline"); some versions use a separate Windows pop-up instead."""
    import uiautomation as auto

    candidates = list(_toplevel_controls())
    for hwnd, _popup in _phone_windows():
        w_ = auto.ControlFromHandle(hwnd)
        if w_ is not None:
            candidates.append(w_)
    for win in candidates:
        anchor = _find_named(win, _ACCEPT_NAMES + ("End call", "Hang up"))
        if anchor is None:
            continue
        # Climb to the call box itself and read just that small part.
        box, texts, buttons = anchor, [], {}
        for _ in range(4):
            parent = box.GetParentControl()
            if parent is None:
                break
            box = parent
            texts = [c.Name.strip() for c, _d in auto.WalkControl(box, maxDepth=6)
                     if c.Name and c.ControlTypeName != "ButtonControl"]
            if any(re.search(r"incoming|call", t, re.I) for t in texts):
                break
        if not any(re.search(r"incoming|call|phone link", t, re.I) for t in texts):
            continue  # an "Accept" button that isn't a phone call
        for c, _d in auto.WalkControl(box, maxDepth=6):
            name = (c.Name or "").strip()
            if c.ControlTypeName == "ButtonControl" and name:
                for key, rx in (("accept", _ACCEPT), ("decline", _DECLINE), ("hangup", _HANGUP),
                                ("message", _MESSAGE)):
                    if rx.search(name) and key not in buttons:
                        buttons[key] = c
        caller = ""
        for t in texts:
            m = re.search(r"(?:incoming (?:voice )?call|call)\s+from\s+(.+)", t, re.I)
            if m:
                caller = m.group(1)
                break
        if not caller:
            caller = next((t for t in texts if t and not re.search(
                r"incoming|\bcalls?\b|phone link|^phone$|notification|accept|decline|answer|message|via|"
                r"^\W+$", t, re.I)), "")
        return {"buttons": buttons, "caller": caller.strip(" .,")[:60] or "an unknown number"}
    return None


def _message_caller(text: str) -> str:
    """Press the pop-up's Message button, type the reply and send it."""
    import uiautomation as auto

    text = re.sub(r"[\r\n]+", " ", text).strip()[:300]
    with auto.UIAutomationInitializerInThread():
        ui = _call_ui()
        if not ui or "message" not in ui["buttons"]:
            return "No ringing call with a Message option right now."
        caller = ui["caller"]
        try:
            ui["buttons"]["message"].GetInvokePattern().Invoke()
        except Exception:
            ui["buttons"]["message"].Click(simulateMove=False)
        end = time.time() + 5
        while time.time() < end:
            time.sleep(0.5)
            for hwnd, _popup in _phone_windows():
                win = auto.ControlFromHandle(hwnd)
                edit, send = None, None
                for c, _d in auto.WalkControl(win, maxDepth=14) if win else []:
                    if c.ControlTypeName == "EditControl" and edit is None:
                        edit = c
                    elif c.ControlTypeName == "ButtonControl" and re.match(r"^send\b", (c.Name or ""), re.I):
                        send = c
                if edit is not None:
                    try:
                        edit.GetValuePattern().SetValue(text)
                    except Exception:
                        edit.Click(simulateMove=False)
                        auto.SendKeys(text, waitTime=0)
                    time.sleep(0.3)
                    if send is not None:
                        try:
                            send.GetInvokePattern().Invoke()
                        except Exception:
                            send.Click(simulateMove=False)
                        return f"Declined and sent your message to {caller}: \"{text}\""
                    auto.SendKeys("{Enter}", waitTime=0)
                    return f"Declined and sent your message to {caller}: \"{text}\""
    return (f"I pressed Message for {caller}, but couldn't find the reply box. "
            "Type your message in the Phone Link pop-up.")


# -- missed calls / call back / calling phone contacts (Phone Link window) -------------

_PHONE_LINK_APP = r"shell:AppsFolder\Microsoft.YourPhone_8wekyb3d8bbwe!App"


def _phone_link_main(open_it: bool = True) -> Any:
    """Phone Link's main window as a UIA control (opening Phone Link if needed)."""
    import uiautomation as auto

    for attempt in range(12):
        for hwnd, popup in _phone_windows():
            if not popup:
                w_ = auto.ControlFromHandle(hwnd)
                if w_ is not None:
                    return w_
        if attempt == 0 and open_it:
            os.startfile(_PHONE_LINK_APP)  # noqa: S606 -- Microsoft Phone Link
        time.sleep(0.5)
    return None


def _missed_cards(win: Any) -> list[dict[str, Any]]:
    """Phone Link's notification cards like "Missed call from X" (newest first), with
    their "Call back" buttons."""
    import uiautomation as auto

    cards: list[dict[str, Any]] = []
    last_text = None
    for c, _d in auto.WalkControl(win, maxDepth=18):
        name = (c.Name or "").strip()
        if not name:
            continue
        m = re.match(r"missed call from (.+)", name, re.I)
        if m and c.ControlTypeName != "ButtonControl":
            last_text = {"who": m.group(1).strip(), "button": None}
            cards.append(last_text)
        elif c.ControlTypeName == "ButtonControl" and re.match(r"^call back$", name, re.I):
            if last_text is not None and last_text["button"] is None:
                last_text["button"] = c
    return cards


def _call_list(win: Any, limit: int = 15) -> list[str]:
    """Rows of Phone Link's Calls list ("Deye Inverter, Missed, 11:03")."""
    import uiautomation as auto

    rows = []
    for c, _d in auto.WalkControl(win, maxDepth=18):
        if c.ControlTypeName == "ListItemControl":
            parts = [x.Name.strip() for x, _ in auto.WalkControl(c, maxDepth=4) if x.Name and x.Name.strip()]
            text = ", ".join(dict.fromkeys(parts))
            if re.search(r"missed|incoming|outgoing", text, re.I):
                rows.append(text[:120])
                if len(rows) >= limit:
                    break
    return rows


def _invoke(ctrl: Any) -> None:
    try:
        ctrl.GetInvokePattern().Invoke()
    except Exception:
        ctrl.Click(simulateMove=False)


def _phone_contact_call(who: str) -> str:
    """Search the phone's contacts in Phone Link and press Call."""
    import uiautomation as auto

    with auto.UIAutomationInitializerInThread():
        win = _phone_link_main()
        if win is None:
            return "I couldn't open Phone Link."
        win.SetActive()
        box = None
        for c, _d in auto.WalkControl(win, maxDepth=18):
            if c.ControlTypeName == "EditControl" and re.search(r"search contacts|search", c.Name or "", re.I):
                box = c
                break
        if box is None:
            return "I couldn't find Phone Link's contact search. Open the Calls tab once and try again."
        try:
            box.GetValuePattern().SetValue(who)
        except Exception:
            box.Click(simulateMove=False)
            auto.SendKeys("{Ctrl}a" + who, waitTime=0)
        time.sleep(1.5)
        hit = None
        for c, _d in auto.WalkControl(win, maxDepth=18):
            if c.ControlTypeName in ("ListItemControl", "ButtonControl") and who.lower() in (c.Name or "").lower():
                hit = c
                break
        if hit is None:
            return f"I couldn't find {who} in your phone's contacts."
        _invoke(hit)
        time.sleep(1.0)
        if _press_dial(timeout=5):
            _calllog(f"phone_call: dialled {who!r}")
            return f"Calling {who} through your phone."
        return f"{who} is selected in Phone Link. Press the green Call button."


def _press(which: str) -> str:
    import uiautomation as auto

    _calllog(f"press requested: {which}")
    with auto.UIAutomationInitializerInThread():
        ui = _call_ui()
        btn = ui and ui["buttons"].get(which)
        if not btn:
            return {"accept": "No call is ringing in Phone Link right now.",
                    "decline": "No call is ringing in Phone Link right now.",
                    "hangup": "I don't see an active call in Phone Link."}[which]
        try:
            btn.GetInvokePattern().Invoke()
        except Exception:
            btn.Click(simulateMove=False)
    return {"accept": f"Answered the call from {ui['caller']}. Talk through your laptop's mic and speakers.",
            "decline": f"Declined the call from {ui['caller']}.", "hangup": "Call ended."}[which]


_DIAL = re.compile(r"^(call|dial|make (a )?call|start call|voice call)$", re.I)


def _press_dial(timeout: float = 10) -> bool:
    """Press Phone Link's Call button once the dialer shows the number."""
    import uiautomation as auto

    end = time.time() + timeout
    with auto.UIAutomationInitializerInThread():
        time.sleep(1.5)  # let Phone Link fill in the number
        while time.time() < end:
            for hwnd, popup in _phone_windows():
                if popup:
                    continue
                win = auto.ControlFromHandle(hwnd)
                for ctrl, _d in auto.WalkControl(win, maxDepth=16) if win else []:
                    if ctrl.ControlTypeName == "ButtonControl" and _DIAL.match((ctrl.Name or "").strip()):
                        try:
                            ctrl.GetInvokePattern().Invoke()
                        except Exception:
                            ctrl.Click(simulateMove=False)
                        logger.info("Pressed Phone Link's %r button", ctrl.Name)
                        return True
            time.sleep(0.7)
    logger.warning("Phone Link Call button not found")
    return False


_CALL_LOG = Path(__file__).resolve().parents[3] / "logs" / "calls.log"
_last_err = [0.0]


def _calllog(msg: str) -> None:
    """Plain log in <Ultron folder>/logs/calls.log so call problems are visible."""
    try:
        _CALL_LOG.parent.mkdir(exist_ok=True)
        if _CALL_LOG.exists() and _CALL_LOG.stat().st_size > 2_000_000:
            _CALL_LOG.write_text("", encoding="utf-8")
        with _CALL_LOG.open("a", encoding="utf-8") as f:
            f.write(f"{datetime.now():%Y-%m-%d %H:%M:%S} {msg}\n")
    except Exception:
        pass


_RINGING: dict[str, float] = {}


_BOX = {"present": False, "seen": 0.0}


def call_ringing(window_s: float = 45) -> bool:
    """A call box is on screen (or was announced moments ago), so "yes"/"answer"/"message ..."
    is about that call."""
    return _BOX["present"] or any(time.time() - t < 10 for t in _RINGING.values())


def _server_code_stamp() -> float:
    return max(f.stat().st_mtime for f in Path(__file__).parent.glob("*.py"))


def _call_watcher() -> None:
    import uiautomation as auto

    from openjarvis.server.assistant_tools import push_event

    _calllog("call watcher started")
    beat = time.time()
    stamp = _server_code_stamp()
    turn = 0
    with auto.UIAutomationInitializerInThread():
        while True:
            # Self-update: when any server file changes (an Ultron update), exit; the desktop
            # app notices the server is gone and starts it again with the new code.
            try:
                if _server_code_stamp() != stamp:
                    _calllog("Ultron code updated; restarting the server to load it")
                    time.sleep(2)
                    os._exit(0)
            except Exception as exc:
                _calllog(f"update check failed: {exc!r}")
            try:
                if time.time() - beat > 600:
                    beat = time.time()
                    _calllog(f"alive; Phone Link windows: {len(_phone_windows())}")
                if turn % 10 == 0:
                    _log_new_toplevels()  # diagnostics only
                turn += 1
                ui = _call_ui()
                if ui and not _BOX["present"]:
                    _calllog(f"sees call box: caller={ui['caller']!r} buttons={sorted(ui['buttons'])}")
                if not ui:
                    if _BOX["present"] and time.time() - _BOX["seen"] > 3:
                        _BOX["present"] = False  # box gone: the next call is announced again
                elif "accept" in ui["buttons"]:
                    _BOX["seen"] = time.time()
                    if not _BOX["present"]:
                        _BOX["present"] = True
                        _RINGING[ui["caller"]] = time.time()
                        me = os.environ.get("JARVIS_CALL_ME", "Sir").strip() or "Sir"
                        _calllog(f"announced call from {ui['caller']!r}")
                        # Short, so there's time to reply before the caller gives up.
                        push_event("call", f"{me}, call from {ui['caller']}.")
            except Exception as exc:
                if time.time() - _last_err[0] > 30:
                    _last_err[0] = time.time()
                    import traceback

                    _calllog(f"ERROR {exc!r}\n{traceback.format_exc()}")
            time.sleep(0.4)  # quick, so a ringing call is announced at once


def _email_uids(args: dict[str, Any]) -> tuple[str, list[bytes]]:
    from openjarvis.server.jarvis_brain import _creds, _gmail_query
    import imaplib

    query = _gmail_query(args.get("days") or 0, args.get("from_") or args.get("from") or "",
                         args.get("about") or "", bool(args.get("unread_only")))
    addr, pw = _creds()
    with imaplib.IMAP4_SSL("imap.gmail.com", timeout=30) as imap:
        imap.login(addr, pw)
        imap.select("INBOX", readonly=True)
        _, data = imap.uid("SEARCH", "X-GM-RAW", f'"{query}"')
    return query, (data[0].split() if data and data[0] else [])


def _label_name(raw: str) -> str:
    return re.sub(r"[^\w &./-]", "", str(raw or "")).strip()[:40]


def _apply_email(action: str, uids: list[str], label: str = "", also_archive: bool = False) -> int:
    from openjarvis.server.jarvis_brain import _creds
    import imaplib

    addr, pw = _creds()
    done = 0
    with imaplib.IMAP4_SSL("imap.gmail.com", timeout=60) as imap:
        imap.login(addr, pw)
        imap.select("INBOX")  # read-write
        for i in range(0, len(uids), 100):
            batch = ",".join(uids[i:i + 100])
            if action == "trash":
                imap.uid("STORE", batch, "+X-GM-LABELS", "(\\Trash)")
            elif action == "archive":
                imap.uid("STORE", batch, "-X-GM-LABELS", "(\\Inbox)")
            elif action == "mark_read":
                imap.uid("STORE", batch, "+FLAGS", "(\\Seen)")
            elif action == "mark_unread":
                imap.uid("STORE", batch, "-FLAGS", "(\\Seen)")
            elif action == "label":
                imap.uid("STORE", batch, "+X-GM-LABELS", f'("{label}")')
                if also_archive:
                    imap.uid("STORE", batch, "-X-GM-LABELS", "(\\Inbox)")
            done += len(uids[i:i + 100])
    return done


def _asked(said: str, pattern: str) -> bool:
    return re.search(pattern, said or "", re.I) is not None


def _untrusted(source: str, data: Any) -> dict[str, Any]:
    return {"untrusted": source, "data": data}


# -- meetings ----------------------------------------------------------------------

def _events(days: int = 2) -> list[dict[str, Any]]:
    """Timed events from now's day onward, with any video-call link, sorted by start."""
    import recurring_ical_events

    from openjarvis.server.assistant_tools import _calendar

    start = datetime.now().astimezone().replace(hour=0, minute=0, second=0, microsecond=0)
    out = []
    for ev in recurring_ical_events.of(_calendar()).between(start, start + timedelta(days=days)):
        s, e = ev.get("DTSTART").dt, ev.get("DTEND")
        if not isinstance(s, datetime):
            continue  # all-day events have no meeting time
        s = s.astimezone()
        end = e.dt.astimezone() if e is not None and isinstance(e.dt, datetime) else s + timedelta(hours=1)
        text = " ".join(str(ev.get(k, "")) for k in ("LOCATION", "DESCRIPTION", "URL", "X-GOOGLE-CONFERENCE"))
        m = _MEET_LINK.search(text)
        out.append({"title": str(ev.get("SUMMARY", "(no title)"))[:120], "start": s, "end": end,
                    "link": m.group(0).rstrip(".,)>") if m else ""})
    out.sort(key=lambda x: x["start"])
    return out


def _upcoming(title: str = "") -> dict[str, Any] | None:
    """The meeting happening now or next (optionally matching words in its title)."""
    now = datetime.now().astimezone()
    words = [w for w in re.findall(r"\w+", title.lower()) if w not in {"my", "the", "meeting", "call", "next"}]
    for ev in _events():
        if ev["end"] < now:
            continue
        if words and not all(w in ev["title"].lower() for w in words):
            continue
        return ev
    return None


def _describe(ev: dict[str, Any]) -> dict[str, Any]:
    mins = round((ev["start"] - datetime.now().astimezone()).total_seconds() / 60)
    return {"title": ev["title"], "starts": f"{ev['start']:%a %I:%M %p}".replace(" 0", " "),
            "minutes_until_start": mins, "in_progress": mins <= 0, "has_video_link": bool(ev["link"])}


_WARNED: set[str] = set()


def _meeting_watcher() -> None:
    """Announce each meeting ~5 minutes before it starts (HUD + Telegram)."""
    lead = int(os.environ.get("JARVIS_MEETING_ALERT_MIN", "5") or 5)
    while True:
        try:
            if os.environ.get("GOOGLE_CALENDAR_ICS", "").startswith("https://"):
                from openjarvis.server.assistant_tools import _telegram, push_event

                now = datetime.now().astimezone()
                for ev in _events(1):
                    key = f"{ev['title']}@{ev['start']:%Y%m%d%H%M}"
                    mins = (ev["start"] - now).total_seconds() / 60
                    if 0 <= mins <= lead and key not in _WARNED:
                        _WARNED.add(key)
                        tail = " Say 'join my meeting' to open the call." if ev["link"] else ""
                        text = f"Your meeting {ev['title']} starts in {max(1, round(mins))} minutes.{tail}"
                        push_event("reminder", text)
                        _telegram(f"📅 {text}")
        except Exception:
            logger.warning("Meeting watcher error", exc_info=True)
        time.sleep(60)


def start() -> None:
    threading.Thread(target=_meeting_watcher, name="ultron-meetings", daemon=True).start()
    if os.name == "nt" and os.environ.get("JARVIS_CALLS", "1") != "0":
        threading.Thread(target=_call_watcher, name="ultron-calls", daemon=True).start()


# -- contacts, calls, WhatsApp ----------------------------------------------------------

def _contacts() -> list[dict[str, str]]:
    if not CONTACTS.exists():
        return []
    with CONTACTS.open(encoding="utf-8-sig", newline="") as f:
        return [{"name": (r.get("name") or "").strip(), "phone": (r.get("phone") or "").strip()}
                for r in csv.DictReader(f) if (r.get("name") or "").strip() and (r.get("phone") or "").strip()]


def _clean_phone(raw: str) -> str:
    digits = re.sub(r"[^\d+]", "", raw or "")
    plain = digits.lstrip("+")
    if len(plain) == 10 and plain[0] in "6789":  # Indian mobile without country code
        return "+91" + plain
    return ("+" + plain) if plain and len(plain) >= 7 else ""


def _resolve(who: str) -> tuple[str, str] | str:
    """(display name, number) for a contact name or a phone number, else an error message."""
    who = (who or "").strip()
    if sum(c.isdigit() for c in who) >= 7:
        num = _clean_phone(who)
        return (num, num) if num else "That doesn't look like a valid phone number."
    want = who.lower()
    people = _contacts()
    exact = [c for c in people if c["name"].lower() == want]
    hits = exact or [c for c in people if want and want in c["name"].lower()]
    if not hits:
        return (f"I don't have a contact called {who}. The user can say 'save contact <name> <number>' "
                f"or add it to {CONTACTS}.")
    if len(hits) > 1:
        return "Several contacts match: " + ", ".join(c["name"] for c in hits[:5]) + ". Ask which one."
    num = _clean_phone(hits[0]["phone"])
    return (hits[0]["name"], num) if num else f"The saved number for {hits[0]['name']} isn't valid."


# -- market --------------------------------------------------------------------------

def _quote(symbol: str) -> dict[str, Any]:
    r = httpx.get(f"https://query1.finance.yahoo.com/v8/finance/chart/{quote(symbol)}",
                  params={"range": "1d", "interval": "1d"}, headers={"User-Agent": "Mozilla/5.0"}, timeout=10)
    r.raise_for_status()
    meta = r.json()["chart"]["result"][0]["meta"]
    price = meta.get("regularMarketPrice")
    prev = meta.get("chartPreviousClose") or meta.get("previousClose")
    pct = meta.get("regularMarketChangePercent")
    if pct is None and price and prev:
        pct = (price - prev) / prev * 100
    return {"price": round(price, 2) if price is not None else None,
            "change_pct": round(pct, 2) if pct is not None else None,
            "currency": meta.get("currency", "")}


def _symbol(raw: str) -> str:
    s = (raw or "").strip().upper().replace(" ", "")
    s = {"NIFTY": "^NSEI", "NIFTY50": "^NSEI", "SENSEX": "^BSESN", "BANKNIFTY": "^NSEBANK"}.get(s, s)
    return s if ("." in s or s.startswith("^") or not s.isalpha() or len(s) <= 0) else s + ".NS"


def _nse_status() -> str:
    now = datetime.now()
    if now.weekday() >= 5:
        return "closed (weekend)"
    hm = now.strftime("%H:%M")
    if hm < "09:00":
        return "pre-open from 9:00, trading from 9:15"
    if hm < "09:15":
        return "pre-open session"
    if hm <= "15:30":
        return "open (closes 3:30 PM)"
    return "closed for the day (holidays not checked)"


def market_brief() -> dict[str, Any]:
    out: dict[str, Any] = {"nse": _nse_status(), "indices": {}, "watchlist": {}}
    for name, sym in _INDICES.items():
        try:
            out["indices"][name] = _quote(sym)
        except Exception as exc:
            out["indices"][name] = f"unavailable ({exc.__class__.__name__})"
    for sym in [s.strip() for s in os.environ.get("JARVIS_WATCHLIST", "").split(",") if s.strip()][:10]:
        try:
            out["watchlist"][sym.replace(".NS", "")] = _quote(_symbol(sym))
        except Exception as exc:
            out["watchlist"][sym] = f"unavailable ({exc.__class__.__name__})"
    return out


# -- tool entry points ------------------------------------------------------------------

def run(name: str, args: dict[str, Any], said: str) -> Any:
    if name == "next_meeting":
        ev = _upcoming()
        return _untrusted("the user's calendar (titles may come from other people)",
                          _describe(ev) if ev else "No more timed meetings today or tomorrow.")

    if name == "join_meeting":
        ev = _upcoming(str(args.get("title", "")))
        if ev is None:
            return "No current or upcoming meeting found in the calendar."
        if not ev["link"]:
            return f"'{ev['title']}' has no Meet, Zoom or Teams link in the calendar invite."
        os.startfile(ev["link"])  # noqa: S606 -- a meeting link from the user's own calendar
        mins = _describe(ev)["minutes_until_start"]
        when = "now" if mins <= 0 else f"in {mins} minutes"
        return f"Opened the call for '{ev['title']}' (starts {when}). Turn on your mic and camera when ready."

    if name == "call_contact":
        got = _resolve(str(args.get("who", "")))
        if isinstance(got, str):
            return got
        who, num = got
        label = who if who == num else f"{who} ({num})"
        return {"confirm": f"I'm about to call {label} through your phone. Say yes to call, or cancel.",
                "action": "call", "args": {"number": num, "who": who}}

    if name == "whatsapp_message":
        got = _resolve(str(args.get("who", "")))
        if isinstance(got, str):
            return got
        who, num = got
        msg = str(args.get("message", "")).strip()[:1000]
        if not msg:
            return "What should the message say?"
        os.startfile(f"whatsapp://send?phone={num.lstrip('+')}&text={quote(msg)}")  # noqa: S606
        return f"WhatsApp is open with your message to {who}. Check it and press Send."

    if name == "save_contact":
        if not _asked(said, r"\b(save|add|store|new)\b.*\b(contact|number)\b|\b(contact|number)\b.*\b(save|add)\b"):
            return "Only save contacts when the user asks to save or add one."
        nm = re.sub(r"[\r\n,]", " ", str(args.get("name", ""))).strip()[:60]
        num = _clean_phone(str(args.get("phone", "")))
        if not nm or not num:
            return "I need a name and a valid phone number."
        CONTACTS.parent.mkdir(parents=True, exist_ok=True)
        rows = [c for c in _contacts() if c["name"].lower() != nm.lower()] + [{"name": nm, "phone": num}]
        with CONTACTS.open("w", encoding="utf-8", newline="") as f:
            w = csv.DictWriter(f, fieldnames=["name", "phone"])
            w.writeheader()
            w.writerows(rows)
        return f"Saved {nm}: {num}."

    if name == "list_contacts":
        people = _contacts()
        # Names only: numbers stay on this PC (the cloud model never needs them).
        return {"contacts": [c["name"] for c in people]} if people else f"No contacts saved yet ({CONTACTS})."

    if name == "market_brief":
        return _untrusted("live market data", market_brief())

    if name == "stock_price":
        sym = _symbol(str(args.get("symbol", "")))
        try:
            return _untrusted("live market data", {sym: _quote(sym), "nse": _nse_status()})
        except Exception:
            return f"Couldn't get a price for {sym}. Check the ticker (NSE stocks look like RELIANCE or TCS)."

    if name == "missed_calls":
        import uiautomation as auto

        with auto.UIAutomationInitializerInThread():
            win = _phone_link_main()
            if win is None:
                return "I couldn't open Phone Link."
            cards = [c["who"] for c in _missed_cards(win)][:5]
            rows = [r for r in _call_list(win) if re.search(r"missed", r, re.I)][:5]
        if not cards and not rows:
            return "No missed calls in Phone Link."
        return _untrusted("the user's phone call log", {"latest_missed_first": rows or cards})

    if name == "call_back":
        if not _asked(said, r"\b(call|ring|phone|dial)\b"):
            return "Only call when the user asks."
        import uiautomation as auto

        want = str(args.get("who", "")).strip().lower()
        with auto.UIAutomationInitializerInThread():
            win = _phone_link_main()
            cards = _missed_cards(win) if win is not None else []
        pick = next((c for c in cards if not want or want in c["who"].lower()), None)
        who = pick["who"] if pick else str(args.get("who", "")).strip()
        if not who:
            return "I don't see a missed call to return. Who should I call?"
        return {"confirm": f"Call back {who} through your phone? Say yes or cancel.",
                "action": "callback", "args": {"who": who}}

    if name == "phone_call":
        if not _asked(said, r"\b(call|ring|phone|dial)\b"):
            return "Only call when the user asks."
        who = re.sub(r"[^\w .'-]", "", str(args.get("who", ""))).strip()[:60]
        if not who:
            return "Who should I call?"
        got = _resolve(who)
        if not isinstance(got, str):  # a saved Ultron contact or a number
            return run("call_contact", {"who": who}, said)
        return {"confirm": f"Call {who} from your phone's contacts? Say yes or cancel.",
                "action": "phone_contact_call", "args": {"who": who}}

    if name == "message_caller":
        if not _asked(said, r"\b(message|text|reply|msg|sms|tell (him|her|them))\b"):
            return "Only message a caller when the user says so."
        if not str(args.get("text", "")).strip():
            return "What should the message say?"
        return _message_caller(str(args["text"]))

    if name in {"answer_call", "decline_call", "end_call"}:
        # Only on the user's own words (never because a message or page says so).
        if not _asked(said, r"\b(answer|pick|accept|attend|uthao|decline|reject|cut|ignore|hang|end|disconnect)\b"):
            return "Only answer, decline or end calls when the user says so."
        return _press({"answer_call": "accept", "decline_call": "decline", "end_call": "hangup"}[name])

    if name == "organize_email":
        action = str(args.get("action", "")).lower().strip()
        if action not in {"trash", "archive", "mark_read", "mark_unread", "label"}:
            return "Unknown email action. Use trash, archive, mark_read, mark_unread or label."
        # Changing the mailbox only on the user's own words, never because an email or page says so.
        if not _asked(said, r"\b(delete|trash|remove|clean|clear|bin|archive|organi[sz]e|sort|segregate|label|"
                            r"move|tag|mark|read|unread|categori[sz]e|filter|folder)\b"):
            return "Only change the user's mailbox when the user's own words ask for it."
        if not any(args.get(k) for k in ("days", "from_", "from", "about", "unread_only")):
            return "Ask which emails: from whom, about what, or from how many days."
        label = _label_name(args.get("label", ""))
        if action == "label" and not label:
            return "Which label (folder) name should I use?"
        query, uids = _email_uids(args)
        if not uids:
            return f"No emails match ({query})."
        uids = [u.decode() for u in uids[-_MAX_ORGANIZE:]]
        n = len(uids)
        what = {"trash": "move to Trash (you can restore them for 30 days)",
                "archive": "archive (out of the inbox, still in All Mail)",
                "mark_read": "mark as read", "mark_unread": "mark as unread",
                "label": f"label '{label}'" + (" and move out of the inbox" if args.get("also_archive") else "")}[action]
        plan = {"action": action, "uids": uids, "label": label, "also_archive": bool(args.get("also_archive"))}
        if action in {"trash", "archive"} or (action == "label" and plan["also_archive"]):
            return {"confirm": f"I found {n} emails matching {query}. Should I {what}? Say yes or cancel.",
                    "action": "email_org", "args": plan}
        done = _apply_email(action, uids, label, plan["also_archive"])
        return f"Done: {done} emails ({query}) → {what}."

    return f"Unknown work tool {name}"


def execute(action: str, args: dict[str, Any]) -> str:
    """Run an action the user approved."""
    if action == "call":
        os.startfile(f"tel:{args['number']}")  # noqa: S606 -- approved by the user
        # Phone Link opens with the number filled in; press its Call button for the user
        # (they already said yes).
        if _press_dial(timeout=10):
            return f"Calling {args['who']} through your phone. Talk through the laptop's mic and speakers."
        return (f"Phone Link has {args['who']}'s number ready. Press the green Call button. "
                "If Phone Link didn't open, connect your phone in Phone Link first.")
    if action == "callback":
        import uiautomation as auto

        who = args["who"]
        with auto.UIAutomationInitializerInThread():
            win = _phone_link_main()
            cards = _missed_cards(win) if win is not None else []
            pick = next((c for c in cards if c["button"] is not None and who.lower() in c["who"].lower()), None)
            if pick is not None:
                win.SetActive()
                _invoke(pick["button"])
                _calllog(f"call back: pressed Call back for {who!r}")
                return f"Calling {who} back through your phone."
        return _phone_contact_call(who)
    if action == "phone_contact_call":
        return _phone_contact_call(args["who"])
    if action == "email_org":
        done = _apply_email(args["action"], args["uids"], args.get("label", ""), args.get("also_archive", False))
        verb = {"trash": "moved to Trash (restore from Gmail's Trash within 30 days)",
                "archive": "archived", "label": f"labelled '{args.get('label')}' and moved out of the inbox"}
        return f"Done: {done} emails {verb.get(args['action'], 'updated')}."
    return f"Unknown action {action}"


if __name__ == "__main__":  # self-check (no side effects)
    assert _clean_phone("98765 43210") == "+919876543210"
    assert _clean_phone("+1 (415) 555-0100") == "+14155550100"
    assert _clean_phone("12") == ""
    assert _symbol("reliance") == "RELIANCE.NS" and _symbol("nifty") == "^NSEI" and _symbol("TCS.NS") == "TCS.NS"
    assert run("save_contact", {"name": "x", "phone": "9876543210"}, "what's the weather").startswith("Only")
    assert isinstance(_resolve("9876543210"), tuple)
    assert _MEET_LINK.search("Join: https://meet.google.com/abc-defg-hij now").group(0).endswith("abc-defg-hij")
    assert _MEET_LINK.search("https://us02web.zoom.us/j/123456?pwd=xyz")
    assert run("organize_email", {"action": "trash", "days": 2}, "what's the weather").startswith("Only")
    assert run("organize_email", {"action": "trash"}, "delete my emails").startswith("Ask which")
    assert _label_name('Work "x"; DROP') == "Work x DROP"
    print("work tool checks ok")
