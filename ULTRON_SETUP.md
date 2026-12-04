# Ultron: setup on a new Windows PC

Personal build of [OpenUltron](https://github.com/codeWithNitish01/OpenUltron) (Apache-2.0) with:
incoming-call handling via Phone Link (announce, Answer / Decline / Message, missed calls, call back),
Gmail search / read / organise, learning (rules, voice shortcuts, corrections), faster replies,
echo filtering, and a self-restarting server.

**No keys or personal data are in this repository.** They live in `%USERPROFILE%\.openjarvis\`
on each PC (see step 4).

**On your phone:** see [MOBILE_SETUP.md](MOBILE_SETUP.md) for the free installable Ultron app
(Gmail, Calendar, YouTube, Instagram/Facebook, Telegram, WhatsApp, shared memory).

## 1. Install the tools (once)
```powershell
winget install Python.Python.3.12
winget install OpenJS.NodeJS
winget install Git.Git
powershell -c "irm https://astral.sh/uv/install.ps1 | iex"
winget install Ollama.Ollama
npm install -g npm@11 omniroute
```
Close and reopen PowerShell after installing.

## 2. Get the code
```powershell
cd $HOME\Desktop
git clone https://github.com/Yashraj-Bhoite/Ultron.git
cd Ultron
```
Later updates: `git pull` in this folder.

## 3. Install Ultron
Use the signed python.org Python (Windows Smart App Control blocks unsigned interpreters):
```powershell
uv venv --python "$env:LOCALAPPDATA\Programs\Python\Python312\python.exe"
uv sync --inexact --extra desktop --extra voice --extra browser
cd frontend; npm install; cd ..
ollama pull qwen3.5:2b
```

## 4. Your keys (never commit these)
```powershell
mkdir $HOME\.openjarvis -Force
notepad $HOME\.openjarvis\cloud-keys.env
```
```
NVIDIA_API_KEY=nvapi-...
JARVIS_CREATOR=Yashraj
JARVIS_HOME_CITY=Pune
OMNIROUTE_LOCAL_FALLBACK=qwen3.5:2b
# optional
GMAIL_ADDRESS=you@gmail.com
GMAIL_APP_PASSWORD=xxxx xxxx xxxx xxxx
GOOGLE_CALENDAR_ICS=https://calendar.google.com/calendar/ical/...
JARVIS_WATCHLIST=RELIANCE.NS,TCS.NS
JARVIS_CALL_ME=Sir
TELEGRAM_BOT_TOKEN=...
# shared memory with the phone app (MOBILE_SETUP.md step 7)
SUPABASE_URL=https://xxxx.supabase.co
SUPABASE_SERVICE_KEY=...
```
OmniRoute storage key (so saved provider keys survive restarts):
```powershell
mkdir $HOME\.omniroute -Force
$k = -join ((1..64) | ForEach-Object { '{0:x}' -f (Get-Random -Maximum 16) })
Add-Content $HOME\.omniroute\.env "STORAGE_ENCRYPTION_KEY=$k"
```

## 5. OmniRoute (the AI router)
Start Ultron once (step 6), open http://127.0.0.1:20128 (default password `CHANGEME`, change it), then:
- **Providers**: add **NVIDIA NIM** (`nvapi-` key) and **Gemini (Google AI Studio)** (free `AIza...` key; don't add billing).
- **Combos**: create `jarvis-free`, strategy **Priority**:
  1. Gemini 3.1 Flash Lite
  2. Nemotron 3.5 Lightning
  3. Nemotron 3 Nano Omni
  4. Nemotron 3.5 Super
  5. Nemotron 3 Ultra
- Keep client API-key auth **off** (or set `OMNIROUTE_API_KEY=` in cloud-keys.env).

## 6. Run
```powershell
.venv\Scripts\python.exe -m openjarvis.jarvis_desktop --open
```
or double-click **Start Jarvis.cmd**. Say **"Ultron"**.

## 7. Calls (optional, Android + Phone Link)
- Pair the phone in **Phone Link** with **Calls** enabled (Bluetooth), Pixel: Link to Windows battery = Unrestricted.
- Windows **Settings → System → Notifications**: Do not disturb **Off**, **Calls (via Phone Link)** **On**.
- Logs: `logs\calls.log`. Check: `.venv\Scripts\python.exe scripts\find_call_popup.py` while a call rings.

## Voice cheat-sheet
- Calls: "answer" / "decline" / "message them I'm driving", "show my missed calls", "call him back"
- Gmail: "emails from the last 2 days", "delete all emails from X this week", "label LinkedIn emails as LinkedIn"
- Learning: "from now on ...", "when I say work mode: ...", "what have you learned?", "forget rule 2", "how can you improve?"
- Market: "market update", "what's Reliance at?"
