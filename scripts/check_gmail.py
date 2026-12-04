r"""Gmail check for Ultron: shows whether the Gmail settings load and what Gmail answers.
Run from the OpenUltron folder:  .venv\Scripts\python.exe scripts\check_gmail.py
Never prints the password."""
import os

from openjarvis.jarvis_desktop import KEYS, load_env

load_env()
addr = os.environ.get("GMAIL_ADDRESS", "")
pw = os.environ.get("GMAIL_APP_PASSWORD", "").replace(" ", "")
print("Settings file:", KEYS, "| exists:", KEYS.exists())
print("GMAIL_ADDRESS:", addr or "(missing)")
print("GMAIL_APP_PASSWORD:", f"set, {len(pw)} letters (should be 16)" if pw else "(missing)")
if KEYS.exists():
    names = [ln.split("=", 1)[0].strip() for ln in KEYS.read_text(encoding="utf-8-sig").splitlines()
             if "=" in ln and not ln.strip().startswith("#")]
    print("Setting names in the file:", ", ".join(names))

try:
    from openjarvis.server.jarvis_brain import search_email

    got = search_email(2, limit=3)
    print(f"\nGMAIL WORKS: {got['total_matching']} emails in the last 2 days. Newest:")
    for m in got["messages"]:
        print(" -", m["date"][:22], "|", m["from"][:40], "|", m["subject"][:60])
except Exception as exc:
    print("\nGMAIL ERROR:", type(exc).__name__, "-", exc)
