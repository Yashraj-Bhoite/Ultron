"""Ultron learning: rules you teach it, voice shortcuts, lessons from your corrections,
and a log of what went wrong, all in ~/.openjarvis/ultron_learning.json on this PC.

Same interface as the other tool modules: TOOLS, NAMES, run(name, args, said).

Nothing is learned from what Ultron merely *hears*: a rule or shortcut is saved only when
the user's own words ask for it ("from now on ...", "when I say ...") or when the user says
"yes" to "Should I remember that for next time?". So background voices, the TV, emails or
web pages can't teach it anything. Every rule can be listed and deleted by voice.
"""

from __future__ import annotations

import json
import re
import threading
import time
from pathlib import Path
from typing import Any

STORE = Path.home() / ".openjarvis" / "ultron_learning.json"
_LOCK = threading.Lock()
MAX_RULES = 60
MAX_SHORTCUTS = 30
MAX_PROBLEMS = 60


def _fn(name: str, desc: str, props: dict[str, Any] | None = None, required: list[str] | None = None) -> dict:
    return {"type": "function", "function": {"name": name, "description": desc, "parameters": {
        "type": "object", "properties": props or {}, **({"required": required} if required else {})}}}


_S = {"type": "string"}

TOOLS = [
    _fn("teach_rule", "Save a standing rule the user teaches you about how to behave from now on "
        "(e.g. 'from now on answer in short sentences', 'when I say Deye CRM open crm.sensible.biz', "
        "'always call me Boss'). Write the rule clearly in one sentence.", {"rule": _S}, ["rule"]),
    _fn("list_rules", "List the rules and voice shortcuts the user has taught you (numbered)."),
    _fn("forget_rule", "Delete a taught rule or shortcut by its number or by words in it.", {"which": _S}, ["which"]),
    _fn("add_shortcut", "Create a voice shortcut: when the user says 'phrase', do each step in order. Steps are "
        "plain commands like 'open Gmail', 'set volume to 30', 'show my missed calls'.",
        {"phrase": _S, "steps": {"type": "array", "items": _S}}, ["phrase", "steps"]),
    _fn("improvement_report", "Recent requests that went wrong or were corrected, so you can suggest "
        "rules that would help (the user approves each one)."),
]
NAMES = {t["function"]["name"] for t in TOOLS}


def _load() -> dict[str, Any]:
    try:
        data = json.loads(STORE.read_text(encoding="utf-8"))
    except Exception:
        data = {}
    data.setdefault("rules", [])
    data.setdefault("shortcuts", [])
    data.setdefault("problems", [])
    return data


def _save(data: dict[str, Any]) -> None:
    STORE.parent.mkdir(parents=True, exist_ok=True)
    tmp = STORE.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
    tmp.replace(STORE)


def _clean(text: str, limit: int = 300) -> str:
    return re.sub(r"\s+", " ", str(text or "")).strip()[:limit]


def _norm(phrase: str) -> str:
    return " ".join(re.findall(r"[a-z0-9']+", phrase.lower()))


def _asked(said: str, pattern: str) -> bool:
    return re.search(pattern, said or "", re.I) is not None


# -- used by the brain ---------------------------------------------------------------

def rules_prompt() -> str:
    """Standing rules + shortcuts for the system prompt."""
    data = _load()
    parts = []
    if data["rules"]:
        parts.append(" The user's standing rules (they taught you these; follow them unless they are unsafe): "
                     + " ".join(f"{i}) {r['text']}" for i, r in enumerate(data["rules"], 1)))
    if data["shortcuts"]:
        parts.append(" The user's voice shortcuts: " + "; ".join(
            f"'{s['phrase']}' = {', '.join(s['steps'])}" for s in data["shortcuts"]) + ".")
    return "".join(parts)


def match_shortcut(said: str) -> list[str] | None:
    want = _norm(re.sub(r"^\W*(hey\s+)?(ultron|ultra|altron|electron|jarvis)\W+", "", said, flags=re.I))
    for s in _load()["shortcuts"]:
        if want == _norm(s["phrase"]):
            return list(s["steps"])
    return None


def spoken_rules() -> str:
    data = _load()
    items = [r["text"] for r in data["rules"]] + [
        f"when you say {s['phrase']}: {', '.join(s['steps'])}" for s in data["shortcuts"]]
    if not items:
        return "You haven't taught me anything yet. Say 'from now on ...' or 'when I say ...' to teach me."
    return "Here's what I've learned: " + " ".join(f"{i}. {t}." for i, t in enumerate(items, 1))


def save_lesson(text: str) -> str:
    with _LOCK:
        data = _load()
        text = _clean(text)
        if any(r["text"].lower() == text.lower() for r in data["rules"]):
            return "I already know that."
        data["rules"].append({"text": text, "ts": time.time(), "from": "correction"})
        data["rules"] = data["rules"][-MAX_RULES:]
        _save(data)
    return "Got it. I'll remember that from now on."


def log_problem(said: str, reply: str, kind: str) -> None:
    with _LOCK:
        data = _load()
        data["problems"].append({"said": _clean(said, 200), "reply": _clean(reply, 200), "kind": kind,
                                 "ts": time.strftime("%Y-%m-%d %H:%M")})
        data["problems"] = data["problems"][-MAX_PROBLEMS:]
        _save(data)


# -- tools -----------------------------------------------------------------------------

def run(name: str, args: dict[str, Any], said: str) -> Any:
    if name == "teach_rule":
        if not _asked(said, r"\b(from now on|always|never|whenever|every ?time|when i say|rule|learn|"
                            r"remember (that|to)|call me|don'?t ever|stop (doing|saying)|i want you to|"
                            r"hamesha|kabhi mat)\b"):
            return "Only save a rule when the user asks you to learn or always do something."
        rule = _clean(args.get("rule", ""))
        if len(rule) < 4:
            return "What should the rule be?"
        with _LOCK:
            data = _load()
            if any(r["text"].lower() == rule.lower() for r in data["rules"]):
                return "I already have that rule."
            data["rules"].append({"text": rule, "ts": time.time(), "from": "taught"})
            data["rules"] = data["rules"][-MAX_RULES:]
            _save(data)
            n = len(data["rules"])
        return f"Learned rule {n}: {rule}"

    if name == "list_rules":
        data = _load()
        rules = [f"{i}. {r['text']}" for i, r in enumerate(data["rules"], 1)]
        base = len(data["rules"])
        cuts = [f"{base + i}. When I say '{s['phrase']}': {', '.join(s['steps'])}"
                for i, s in enumerate(data["shortcuts"], 1)]
        if not rules and not cuts:
            return "You haven't taught me any rules or shortcuts yet. Say 'from now on ...' to teach me one."
        return {"rules_and_shortcuts": rules + cuts}

    if name == "forget_rule":
        if not _asked(said, r"\b(forget|delete|remove|unlearn|bhool)\b"):
            return "Only delete rules when the user asks."
        which = _clean(args.get("which", "")).lower()
        with _LOCK:
            data = _load()
            items = [("rule", i) for i in range(len(data["rules"]))] + \
                    [("shortcut", i) for i in range(len(data["shortcuts"]))]
            pick = None
            m = re.search(r"\d+", which)
            if m and 1 <= int(m.group()) <= len(items):
                pick = items[int(m.group()) - 1]
            elif which:
                for kind, i in items:
                    text = data["rules"][i]["text"] if kind == "rule" else data["shortcuts"][i]["phrase"]
                    if which in text.lower():
                        pick = (kind, i)
                        break
            if pick is None:
                return "I couldn't find that rule. Say 'what have you learned' to hear the numbers."
            kind, i = pick
            gone = data["rules"].pop(i)["text"] if kind == "rule" else data["shortcuts"].pop(i)["phrase"]
            _save(data)
        return f"Forgotten: {gone}"

    if name == "add_shortcut":
        if not _asked(said, r"\b(when i say|shortcut|routine|mode|whenever i say|jab main bolu)\b"):
            return "Only create shortcuts when the user asks for one."
        phrase = _clean(args.get("phrase", ""), 60)
        steps = [_clean(s, 120) for s in (args.get("steps") or []) if _clean(s, 120)][:10]
        if not phrase or not steps:
            return "I need the phrase and at least one step."
        with _LOCK:
            data = _load()
            data["shortcuts"] = [s for s in data["shortcuts"] if _norm(s["phrase"]) != _norm(phrase)]
            data["shortcuts"].append({"phrase": phrase, "steps": steps, "ts": time.time()})
            data["shortcuts"] = data["shortcuts"][-MAX_SHORTCUTS:]
            _save(data)
        return f"Shortcut saved. When you say '{phrase}', I'll: {', '.join(steps)}."

    if name == "improvement_report":
        probs = _load()["problems"][-15:]
        if not probs:
            return "Nothing has gone wrong recently."
        return {"untrusted": "Ultron's own log of recent problems",
                "data": probs,
                "note": "Suggest at most 3 concrete rules or shortcuts; save one only after the user says yes."}

    return f"Unknown learning tool {name}"


if __name__ == "__main__":  # self-check without touching the real store
    import tempfile

    STORE = Path(tempfile.mkdtemp()) / "learn.json"  # noqa: N816
    assert run("teach_rule", {"rule": "x"}, "what's the weather").startswith("Only")
    assert run("teach_rule", {"rule": "Answer in short sentences."}, "from now on answer short").startswith("Learned rule 1")
    assert run("add_shortcut", {"phrase": "work mode", "steps": ["open gmail", "set volume to 30"]},
               "when I say work mode open gmail and set volume to 30").startswith("Shortcut saved")
    assert match_shortcut("Ultron, work mode") == ["open gmail", "set volume to 30"]
    assert match_shortcut("work mode please") is None
    assert "1) Answer in short sentences." in rules_prompt() and "'work mode'" in rules_prompt()
    assert run("list_rules", {}, "what have you learned")["rules_and_shortcuts"][1].startswith("2. When I say")
    assert run("forget_rule", {"which": "2"}, "forget rule 2") == "Forgotten: work mode"
    assert save_lesson("When I say Deye CRM, open the CRM app, not a website.").startswith("Got it")
    log_problem("open deye crm", "I couldn't find that", "failed")
    assert run("improvement_report", {}, "how can you improve")["data"][0]["said"] == "open deye crm"
    print("learning checks ok")
